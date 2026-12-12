package com.purevideo.offline.mdx

import java.nio.FloatBuffer
import java.util.concurrent.CompletableFuture
import kotlin.math.PI
import kotlin.math.cos

/**
 * STFT/iSTFT with the semantics of `torch.stft`/`torch.istft` as used by audio-separator's MDX
 * pipeline: periodic Hann window, `center=True` with reflect padding, one-sided spectrum truncated
 * to the first [dimF] bins.
 *
 * Optimized for mobile CPUs:
 * - Bulk staging array avoids millions of per-element JNI FloatBuffer get/put calls.
 * - Left and right stereo channels run concurrently across two threads.
 * - Interior frames skip reflect-padding bounds checks.
 */
class Stft(val nFft: Int, val hop: Int, val dimF: Int) {
    private val fftL = Fft(nFft)
    private val fftR = Fft(nFft)
    private val half = nFft / 2
    private val window = DoubleArray(nFft) { 0.5 - 0.5 * cos(2.0 * PI * it / nFft) }
    private val frameL = DoubleArray(2 * nFft)
    private val frameR = DoubleArray(2 * nFft)
    private var yL = DoubleArray(0)
    private var yR = DoubleArray(0)
    private var env = DoubleArray(0)
    private var envLength = -1
    private var staging = FloatArray(0)

    init {
        require(nFft >= 2 && nFft % 2 == 0) { "nFft must be even" }
        require(hop > 0) { "hop must be positive" }
        require(dimF in 1..half + 1) { "dimF must be in 1..${half + 1}" }
    }

    /** Number of frames produced for a chunk of [length] samples. */
    fun frames(length: Int): Int = 1 + length / hop

    /** Writes the spectrogram of the stereo chunk ([chunkL], [chunkR], equal lengths) into [out]. */
    fun forward(chunkL: FloatArray, chunkR: FloatArray, out: FloatBuffer) = forward(chunkL, chunkR, out, 0)

    /** As [forward], writing the `[4, dimF, frames]` block at float index [offset] of [out] (a batch slot). */
    fun forward(chunkL: FloatArray, chunkR: FloatArray, out: FloatBuffer, offset: Int) {
        val len = chunkL.size
        require(chunkR.size == len) { "channel lengths differ" }
        require(len > half) { "chunk must be longer than nFft/2" }
        val dimT = frames(len)
        val blockSize = 4 * dimF * dimT
        require(offset >= 0 && out.capacity() >= offset + blockSize) { "output buffer too small" }
        ensureStaging(blockSize)

        val rightTask = CompletableFuture.runAsync {
            forwardChannel(chunkR, len, dimT, 2 * dimF * dimT, fftR, frameR)
        }
        forwardChannel(chunkL, len, dimT, 0, fftL, frameL)
        rightTask.join()

        out.position(offset)
        out.put(staging, 0, blockSize)
        out.rewind()
    }

    private fun forwardChannel(
        x: FloatArray,
        len: Int,
        dimT: Int,
        chOffset: Int,
        fft: Fft,
        frame: DoubleArray
    ) {
        val reBase = chOffset
        val imBase = chOffset + dimF * dimT
        for (t in 0 until dimT) {
            val start = t * hop - half
            if (start >= 0 && start + nFft <= len) {
                for (k in 0 until nFft) {
                    frame[2 * k] = window[k] * x[start + k]
                    frame[2 * k + 1] = 0.0
                }
            } else {
                for (k in 0 until nFft) {
                    frame[2 * k] = window[k] * x[reflect(start + k, len)]
                    frame[2 * k + 1] = 0.0
                }
            }
            fft.forward(frame)
            for (f in 0 until dimF) {
                val idx = f * dimT + t
                staging[reBase + idx] = frame[2 * f].toFloat()
                staging[imBase + idx] = frame[2 * f + 1].toFloat()
            }
        }
    }

    /**
     * Inverse of [forward]: bins `>= dimF` are treated as 0 and the imaginary parts of the DC and
     * Nyquist bins are ignored (irfft semantics). Writes `outL.size` samples per channel.
     */
    fun inverse(spec: FloatBuffer, outL: FloatArray, outR: FloatArray) = inverse(spec, 0, outL, outR)

    /** As [inverse], reading the `[4, dimF, frames]` block at float index [offset] of [spec] (a batch slot). */
    fun inverse(spec: FloatBuffer, offset: Int, outL: FloatArray, outR: FloatArray) {
        val len = outL.size
        require(outR.size == len) { "channel lengths differ" }
        require(len > half) { "chunk must be longer than nFft/2" }
        val dimT = frames(len)
        val blockSize = 4 * dimF * dimT
        require(offset >= 0 && spec.capacity() >= offset + blockSize) { "spectrogram buffer too small" }
        val total = (dimT - 1) * hop + nFft
        prepareEnvelope(len, dimT, total)
        ensureStaging(blockSize)

        spec.position(offset)
        spec.get(staging, 0, blockSize)
        spec.rewind()

        val scale = 1.0 / nFft
        val rightTask = CompletableFuture.runAsync {
            inverseChannel(len, dimT, total, scale, 2 * dimF * dimT, fftR, frameR, yR, outR)
        }
        inverseChannel(len, dimT, total, scale, 0, fftL, frameL, yL, outL)
        rightTask.join()
    }

    private fun inverseChannel(
        len: Int,
        dimT: Int,
        total: Int,
        scale: Double,
        chOffset: Int,
        fft: Fft,
        frame: DoubleArray,
        y: DoubleArray,
        out: FloatArray
    ) {
        val reBase = chOffset
        val imBase = chOffset + dimF * dimT
        val maxBin = minOf(dimF, half + 1)
        java.util.Arrays.fill(y, 0, total, 0.0)
        for (t in 0 until dimT) {
            java.util.Arrays.fill(frame, 0.0)
            for (f in 0 until maxBin) {
                val idx = f * dimT + t
                val re = staging[reBase + idx].toDouble()
                val im = if (f == 0 || f == half) 0.0 else staging[imBase + idx].toDouble()
                frame[2 * f] = re
                frame[2 * f + 1] = im
                if (f != 0 && f != half) {
                    frame[2 * (nFft - f)] = re
                    frame[2 * (nFft - f) + 1] = -im
                }
            }
            fft.inverse(frame)
            val base = t * hop
            for (k in 0 until nFft) {
                y[base + k] += frame[2 * k] * scale * window[k]
            }
        }
        for (i in 0 until len) {
            val e = env[i]
            out[i] = if (e > 1e-11) (y[half + i] / e).toFloat() else 0f
        }
    }

    private fun ensureStaging(size: Int) {
        if (staging.size < size) staging = FloatArray(size)
    }

    private fun prepareEnvelope(len: Int, dimT: Int, total: Int) {
        if (yL.size < total) yL = DoubleArray(total)
        if (yR.size < total) yR = DoubleArray(total)
        if (envLength == len) return
        val full = DoubleArray(total)
        for (t in 0 until dimT) {
            val base = t * hop
            for (k in 0 until nFft) {
                val w = window[k]
                full[base + k] += w * w
            }
        }
        env = DoubleArray(len) { full[half + it] }
        envLength = len
    }

    private fun reflect(i: Int, len: Int): Int {
        var idx = i
        val period = 2 * (len - 1)
        if (idx < 0) idx = -idx
        idx %= period
        return if (idx >= len) period - idx else idx
    }
}
