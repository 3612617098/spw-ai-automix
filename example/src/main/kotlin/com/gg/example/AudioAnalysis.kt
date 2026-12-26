package com.codex.aimix

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.math.abs

data class AnalysisReport(
    val cacheHit: Boolean,
    val sampleRate: Int,
    val durationSeconds: Double,
    val device: String,
    val beats: List<FloatArray>,
    val downbeats: List<FloatArray>,
    val agreement: Double
)

class AudioAnalysis(private val models: BeatModels) {
    private val frontend = MelSpectrogram.fromResources()
    private val cacheRoot: Path = Path.of(
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
        "Codex", "SpwAiAutomix", "edges-v2"
    ).also(Files::createDirectories)

    fun analyze(pathText: String, cache: Boolean = true,tail:Boolean=true): AnalysisReport {
        val path = Path.of(pathText)
        val attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
        val cacheFile = cacheRoot.resolve(cacheKey(path, attrs.size(), attrs.lastModifiedTime().toMillis()) + (if(tail) "-tail.bin" else "-head.bin"))
        if (cache) readCache(cacheFile)?.let { return it.copy(cacheHit = true, device = models.executionProvider) }

        val decoded = BassRuntime.decode(path.toAbsolutePath().toString(),36,tail)
        require(decoded.sampleRate > 0 && decoded.channels > 0)
        val mono = resampleMono(decoded.pcm, decoded.channels, decoded.sampleRate, 22050)
        val mel = frontend.transform(mono)
        Diagnostics.note("edge tail="+tail+" frames="+mel.size+" offset="+decoded.offset)
        val raw = models.predict(mel)
        val beats = raw.map { postprocess(it.beats).apply { for(i in indices)this[i]+=decoded.offset.toFloat() } }
        val downbeats = raw.map { postprocess(it.downbeats).apply { for(i in indices)this[i]+=decoded.offset.toFloat() } }
        val report = AnalysisReport(
            cacheHit = false,
            sampleRate = decoded.sampleRate,
            durationSeconds = decoded.duration,
            device = models.executionProvider,
            beats = beats,
            downbeats = downbeats,
            agreement = averageAgreement(downbeats)
        )
        writeCache(cacheFile, report)
        return report
    }

    private fun resampleMono(interleaved: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray {
        val sourceFrames = interleaved.size / channels
        require(sourceFrames > 0) { "Decoded audio is empty" }
        val mono = FloatArray(sourceFrames) { frame ->
            var sum = 0.0
            for (channel in 0 until channels) sum += interleaved[frame * channels + channel]
            (sum / channels).toFloat()
        }
        if (sourceRate == targetRate) return mono
        val outputFrames = (sourceFrames.toLong() * targetRate / sourceRate).toInt().coerceAtLeast(1)
        return FloatArray(outputFrames) { frame ->
            val position = frame.toDouble() * sourceRate / targetRate
            val left = position.toInt().coerceIn(0, sourceFrames - 1)
            val right = (left + 1).coerceAtMost(sourceFrames - 1)
            val fraction = position - left
            (mono[left] * (1 - fraction) + mono[right] * fraction).toFloat()
        }
    }

    private fun postprocess(logits: FloatArray): FloatArray {
        val candidates = mutableListOf<Int>()
        for (i in logits.indices) {
            if (logits[i] <= 0f) continue
            var maximum = Float.NEGATIVE_INFINITY
            val from = (i - 3).coerceAtLeast(0)
            val until = (i + 3).coerceAtMost(logits.lastIndex)
            for (j in from..until) maximum = maxOf(maximum, logits[j])
            if (logits[i] == maximum) candidates += i
        }
        if (candidates.isEmpty()) return FloatArray(0)
        val grouped = mutableListOf<Float>()
        var current = candidates.first().toFloat()
        var count = 1
        for (next in candidates.drop(1)) {
            if (next - current <= 1.0) {
                current += (next - current) / (count + 1)
                count++
            } else {
                grouped += current
                current = next.toFloat()
                count = 1
            }
        }
        grouped += current
        return grouped.map { it / (22050f / 441f) }.toFloatArray()
    }

    private fun averageAgreement(series: List<FloatArray>): Double {
        fun overlap(a: FloatArray, b: FloatArray): Double {
            if (a.isEmpty() || b.isEmpty()) return if (a.isEmpty() && b.isEmpty()) 1.0 else 0.0
            val hits = a.count { first -> b.any { second -> abs(first - second) <= 0.07f } }
            return hits.toDouble() / maxOf(a.size, b.size)
        }
        val scores = mutableListOf<Double>()
        for (i in series.indices) for (j in i + 1 until series.size) scores += overlap(series[i], series[j])
        return scores.average().takeIf { it.isFinite() } ?: 0.0
    }

    private fun cacheKey(path: Path, size: Long, modified: Long): String {
        val bytes = "${path.toAbsolutePath().normalize()}|$size|$modified|beatthis-final-onnx-36s-v2".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun readCache(file: Path): AnalysisReport? = runCatching {
        DataInputStream(Files.newInputStream(file)).use { input ->
            require(input.readInt() == CACHE_MAGIC)
            val rate = input.readInt()
            val duration = input.readDouble()
            val agreement = input.readDouble()
            val beat = List(3) { input.readTimes() }
            val downbeat = List(3) { input.readTimes() }
            AnalysisReport(true, rate, duration, models.executionProvider, beat, downbeat, agreement)
        }
    }.getOrNull()

    private fun writeCache(file: Path, report: AnalysisReport) {
        runCatching {
            val temp = Files.createTempFile(cacheRoot, "analysis-", ".tmp")
            DataOutputStream(Files.newOutputStream(temp)).use { output ->
                output.writeInt(CACHE_MAGIC)
                output.writeInt(report.sampleRate)
                output.writeDouble(report.durationSeconds)
                output.writeDouble(report.agreement)
                report.beats.forEach { output.writeTimes(it) }
                report.downbeats.forEach { output.writeTimes(it) }
            }
            Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun DataInputStream.readTimes(): FloatArray {
        val length = readInt().coerceIn(0, 2_000_000)
        return FloatArray(length) { readFloat() }
    }

    private fun DataOutputStream.writeTimes(values: FloatArray) {
        writeInt(values.size)
        values.forEach(::writeFloat)
    }

    companion object { private const val CACHE_MAGIC = 0x53505741 }
}



