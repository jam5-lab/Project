package com.purevideo.offline

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Button
import android.widget.EditText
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
import androidx.core.content.ContextCompat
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
    private var updateReceiverRegistered = false
    private val updateDownloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val completedId = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            val expectedId = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).getLong(UPDATE_DOWNLOAD_ID, -1L)
            if (completedId == expectedId && completedId != -1L) handleUpdateDownload(completedId)
        }
    }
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

        acceptSharedMedia(intent)
        acceptSharedLink(intent)
        inspectButton.setOnClickListener { inspectRemoteUrl() }
        linkProcessButton.setOnClickListener { processRemoteUrl() }
        updateButton.setOnClickListener { checkForUpdates(showUpToDate = true) }
        checkForUpdates(showUpToDate = false)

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
                val formatsObject = info.callAttr("get", "formats")
                val formats = formatsObject?.asList().orEmpty()

                // Do not reject a URL based on a possibly incomplete codec-metadata
                // view from the Python bridge. yt-dlp selects the actual audio stream
                // during download; if none is available, its download error is shown.
                val formatOptions = formats.mapNotNull { format ->
                    val formatId = format.callAttr("get", "format_id")?.toString().orEmpty()
                    val videoCodec = format.callAttr("get", "vcodec")?.toString().orEmpty()
                    if (formatId.isBlank() || videoCodec.isBlank() ||
                        videoCodec.equals("none", ignoreCase = true)
                    ) {
                        null
                    } else {
                        VideoFormatOption(
                            formatId = formatId,
                            extension = format.callAttr("get", "ext")?.toString()?.takeIf { it.isNotBlank() } ?: "unknown",
                            width = format.callAttr("get", "width")?.toString()?.toIntOrNull() ?: 0,
                            height = format.callAttr("get", "height")?.toString()?.toIntOrNull() ?: 0,
                            fps = format.callAttr("get", "fps")?.toString()?.toDoubleOrNull() ?: 0.0,
                            videoCodec = videoCodec,
                            audioCodec = format.callAttr("get", "acodec")?.toString().orEmpty()
                        )
                    }
                }
                val availableFormats = VideoFormatSelector.fromFormats(formatOptions)
                val selectors = availableFormats.map { it.formatId }
                val labels = availableFormats.map { it.label }
                val title = info.callAttr("get", "title")?.toString().orEmpty()
                runOnUiThread {
                    selectedFormatIds = selectors
                    inspectedUrl = video
                    qualitySpinner.adapter = ArrayAdapter(
                        this, android.R.layout.simple_spinner_dropdown_item, labels
                    )
                    qualitySpinner.setSelection(0)
                    statusText.text = if (labels.isEmpty()) {
                        "لم يعثر yt-dlp على صيغ فيديو. عدد السجلات المستلمة: ${formats.size}."
                    } else {
                        "تم فحص الفيديو: ${title.ifBlank { "بدون عنوان" }} — ${labels.size} صيغة فيديو متاحة."
                    }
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

        val selectedFormatId = selectedFormatIds.getOrNull(qualitySpinner.selectedItemPosition)
            ?: selectedFormatIds.first()
        linkProcessButton.isEnabled = false
        inspectButton.isEnabled = false
        startButton.isEnabled = false
        statusText.text = "جارٍ تنزيل الفيديو بالجودة المختارة إلى الهاتف..."

        worker.execute {
            var handedOffToLocalProcessing = false
            var downloadDir: File? = null
            try {
                initializeDownloader()
                downloadDir = File(cacheDir, "purevideo_download").apply {
                    deleteRecursively()
                    mkdirs()
                }

                // Download the exact format selected by the user, including its container
                // and codec. If it has no audio, the audio stream is fetched separately.
                val videoSelector = selectedFormatId
                val videoFile = downloadYtDlpTrack(
                    url = video,
                    selector = videoSelector,
                    directory = downloadDir,
                    outputPrefix = "video",
                    progressLabel = "تنزيل الفيديو"
                )

                val readyFile = if (hasMediaTrack(videoFile, "audio/")) {
                    showStatus("الفيديو يحتوي على الصوت بالفعل. جارٍ تجهيز الملف...")
                    videoFile
                } else {
                    showStatus("الفيديو بلا مسار صوت. جارٍ تنزيل الصوت منفصلًا...")
                    val audioFile = try {
                        downloadYtDlpTrack(
                            url = video,
                            selector = "bestaudio[ext=m4a]/bestaudio",
                            directory = downloadDir,
                            outputPrefix = "audio",
                            progressLabel = "تنزيل الصوت"
                        )
                    } catch (error: Exception) {
                        throw IOException(
                            "تعذر تنزيل مسار الصوت؛ أوقفت العملية حتى لا يُحفظ فيديو صامت. ${error.message}",
                            error
                        )
                    }

                    if (!hasMediaTrack(audioFile, "audio/")) {
                        throw IOException("لم يتضمن الملف الصوتي الذي نُزّل مسارًا صوتيًا صالحًا.")
                    }

                    val merged = File(downloadDir, "merged.mp4")
                    mergeDownloadedStreams(videoFile, audioFile, merged)
                    if (!hasMediaTrack(merged, "video/") || !hasMediaTrack(merged, "audio/")) {
                        throw IOException("فشل دمج مساري الفيديو والصوت؛ الملف الناتج لا يحتوي المسارين.")
                    }
                    merged
                }

                if (!hasMediaTrack(readyFile, "video/") || !hasMediaTrack(readyFile, "audio/")) {
                    throw IOException("الملف الذي تم تنزيله لا يحتوي مساري فيديو وصوت معًا.")
                }

                showStatus("اكتمل التنزيل وتجهيز المسارين. سيبدأ العزل محليًا على الهاتف...")
                runOnUiThread {
                    processLocally(null, false, readyFile, alreadyProcessing = true)
                }
                handedOffToLocalProcessing = true
            } catch (error: Exception) {
                downloadDir?.deleteRecursively()
                finish("تعذر تنزيل الرابط على الهاتف: ${error.message ?: "خطأ غير معروف"}")
            } finally {
                if (!handedOffToLocalProcessing) {
                    runOnUiThread {
                        linkProcessButton.isEnabled = true
                        inspectButton.isEnabled = true
                        startButton.isEnabled = true
                    }
                }
            }
        }
    }

    /**
     * Downloads exactly one yt-dlp stream. No yt-dlp merge is requested:
     * FFmpegKit performs any required muxing locally afterward.
     */
    private fun downloadYtDlpTrack(
        url: String,
        selector: String,
        directory: File,
        outputPrefix: String,
        progressLabel: String
    ): File {
        val template = File(directory, "$outputPrefix.%(ext)s").absolutePath
        val request = YoutubeDLRequest(url).apply {
            setOutputTemplate(template)
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--no-warnings")
            addOption("--retries", "3")
            addOption("--fragment-retries", "3")
            addOption("--file-access-retries", "2")
            addOption("--socket-timeout", "30")
            addOption("--concurrent-fragments", "1")
            addOption("-f", selector)
        }

        val log = StringBuilder()
        val response = YoutubeDL.execute(request) { progress, eta, line ->
            synchronized(log) {
                log.append(line).append('\n')
                if (log.length > 6000) log.delete(0, log.length - 6000)
            }
            showStatus("$progressLabel: ${progress.toInt()}% — ${line.take(100)}")
        }

        if (response.exitCode != 0) {
            val details = synchronized(log) { log.toString().takeLast(1200) }
            throw IOException("فشل yt-dlp في $progressLabel. $details")
        }

        return directory.listFiles()
            ?.filter {
                it.isFile && it.name.startsWith("$outputPrefix.") &&
                    it.length() > 0L && !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl")
            }
            ?.maxByOrNull { it.length() }
            ?: throw IOException("لم ينتج yt-dlp ملفًا صالحًا لمرحلة $progressLabel.")
    }

    /** Checks the actual media streams rather than trusting the file extension. */
    private fun hasMediaTrack(file: File, mimePrefix: String): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount).any { index ->
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
                mime.startsWith(mimePrefix, ignoreCase = true)
            }
        } catch (error: Exception) {
            false
        } finally {
            extractor.release()
        }
    }

    /**
     * Muxes separate streams with stream-copy first. If the source video codec
     * cannot be placed in MP4, retry with H.264 encoding for container compatibility.
     */
    private fun mergeDownloadedStreams(video: File, audio: File, output: File) {
        val inputs = "-i ${quote(video.absolutePath)} -i ${quote(audio.absolutePath)} "
        val copyCommand = "-hide_banner -nostdin -loglevel error -y " + inputs +
            "-map 0:v:0 -map 1:a:0 -c:v copy -c:a aac -b:a 192k " +
            "-movflags +faststart ${quote(output.absolutePath)}"
        try {
            runFfmpeg(copyCommand)
        } catch (copyError: Exception) {
            output.delete()
            val compatibleCommand = "-hide_banner -nostdin -loglevel error -y " + inputs +
                "-map 0:v:0 -map 1:a:0 -c:v libx264 -preset ultrafast -crf 18 " +
                "-pix_fmt yuv420p -c:a aac -b:a 192k -movflags +faststart " +
                quote(output.absolutePath)
            try {
                runFfmpeg(compatibleCommand)
            } catch (encodeError: Exception) {
                throw IOException(
                    "تعذر دمج الفيديو والصوت. فشل النسخ المباشر وإعادة الترميز: ${encodeError.message}",
                    encodeError
                )
            }
        }
        if (!output.exists() || output.length() == 0L) {
            throw IOException("لم ينتج FFmpegKit ملف فيديو مدمجًا.")
        }
    }

    private fun processLocally(sourceUri: Uri?, audioOnly: Boolean, downloadedFile: File? = null, alreadyProcessing: Boolean = false) {
        if (!alreadyProcessing && !processing.compareAndSet(false, true)) return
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

                // Load Demucs once per app process; reuse the resident model for later videos.
                // Processing remains single-file through the single-thread worker.
                if (!engineReady) {
                    showStatus("جاري تحميل نموذج Demucs على الجوال...")
                    NativeEngine.loadModel(model.absolutePath)
                    engineReady = true
                } else {
                    showStatus("محرك العزل جاهز؛ تتم إعادة استخدام النموذج المحمّل...")
                }
                val prepared = File(workDir, "prepared.f32")
                NativeEngine.prepareInput(raw.absolutePath, 44100, 2, prepared.absolutePath) { fraction, stage ->
                    showStatus("تجهيز الصوت: ${(fraction * 100).toInt()}%")
                    true
                }

                val stems = File(workDir, "stems").apply { mkdirs() }
                showStatus("جاري عزل الموسيقى محليًا. قد تستغرق العملية وقتًا...")
                // Keep one video in flight. The native engine shares work across all CPU
                // cores; two concurrent 7.8-second segments can improve throughput when
                // enough RAM is available (about 0.6 GB per segment).
                val memoryInfo = android.app.ActivityManager.MemoryInfo()
                (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
                    .getMemoryInfo(memoryInfo)
                val inferenceThreads = if (
                    memoryInfo.totalMem >= 5L * 1024 * 1024 * 1024 &&
                    memoryInfo.availMem >= 1.8L * 1024 * 1024 * 1024 &&
                    !memoryInfo.lowMemory
                ) 2 else 1
                showStatus("العزل يعمل على مقاطع متزامنة: $inferenceThreads مع الحفاظ على جودة النموذج...")
                NativeEngine.separate(
                    prepared.absolutePath,
                    stems.absolutePath,
                    selected = setOf("vocals", "other"),
                    threads = inferenceThreads,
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
                downloadedFile?.parentFile?.deleteRecursively()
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


    /**
     * Checks the public GitHub Releases feed. APKs are published by the build
     * workflow, so users do not need to search for workflow artifacts manually.
     */
    private fun checkForUpdates(showUpToDate: Boolean) {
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

    /**
     * Android DownloadManager owns the persistent notification and progress UI.
     */
    private fun downloadAndInstallUpdate(downloadUrl: String) {
        if (hasActiveUpdateDownload()) {
            showStatus("التحديث قيد التنزيل بالفعل. تابعي تقدمه من إشعار Android.")
            return
        }
        try {
            val request = DownloadManager.Request(Uri.parse(downloadUrl))
                .setTitle("تحديث PureVideo")
                .setDescription("جارٍ تنزيل ملف التحديث...")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)
                .addRequestHeader("User-Agent", "PureVideo-Android")
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, UPDATE_APK_NAME)
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val downloadId = manager.enqueue(request)
            getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).edit()
                .putLong(UPDATE_DOWNLOAD_ID, downloadId).apply()
            updateButton.isEnabled = true
            showStatus("بدأ تنزيل التحديث عبر Android. تابعي نسبة التنزيل من إشعار PureVideo.")
        } catch (error: Exception) {
            updateButton.isEnabled = true
            showStatus("تعذر بدء تنزيل التحديث: ${error.message ?: "حاولي مرة أخرى"}")
        }
    }

    private fun hasActiveUpdateDownload(): Boolean {
        val id = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).getLong(UPDATE_DOWNLOAD_ID, -1L)
        if (id == -1L) return false
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (!cursor.moveToFirst()) return false
            val state = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            return state == DownloadManager.STATUS_PENDING ||
                state == DownloadManager.STATUS_RUNNING || state == DownloadManager.STATUS_PAUSED
        }
    }

    private fun handleUpdateDownload(downloadId: Long) {
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        manager.query(DownloadManager.Query().setFilterById(downloadId)).use { cursor ->
            if (!cursor.moveToFirst()) {
                clearUpdateDownload()
                showStatus("تعذر العثور على ملف التحديث في سجل التنزيلات.")
                return
            }
            when (cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                DownloadManager.STATUS_SUCCESSFUL -> installDownloadedUpdate()
                DownloadManager.STATUS_FAILED -> {
                    val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    clearUpdateDownload()
                    showStatus("فشل تنزيل التحديث (رمز $reason). تحققي من الاتصال ثم أعيدي المحاولة.")
                }
                DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED ->
                    showStatus("تنزيل تحديث PureVideo جارٍ. تابعي النسبة من إشعار Android.")
            }
        }
    }

    private fun resumePendingUpdate() {
        val id = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).getLong(UPDATE_DOWNLOAD_ID, -1L)
        if (id != -1L) handleUpdateDownload(id)
    }

    private fun installDownloadedUpdate() {
        val apkFile = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), UPDATE_APK_NAME)
        try {
            if (!apkFile.isFile || apkFile.length() < 1_000_000L) {
                throw IOException("ملف التحديث غير مكتمل")
            }
            val archive = packageManager.getPackageArchiveInfo(
                apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES
            ) ?: throw IOException("ملف APK غير صالح أو تالف")
            if (archive.packageName != packageName) throw IOException("معرّف التطبيق داخل التحديث لا يطابق PureVideo")
            if (archive.longVersionCode <= BuildConfig.VERSION_CODE.toLong()) {
                throw IOException("رقم إصدار التحديث ليس أحدث من النسخة المثبتة")
            }
            val installed = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val oldSigners = installed.signingInfo?.apkContentsSigners
                ?: throw IOException("تعذرت قراءة شهادة توقيع النسخة المثبتة")
            val newSigners = archive.signingInfo?.apkContentsSigners
                ?: throw IOException("تعذرت قراءة شهادة توقيع ملف التحديث")
            val sameSigner = oldSigners.size == newSigners.size &&
                oldSigners.zip(newSigners).all { pair ->
                    pair.first.toByteArray().contentEquals(pair.second.toByteArray())
                }
            if (!sameSigner) throw IOException("شهادة توقيع التحديث مختلفة؛ أُوقف التثبيت لحماية النسخة الحالية")

            val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            clearUpdateDownload()
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(installIntent)
            showStatus("اكتمل التنزيل والتحقق من الملف والتوقيع. أكملي التثبيت من نافذة Android.")
        } catch (error: Exception) {
            clearUpdateDownload()
            showStatus("لم يُفتح التثبيت: ${error.message ?: "ملف التحديث غير صالح"}")
        }
    }

    private fun clearUpdateDownload() {
        getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).edit().remove(UPDATE_DOWNLOAD_ID).apply()
    }

    override fun onStart() {
        super.onStart()
        if (!updateReceiverRegistered) {
            ContextCompat.registerReceiver(
                this, updateDownloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                ContextCompat.RECEIVER_EXPORTED
            )
            updateReceiverRegistered = true
        }
        resumePendingUpdate()
    }

    override fun onStop() {
        if (updateReceiverRegistered) {
            unregisterReceiver(updateDownloadReceiver)
            updateReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (engineReady) NativeEngine.cancel()
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PureVideo"
        private const val UPDATE_PREFS = "purevideo_update_download"
        private const val UPDATE_DOWNLOAD_ID = "download_id"
        private const val UPDATE_APK_NAME = "PureVideo-update.apk"
        private const val MODEL_FILE = "htdemucs_6s.safetensors"
        private const val MIN_MODEL_BYTES = 50_000_000L
    }
}
