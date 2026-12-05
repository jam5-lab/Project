package com.purevideo.offline

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.arthenica.ffmpegkit.FFmpegKit
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private var selectedUri: Uri? = null
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private val worker = Executors.newSingleThreadExecutor()
    private val processing = AtomicBoolean(false)
    private var engineReady = false

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selectedUri = uri
        statusText.text = if (uri == null) "لم يتم اختيار ملف" else "تم اختيار الملف. جاهز للمعالجة دون إنترنت."
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { /* Some providers do not grant persistable access. */ }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        val selectButton = findViewById<Button>(R.id.selectFileBtn)
        startButton = findViewById(R.id.startProcessBtn)
        val modeGroup = findViewById<RadioGroup>(R.id.outputModeGroup)

        acceptSharedMedia(intent)

        selectButton.setOnClickListener {
            if (!processing.get()) picker.launch(arrayOf("video/*", "audio/*"))
        }
        startButton.setOnClickListener {
            val uri = selectedUri
            if (uri == null) {
                statusText.text = "اختاري ملف فيديو أو صوت أولاً"
                return@setOnClickListener
            }
            processLocally(uri, modeGroup.checkedRadioButtonId == R.id.modeAudio)
        }
    }

    private fun acceptSharedMedia(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND) return
        val sharedUri = incoming.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
        selectedUri = sharedUri
        try {
            contentResolver.takePersistableUriPermission(
                sharedUri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
            // The temporary read grant from the share intent is still usable.
        }
        statusText.text = "تم استلام الملف من التطبيق الآخر. اختاري صيغة الإخراج ثم ابدئي العزل."
    }

    private fun processLocally(sourceUri: Uri, audioOnly: Boolean) {
        if (!processing.compareAndSet(false, true)) return
        startButton.isEnabled = false
        statusText.text = "جاري تجهيز محرك العزل المحلي..."

        worker.execute {
            val workDir = File(cacheDir, "purevideo_work").apply {
                deleteRecursively()
                mkdirs()
            }
            try {
                val input = File(workDir, "input.media")
                contentResolver.openInputStream(sourceUri)?.use { stream ->
                    input.outputStream().use { stream.copyTo(it) }
                } ?: throw IOException("تعذر فتح الملف المختار")
                if (input.length() == 0L) throw IOException("الملف فارغ أو غير قابل للقراءة")

                val model = File(filesDir, MODEL_FILE)
                if (!model.exists() || model.length() < MIN_MODEL_BYTES) {
                    showStatus("جاري تجهيز نموذج العزل المضمّن...")
                    assets.open(MODEL_FILE).use { source ->
                        model.outputStream().use { target -> source.copyTo(target) }
                    }
                }
                if (model.length() < MIN_MODEL_BYTES) throw IOException("ملف نموذج العزل غير مكتمل")

                val raw = File(workDir, "decoded.f32")
                runFfmpeg(
                    "-hide_banner -nostdin -loglevel error -y -threads 1 " +
                        "-i ${quote(input.absolutePath)} -vn -ac 2 -ar 44100 " +
                        "-f f32le -acodec pcm_f32le ${quote(raw.absolutePath)}"
                )
                if (!raw.exists() || raw.length() < 4096L) {
                    throw IOException("تعذر استخراج الصوت من الملف")
                }

                showStatus("جاري تحميل نموذج Demucs على الجوال...")
                NativeEngine.loadModel(model.absolutePath)
                engineReady = true
                val prepared = File(workDir, "prepared.f32")
                NativeEngine.prepareInput(raw.absolutePath, 44100, 2, prepared.absolutePath) { fraction, stage ->
                    showStatus("تجهيز الصوت: ${(fraction * 100).toInt()}%")
                    true
                }

                val stems = File(workDir, "stems").apply { mkdirs() }
                showStatus("جاري عزل الموسيقى محليًا. قد تستغرق العملية وقتًا...")
                NativeEngine.separate(
                    prepared.absolutePath,
                    stems.absolutePath,
                    selected = setOf("vocals", "other"),
                    threads = 1,
                    computeThreads = 0,
                    gpu = true
                ) { fraction, stage ->
                    showStatus("عزل الموسيقى: ${(fraction * 100).toInt()}%")
                    true
                }

                val vocals = File(stems, "vocals.wav")
                val ambience = File(stems, "other.wav")
                if (!vocals.exists() || vocals.length() == 0L) {
                    throw IOException("لم ينتج محرك العزل مسار الصوت البشري")
                }

                val mixed = File(workDir, if (audioOnly) "PureVideo.mp3" else "PureVideo.mp4")
                // Keep input index 0 as the original media, index 1 as vocals,
                // and index 2 as the low-level residual/ambience stem.
                val finalInputs = "-i ${quote(input.absolutePath)} " +
                    "-i ${quote(vocals.absolutePath)} " +
                    (if (ambience.exists() && ambience.length() > 0L) {
                        "-i ${quote(ambience.absolutePath)} "
                    } else "")
                val finalMap = if (audioOnly) {
                    "-map [a] -vn -c:a libmp3lame -b:a 192k"
                } else {
                    "-map 0:v:0 -map [a] -c:v copy -c:a aac -b:a 192k -shortest -movflags +faststart"
                }
                val finalFilter = if (ambience.exists() && ambience.length() > 0L) {
                    "[1:a]volume=1.0[v];[2:a]volume=0.12[o];[v][o]amix=inputs=2:duration=first:dropout_transition=0[a]"
                } else "[1:a]anull[a]"
                val finalCommand = "-hide_banner -nostdin -loglevel error -y -threads 1 " +
                    finalInputs + "-filter_complex " + quote(finalFilter) + " " +
                    finalMap + " ${quote(mixed.absolutePath)}"
                runFfmpeg(finalCommand)

                if (!mixed.exists() || mixed.length() == 0L) {
                    throw IOException("فشل إنشاء الملف النهائي")
                }
                val saved = saveToMediaLibrary(mixed, audioOnly)
                finish("اكتملت المعالجة دون إنترنت، وحُفظ الملف في مجلد PureVideo.")
                Log.i(TAG, "Saved processed media: $saved")
            } catch (error: Throwable) {
                Log.e(TAG, "Offline separation failed", error)
                finish("تعذرت المعالجة: ${error.message ?: "خطأ غير معروف"}. لم يُحذف الملف الأصلي.")
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    private fun runFfmpeg(command: String) {
        val session = FFmpegKit.execute(command)
        if (!session.returnCode.isValueSuccess) {
            val details = session.allLogsAsString.orEmpty().takeLast(2500)
            throw IOException("فشل FFmpeg: $details")
        }
    }

    private fun saveToMediaLibrary(file: File, audioOnly: Boolean): Uri {
        val collection = if (audioOnly) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (audioOnly) "audio/mpeg" else "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH,
                    if (audioOnly) "Music/PureVideo" else "Movies/PureVideo")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(collection, values)
            ?: throw IOException("تعذر إنشاء ملف في مكتبة الجهاز")
        try {
            contentResolver.openOutputStream(uri, "w")?.use { output ->
                file.inputStream().use { it.copyTo(output) }
            } ?: throw IOException("تعذر كتابة الملف النهائي")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                contentResolver.update(uri, done, null, null)
            }
            return uri
        } catch (error: Exception) {
            contentResolver.delete(uri, null, null)
            throw error
        }
    }

    private fun quote(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    private fun showStatus(message: String) {
        runOnUiThread { if (!isFinishing && !isDestroyed) statusText.text = message }
    }

    private fun finish(message: String) {
        processing.set(false)
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                startButton.isEnabled = true
                statusText.text = message
            }
        }
    }

    override fun onDestroy() {
        if (engineReady) NativeEngine.cancel()
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PureVideo"
        private const val MODEL_FILE = "htdemucs_6s.safetensors"
        private const val MIN_MODEL_BYTES = 50_000_000L
    }
}
