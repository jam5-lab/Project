package com.purevideo.offline

import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.arthenica.ffmpegkit.FFmpegKit
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private var selectedUri: Uri? = null
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val processing = AtomicBoolean(false)

    private val pickMediaLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            selectedUri = uri
            statusText.text = if (uri != null) {
                "تم اختيار الملف بنجاح"
            } else {
                "لم يتم اختيار ملف"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        val selectButton = findViewById<Button>(R.id.selectFileBtn)
        startButton = findViewById(R.id.startProcessBtn)
        val modeGroup = findViewById<RadioGroup>(R.id.outputModeGroup)

        selectButton.setOnClickListener {
            if (!processing.get()) {
                pickMediaLauncher.launch("*/*")
            }
        }

        startButton.setOnClickListener {
            val uri = selectedUri
            if (uri == null) {
                statusText.text = "اختاري فيديو أو ملف صوتي أولاً"
                return@setOnClickListener
            }

            val audioOnly = modeGroup.checkedRadioButtonId == R.id.modeAudio
            processLocally(uri, audioOnly)
        }
    }

    private fun processLocally(sourceUri: Uri, audioOnly: Boolean) {
        if (!processing.compareAndSet(false, true)) return

        startButton.isEnabled = false
        statusText.text = "جاري تجهيز الملف..."

        try {
            ioExecutor.execute {
                var inputFile: File? = null
                var outputFile: File? = null

                try {
                    inputFile = copyUriToCache(sourceUri)

                    val outputRoot = getExternalFilesDir(null) ?: filesDir
                    val outputDirectory = File(outputRoot, "PureVideo_Outputs")
                    if (!outputDirectory.exists() && !outputDirectory.mkdirs()) {
                        throw IOException("تعذر إنشاء مجلد الملفات الناتجة")
                    }

                    val extension = if (audioOnly) "mp3" else "mp4"
                    outputFile = File(
                        outputDirectory,
                        "PureVideo_${System.currentTimeMillis()}.$extension"
                    )

                    // Use channel-independent filters to avoid stereo-only pan failures
                    // on mono recordings. This is basic filtering, not AI music separation.
                    val audioFilter = "highpass=f=120,lowpass=f=3800"

                    val commonOptions =
                        "-hide_banner -nostdin -loglevel error -y " +
                            "-threads 1 -filter_threads 1 -filter_complex_threads 1 "

                    val command = if (audioOnly) {
                        commonOptions +
                            "-i ${quote(inputFile.absolutePath)} " +
                            "-map 0:a:0 -vn -af ${quote(audioFilter)} " +
                            "-c:a libmp3lame -b:a 192k " +
                            "${quote(outputFile.absolutePath)}"
                    } else {
                        commonOptions +
                            "-i ${quote(inputFile.absolutePath)} " +
                            "-map 0:v:0 -map 0:a:0? " +
                            "-c:v copy -af ${quote(audioFilter)} " +
                            "-c:a aac -b:a 192k -movflags +faststart " +
                            "${quote(outputFile.absolutePath)}"
                    }

                    showStatus("جاري المعالجة أوفلاين داخل الجوال...")

                    FFmpegKit.executeAsync(command) { session ->
                        val succeeded = session.returnCode.isValueSuccess &&
                            outputFile.exists() && outputFile.length() > 0L

                        if (!succeeded) {
                            saveDiagnostics(
                                "Return code: ${session.returnCode}\n" +
                                    session.allLogsAsString
                            )
                            Log.e(TAG, "FFmpeg processing failed: ${session.returnCode}")
                            outputFile.delete()
                        }

                        inputFile.delete()
                        finishProcessing(
                            if (succeeded) {
                                "انتهت المعالجة. الملف محفوظ في مجلد PureVideo_Outputs داخل ملفات التطبيق."
                            } else {
                                "تعذرت معالجة الملف. تحققي من أن الملف يحتوي على مسار صوت أو فيديو مناسب."
                            }
                        )
                    }
                } catch (exception: Exception) {
                    Log.e(TAG, "Media processing setup failed", exception)
                    inputFile?.delete()
                    outputFile?.delete()
                    saveDiagnostics(Log.getStackTraceString(exception))
                    finishProcessing(
                        "تعذر تجهيز الملف: ${exception.localizedMessage ?: "خطأ غير معروف"}"
                    )
                }
            }
        } catch (exception: Exception) {
            Log.e(TAG, "Could not start processing task", exception)
            finishProcessing("تعذر بدء المعالجة. أغلقي التطبيق وافتحيه مجددًا.")
        }
    }

    private fun copyUriToCache(uri: Uri): File {
        val temporaryFile = File(cacheDir, "purevideo_input_${System.currentTimeMillis()}.bin")
        val inputStream = contentResolver.openInputStream(uri)
            ?: throw IOException("تعذر فتح الملف المحدد")

        inputStream.use { input ->
            temporaryFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        if (!temporaryFile.exists() || temporaryFile.length() == 0L) {
            temporaryFile.delete()
            throw IOException("الملف فارغ أو تعذرت قراءته")
        }

        return temporaryFile
    }

    private fun quote(value: String): String =
        "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    private fun showStatus(message: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) statusText.text = message
        }
    }

    private fun finishProcessing(message: String) {
        processing.set(false)
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                startButton.isEnabled = true
                statusText.text = message
            }
        }
    }

    private fun saveDiagnostics(details: String) {
        try {
            val diagnosticFile = File(filesDir, "latest_processing_error.txt")
            diagnosticFile.writeText(details.takeLast(MAX_LOG_CHARS))
        } catch (exception: Exception) {
            Log.e(TAG, "Could not save diagnostics", exception)
        }
    }

    override fun onDestroy() {
        ioExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PureVideo"
        private const val MAX_LOG_CHARS = 12000
    }
}
