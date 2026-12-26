package com.codex.aimix

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.WString
import java.io.Closeable
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path

data class BeatPredictions(val beats: FloatArray, val downbeats: FloatArray)

class BeatModels private constructor(
    private val env: OrtEnvironment,
    private val sessions: List<OrtSession>,
    private val extractedModels: List<Path>,
    val executionProvider: String,
    private val cudaLibraryDirectory: AutoCloseable?
) : Closeable {
    fun predict(mel: Array<FloatArray>): List<BeatPredictions> {
        require(mel.isNotEmpty() && mel.all { it.size == MEL_BINS })
        val flat = FloatArray(mel.size * MEL_BINS)
        var offset = 0
        mel.forEach { row -> row.copyInto(flat, offset); offset += row.size }
        val predictions = sessions.map { session ->
            val outBeat = FloatArray(mel.size)
            val outDownbeat = FloatArray(mel.size)
            for (start in chunkStarts(mel.size)) {
                val chunk = FloatArray(CHUNK * MEL_BINS)
                val sourceStart = maxOf(0, start)
                val sourceEnd = minOf(mel.size, start + CHUNK)
                val destinationStart = maxOf(0, -start)
                for (frame in sourceStart until sourceEnd) {
                    mel[frame].copyInto(chunk, (destinationStart + frame - sourceStart) * MEL_BINS)
                }
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(chunk),
                    longArrayOf(1, CHUNK.toLong(), MEL_BINS.toLong())
                ).use { tensor ->
                    session.run(mapOf("mel" to tensor)).use { result ->
                        val beat = result[0].value as Array<FloatArray>
                        val downbeat = result[1].value as Array<FloatArray>
                        val keepStart = maxOf(start + BORDER, 0)
                        val keepEnd = minOf(start + CHUNK - BORDER, mel.size)
                        for (frame in keepStart until keepEnd) {
                            val modelIndex = frame - start
                            outBeat[frame] = beat[0][modelIndex]
                            outDownbeat[frame] = downbeat[0][modelIndex]
                        }
                    }
                }
            }
            BeatPredictions(outBeat, outDownbeat)
        }
        return predictions
    }

    override fun close() {
        sessions.forEach { runCatching { it.close() } }
        extractedModels.forEach { runCatching { Files.deleteIfExists(it) } }
        runCatching { cudaLibraryDirectory?.close() }
    }

    companion object {
        private const val MEL_BINS = 128
        private const val CHUNK = 1500
        private const val BORDER = 6
        private val cudaHandles=mutableMapOf<Path,com.sun.jna.NativeLibrary>()
        private val modelNames = listOf("final0", "final1", "final2")

        private interface Kernel32 : Library {
            fun SetDllDirectoryW(directory: WString): Boolean
        }

        private fun chunkStarts(size: Int): List<Int> {
            val starts = mutableListOf<Int>()
            var start = -BORDER
            while (start < size - BORDER) {
                starts += start
                start += CHUNK - 2 * BORDER
            }
            if (size > CHUNK - 2 * BORDER && starts.isNotEmpty()) starts[starts.lastIndex] = size - (CHUNK - BORDER)
            return starts
        }

        fun open(device: String): BeatModels {
            val loader = BeatModels::class.java.classLoader
            val paths = mutableListOf<Path>()
            val sessions = mutableListOf<OrtSession>()
            try {
                val env = OrtEnvironment.getEnvironment()
                for (name in modelNames) {
                    val path = Files.createTempFile("spw-aimix-$name-", ".onnx")
                    paths.add(path)
                    loader.getResourceAsStream("models/$name.onnx")!!.use { input ->
                        Files.newOutputStream(path).use(input::copyTo)
                    }
                }
                if (device != "cpu") {
                    try {
                        val dir = Path.of(System.getenv("SPW_AI_CUDA_LIB_DIR")?.takeIf { it.isNotBlank() }
                            ?: Path.of(System.getenv("LOCALAPPDATA"), "Codex","SpwAiAutomix","cuda12").toString())
                        val names = listOf("cudart64_12","cublasLt64_12","cublas64_12","cufft64_11","cudnn64_9",
                            "cudnn_graph64_9","cudnn_ops64_9","cudnn_heuristic64_9","cudnn_engines_precompiled64_9",
                            "cudnn_engines_runtime_compiled64_9","cudnn_cnn64_9","cudnn_adv64_9")
                        for (name in names) {
                            val file = dir.resolve("$name.dll")
                            if (Files.isRegularFile(file)) cudaHandles.getOrPut(file) { com.sun.jna.NativeLibrary.getInstance(file.toAbsolutePath().toString()) }
                        }
                        for (path in paths) OrtSession.SessionOptions().use {
                            it.addCUDA(0)
                            sessions.add(env.createSession(path.toString(),it))
                        }
                        return BeatModels(env,sessions,paths,"CUDA",null)
                    } catch (e: Throwable) {
                        if (device != "auto") throw e
                        sessions.forEach { it.close() }
                        sessions.clear()
                    }
                }
                for (path in paths) OrtSession.SessionOptions().use { sessions.add(env.createSession(path.toString(),it)) }
                return BeatModels(env,sessions,paths,if(device=="cpu") "CPU" else "CPU 回退",null)
            } catch (e: Throwable) {
                sessions.forEach { runCatching { it.close() } }
                paths.forEach { runCatching { Files.deleteIfExists(it) } }
                throw e
            }
        }
    }
}

