package com.codex.aimix

import org.jtransforms.fft.DoubleFFT_1D
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Beat This! frontend: 22.05 kHz mono, 1024 point periodic Hann, 441 hop, 128 Slaney mel bins. */
class MelSpectrogram private constructor(
    private val filters: FloatArray,
    private val window: FloatArray
) {
    fun transform(samples: FloatArray): Array<FloatArray> {
        require(samples.isNotEmpty()) { "Audio is empty" }
        val frames = samples.size / HOP + 1
        val mel = Array(frames) { FloatArray(MELS) }
        val fft = DoubleFFT_1D(FFT_SIZE.toLong())
        val complex = DoubleArray(FFT_SIZE * 2)
        val magnitudes = DoubleArray(FFT_SIZE / 2 + 1)

        for (frame in 0 until frames) {
            val center = frame * HOP
            for (i in 0 until FFT_SIZE) {
                val sampleIndex = reflect(center + i - FFT_SIZE / 2, samples.size)
                complex[2 * i] = samples[sampleIndex].toDouble() * window[i]
                complex[2 * i + 1] = 0.0
            }
            fft.complexForward(complex)
            for (bin in magnitudes.indices) {
                val re = complex[2 * bin]
                val im = complex[2 * bin + 1]
                magnitudes[bin] = kotlin.math.hypot(re, im) / FRAME_NORM
            }
            val row = mel[frame]
            for (bin in magnitudes.indices) {
                val magnitude = magnitudes[bin]
                val filterOffset = bin * MELS
                for (m in 0 until MELS) row[m] += (magnitude * filters[filterOffset + m]).toFloat()
            }
            for (m in 0 until MELS) row[m] = kotlin.math.ln1p(1000.0 * row[m]).toFloat()
        }
        return mel
    }

    private fun reflect(index: Int, size: Int): Int {
        if (size < 2) return 0
        val period = 2 * size - 2
        val folded = ((index % period) + period) % period
        return if (folded < size) folded else period - folded
    }

    companion object {
        private const val FFT_SIZE = 1024
        private const val HOP = 441
        private const val MELS = 128
        private const val FRAME_NORM = 32.0

        fun fromResources(loader: ClassLoader = MelSpectrogram::class.java.classLoader): MelSpectrogram {
            val filters = readFloats(loader, "/models/mel_filterbank.f32", 513 * MELS)
            val window = readFloats(loader, "/models/hann_window.f32", FFT_SIZE)
            return MelSpectrogram(filters, window)
        }

        private fun readFloats(loader: ClassLoader, resource: String, count: Int): FloatArray {
            val bytes = loader.getResourceAsStream(resource.removePrefix("/"))?.use { it.readBytes() }
                ?: error("Missing model frontend resource $resource")
            require(bytes.size == count * 4) { "Invalid frontend resource size for $resource" }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(count).also(buffer::get)
        }
    }
}
