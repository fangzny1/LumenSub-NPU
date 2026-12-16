package com.lumensub.npu_live_subtitle

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class LlamaProcessManager(private val context: Context) {
    @Volatile
    private var process: Process? = null

    @Volatile
    var isReady: Boolean = false
        private set

    fun start(config: EngineConfig): Boolean {
        stop()

        val modelFile = File(config.llmModelPath)
        if (!modelFile.exists()) {
            EngineEventBus.log("LLM model not found: ${config.llmModelPath}")
            return false
        }

        val nativeDir = context.applicationInfo.nativeLibraryDir
        val serverBin = File(nativeDir, "libllama_server.so")
        if (!serverBin.exists()) {
            EngineEventBus.log("libllama_server.so missing in $nativeDir")
            return false
        }

        val cmd = mutableListOf(
            serverBin.absolutePath,
            "-m", modelFile.absolutePath,
            "-c", config.contextSize.toString(),
            "-fa", "on",
            "-np", "1",
            "--no-warmup",
            "--jinja",
            "--host", "127.0.0.1",
            "--port", config.port.toString()
        )

        if (config.backend == "npu") {
            cmd.addAll(
                listOf(
                    "-dev", "HTP0",
                    "-ngl", "99",
                    "--no-host",
                    "-b", "512",
                    "-ub", "512"
                )
            )
        } else {
            cmd.addAll(
                listOf(
                    "-dev", "none",
                    "-ngl", "0",
                    "-t", "6",
                    "-ctk", "q4_0",
                    "-ctv", "q4_0",
                    "-b", "512",
                    "-ub", "256"
                )
            )
        }

        val pb = ProcessBuilder(cmd)
        pb.directory(File(nativeDir))
        pb.redirectErrorStream(true)

        val env = pb.environment()
        // Android 16+ (SDK 36) enforces strict VNDK namespace isolation; Android 15 and below need /vendor/lib64 for libcdsprpc.so
        env["LD_LIBRARY_PATH"] = if (android.os.Build.VERSION.SDK_INT >= 36) {
            nativeDir
        } else {
            "$nativeDir:/vendor/lib64:/system/lib64"
        }
        env["ADSP_LIBRARY_PATH"] = "$nativeDir;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp"

        if (config.shouldEnableLedger) {
            env["LLAMA_LEDGER"] = "1"
            val kvPool = if (config.contextSize >= 6144) 2048 else 1024
            env["LLAMA_LEDGER_KV_SIZE"] = kvPool.toString()
            env["LLAMA_LEDGER_NEIGHBOR"] = "16"
            EngineEventBus.log(
                "Starting llama-server [${config.backend.uppercase()} + LEDGER kv=$kvPool, ctx=${config.contextSize}]..."
            )
        } else {
            env["LLAMA_LEDGER"] = "0"
            EngineEventBus.log(
                "Starting llama-server [${config.backend.uppercase()}, ctx=${config.contextSize}]..."
            )
        }

        return try {
            val proc = pb.start()
            process = proc

            Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val l = line ?: continue
                            if (l.contains("HTP") || l.contains("Ledger") || l.contains("listening") ||
                                l.contains("error", ignoreCase = true) || l.contains("failed", ignoreCase = true)
                            ) {
                                EngineEventBus.log("[llama] $l")
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }, "llama-log-reader").start()

            val deadline = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) {
                    EngineEventBus.log("llama-server exited prematurely with code ${proc.exitValue()}")
                    return false
                }
                if (checkHealth(config.port)) {
                    isReady = true
                    EngineEventBus.log("llama-server READY on 127.0.0.1:${config.port}")
                    return true
                }
                Thread.sleep(300)
            }
            EngineEventBus.log("llama-server health check timed out")
            stop()
            false
        } catch (e: Exception) {
            EngineEventBus.log("Failed to start llama-server: ${e.message}")
            stop()
            false
        }
    }

    fun stop() {
        isReady = false
        val p = process
        process = null
        if (p != null) {
            try {
                p.destroy()
                if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun checkHealth(port: Int): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = 500
                readTimeout = 500
                requestMethod = "GET"
            }
            conn.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }
}
