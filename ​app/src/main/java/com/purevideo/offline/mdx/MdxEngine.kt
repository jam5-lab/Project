package com.purevideo.offline.mdx

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking

/**
 * CPU-only MDX-Net 3_9662 runner. The model is downloaded once, verified, and kept
 * in app-private storage. Audio never leaves the device.
 */
object MdxEngine {
    private const val MODEL_NAME = "UVR_MDXNET_3_9662.onnx"
    private const val MODEL_URL = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR_MDXNET_3_9662.onnx"
    private const val MODEL_SIZE = 29_704_436L
    private const val MODEL_SHA256 = "e02220e80d8253f4c2209f8924298b2b686bbdf2868b788ff5500fb9bd94aadc"
    private const val N_FFT = 6144
    private const val DIM_F = 2048
    private const val DIM_T = 256
    private const val HOP = 1024
    private const val COMPENSATE = 1.035f
    private const val OVERLAP = 0.25

    fun separate(
        context: Context,
        inputF32: File,
        outputF32: File,
        progress: (Int, Int) -> Unit
    ) {
        val modelFile = ensureModel(context)
        PcmFileReader(inputF32).use { source ->
            PcmFileWriter(outputF32).use { writer ->
                val ortModel = CpuOrtSpectrogramModel(modelFile)
                try {
                    val separator = MdxSeparator(
                        MdxParams(N_FFT, DIM_F, DIM_T, HOP, COMPENSATE, OVERLAP),
                        ortModel
                    )
                    runBlocking {
                        separator.demix(source, COMPENSATE, PrimarySink { _, left, right, count ->
                            // The model's input is compensated; restore the original level.
                            for (i in 0 until count) {
                                left[i] /= COMPENSATE
                                right[i] /= COMPENSATE
                            }
                            writer.write(left, right, 0, count)
                        }) { done, total -> progress(done, total) }
                    }
                } finally {
                    ortModel.close()
                }
            }
        }
    }

    private fun ensureModel(context: Context): File {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val target = File(dir, MODEL_NAME)
        if (target.isFile && target.length() == MODEL_SIZE) return target

        val part = File(dir, "$MODEL_NAME.part")
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 60000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("تعذر تنزيل نموذج 3_9662: HTTP ${connection.responseCode}")
            }
            connection.inputStream.use { input ->
                FileOutputStream(part).use { output -> input.copyTo(output, 128 * 1024) }
            }
        } finally {
            connection.disconnect()
        }
        if (!part.isFile || part.length() != MODEL_SIZE) {
            part.delete()
            throw IllegalStateException("حجم نموذج 3_9662 غير مكتمل")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != MODEL_SHA256) {
            part.delete()
            throw IllegalStateException("فشل التحقق من سلامة نموذج 3_9662")
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) throw IllegalStateException("تعذر حفظ نموذج 3_9662")
        return target
    }
}

/** ONNX Runtime session deliberately uses CPU only; no WebGPU/NNAPI provider is requested. */
private class CpuOrtSpectrogramModel(modelFile: File) : SpectrogramModel {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    override val batch: Int = 1
    override val input: FloatBuffer = allocate(4 * 2048 * 256)
    override val output: FloatBuffer = allocate(4 * 2048 * 256)

    init {
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(minOf(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
        options.setInterOpNumThreads(1)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        session = try { env.createSession(modelFile.absolutePath, options) } finally { options.close() }
    }

    override suspend fun run(input: FloatBuffer, output: FloatBuffer) {
        input.rewind()
        OnnxTensor.createTensor(env, input, longArrayOf(1, 4, 2048, 256)).use { tensor ->
            session.run(mapOf("input" to tensor)).use { result ->
                val value = (result.get("output").orElseThrow() as OnnxTensor).floatBuffer
                value.rewind()
                output.rewind()
                output.put(value)
                output.rewind()
            }
        }
    }

    override fun close() = session.close()

    private fun allocate(count: Int): FloatBuffer =
        ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
}
