package com.purevideo.offline

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.arthenica.ffmpegkit.FFmpegKit
import java.io.File

class MainActivity : AppCompatActivity() {

    private var selectedUri: Uri? = null
    private lateinit var statusText: TextView

    private val pickMediaLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            selectedUri = uri
            statusText.text = if (uri != null) "تم اختيار الملف بنجاح" else "لم يتم اختيار ملف"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        val selectBtn = findViewById<Button>(R.id.selectFileBtn)
        val startBtn = findViewById<Button>(R.id.startProcessBtn)
        val modeGroup = findViewById<RadioGroup>(R.id.outputModeGroup)

        selectBtn.setOnClickListener {
            pickMediaLauncher.launch("*/*")
        }

        startBtn.setOnClickListener {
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
        statusText.text = "جاري المعالجة أوفلاين داخل الجوال..."

        val inputFile = copyUriToCache(sourceUri)
        val outDir = File(getExternalFilesDir(null), "PureVideo_Outputs").apply { mkdirs() }
        val outputFile = if (isAudioOnly) {
            File(outDir, "PureVideo_${System.currentTimeMillis()}.mp3")
        } else {
            File(outDir, "PureVideo_${System.currentTimeMillis()}.mp4")
        }

        val filterGraph = "pan=mono|c0=0.5*c0+-0.5*c1,highpass=f=120,lowpass=f=3800"

        val cmd = if (isAudioOnly) {
            "-y -i \"${inputFile.absolutePath}\" -af \"$filterGraph\" -b:a 192k \"${outputFile.absolutePath}\""
        } else {
            "-y -i \"${inputFile.absolutePath}\" -af \"$filterGraph\" -c:v copy -c:a aac -b:a 192k -shortest \"${outputFile.absolutePath}\""
        }

        FFmpegKit.executeAsync(cmd) { session ->
            runOnUiThread {
                if (session.returnCode.isValueSuccess) {
                    statusText.text = "تم العزل وحفظ الملف:\n${outputFile.absolutePath}"
                } else {
                    statusText.text = "تعذرت معالجة الملف، جرّبي ملفاً آخر"
                }
            }
        }
    }

    private fun copyUriToCache(uri: Uri): File {
        val tempFile = File(cacheDir, "input_${System.currentTimeMillis()}")
        contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        return tempFile
    }
}
