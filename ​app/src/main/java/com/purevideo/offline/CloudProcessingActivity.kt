package com.purevideo.offline

import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Optional cloud workflow. Local processing is untouched and remains available
 * without ads. The selected media is not opened for upload until the user
 * explicitly consents and Google's server-side reward verification succeeds.
 */
class CloudProcessingActivity : AppCompatActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var selectedUri: Uri? = null
    private var selectedName: String = "media"
    private lateinit var status: TextView
    private lateinit var startButton: Button

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedUri = uri
            runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            selectedName = queryDisplayName(uri)
            findViewById<TextView>(R.id.cloudSelectedFile).text = selectedName
            status.text = "تم اختيار الملف. لن يُرفع إلا بعد الموافقة وتأكيد مكافأة الإعلان."
            startButton.isEnabled = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cloud_processing)
        status = findViewById(R.id.cloudStatus)
        startButton = findViewById(R.id.cloudStartBtn)
        startButton.isEnabled = false

        findViewById<Button>(R.id.cloudSelectFileBtn).setOnClickListener {
            picker.launch(arrayOf("video/*", "audio/*"))
        }
        startButton.setOnClickListener { requestCloudConsent() }

        if (BuildConfig.CLOUD_API_BASE_URL.isBlank()) {
            status.text = "الخادم السحابي لم يُنشر أو يُربط بعنوانه بعد. المعالجة المحلية تعمل كالمعتاد."
            startButton.isEnabled = false
        }
    }

    private fun requestCloudConsent() {
        if (selectedUri == null) {
            status.text = "اختاري ملفًا أولاً."
            return
        }
        AlertDialog.Builder(this)
            .setTitle("الموافقة على رفع الملف")
            .setMessage(
                "سيُرسل الملف المحدد إلى خادم PureVideo لمعالجته. " +
                    "قد تستهلك العملية بيانات الإنترنت، وسيُحذف الملف المؤقت بعد تجهيز النتيجة. " +
                    "بعد الموافقة سيظهر إعلان اختياري بمكافأة. لن يتم الرفع إذا لم تكتمل مشاهدة الإعلان أو لم تؤكد Google المكافأة."
            )
            .setPositiveButton("أوافق وأتابع") { _, _ -> createSessionAndLoadAd() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun createSessionAndLoadAd() {
        startButton.isEnabled = false
        status.text = "جارٍ تجهيز جلسة آمنة للإعلان..."
        worker.execute {
            try {
                val session = postForJson("/api/cloud/session")
                val sessionId = session.getString("session_id")
                val nonce = session.getString("ssv_custom_data")
                runOnUiThread {
                    status.text = "جارٍ تحميل إعلان المكافأة..."
                    RewardedAdsManager.loadAfterConsent(
                        this,
                        nonce,
                        onLoaded = {
                            runOnUiThread {
                                AlertDialog.Builder(this)
                                    .setTitle("إعلان اختياري")
                                    .setMessage("شاهدي الإعلان بالكامل للحصول على معالجة سحابية مجانية. لن يتم رفع الملف دون تأكيد المكافأة.")
                                    .setPositiveButton("مشاهدة الإعلان") { _, _ ->
                                        status.text = "الإعلان قيد العرض..."
                                        RewardedAdsManager.show(
                                            this,
                                            onReward = { _, _ ->
                                                status.text = "تم استلام إشارة المكافأة. ننتظر تأكيد Google الآمن..."
                                                waitForServerRewardThenUpload(sessionId)
                                            },
                                            onUnavailable = { message ->
                                                status.text = "لم يكتمل الإعلان: $message لم يتم رفع الملف."
                                                startButton.isEnabled = true
                                            }
                                        )
                                    }
                                    .setNegativeButton("ليس الآن") { _, _ ->
                                        status.text = "تم الإلغاء. لم يتم رفع الملف."
                                        startButton.isEnabled = true
                                    }
                                    .setOnCancelListener {
                                        status.text = "تم الإلغاء. لم يتم رفع الملف."
                                        startButton.isEnabled = true
                                    }
                                    .show()
                            }
                        },
                        onFailed = { message ->
                            runOnUiThread {
                                status.text = "الإعلان غير متاح حاليًا: $message لم يتم رفع الملف."
                                startButton.isEnabled = true
                            }
                        }
                    )
                }
            } catch (error: Exception) {
                runOnUiThread {
                    status.text = "تعذر تجهيز الخدمة السحابية: ${error.message ?: "خطأ اتصال"}. لم يتم رفع الملف."
                    startButton.isEnabled = true
                }
            }
        }
    }

    private fun waitForServerRewardThenUpload(sessionId: String) {
        worker.execute {
            try {
                var verified = false
                for (attempt in 0 until 60) {
                    val state = getJson("/api/cloud/session/$sessionId")
                    if (state.optBoolean("rewarded")) {
                        verified = true
                        break
                    }
                    Thread.sleep(2_000)
                }
                if (!verified) throw IllegalStateException("لم يصل تأكيد المكافأة من Google خلال المهلة.")
                runOnUiThread { status.text = "تم تأكيد المكافأة. جارٍ رفع الملف ومعالجته..." }
                val uri = selectedUri ?: throw IllegalStateException("لم يعد الملف المحدد متاحًا.")
                val resultUri = uploadAndDownload(sessionId, uri, selectedName)
                runOnUiThread {
                    status.text = "اكتملت المعالجة السحابية. حُفظ الناتج في مجلد التنزيلات: $resultUri"
                    Toast.makeText(this, "اكتملت المعالجة السحابية", Toast.LENGTH_LONG).show()
                    startButton.isEnabled = true
                }
            } catch (error: Exception) {
                runOnUiThread {
                    status.text = "تعذرت المعالجة السحابية: ${error.message ?: "خطأ غير معروف"}. لم يُستخدم أي مسار بديل لرفع الملف."
                    startButton.isEnabled = true
                }
            }
        }
    }

    private fun postForJson(path: String): JSONObject = requestJson(path, "POST")
    private fun getJson(path: String): JSONObject = requestJson(path, "GET")

    private fun requestJson(path: String, method: String): JSONObject {
        val connection = URL(apiUrl(path)).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.setRequestProperty("Accept", "application/json")
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) throw IllegalStateException("HTTP $code: $body")
            JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    private fun uploadAndDownload(sessionId: String, uri: Uri, filename: String): Uri {
        val boundary = "PureVideo-${UUID.randomUUID()}"
        val safeFilename = filename.replace(Regex("[\\r\\n\\\"]"), "_").take(100).ifBlank { "media" }
        val connection = URL(apiUrl("/api/cloud/process")).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 30_000
        connection.readTimeout = 60 * 60 * 1000
        connection.setChunkedStreamingMode(1024 * 1024)
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        try {
            BufferedOutputStream(connection.outputStream).use { output ->
                fun writeText(value: String) {
                    output.write(value.toByteArray(Charsets.UTF_8))
                }
                writeText("--$boundary\r\nContent-Disposition: form-data; name=\"session_id\"\r\n\r\n$sessionId\r\n")
                writeText("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safeFilename\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                contentResolver.openInputStream(uri)?.use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                } ?: throw IllegalStateException("تعذر قراءة الملف المحدد.")
                writeText("\r\n--$boundary--\r\n")
                output.flush()
            }

            val code = connection.responseCode
            if (code !in 200..299) {
                val message = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("HTTP $code: $message")
            }
            val contentType = connection.contentType.orEmpty()
            val isVideo = contentType.contains("video")
            val extension = if (isVideo) ".mp4" else ".mp3"
            val mimeType = if (isVideo) "video/mp4" else "audio/mpeg"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "PureVideo_Cloud_${System.currentTimeMillis()}$extension")
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PureVideo")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val savedUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("تعذر إنشاء ملف في مجلد التنزيلات.")
            try {
                contentResolver.openOutputStream(savedUri)?.use { output ->
                    BufferedInputStream(connection.inputStream).use { input -> input.copyTo(output) }
                } ?: throw IllegalStateException("تعذر حفظ الملف الناتج.")
                contentResolver.update(savedUri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
                return savedUri
            } catch (error: Exception) {
                contentResolver.delete(savedUri, null, null)
                throw error
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun apiUrl(path: String): String =
        BuildConfig.CLOUD_API_BASE_URL.trimEnd('/') + path

    private fun queryDisplayName(uri: Uri): String {
        val cursor = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
        return cursor?.use {
            if (it.moveToFirst()) it.getString(0) else "media"
        } ?: "media"
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}
