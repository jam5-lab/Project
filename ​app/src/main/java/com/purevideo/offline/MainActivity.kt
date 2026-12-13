package com.purevideo.offline

import android.app.Activity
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
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.content.pm.PackageManager
import android.Manifest
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.ArrayAdapter
import org.json.JSONObject
import org.json.JSONArray
import android.widget.RadioGroup
import android.widget.TextView
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.purevideo.offline.mdx.MdxEngine
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.min

class MainActivity : AppCompatActivity() {
    private var selectedUri: Uri? = null
    private var selectedUris: List<Uri> = emptyList()
    private val pendingLocalUris = mutableListOf<Uri>()
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private lateinit var linkInput: EditText
    private lateinit var qualitySpinner: Spinner
    private lateinit var inspectButton: Button
    private lateinit var linkProcessButton: Button
    private lateinit var updateButton: Button
    private lateinit var cancelButton: Button
    private lateinit var remoteModeGroup: RadioGroup
    private var selectedRemoteAudioOnly = false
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
    private val notificationPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val processing = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var activeMdxProcessor: MdxEngine.Processor? = null
    @Volatile private var activeProcessingStartedAtMs: Long = 0L
    private val activeYtDlpProcessId = "PureVideo-" + UUID.randomUUID().toString()
    private val downloaderUpdateStarted = AtomicBoolean(false)
    private var selectedFormatIds: List<String> = emptyList()
    private var inspectedUrl: String? = null
    private var inspectedTitle: String? = null

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val uris = mutableListOf<Uri>()
            data?.clipData?.let { clip ->
                for (index in 0 until clip.itemCount) {
                    clip.getItemAt(index).uri?.let { uris.add(it) }
                }
            }
            if (uris.isEmpty()) data?.data?.let { uris.add(it) }

            selectedUris = uris.take(2)
            selectedUri = selectedUris.firstOrNull()
            val grantedFlags = (data?.flags ?: 0) and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            selectedUris.forEach { uri ->
                try {
                    contentResolver.takePersistableUriPermission(uri, grantedFlags)
                } catch (_: Exception) { /* Provider may grant temporary access only. */ }
            }
            statusText.text = when {
                selectedUris.isEmpty() -> "لم يتم اختيار ملف"
                uris.size > 2 -> "تم اختيار أول ملفين فقط. ستتم معالجتهما بالتتابع دون تشغيل عمليتين ثقيلتين معًا."
                selectedUris.size == 2 -> "تم اختيار ملفين. ستتم معالجتهما بالتتابع دون إنترنت."
                else -> "تم اختيار ملف واحد. جاهز للمعالجة دون إنترنت."
            }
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
        findViewById<Button>(R.id.appInfoSettingsBtn).setOnClickListener { showAppInfoSettings() }
        cancelButton = findViewById(R.id.cancelProcessBtn)
        cancelButton.setOnClickListener { requestCancelProcessing() }
        remoteModeGroup = findViewById(R.id.remoteModeGroup)
        remoteModeGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedRemoteAudioOnly = checkedId == R.id.remoteModeAudio
            selectedFormatIds = emptyList()
            inspectedUrl = null
            inspectedTitle = null
            qualitySpinner.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item, emptyList<String>()
            )
            statusText.text = if (selectedRemoteAudioOnly) {
                "اختير تنزيل الصوت فقط. افحصي الرابط لعرض صيغ الصوت المتاحة."
            } else {
                "اختير تنزيل الفيديو. افحصي الرابط لعرض دقات الفيديو المتاحة."
            }
        }

        acceptSharedMedia(intent)
        acceptSharedLink(intent)
        inspectButton.setOnClickListener { inspectRemoteUrl() }
        linkProcessButton.setOnClickListener { processRemoteUrl() }
        updateButton.setOnClickListener { checkForUpdates(showUpToDate = true) }
        checkForUpdates(showUpToDate = false)

        selectButton.setOnClickListener {
            if (!processing.get()) {
                val pickIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "audio/*"))
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                picker.launch(pickIntent)
            }
        }
        startButton.setOnClickListener {
            val files = selectedUris.ifEmpty { listOfNotNull(selectedUri) }
            if (files.isEmpty()) {
                statusText.text = "اختاري ملف فيديو أو صوت أولاً"
                return@setOnClickListener
            }
            pendingLocalUris.clear()
            pendingLocalUris.addAll(files.drop(1).take(1))
            val audioOnly = modeGroup.checkedRadioButtonId == R.id.modeAudio
            processLocally(files.first(), audioOnly)
        }
    }

    /** Shows app details and shortcuts to the relevant Android settings pages. */
    private fun showAppInfoSettings() {
        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "غير معروف"

        AlertDialog.Builder(this)
            .setTitle("معلومات PureVideo")
            .setMessage(
                "الإصدار: $versionName\n\n" +
                    "معالجة الملفات الموجودة على الجهاز تتم محليًا دون الحاجة إلى الإنترنت. " +
                    "يُستخدم الإنترنت فقط لفحص الروابط العامة وتنزيل محتواها.\n\n" +
                    "يمكن فتح إعدادات Android لإدارة أذونات التطبيق واستهلاك البطارية."
            )
            .setPositiveButton("إعدادات التطبيق") { _, _ ->
                openAndroidSettings(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                )
            }
            .setNeutralButton("إعدادات البطارية") { _, _ ->
                openAndroidSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    /** Opens a system settings screen without allowing an unavailable activity to crash the app. */
    private fun openAndroidSettings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (error: Exception) {
            Log.w(TAG, "Unable to open Android settings screen.", error)
            statusText.text = "تعذر فتح صفحة الإعدادات على هذا الجهاز."
        }
    }

    private fun acceptSharedMedia(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND) return
        val sharedUri = incoming.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
        selectedUri = sharedUri
        selectedUris = listOf(sharedUri)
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
        // Initialize the embedded yt-dlp runtime only when link processing is requested.
        YoutubeDL.init(applicationContext)

        // Refresh yt-dlp once in the background worker. Network/update failures must
        // never block local offline processing or prevent the current link operation.
        if (downloaderUpdateStarted.compareAndSet(false, true)) {
            runCatching {
                YoutubeDL.updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
            }.onFailure { error ->
                Log.w(TAG, "Skipping optional yt-dlp update; bundled version remains available.", error)
            }
        }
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
        selectedFormatIds = emptyList()
        inspectedUrl = null
        inspectedTitle = null
        inspectButton.isEnabled = false
        statusText.text = "جارٍ فحص الفيديو واستخراج الدقات المتاحة..."
        worker.execute {
            try {
                initializeDownloader()
                val infoRequest = YoutubeDLRequest(video).apply {
                    addOption("--no-playlist")
                    addOption("--skip-download")
                    addOption("--no-warnings")
                }
                // Inspection and downloading now share the same embedded yt-dlp runtime.
                val info = YoutubeDL.getInfo(infoRequest)
                val formats = info.formats.orEmpty()

                val audioMode = selectedRemoteAudioOnly
                val selectors: List<String>
                val labels: List<String>
                if (audioMode) {
                    // Keep only genuine audio-only streams; exclude thumbnails/storyboards.
                    val audioChoices = formats
                        .filter { format ->
                            !format.formatId.isNullOrBlank() &&
                                format.vcodec.equals("none", ignoreCase = true) &&
                                !format.acodec.isNullOrBlank() &&
                                !format.acodec.equals("none", ignoreCase = true) &&
                                !format.ext.equals("mhtml", ignoreCase = true)
                        }
                        .distinctBy { it.formatId }
                        .sortedWith(
                            compareByDescending<com.yausername.youtubedl_android.mapper.VideoFormat> { it.abr }
                                .thenByDescending { it.ext.equals("m4a", ignoreCase = true) }
                        )
                    selectors = audioChoices.mapNotNull { it.formatId }
                    labels = audioChoices.map { format ->
                        val bitrate = if (format.abr > 0) " — ${format.abr} kbps" else ""
                        "${format.ext.orEmpty().uppercase(Locale.ROOT)}$bitrate"
                    }
                } else {
                    val formatOptions = formats.mapNotNull { format ->
                        val formatId = format.formatId.orEmpty()
                        val videoCodec = format.vcodec.orEmpty()
                        if (formatId.isBlank() || videoCodec.isBlank() ||
                            videoCodec.equals("none", ignoreCase = true) ||
                            format.ext.equals("mhtml", ignoreCase = true)
                        ) {
                            null
                        } else {
                            VideoFormatOption(
                                formatId = formatId,
                                extension = format.ext?.takeIf { it.isNotBlank() } ?: "unknown",
                                width = format.width,
                                height = format.height,
                                fps = format.fps.toDouble(),
                                videoCodec = videoCodec,
                                audioCodec = format.acodec.orEmpty()
                            )
                        }
                    }
                    val availableFormats = VideoFormatSelector.fromFormats(formatOptions)
                    selectors = availableFormats.map { it.formatId }
                    labels = availableFormats.map { it.label }
                }

                val title = info.title.orEmpty()
                runOnUiThread {
                    selectedFormatIds = selectors
                    inspectedUrl = video
                    inspectedTitle = title
                    qualitySpinner.adapter = ArrayAdapter(
                        this, android.R.layout.simple_spinner_dropdown_item, labels
                    )
                    if (labels.isNotEmpty()) qualitySpinner.setSelection(0)
                    statusText.text = if (labels.isEmpty()) {
                        if (audioMode) "لم يعثر الرابط على صيغ صوت مستقلة قابلة للتنزيل."
                        else "لم يعثر الرابط على صيغ فيديو قابلة للتنزيل."
                    } else {
                        val kind = if (audioMode) "صيغة صوت" else "دقة فيديو"
                        "تم فحص: ${title.ifBlank { "بدون عنوان" }} — ${labels.size} $kind متاحة."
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
        val sourceTitle = inspectedTitle?.takeIf { it.isNotBlank() }
        val selectedFormatId = selectedFormatIds.getOrNull(qualitySpinner.selectedItemPosition)
            ?: selectedFormatIds.first()
        val audioOnly = selectedRemoteAudioOnly
        val remoteCacheKey = cacheKey("$video|${if (audioOnly) "audio" else "video"}|$selectedFormatId")
        if (hasProcessedRemoteOutput(remoteCacheKey)) return
        cancelRequested.set(false)
        if (!processing.compareAndSet(false, true)) return
        if (!startKeepAliveService()) {
            processing.set(false)
            return
        }

        linkProcessButton.isEnabled = false
        inspectButton.isEnabled = false
        startButton.isEnabled = false
        cancelButton.visibility = View.VISIBLE
        cancelButton.isEnabled = true
        cancelButton.text = "إيقاف التنزيل"
        statusText.text = if (audioOnly) "جارٍ تنزيل الصوت فقط إلى الهاتف..." else "جارٍ تنزيل الفيديو إلى الهاتف..."

        worker.execute {
            var handedOffToLocalProcessing = false
            try {
                ensureNotCancelled()
                initializeDownloader()
                val downloadDir = File(cacheDir, "purevideo_download_$remoteCacheKey").apply { mkdirs() }
                val readyFile: File
                if (audioOnly) {
                    // Try the selected audio-only stream first. If YouTube rejects that
                    // adaptive audio URL with 403, fall back to a progressive A/V format
                    // and let the existing offline pipeline discard its video track.
                    readyFile = try {
                        downloadYtDlpTrack(
                            url = video,
                            selector = selectedFormatId,
                            directory = downloadDir,
                            outputPrefix = "audio",
                            progressLabel = "تنزيل الصوت فقط"
                        )
                    } catch (error: Exception) {
                        if (!isForbiddenDownloadError(error)) throw error
                        showStatus(
                            "رفض YouTube مسار الصوت المنفصل (403). ستُنزّل نسخة فيديو مؤقتة لاستخراج الصوت منها؛ قد تستهلك بيانات أكثر..."
                        )
                        downloadYtDlpTrack(
                            url = video,
                            selector = "best[acodec!=none][vcodec!=none]",
                            directory = downloadDir,
                            outputPrefix = "audio_source",
                            progressLabel = "تنزيل مصدر مؤقت لاستخراج الصوت"
                        )
                    }
                    if (!hasMediaTrack(readyFile, "audio/")) {
                        throw IOException("الملف الذي نُزّل لا يحتوي مسارًا صوتيًا صالحًا.")
                    }
                } else {
                    val videoFile = downloadYtDlpTrack(
                        url = video,
                        selector = selectedFormatId,
                        directory = downloadDir,
                        outputPrefix = "video",
                        progressLabel = "تنزيل الفيديو"
                    )
                    readyFile = if (hasMediaTrack(videoFile, "audio/")) {
                        videoFile
                    } else {
                        showStatus("الفيديو بلا مسار صوت. جارٍ تنزيل الصوت المرافق...")
                        try {
                            val audioFile = downloadYtDlpTrack(
                                url = video,
                                selector = "bestaudio[ext=m4a]/bestaudio",
                                directory = downloadDir,
                                outputPrefix = "audio",
                                progressLabel = "تنزيل صوت الفيديو"
                            )
                            if (!hasMediaTrack(audioFile, "audio/") || hasMediaTrack(audioFile, "video/")) {
                                throw IOException("تعذر الحصول على مسار صوت مستقل صالح للفيديو.")
                            }
                            val merged = File(downloadDir, "merged.mp4")
                            mergeDownloadedStreams(videoFile, audioFile, merged)
                            if (!hasMediaTrack(merged, "video/") || !hasMediaTrack(merged, "audio/")) {
                                throw IOException("فشل دمج مساري الفيديو والصوت.")
                            }
                            merged
                        } catch (error: Exception) {
                            if (!isForbiddenDownloadError(error)) throw error
                            showStatus(
                                "رفض YouTube مسار الصوت المنفصل (403). جارٍ تجربة صيغة فيديو وصوت مدمجين بدلًا منه..."
                            )
                            val combined = downloadYtDlpTrack(
                                url = video,
                                selector = "best[acodec!=none][vcodec!=none]",
                                directory = downloadDir,
                                outputPrefix = "video_combined",
                                progressLabel = "تنزيل فيديو مع صوت مدمج"
                            )
                            if (!hasMediaTrack(combined, "video/") || !hasMediaTrack(combined, "audio/")) {
                                throw IOException("الصيغة البديلة لا تحتوي مساري الفيديو والصوت.")
                            }
                            combined
                        }
                    }
                    if (!hasMediaTrack(readyFile, "video/") || !hasMediaTrack(readyFile, "audio/")) {
                        throw IOException("ملف الفيديو لا يحتوي مساري الفيديو والصوت.")
                    }
                }
                ensureNotCancelled()
                showStatus(if (audioOnly) "اكتمل تنزيل الصوت. سيبدأ عزل الموسيقى..." else "اكتمل تنزيل الفيديو. سيبدأ عزل الموسيقى...")
                runOnUiThread {
                    processLocally(
                        sourceUri = null,
                        audioOnly = audioOnly,
                        downloadedFile = readyFile,
                        downloadedDisplayName = sourceTitle,
                        alreadyProcessing = true,
                        remoteCacheKey = remoteCacheKey
                    )
                }
                handedOffToLocalProcessing = true
            } catch (error: Exception) {
                if (error is CancellationException || cancelRequested.get()) {
                    finish("تم إيقاف العملية بناءً على طلبك. احتُفظ بالتنزيل الجزئي والملفات المكتملة.")
                } else finish(
                    "تعذر تنزيل الرابط على الهاتف: ${error.message ?: "خطأ غير معروف"}. " +
                        "احتُفظ بالتنزيل الجزئي؛ أعيدي المحاولة لاستكماله إذا ظل المصدر يتيحه."
                )
            } finally {
                if (!handedOffToLocalProcessing) {
                    stopKeepAliveService()
                    runOnUiThread {
                        linkProcessButton.isEnabled = true
                        inspectButton.isEnabled = true
                        startButton.isEnabled = true
                        cancelButton.visibility = View.GONE
                    }
                }
            }
        }
    }

    /** Detects a YouTube 403 so the caller can try a compatible combined stream. */
    private fun isForbiddenDownloadError(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (Regex("(?i)(HTTP Error 403|\\b403\\b|Forbidden)").containsMatchIn(current.message.orEmpty())) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /** Returns true only for public YouTube hostnames. */
    private fun isYouTubeUrl(value: String): Boolean {
        return try {
            val host = Uri.parse(value).host?.lowercase(Locale.ROOT).orEmpty()
            host == "youtu.be" || host == "youtube.com" ||
                host.endsWith(".youtube.com") ||
                host == "youtube-nocookie.com" ||
                host.endsWith(".youtube-nocookie.com")
        } catch (_: Exception) {
            false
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
        directory.mkdirs()
        val expectedMime = if (outputPrefix == "video" || outputPrefix == "video_combined" || outputPrefix == "audio_source") "video/" else "audio/"
        val existing = directory.listFiles()
            ?.filter {
                it.isFile && it.name.startsWith("$outputPrefix.") &&
                    it.length() > 0L && !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl")
            }
            ?.maxByOrNull { it.length() }
        if (existing != null && hasMediaTrack(existing, expectedMime)) {
            showStatus("$progressLabel: استُخدم الملف المكتمل المحفوظ مسبقًا.")
            return existing
        }

        // YouTube's player policies changed: android_vr began returning 403 for
        // all formats in August 2026. Try yt-dlp's current defaults, then Android,
        // then TV as a last fallback. Other websites keep default behavior.
        val clientProfiles: List<String?> = if (isYouTubeUrl(url)) {
            listOf(null, "android", "tv")
        } else {
            listOf(null)
        }
        val log = StringBuilder()
        var succeeded = false
        var lastExitCode = -1
        var lastFailureWasForbidden = false
        var stopClientFallback = false

        for (clientProfile in clientProfiles) {
            ensureNotCancelled()
            if (succeeded || stopClientFallback) break
            for (attempt in 0..1) {
                ensureNotCancelled()
                val request = YoutubeDLRequest(url).apply {
                    addOption("-o", File(directory, "$outputPrefix.%(ext)s").absolutePath)
                    addOption("--no-playlist")
                    addOption("--no-mtime")
                    addOption("--write-info-json")
                    addOption("--no-warnings")
                    addOption("--continue")
                    addOption("--retries", "5")
                    addOption("--fragment-retries", "8")
                    addOption("--file-access-retries", "3")
                    addOption("--extractor-retries", "3")
                    addOption("--socket-timeout", "60")
                    addOption("--concurrent-fragments", "3")
                    if (clientProfile != null) {
                        addOption("--extractor-args", "youtube:player_client=$clientProfile")
                    }
                    // Format IDs are client-specific. If a separate audio stream is
                    // rejected, reselect the best audio stream for the alternate client
                    // instead of reusing an ID extracted from the default client.
                    val profileSelector = if (clientProfile != null && expectedMime == "audio/") {
                        "bestaudio"
                    } else {
                        selector
                    }
                    addOption("-f", profileSelector)
                }

                val attemptLog = StringBuilder()
                val response = YoutubeDL.execute(request, activeYtDlpProcessId, false) { progress, eta, line ->
                    synchronized(attemptLog) {
                        attemptLog.append(line).append('\n')
                        if (attemptLog.length > 5000) attemptLog.delete(0, attemptLog.length - 5000)
                    }
                    showStatus("$progressLabel: ${progress.toInt()}% — ${line.take(100)}")
                }
                lastExitCode = response.exitCode
                val details = synchronized(attemptLog) { attemptLog.toString() }
                synchronized(log) {
                    log.append(
                        "[client=${clientProfile ?: "default"}, attempt=${attempt + 1}]\n"
                    ).append(details).append('\n')
                    if (log.length > 12000) log.delete(0, log.length - 12000)
                }

                if (lastExitCode == 0) {
                    succeeded = true
                    break
                }

                lastFailureWasForbidden =
                    Regex("(?i)(HTTP Error 403|\\b403\\b|Forbidden)").containsMatchIn(details)
                if (!lastFailureWasForbidden) {
                    stopClientFallback = true
                    break
                }
                if (attempt == 0 && lastFailureWasForbidden) {
                    // Discard only stale partial bytes for this output before re-extracting.
                    directory.listFiles()
                        ?.filter {
                            it.isFile && it.name.startsWith("$outputPrefix.") &&
                                (it.name.endsWith(".part") || it.name.endsWith(".ytdl"))
                        }
                        ?.forEach { it.delete() }
                    showStatus(
                        "$progressLabel: رفض المصدر طلب التنزيل؛ ستتم إعادة استخراج الرابط ببيانات جديدة..."
                    )
                    Thread.sleep(1200)
                    ensureNotCancelled()
                    continue
                }

                if (lastFailureWasForbidden && clientProfile != clientProfiles.last()) {
                    showStatus(
                        "$progressLabel: رفض خادم الوسائط المسار الحالي (403). جارٍ تجربة مشغّل YouTube بديل..."
                    )
                }
                break
            }
        }
        if (!succeeded) {
            val details = synchronized(log) { log.toString().takeLast(2500) }
            val reason = if (lastFailureWasForbidden) {
                "رفض خادم الوسائط كل مسارات التنزيل المتاحة (HTTP 403)"
            } else {
                "رمز $lastExitCode"
            }
            throw IOException("فشل yt-dlp في $progressLabel ($reason). $details")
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

    private fun processLocally(
        sourceUri: Uri?,
        audioOnly: Boolean,
        downloadedFile: File? = null,
        downloadedDisplayName: String? = null,
        alreadyProcessing: Boolean = false,
        remoteCacheKey: String? = null
    ) {
        if (!alreadyProcessing) cancelRequested.set(false)
        if (!alreadyProcessing && !processing.compareAndSet(false, true)) return
        if (!alreadyProcessing && !startKeepAliveService()) {
            processing.set(false)
            return
        }
        startButton.isEnabled = false
        cancelButton.visibility = View.VISIBLE
        cancelButton.isEnabled = true
        cancelButton.text = "إيقاف العزل"
        statusText.text = "جاري تجهيز محرك العزل المحلي..."

        worker.execute {
            val totalStartedAt = SystemClock.elapsedRealtime()
            activeProcessingStartedAtMs = totalStartedAt
            var inputPreparationMs = 0L
            var audioExtractionMs = 0L
            var mdxInferenceMs = 0L
            var audioPostProcessingMs = 0L
            var finalMuxMs = 0L
            val workKey = remoteCacheKey ?: ("local_" + java.lang.System.nanoTime().toString())
            val workDir = File(cacheDir, "purevideo_work_$workKey").apply { mkdirs() }
            var completed = false
            try {
                ensureNotCancelled()
                val inputPreparationStartedAt = SystemClock.elapsedRealtime()
                val input = if (downloadedFile != null) {
                    if (!downloadedFile.isFile || downloadedFile.length() == 0L) {
                        throw IOException("ملف التنزيل غير موجود أو فارغ.")
                    }
                    downloadedFile
                } else {
                    val localInput = File(workDir, "input.media")
                    val uri = sourceUri ?: throw IOException("لم يتم تحديد ملف مصدر")
                    contentResolver.openInputStream(uri)?.use { stream ->
                        localInput.outputStream().use { target -> stream.copyTo(target) }
                    } ?: throw IOException("تعذر فتح الملف المختار")
                    localInput
                }
                inputPreparationMs += SystemClock.elapsedRealtime() - inputPreparationStartedAt
                if (input.length() == 0L) throw IOException("الملف فارغ أو غير قابل للقراءة")

                val durationSeconds = mediaDurationSeconds(input)
                if (durationSeconds <= 0.0) {
                    throw IOException("تعذر قراءة مدة الملف؛ لا يمكن تقسيمه إلى مقاطع آمنة.")
                }

                val partsDir = File(workDir, "audio_parts").apply { mkdirs() }
                val concatList = File(workDir, "audio_concat.txt")
                concatList.delete()
                val chunkCount = ceil(durationSeconds / CHUNK_SECONDS.toDouble()).toInt().coerceAtLeast(1)

                var mdxProcessor: MdxEngine.Processor? = null
                try {
                    for (chunkIndex in 0 until chunkCount) {
                    val partFile = File(partsDir, String.format(Locale.US, "audio_%04d.flac", chunkIndex))
                    ensureNotCancelled()
                    if (partFile.isFile && partFile.length() > 1024L) {
                        appendConcatEntry(concatList, partFile)
                        showStatus("استعادة التقدم: تم تجاوز المقطع المكتمل ${chunkIndex + 1} من $chunkCount.")
                        continue
                    }

                    val coreStart = chunkIndex * CHUNK_SECONDS.toDouble()
                    val coreDuration = min(CHUNK_SECONDS.toDouble(), durationSeconds - coreStart)
                    val chunkStart = (coreStart - CHUNK_OVERLAP_SECONDS).coerceAtLeast(0.0)
                    val chunkEnd = min(durationSeconds, coreStart + coreDuration + CHUNK_OVERLAP_SECONDS)
                    val extractedDuration = chunkEnd - chunkStart
                    val trimOffset = coreStart - chunkStart
                    val segmentDir = File(
                        workDir, String.format(Locale.US, "segment_%04d", chunkIndex)
                    ).apply {
                        deleteRecursively()
                        mkdirs()
                    }
                    val raw = File(segmentDir, "decoded.f32")
                    val prepared = File(segmentDir, "prepared.f32")
                    val stems = File(segmentDir, "stems").apply { mkdirs() }

                    showStatus("تجهيز المقطع ${chunkIndex + 1} من $chunkCount — قراءة الصوت...")
                    ensureNotCancelled()
                    val extractionStartedAt = SystemClock.elapsedRealtime()
                    runFfmpeg(
                        "-hide_banner -nostdin -loglevel error -y -threads 0 " +
                            "-ss ${formatSeconds(chunkStart)} -i ${quote(input.absolutePath)} " +
                            "-t ${formatSeconds(extractedDuration)} -vn -ac 2 -ar 44100 " +
                            "-f f32le -acodec pcm_f32le ${quote(raw.absolutePath)}"
                    )
                    audioExtractionMs += SystemClock.elapsedRealtime() - extractionStartedAt
                    if (!raw.exists() || raw.length() < 4096L) {
                        throw IOException("تعذر استخراج الصوت من المقطع ${chunkIndex + 1}.")
                    }

                    val separatedRaw = File(segmentDir, "vocals.f32")
                    showStatus("التحقق من نموذج العزل MDX-Net 3_9662...")
                    val processor = mdxProcessor ?: MdxEngine.Processor(
                        this,
                        modelProgress = { downloaded, total ->
                            val percent = if (total <= 0L) 0 else
                                (downloaded * 100L / total).toInt()
                            val downloadedMb = String.format(Locale.US, "%.1f", downloaded / 1_048_576.0)
                            val totalMb = String.format(Locale.US, "%.1f", total / 1_048_576.0)
                            showStatus("تنزيل نموذج العزل لأول مرة: $percent% ($downloadedMb من $totalMb MB)")
                        },
                        shouldCancel = { cancelRequested.get() }
                    ).also { mdxProcessor = it; activeMdxProcessor = it }
                    ensureNotCancelled()
                    val mdxStartedAt = SystemClock.elapsedRealtime()
                    processor.separate(raw, separatedRaw) { done, total ->
                        val fraction = if (total <= 0) 0f else done.toFloat() / total
                        val overall = ((chunkIndex + fraction) / chunkCount * 100).toInt()
                        showStatus("عزل 3_9662: $overall% — المقطع ${chunkIndex + 1} من $chunkCount (CPU)")
                    }
                    mdxInferenceMs += SystemClock.elapsedRealtime() - mdxStartedAt
                    ensureNotCancelled()
                    val postProcessStartedAt = SystemClock.elapsedRealtime()
                    runFfmpeg(
                        "-hide_banner -nostdin -loglevel error -y -f f32le -ar 44100 -ac 2 " +
                            "-i ${quote(separatedRaw.absolutePath)} -c:a pcm_s16le " +
                            "${quote(File(stems, "vocals.wav").absolutePath)}"
                    )

                    val vocals = File(stems, "vocals.wav")
                    val ambience = File(stems, "other.wav")
                    if (!vocals.isFile || vocals.length() == 0L) {
                        throw IOException("لم ينتج محرك العزل مسار الصوت البشري في المقطع ${chunkIndex + 1}.")
                    }
                    val temporaryPart = File(
                        partsDir, "audio_${String.format(Locale.US, "%04d", chunkIndex)}.tmp"
                    )
                    temporaryPart.delete()
                    val trim = formatSeconds(trimOffset)
                    val coreLength = formatSeconds(coreDuration)
                    val hasAmbience = ambience.isFile && ambience.length() > 0L
                    val mixFilter = if (hasAmbience) {
                        "[0:a]volume=1.0[v];[1:a]volume=0.12[o];" +
                            "[v][o]amix=inputs=2:duration=first:dropout_transition=0[a]"
                    } else {
                        "[0:a]anull[a]"
                    }
                    val mixInputs = if (hasAmbience) {
                        "-ss $trim -i ${quote(vocals.absolutePath)} " +
                            "-ss $trim -i ${quote(ambience.absolutePath)} "
                    } else {
                        "-ss $trim -i ${quote(vocals.absolutePath)} "
                    }
                    runFfmpeg(
                        "-hide_banner -nostdin -loglevel error -y $mixInputs " +
                            "-t $coreLength -filter_complex ${quote(mixFilter)} -map [a] " +
                            "-c:a flac -compression_level 5 -f flac ${quote(temporaryPart.absolutePath)}"
                    )
                    if (!temporaryPart.isFile || temporaryPart.length() <= 1024L) {
                        throw IOException("تعذر حفظ المقطع الصوتي المعزول ${chunkIndex + 1}.")
                    }
                    if (partFile.exists()) partFile.delete()
                    if (!temporaryPart.renameTo(partFile)) {
                        throw IOException("تعذر تثبيت المقطع المعزول ${chunkIndex + 1} للاستئناف.")
                    }
                    appendConcatEntry(concatList, partFile)
                    audioPostProcessingMs += SystemClock.elapsedRealtime() - postProcessStartedAt
                    segmentDir.deleteRecursively()
                    }
                } finally {
                    activeMdxProcessor = null
                    mdxProcessor?.close()
                }

                if (!concatList.isFile || concatList.length() == 0L) {
                    throw IOException("لم تُنشأ مقاطع صوتية صالحة للدمج.")
                }
                ensureNotCancelled()
                // Use the title from link inspection before looking at temporary cache filenames.
                val sourceName = sourceUri?.let { getSourceDisplayName(it) }
                    ?: downloadedDisplayName
                    ?: downloadedFile?.let { getDownloadedSourceDisplayName(it) }
                    ?: "PureVideo"
                val safeBaseName = sourceName
                    .substringBeforeLast('.', sourceName)
                    .replace(Regex("""[\\/:*?"<>|]"""), "_")
                    .trim()
                    .trimEnd('.', ' ')
                    .ifBlank { "PureVideo" }
                val output = File(
                    workDir,
                    safeBaseName + "_بدون_موسيقى." + if (audioOnly) "mp3" else "mp4"
                )
                showStatus("اكتملت المقاطع. جارٍ دمج الصوت النهائي وحفظ الملف...")
                val finalMuxStartedAt = SystemClock.elapsedRealtime()
                if (audioOnly) {
                    runFfmpeg(
                        "-hide_banner -nostdin -loglevel error -y " +
                            "-f concat -safe 0 -i ${quote(concatList.absolutePath)} " +
                            "-map 0:a:0 -vn -c:a libmp3lame -b:a 192k ${quote(output.absolutePath)}"
                    )
                } else {
                    runFfmpeg(
                        "-hide_banner -nostdin -loglevel error -y -i ${quote(input.absolutePath)} " +
                            "-f concat -safe 0 -i ${quote(concatList.absolutePath)} " +
                            "-map 0:v:0 -map 1:a:0 -c:v copy -c:a aac -b:a 192k " +
                            "-shortest -movflags +faststart ${quote(output.absolutePath)}"
                    )
                }
                finalMuxMs += SystemClock.elapsedRealtime() - finalMuxStartedAt
                if (!output.exists() || output.length() == 0L) {
                    throw IOException("فشل إنشاء الملف النهائي")
                }
                ensureNotCancelled()
                val saved = saveToMediaLibrary(output, audioOnly)
                if (remoteCacheKey != null) {
                    getSharedPreferences(PROCESSED_PREFS, MODE_PRIVATE).edit()
                        .putString(remoteCacheKey, saved.toString()).apply()
                }
                completed = true
                val totalElapsedMs = SystemClock.elapsedRealtime() - totalStartedAt
                val timingSummary = "\n\nتفاصيل الوقت:" +
                    "\n• تجهيز الملف: ${formatElapsedTime(inputPreparationMs)}" +
                    "\n• استخراج الصوت: ${formatElapsedTime(audioExtractionMs)}" +
                    "\n• عزل MDX-Net: ${formatElapsedTime(mdxInferenceMs)}" +
                    "\n• معالجة المقاطع: ${formatElapsedTime(audioPostProcessingMs)}" +
                    "\n• الدمج والحفظ النهائي: ${formatElapsedTime(finalMuxMs)}" +
                    "\n• الإجمالي: ${formatElapsedTime(totalElapsedMs)}"
                finish("اكتملت المعالجة وحُفظ الملف في مجلد PureVideo.$timingSummary")
                // Only locally selected files have a sourceUri. Remote-link downloads
                // never expose the replace-original action.
                if (sourceUri != null) {
                    promptToReplaceOriginal(sourceUri, saved)
                }
                Log.i(TAG, "Saved processed media: $saved")
            } catch (error: Throwable) {
                if (error is CancellationException || cancelRequested.get()) {
                    finish("تم إيقاف العزل بناءً على طلبك. احتُفظ بالمقاطع المكتملة لاستكمالها لاحقًا، ولم يُحذف الملف الأصلي.")
                } else {
                    Log.e(TAG, "Offline separation failed", error)
                    finish(
                    "تعذرت المعالجة: ${error.message ?: "خطأ غير معروف"}. " +
                        "احتُفظ بالمقاطع المكتملة؛ أعيدي المحاولة لاستكمالها. لم يُحذف الملف الأصلي."
                    )
                }
            } finally {
                if (completed) {
                    workDir.deleteRecursively()
                    downloadedFile?.parentFile?.deleteRecursively()
                }
                val nextUri = if (completed && pendingLocalUris.isNotEmpty()) {
                    pendingLocalUris.removeAt(0)
                } else {
                    pendingLocalUris.clear()
                    null
                }
                stopKeepAliveService()
                activeMdxProcessor = null
                activeProcessingStartedAtMs = 0L
                if (nextUri != null) {
                    runOnUiThread {
                        statusText.text = "اكتمل الملف الأول. جارٍ بدء معالجة الملف الثاني..."
                        processLocally(nextUri, audioOnly)
                    }
                }
            }
        }
    }

    private fun startKeepAliveService(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestBatteryOptimizationExemptionIfNeeded()
        return try {
            val serviceIntent = Intent(this, ProcessingKeepAliveService::class.java)
                .setAction(ProcessingKeepAliveService.ACTION_START)
            ContextCompat.startForegroundService(this, serviceIntent)
            true
        } catch (error: Exception) {
            statusText.text =
                "تعذر تشغيل خدمة حماية العزل في الخلفية: ${error.message ?: "خطأ غير معروف"}"
            false
        }
    }

    /**
     * Ask Android to exempt PureVideo from Doze/app standby restrictions.
     * The user remains in control; declining does not block local processing.
     */
    private fun requestBatteryOptimizationExemptionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return

        val preferences = getSharedPreferences("purevideo_runtime", MODE_PRIVATE)
        if (preferences.getBoolean("battery_exemption_prompt_shown", false)) return
        preferences.edit().putBoolean("battery_exemption_prompt_shown", true).apply()

        AlertDialog.Builder(this)
            .setTitle("السماح باستمرار العزل")
            .setMessage(
                "قد يوقف Android أو وضع توفير الطاقة المعالجة الطويلة عند إغلاق الشاشة. " +
                    "يمكن السماح لـ PureVideo بالعمل دون تحسينات البطارية أثناء العزل. " +
                    "سيظل بإمكانك إيقاف التطبيق أو إلغاء الإذن من إعدادات الهاتف."
            )
            .setNegativeButton("ليس الآن", null)
            .setPositiveButton("السماح") { _, _ ->
                try {
                    val request = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(request)
                } catch (error: Exception) {
                    Log.w(TAG, "Battery optimization exemption request unavailable", error)
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        showStatus("يمكن ضبط البطارية يدويًا من إعدادات التطبيق في الهاتف.")
                    }
                }
            }
            .show()
    }

    private fun ensureNotCancelled() {
        if (cancelRequested.get()) throw CancellationException("أُلغيت العملية بواسطة المستخدم")
    }

    private fun requestCancelProcessing() {
        if (!processing.get() || !cancelRequested.compareAndSet(false, true)) return
        cancelButton.isEnabled = false
        cancelButton.text = "جارٍ إيقاف العملية..."
        statusText.text = "جارٍ إيقاف التنزيل أو العزل بأمان؛ قد يستغرق ذلك لحظات..."
        try {
            YoutubeDL.destroyProcessById(activeYtDlpProcessId)
        } catch (error: Exception) {
            Log.w(TAG, "Could not stop yt-dlp process", error)
        }
        try {
            FFmpegKit.cancel()
        } catch (error: Exception) {
            Log.w(TAG, "Could not cancel FFmpeg sessions", error)
        }
        activeMdxProcessor?.cancel()
    }

    private fun stopKeepAliveService() {
        try {
            stopService(Intent(applicationContext, ProcessingKeepAliveService::class.java))
        } catch (error: Exception) {
            Log.w(TAG, "Could not stop processing foreground service", error)
        }
    }

    private fun runFfmpeg(command: String) {
        ensureNotCancelled()
        val session = FFmpegKit.execute(command)
        ensureNotCancelled()
        if (!session.returnCode.isValueSuccess) {
            val details = session.allLogsAsString.orEmpty().takeLast(2500)
            throw IOException("فشل FFmpeg: $details")
        }
    }

    private fun getSourceDisplayName(uri: Uri): String? {
        // Prefer the provider's real display name (SAF, Downloads, Photos, etc.).
        val providerName = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index)?.takeIf { it.isNotBlank() } else null
                } else null
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not read source display name from provider", error)
            null
        }
        if (!providerName.isNullOrBlank()) return providerName

        // Some document providers omit DISPLAY_NAME. Recover a real filename
        // from document IDs/paths when available; never silently label it PureVideo.
        val documentPath = runCatching {
            if (android.provider.DocumentsContract.isDocumentUri(this, uri)) {
                android.provider.DocumentsContract.getDocumentId(uri)
                    .substringAfter(':', "")
                    .takeIf { it.isNotBlank() }
            } else null
        }.getOrNull()
        val candidate = documentPath?.substringAfterLast('/')
            ?: uri.lastPathSegment?.substringAfterLast('/')
        val decoded = candidate?.let { Uri.decode(it) }?.trim()
        return decoded?.takeIf {
            it.isNotBlank() && !it.matches(Regex("\\d+")) && !it.contains("://")
        }
    }

    private fun getDownloadedSourceDisplayName(file: File): String {
        val infoFile = File(file.parentFile, file.nameWithoutExtension + ".info.json")
        return try {
            if (infoFile.isFile) {
                JSONObject(infoFile.readText()).optString("title").takeIf { it.isNotBlank() }
            } else null
        } catch (error: Exception) {
            Log.w(TAG, "Could not read downloaded media title", error)
            null
        } ?: file.nameWithoutExtension.takeUnless {
            it in setOf("video", "audio", "video_combined", "audio_source", "merged")
        } ?: "PureVideo"
    }

    private fun uniqueMediaDisplayName(collection: Uri, desiredName: String): String {
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val extension = if (dot > 0) desiredName.substring(dot) else ""
        var candidate = desiredName
        var suffix = 2
        while (true) {
            val exists = contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(candidate),
                null
            )?.use { it.moveToFirst() } ?: false
            if (!exists) return candidate
            candidate = "${base} (${suffix})${extension}"
            suffix++
        }
    }

    private fun saveToMediaLibrary(file: File, audioOnly: Boolean): Uri {
        val collection = if (audioOnly) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueMediaDisplayName(collection, file.name))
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

    private fun cacheKey(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { byte ->
            String.format(Locale.US, "%02x", byte.toInt() and 0xff)
        }
    }

    private fun hasProcessedRemoteOutput(key: String): Boolean {
        val preferences = getSharedPreferences(PROCESSED_PREFS, MODE_PRIVATE)
        val savedUri = preferences.getString(key, null) ?: return false
        return try {
            val descriptor = contentResolver.openFileDescriptor(Uri.parse(savedUri), "r")
                ?: throw IOException("الملف المحفوظ لم يعد متاحًا")
            descriptor.close()
            showStatus("عولج هذا الرابط بهذه الجودة سابقًا؛ الملف موجود في مكتبة الجهاز ولن يُنزّل مجددًا.")
            true
        } catch (_: Exception) {
            preferences.edit().remove(key).apply()
            false
        }
    }

    private fun mediaDurationSeconds(file: File): Double {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var audioDurationUs = 0L
            var anyDurationUs = 0L
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (!format.containsKey(MediaFormat.KEY_DURATION)) continue
                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                if (durationUs > anyDurationUs) anyDurationUs = durationUs
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/", ignoreCase = true) && durationUs > audioDurationUs) {
                    audioDurationUs = durationUs
                }
            }
            val durationUs = if (audioDurationUs > 0L) audioDurationUs else anyDurationUs
            durationUs / 1_000_000.0
        } finally {
            extractor.release()
        }
    }

    private fun formatSeconds(seconds: Double): String =
        String.format(Locale.US, "%.6f", seconds.coerceAtLeast(0.0))

    private fun appendConcatEntry(listFile: File, mediaFile: File) {
        val escapedPath = mediaFile.absolutePath
            .replace("\\", "\\\\")
            .replace("'", "'\\''")
        listFile.appendText("file '$escapedPath'\n", Charsets.UTF_8)
    }

    private fun quote(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    private fun formatElapsedTime(milliseconds: Long): String {
        val totalSeconds = milliseconds.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun showStatus(message: String) {
        val startedAt = activeProcessingStartedAtMs
        val displayMessage = if (processing.get() && startedAt > 0L) {
            "$message\nالوقت المنقضي: ${formatElapsedTime(SystemClock.elapsedRealtime() - startedAt)}"
        } else message
        if (processing.get()) ProcessingNotification.update(applicationContext, displayMessage)
        runOnUiThread { if (!isFinishing && !isDestroyed) statusText.text = displayMessage }
    }

    /**
     * Offers an optional replacement only for a file selected from device storage.
     * The processed copy is saved and verified before the original is touched.
     */
    private fun promptToReplaceOriginal(originalUri: Uri, processedUri: Uri) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread

            AlertDialog.Builder(this)
                .setTitle("اكتملت المعالجة")
                .setMessage(
                    "تم حفظ النسخة الخالية من الموسيقى في مجلد PureVideo.\n\n" +
                        "هل تريدين استبدال الملف الأصلي بالنسخة المعالجة؟ " +
                        "إذا تعذّر على Android حذف الأصل، ستبقى النسختان محفوظتين."
                )
                .setNegativeButton("الاحتفاظ بالملفين", null)
                .setPositiveButton("استبدال الملف الأصلي") { _, _ ->
                    worker.execute {
                        try {
                            val processedSize = contentResolver.openAssetFileDescriptor(
                                processedUri, "r"
                            )?.use { it.length } ?: -1L
                            if (processedSize == 0L) {
                                throw IOException("النسخة المعالجة فارغة؛ لم يُحذف الملف الأصلي.")
                            }

                            val deleted = if (
                                android.provider.DocumentsContract.isDocumentUri(this, originalUri)
                            ) {
                                android.provider.DocumentsContract.deleteDocument(
                                    contentResolver, originalUri
                                )
                            } else {
                                contentResolver.delete(originalUri, null, null) > 0
                            }

                            runOnUiThread {
                                statusText.text = if (deleted) {
                                    "تم استبدال الملف الأصلي. النسخة المعالجة محفوظة في مجلد PureVideo."
                                } else {
                                    "تعذّر حذف الملف الأصلي بسبب صلاحيات Android. النسخة المعالجة محفوظة، والأصل لم يتغير."
                                }
                            }
                        } catch (error: Exception) {
                            Log.w(TAG, "Could not replace original media", error)
                            runOnUiThread {
                                statusText.text =
                                    "لم يسمح Android باستبدال الملف الأصلي. النسخة المعالجة محفوظة والأصل لم يُحذف."
                            }
                        }
                    }
                }
                .show()
        }
    }

    private fun finish(message: String) {
        processing.set(false)
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                startButton.isEnabled = true
                inspectButton.isEnabled = true
                linkProcessButton.isEnabled = true
                cancelButton.visibility = View.GONE
                cancelButton.isEnabled = true
                cancelButton.text = "إيقاف العملية"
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
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PureVideo"
        private const val UPDATE_PREFS = "purevideo_update_download"
        private const val UPDATE_DOWNLOAD_ID = "download_id"
        private const val UPDATE_APK_NAME = "PureVideo-update.apk"
        private const val PROCESSED_PREFS = "purevideo_processed_links"
        private const val CHUNK_SECONDS = 300
        private const val CHUNK_OVERLAP_SECONDS = 15.0
    }
}