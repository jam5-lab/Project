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
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.coroutineContext

/**
 * CPU-only MDX-Net 3_9662 runner. The model is downloaded once, verified, and kept
 * in app-private storage. Audio never leaves the device.
 */
object MdxEngine {
    private const val MODEL_NAME = "UVR_MDXNET_3_9662.onnx"
    private const val MODEL_URL = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR_MDXNET_3_9662.onnx"
    private const val MODEL_SIZE = 29_704_436L
    private const val MODEL_SHA256 = "e02220e80d8253f4c2209f8924298b2b686bbdf2868b788ff5500fb9bd94aadc"
    private const val MODEL_CONNECT_TIMEOUT_MS = 25_000
    private const val MODEL_READ_TIMEOUT_MS = 90_000
    private const val MODEL_MAX_ATTEMPTS = 3
    private const val N_FFT = 6144
    private const val DIM_F = 2048
    private const val DIM_T = 256
    private const val HOP = 1024
    private const val COMPENSATE = 1.035f
    private const val OVERLAP = 0.15

    /**
     * Holds one ONNX Runtime session for an entire multi-part job. Reusing it avoids
     * repeatedly creating and optimizing the model session for every five-minute part.
     */
    class Processor(
        context: Context,
        modelProgress: (Long, Long) -> Unit = { _, _ -> },
        private val shouldCancel: () -> Boolean = { false }
    ) : AutoCloseable {
        @Volatile private var activeJob: Job? = null
        private val ortModel = CpuOrtSpectrogramModel(ensureModel(context, modelProgress, shouldCancel))

        fun separate(
            inputF32: File,
            outputF32: File,
            progress: (Int, Int) -> Unit
        ) {
            PcmFileReader(inputF32).use { source ->
                PcmFileWriter(outputF32).use { writer ->
                    val separator = MdxSeparator(
                        MdxParams(N_FFT, DIM_F, DIM_T, HOP, COMPENSATE, OVERLAP),
                        ortModel
                    )
                    runBlocking {
                        activeJob = coroutineContext[Job]
                        try {
                            separator.demix(source, COMPENSATE, PrimarySink { _, left, right, count ->
                                // The model's input is compensated; restore the original level.
                                for (i in 0 until count) {
                                    left[i] /= COMPENSATE
                                    right[i] /= COMPENSATE
                                }
                                writer.write(left, right, 0, count)
                            }) { done, total -> progress(done, total) }
                        } finally {
                            activeJob = null
                        }
                    }
                }
            }
        }

        fun cancel() {
            activeJob?.cancel(CancellationException("Processing cancelled by user"))
        }

        override fun close() {
            ortModel.close()
        }
    }

    /** Backwards-compatible one-file entry point. */
    fun separate(
        context: Context,
        inputF32: File,
        outputF32: File,
        modelProgress: (Long, Long) -> Unit = { _, _ -> },
        progress: (Int, Int) -> Unit
    ) {
        Processor(context, modelProgress).use { processor ->
            processor.separate(inputF32, outputF32, progress)
        }
    }

    /**
     * Reuses a verified cached model. Partial downloads are retained and resumed with
     * HTTP Range when the server supports it; a full response safely replaces the part.
     */
    private fun ensureModel(
        context: Context,
        progress: (Long, Long) -> Unit,
        shouldCancel: () -> Boolean
    ): File {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val target = File(dir, MODEL_NAME)
        if (isValidModel(target)) return target
        if (target.exists()) target.delete()

        val part = File(dir, "$MODEL_NAME.part")
        var lastError: Exception? = null

        for (attempt in 1..MODEL_MAX_ATTEMPTS) {
            if (shouldCancel()) throw CancellationException("Model download cancelled")
            var connection: HttpURLConnection? = null
            try {
                var existingBytes = if (part.isFile) part.length() else 0L
                if (existingBytes > MODEL_SIZE) {
                    part.delete()
                    existingBytes = 0L
                }

                connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = MODEL_CONNECT_TIMEOUT_MS
                    readTimeout = MODEL_READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    if (existingBytes in 1 until MODEL_SIZE) {
                        setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                    setRequestProperty("User-Agent", "PureVideo-Android/1.0")
                }

                connection.connect()
                val response = connection.responseCode

                if (response == 416 &&
                    part.isFile && part.length() == MODEL_SIZE && isValidModel(part)
                ) {
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) throw IllegalStateException("تعذر حفظ نموذج 3_9662")
                    return target
                }

                if (response !in 200..299) {
                    throw IllegalStateException("تعذر تنزيل نموذج 3_9662: HTTP $response")
                }

                // Append only when the server explicitly confirms a partial response.
                val contentRange = connection.getHeaderField("Content-Range").orEmpty()
                val append = response == HttpURLConnection.HTTP_PARTIAL &&
                    existingBytes > 0L && part.isFile &&
                    contentRange.startsWith("bytes $existingBytes-")
                if (response == HttpURLConnection.HTTP_PARTIAL && !append) {
                    part.delete()
                    throw IllegalStateException("استجابة استكمال تنزيل النموذج غير متطابقة؛ أعيدي المحاولة")
                }
                if (!append) part.delete()

                val initialBytes = if (append) part.length() else 0L
                val declaredLength = connection.contentLengthLong
                val expectedTotal = if (append && declaredLength >= 0L) {
                    (initialBytes + declaredLength).coerceAtMost(MODEL_SIZE)
                } else {
                    MODEL_SIZE
                }

                connection.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var downloaded = initialBytes
                        while (true) {
                            if (shouldCancel()) throw CancellationException("Model download cancelled")
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            downloaded += count
                            if (downloaded > MODEL_SIZE) {
                                throw IllegalStateException("حجم نموذج 3_9662 أكبر من المتوقع")
                            }
                            progress(downloaded, MODEL_SIZE)
                        }
                        output.fd.sync()
                    }
                }

                if (!isValidModel(part)) {
                    throw IllegalStateException(
                        "لم يكتمل تنزيل نموذج 3_9662 أو فشل التحقق منه. " +
                            "حُفظ الجزء المكتمل لاستكمال التنزيل لاحقًا."
                    )
                }

                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    throw IllegalStateException("تعذر حفظ نموذج 3_9662 في ملفات التطبيق")
                }
                progress(MODEL_SIZE, MODEL_SIZE)
                return target
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastError = error
                if (attempt < MODEL_MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(1_500L * attempt)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IllegalStateException("أُلغيت محاولة تنزيل نموذج 3_9662", interrupted)
                    }
                }
            } finally {
                connection?.disconnect()
            }
        }

        val detail = lastError?.message ?: "تعذر الاتصال بمصدر النموذج"
        throw IllegalStateException(
            "تعذر تجهيز نموذج العزل 3_9662 بعد $MODEL_MAX_ATTEMPTS محاولات: $detail. " +
                "تحققي من الإنترنت ثم أعيدي المحاولة؛ سيُستكمل تنزيل النموذج من الجزء المحفوظ.",
            lastError
        )
    }

    private fun isValidModel(file: File): Boolean {
        if (!file.isFile || file.length() != MODEL_SIZE) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        return actual == MODEL_SHA256
    }
}

/** ONNX Runtime session tuned strictly for mobile ARM64 CPU performance (Zero-Copy Tensor reuse). */
private class CpuOrtSpectrogramModel(modelFile: File) : SpectrogramModel {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    override val batch: Int = 1
    override val input: FloatBuffer = allocate(4 * 2048 * 256)
    override val output: FloatBuffer = allocate(4 * 2048 * 256)

    // إعادة استخدام نفس الـ Tensor طوال الجلسة لتجنب إعادة إنشائه في كل نافذة صوتية
    private val reusableInputTensor: OnnxTensor
    private val inputMap: Map<String, OnnxTensor>

    init {
        // حصر الخيوط على أنوية الأداء العالي (2 إلى 4) لتجنب تباطؤ أنوية الكفاءة البطيئة
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setCpuMemArena(true)
            setMemoryPatternOptimization(true)
        }

        val optimizedFile = File(modelFile.parentFile, "UVR_MDXNET_3_9662.optimized.ort")
        val sourcePath = if (optimizedFile.isFile && optimizedFile.length() > 0L) {
            optimizedFile.absolutePath
        } else {
            try { options.setOptimizedModelFilePath(optimizedFile.absolutePath) } catch (_: Throwable) {}
            modelFile.absolutePath
        }

        try {
            options.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
        } catch (_: Throwable) {}

        session = try {
            env.createSession(sourcePath, options)
        } catch (_: Throwable) {
            optimizedFile.delete()
            val fallbackOpts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setCpuMemArena(true)
                setMemoryPatternOptimization(true)
            }
            try { env.createSession(modelFile.absolutePath, fallbackOpts) } finally { fallbackOpts.close() }
        } finally {
            options.close()
        }

        input.rewind()
        reusableInputTensor = OnnxTensor.createTensor(env, input, longArrayOf(1, 4, 2048, 256))
        inputMap = mapOf("input" to reusableInputTensor)
    }

    override suspend fun run(input: FloatBuffer, output: FloatBuffer) {
        input.rewind()
        session.run(inputMap).use { result ->
            val value = (result.get("output").orElseThrow() as OnnxTensor).floatBuffer
            value.rewind()
            output.rewind()
            output.put(value)
            output.rewind()
        }
    }

    override fun close() {
        reusableInputTensor.close()
        session.close()
    }

    private fun allocate(count: Int): FloatBuffer =
        ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
}
