package com.purevideo.offline

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.ArrayAdapter
import org.json.JSONObject
import org.json.JSONArray
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.arthenica.ffmpegkit.FFmpegKit
import dev.ffmpegkit_maintained.ytdlp.compat.*
import com.chaquo.python.Python
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private var selectedUri: Uri? = null
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private lateinit var linkInput: EditText
    private lateinit var qualitySpinner: Spinner
    private lateinit var inspectButton: Button
    private lateinit var linkProcessButton: Button
    private lateinit var updateButton: Button
    private val updateChecking = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor()
    private val processing = AtomicBoolean(false)
    private var engineReady = false
    private var selectedFormatIds: List<String> = emptyList()
    private var inspectedUrl: String? = null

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
        linkInput = findViewById(R.id.videoUrlInput)
        qualitySpinner = findViewById(R.id.qualitySpinner)
        inspectButton = findViewById(R.id.inspectUrlBtn)
        linkProcessButton = findViewById(R.id.processUrlBtn)
        updateButton = findViewById(R.id.checkUpdatesBtn)
        findViewById<Button>(R.id.appInfoSettingsBtn).setOnClickListener { showInfoAndSettingsMenu() }

        acceptSharedMedia(intent)
        acceptSharedLink(intent)
        inspectButton.setOnClickListener { inspectRemoteUrl() }
        linkProcessButton.setOnClickListener { processRemoteUrl() }
        updateButton.setOnClickListener { checkForUpdates(showUpToDate = true) }
        if (settings().getBoolean(KEY_AUTO_CHECK_UPDATES, true)) {
            checkForUpdates(showUpToDate = false)
        }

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

    private fun acceptSharedLink(incoming: Intent?) {
        if (incoming?.action == Intent.ACTION_SEND && incoming.type == "text/plain") {
            linkInput.setText(incoming.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
            statusText.text = "تم استلام الرابط. افحصيه لتنزيله ومعالجته على الهاتف."
        } else if (incoming?.action == Intent.ACTION_VIEW) {
            linkInput.setText(incoming.dataString.orEmpty())
            statusText.text = "تم استلام الرابط. افحصيه لتنزيله ومعالجته على الهاتف."
        }
    }

    private fun settings() = getSharedPreferences("purevideo_settings", MODE_PRIVATE)

    private fun showInfoAndSettingsMenu() {
        AlertDialog.Builder(this)
            .setTitle("PureVideo")
            .setItems(arrayOf("معلومات التطبيق", "الإعدادات")) { _, choice ->
                if (choice == 0) showAppInformation() else showAppSettings()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showAppInformation() {
        // Public-facing information only. Keep device diagnostics and internal
        // implementation details out of the user-facing app information screen.
        val details = """
            PureVideo
            الإصدار: ${BuildConfig.VERSION_NAME}

            يساعدك التطبيق على تقليل الموسيقى مع الحفاظ على الصوت البشري قدر الإمكان.

            تتم معالجة الملفات المختارة من الجهاز محليًا على الهاتف، ولا يُحذف الملف الأصلي بعد المعالجة.
            يتطلب فحص الروابط العامة وتنزيلها اتصالًا بالإنترنت.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("حول PureVideo")
            .setMessage(details)
            .setPositiveButton("حسنًا", null)
            .setNeutralButton("الإعدادات") { _, _ -> showAppSettings() }
            .show()
    }

    private fun showAppSettings() {
        val prefs = settings()
        val labels = arrayOf(
            "التحقق تلقائيًا من التحديثات عند فتح التطبيق",
            "إبقاء الشاشة مضاءة أثناء المعالجة",
            "عرض تفاصيل مراحل المعالجة ونسب التقدم"
        )
        val keys = arrayOf(
            KEY_AUTO_CHECK_UPDATES,
            KEY_KEEP_SCREEN_ON,
            KEY_DETAILED_PROGRESS
        )
        val checked = BooleanArray(keys.size) { index ->
            prefs.getBoolean(keys[index], true)
        }
        AlertDialog.Builder(this)
            .setTitle("إعدادات PureVideo")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                prefs.edit().putBoolean(keys[which], isChecked).apply()
                if (which == 1) setProcessingScreenState(processing.get())
            }
            .setPositiveButton("تم", null)
            .setNeutralButton("معلومات التطبيق") { _, _ -> showAppInformation() }
            .show()
    }

    private fun setProcessingScreenState(active: Boolean) {
        val keepAwake = settings().getBoolean(KEY_KEEP_SCREEN_ON, true)
        if (active && keepAwake) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun showProgress(message: String) {
        if (settings().getBoolean(KEY_DETAILED_PROGRESS, true)) {
            showStatus(message)
        }
    }

    private fun initializeDownloader() {
        // yt-dlp and its FFmpeg helper run inside this Android process.
        YoutubeDL.init(applicationContext)
    }

    /**
     * Metadata-only inspection: yt-dlp extracts available progressive formats
     * without downloading the video bytes.
     */
    private fun inspectRemoteUrl() {
        val video = linkInput.text.toString().trim()
        if (!video.startsWith("https://") && !video.startsWith("http://")) {
            statusText.text = "أدخلي رابط فيديو صحيحًا يبدأ بـ https:// أو http://"
            return
        }
        if (!processing.compareAndSet(false, true)) return
        inspectButton.isEnabled = false
        statusText.text = "جارٍ فحص الفيديو واستخراج الدقات المتاحة..."
        worker.execute {
            try {
                initializeDownloader()
                val python = Python.getInstance()
                val ytDlp = python.getModule("yt_dlp")
                val options = python.getBuiltins().callAttr("dict")
                // PyObject.put can be interpreted as attribute assignment by the
                // Java-Python bridge. Use Python's mapping protocol explicitly.
                options.callAttr("__setitem__", "quiet", true)
                options.callAttr("__setitem__", "no_warnings", true)
                options.callAttr("__setitem__", "skip_download", true)
                options.callAttr("__setitem__", "noplaylist", true)
                val extractor = ytDlp.callAttr("YoutubeDL", options)
                val info = extractor.callAttr("extract_info", video, false)
                val formats = info.get("formats")?.asList().orEmpty()

                // Reject silent or video-only pages before offering a download.
                // Some platforms expose video and audio as separate format entries.
                val hasAudio = formats.any { format ->
                    val codec = format.get("acodec")?.toString().orEmpty()
                    codec.isNotBlank() && codec.lowercase() !in setOf("none", "null")
                }
                if (!hasAudio) {
                    throw IOException("لم يعثر yt-dlp على مسار صوت قابل للتنزيل لهذا الرابط.")
                }

                val heights = formats.mapNotNull { format ->
                    val height = format.get("height")?.toString()?.toIntOrNull() ?: 0
                    val codec = format.get("vcodec")?.toString().orEmpty()
                    if (codec.isNotBlank() && codec != "none" && height > 0) height else null
                }
                val qualityOptions = VideoFormatSelector.fromHeights(heights)
                val selectors = qualityOptions.map { it.selector }
                val labels = qualityOptions.map { it.label }
                val title = info.get("title")?.toString().orEmpty()
                runOnUiThread {
                    selectedFormatIds = selectors
                    inspectedUrl = video
                    qualitySpinner.adapter = ArrayAdapter(
                        this, android.R.layout.simple_spinner_dropdown_item, labels
                    )
                    qualitySpinner.setSelection(0)
                    statusText.text = "تم فحص الفيديو: ${title.ifBlank { "بدون عنوان" }} — ${labels.size} خيار جودة متاح."
                }
            } catch (error: Exception) {
                showStatus("تعذر فحص الرابط: ${error.message ?: "الرابط غير مدعوم أو يتطلب صلاحية وصول"}")
            } finally {
                processing.set(false)
                runOnUiThread { inspectButton.isEnabled = true }
            }
        }
    }

    private fun processRemoteUrl() {
        val video = linkInput.text.toString().trim()
        if (!video.startsWith("https://") && !video.startsWith("http://")) {
            statusText.text = "أدخلي رابط فيديو صحيحًا أولاً."
            return
        }
        if (selectedFormatIds.isEmpty() || inspectedUrl != video) {
            statusText.text = "افحصي هذا الرابط أولاً لاستخراج دقاته المتاحة."
            return
        }
        if (!processing.compareAndSet(false, true)) return
        val chosenFormatId = selectedFormatIds.getOrNull(qualitySpinner.selectedItemPosition)
            ?: selectedFormatIds.first()
        linkProcessButton.isEnabled = false
        inspectButton.isEnabled = false
        startButton.isEnabled = false
        statusText.text = "جارٍ تنزيل الفيديو بالجودة المختارة إلى الهاتف..."
        worker.execute {
            var downloaded: File? = null
            try {
                initializeDownloader()
                val downloadDir = File(cacheDir, "purevideo_download").apply {
                    deleteRecursively()
                    mkdirs()
                }
                val outputTemplate = File(downloadDir, "source.%(ext)s").absolutePath
                val request = YoutubeDLRequest(video).apply {
                    setOutputTemplate(outputTemplate)
                    addOption("--no-playlist")
                    addOption("--no-mtime")
                    addOption("--no-warnings")
                    addOption("--retries", "3")
                    addOption("--fragment-retries", "3")
                    addOption("--file-access-retries", "2")
                    addOption("--socket-timeout", "30")
                    addOption("--concurrent-fragments", "1")
                    // Download separate video/audio streams and merge them locally.
                    addOption("-f", chosenFormatId)
                    addOption("--merge-output-format", "mp4")
                }
                val downloadLog = StringBuilder()
                val response = YoutubeDL.execute(request) { progress, eta, line ->
                    synchronized(downloadLog) {
                        downloadLog.append(line).append('\n')
                        if (downloadLog.length > 6000) {
                            downloadLog.delete(0, downloadLog.length - 6000)
                        }
                    }
                    showStatus("تنزيل الفيديو: ${progress.toInt()}% — ${line.take(100)}")
                }
                if (response.exitCode != 0) {
                    val details = synchronized(downloadLog) { downloadLog.toString().takeLast(1200) }
                    throw IOException("فشل yt-dlp في تنزيل الرابط. ${details}")
                }
                downloaded = downloadDir.listFiles()
                    ?.filter { it.isFile && it.length() > 0L && !it.name.endsWith(".part") }
                    ?.maxByOrNull { it.length() }
                    ?: throw IOException("لم ينتج yt-dlp ملف فيديو قابلًا للمعالجة")
                showStatus("اكتمل التنزيل. سيبدأ عزل الموسيقى محليًا على الهاتف...")
                val readyFile = downloaded
                runOnUiThread { processLocally(null, false, readyFile, alreadyProcessing = true) }
            } catch (error: Exception) {
                downloaded?.parentFile?.deleteRecursively()
                finish("تعذر تنزيل الرابط على الهاتف: ${error.message}")
            } finally {
                runOnUiThread {
                    linkProcessButton.isEnabled = true
                    inspectButton.isEnabled = true
                    startButton.isEnabled = true
                }
            }
        }
    }

    private fun processLocally(sourceUri: Uri?, audioOnly: Boolean, downloadedFile: File? = null, alreadyProcessing: Boolean = false) {
        if (!alreadyProcessing && !processing.compareAndSet(false, true)) return
        setProcessingScreenState(true)
        startButton.isEnabled = false
        statusText.text = "جاري تجهيز محرك العزل المحلي..."

        worker.execute {
            val workDir = File(cacheDir, "purevideo_work").apply {
                deleteRecursively()
                mkdirs()
            }
            try {
                val input = File(workDir, "input.media")
                if (downloadedFile != null) {
                    downloadedFile.inputStream().use { stream ->
                        input.outputStream().use { stream.copyTo(it) }
                    }
                } else {
                    val uri = sourceUri ?: throw IOException("لم يتم تحديد ملف مصدر")
                    contentResolver.openInputStream(uri)?.use { stream ->
                        input.outputStream().use { stream.copyTo(it) }
                    } ?: throw IOException("تعذر فتح الملف المختار")
                }
                if (input.length() == 0L) throw IOException("الملف فارغ أو غير قابل للقراءة")

                // Keep the large AI model in persistent app storage, outside the APK.
                // It is downloaded and checksum-verified once; app updates preserve it.
                val model = ensureModelAvailable()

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
                    showProgress("تجهيز الصوت: ${(fraction * 100).toInt()}%")
                    true
                }

                val stems = File(workDir, "stems").apply { mkdirs() }
                showStatus("جاري عزل الموسيقى محليًا. قد تستغرق العملية وقتًا...")
                // The engine uses one memory-heavy Demucs segment at a time.
                // Give its internal math pool up to four cores: two cores left the
                // phone underutilized, while an unlimited pool can make the UI less responsive.
                val computeCores = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                NativeEngine.separate(
                    prepared.absolutePath,
                    stems.absolutePath,
                    selected = setOf("vocals", "other"),
                    threads = 1,
                    computeThreads = computeCores,
                    gpu = true
                ) { fraction, stage ->
                    val percent = (fraction * 100).toInt()
                    val message = if (fraction <= 0f) {
                        "جارٍ تحليل أول مقطع صوتي؛ سيظهر التقدم بعد اكتماله..."
                    } else {
                        "عزل الموسيقى: ${percent}%"
                    }
                    showProgress(message)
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
                downloadedFile?.parentFile?.deleteRecursively()
            }
        }
    }

    /**
     * Returns the persistent on-device model. A valid existing copy is reused
     * across app updates and works offline. First-time setup downloads the
     * pinned public model and verifies its SHA-256 before making it available.
     */
    private fun ensureModelAvailable(): File {
        val model = File(filesDir, MODEL_FILE)
        if (model.exists() && model.length() >= MIN_MODEL_BYTES &&
            sha256(model) == MODEL_SHA256
        ) {
            return model
        }

        showStatus("نموذج العزل غير موجود. جارٍ تنزيله مرة واحدة لإعداده للاستخدام دون إنترنت...")
        val temporary = File(filesDir, "$MODEL_FILE.download")
        temporary.delete()

        val connection = (URL(MODEL_DOWNLOAD_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30000
            readTimeout = 180000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "PureVideo-Android")
        }

        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("تعذر تنزيل نموذج العزل. تحققي من اتصال الإنترنت ثم حاولي مجددًا.")
            }
            connection.inputStream.use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }

            if (!temporary.exists() || temporary.length() < MIN_MODEL_BYTES) {
                throw IOException("تنزيل نموذج العزل غير مكتمل. أعيدي المحاولة مع اتصال إنترنت مستقر.")
            }
            if (sha256(temporary) != MODEL_SHA256) {
                throw IOException("فشل التحقق من سلامة نموذج العزل. حُذفت النسخة غير السليمة.")
            }

            if (model.exists() && !model.delete()) {
                throw IOException("تعذر استبدال ملف نموذج العزل القديم.")
            }
            if (!temporary.renameTo(model)) {
                throw IOException("تعذر حفظ نموذج العزل في مساحة التطبيق.")
            }
            return model
        } catch (error: Exception) {
            temporary.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte ->
            "%02x".format(byte.toInt() and 0xff)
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
            setProcessingScreenState(false)
            if (!isFinishing && !isDestroyed) {
                startButton.isEnabled = true
                statusText.text = message
            }
        }
    }


    /**
     * Checks the public GitHub Releases feed. APKs are published by the build
     * workflow, so users do not need to search for workflow artifacts manually.
     */
    private fun checkForUpdates(showUpToDate: Boolean) {
        if (!showUpToDate && !settings().getBoolean(KEY_AUTO_CHECK_UPDATES, true)) return
        if (!updateChecking.compareAndSet(false, true)) return
        updateButton.isEnabled = false
        if (showUpToDate) statusText.text = "جارٍ التحقق من وجود تحديث..."

        worker.execute {
            try {
                val connection = URL(
                    "https://api.github.com/repos/jam5-lab/Project/releases/latest"
                ).openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 20000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "PureVideo-Android")
                try {
                    if (connection.responseCode !in 200..299) {
                        throw IOException("تعذر الوصول إلى خدمة التحديثات")
                    }
                    val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    val tag = release.optString("tag_name")
                    val buildNumber = tag.removePrefix("pv-").toIntOrNull()
                        ?: throw IOException("تعذر قراءة رقم إصدار التحديث")
                    val latestVersionCode = 1000 + buildNumber
                    val assets = release.optJSONArray("assets") ?: JSONArray()
                    var apkUrl: String? = null
                    for (index in 0 until assets.length()) {
                        val asset = assets.optJSONObject(index) ?: continue
                        if (asset.optString("name") == "PureVideo.apk") {
                            apkUrl = asset.optString("browser_download_url")
                            break
                        }
                    }
                    if (apkUrl.isNullOrBlank()) throw IOException("ملف التحديث غير متوفر حاليًا")

                    if (latestVersionCode > BuildConfig.VERSION_CODE) {
                        val downloadUrl = apkUrl
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                AlertDialog.Builder(this)
                                    .setTitle("يتوفر تحديث جديد")
                                    .setMessage("توجد نسخة أحدث من PureVideo. هل تريدين تنزيلها وتثبيتها الآن؟")
                                    .setNegativeButton("لاحقًا", null)
                                    .setPositiveButton("تحديث") { _, _ -> downloadAndInstallUpdate(downloadUrl) }
                                    .show()
                            }
                        }
                    } else if (showUpToDate) {
                        showStatus("أنتِ تستخدمين أحدث إصدار من PureVideo.")
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (error: Exception) {
                if (showUpToDate) showStatus("تعذر التحقق من التحديثات: ${error.message ?: "تحققي من اتصال الإنترنت"}")
            } finally {
                updateChecking.set(false)
                runOnUiThread { if (!isFinishing && !isDestroyed) updateButton.isEnabled = true }
            }
        }
    }

    private fun downloadAndInstallUpdate(downloadUrl: String) {
        updateButton.isEnabled = false
        showStatus("جارٍ تنزيل تحديث PureVideo...")
        worker.execute {
            try {
                val connection = URL(downloadUrl).openConnection() as HttpURLConnection
                connection.connectTimeout = 20000
                connection.readTimeout = 60000
                connection.setRequestProperty("User-Agent", "PureVideo-Android")
                val updateDir = File(cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updateDir, "PureVideo.apk")
                try {
                    if (connection.responseCode !in 200..299) {
                        throw IOException("فشل تنزيل ملف التحديث")
                    }
                    connection.inputStream.use { input ->
                        FileOutputStream(apkFile).use { output -> input.copyTo(output) }
                    }
                } finally {
                    connection.disconnect()
                }
                if (!apkFile.exists() || apkFile.length() < 1_000_000L) {
                    throw IOException("ملف التحديث غير مكتمل")
                }

                val apkUri = FileProvider.getUriForFile(
                    this, "$packageName.fileprovider", apkFile
                )
                runOnUiThread {
                    try {
                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(apkUri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(installIntent)
                        statusText.text = "تم تنزيل التحديث. أكملي التثبيت من نافذة Android."
                    } catch (error: Exception) {
                        statusText.text = "تعذر فتح مثبت Android: ${error.message}"
                    } finally {
                        updateButton.isEnabled = true
                    }
                }
            } catch (error: Exception) {
                showStatus("تعذر تنزيل التحديث: ${error.message ?: "حاولي مرة أخرى"}")
                runOnUiThread { if (!isFinishing && !isDestroyed) updateButton.isEnabled = true }
            }
        }
    }

    override fun onDestroy() {
        if (engineReady) NativeEngine.cancel()
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PureVideo"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_DETAILED_PROGRESS = "detailed_progress"
        private const val MODEL_FILE = "htdemucs_6s.safetensors"
        private const val MIN_MODEL_BYTES = 50_000_000L
        private const val MODEL_SHA256 = "d2a1745f0744721f6b8ca5bf469b67c651ea5ed1b52998cab033b2158609d411"
        private const val MODEL_DOWNLOAD_URL = "https://huggingface.co/adefossez/HTDemucs-6s/resolve/3c5ee475be622df764938de97e4281a7b07ffa58/5c90dfd2.safetensors"
    }
}
