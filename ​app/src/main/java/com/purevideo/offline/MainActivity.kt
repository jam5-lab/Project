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

class MainActivity : AppCompatActivity() {

    private var selectedUri: Uri? = null
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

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
            pickMediaLauncher.launch("*/*")
        }

        startButton.setOnClickListener {
            val uri = selectedUri
            if (uri == null) {
                statusText.text = "اختاري فيديو أو ملف صوتي أولاً"
                return@setOnClickListener
            }

            val isAudioOnly = modeGroup.checkedRadioButtonId == R.id.modeAudio
            processLocally(uri, isAudioOnly)
        }
    }

    private fun processLocally(sourceUri: Uri, isAudioOnly: Boolean) {
        startButton.isEnabled = false
        statusText.text = "جاري تجهيز الملف..."

        ioExecutor.execute {
            var inputFile: File? = null

            try {
                val preparedInput = copyUriToCache(sourceUri)
                inputFile = preparedInput

                val outputBase = getExternalFilesDir(null) ?: filesDir
                val outputDirectory = File(outputBase, "PureVideo_Outputs")
                if (!outputDirectory.exists() && !outputDirectory.mkdirs()) {
                    throw IOException("تعذر إنشاء مجلد الملفات الناتجة")
                }

                val extension = if (isAudioOnly) "mp3" else "mp4"
                val outputFile = File(
                    outputDirectory,
                    "PureVideo_${System.currentTimeMillis()}.$extension"
                )

                val filterGraph =
                    "pan=mono|c0=0.5*c0+-0.5*c1,highpass=f=120,lowpass=f=3800"

                val command = if (isAudioOnly) {
                    "-y -i ${quote(preparedInput.absolutePath)} " +
                        "-af ${quote(filterGraph)} -b:a 192k ${quote(outputFile.absolutePath)}"
                } else {
                    "-y -i ${quote(preparedInput.absolutePath)} " +
                        "-af ${quote(filterGraph)} -c:v copy -c:a aac " +
                        "-b:a 192k -shortest ${quote(outputFile.absolutePath)}"
                }

                runOnUiThread {
                    statusText.text = "جاري المعالجة أوفلاين داخل الجوال..."
                }

                FFmpegKit.executeAsync(command) { session ->
                    val succeeded = session.returnCode.isValueSuccess &&
                        outputFile.exists() && outputFile.length() > 0

                    if (!succeeded) {
                        Log.e(
                            TAG,
                            "FFmpeg failed. Return code: ${session.returnCode}; " +
                                "logs: ${session.allLogsAsString}"
                        )
                    }

                    preparedInput.delete()

                    runOnUiThread {
                        startButton.isEnabled = true
                        statusText.text = if (succeeded) {
                            "تم العزل وحفظ الملف:\n${outputFile.absolutePath}"
                        } else {
                            "تعذرت معالجة الملف. جرّبي ملفاً آخر."
                        }
                    }
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Local media processing failed", exception)
                inputFile?.delete()

                runOnUiThread {
                    startButton.isEnabled = true
                    statusText.text = "تعذر تجهيز الملف: ${exception.localizedMessage ?: "خطأ غير معروف"}"
                }
            }
        }
    }

    private fun copyUriToCache(uri: Uri): File {
        val inputStream = contentResolver.openInputStream(uri)
            ?: throw IOException("تعذر فتح الملف المحدد")

        val temporaryFile = File(cacheDir, "input_${System.currentTimeMillis()}")
        inputStream.use { input ->
            temporaryFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        if (!temporaryFile.exists() || temporaryFile.length() == 0L) {
            temporaryFile.delete()
            throw IOException("الملف المحدد فارغ أو تعذر قراءته")
        }

        return temporaryFile
    }

    // Keep file paths and filter arguments grouped for FFmpegKit.
    private fun quote(value: String): String = "\"$value\""

    override fun onDestroy() {
        ioExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PureVideo"
    }
}
