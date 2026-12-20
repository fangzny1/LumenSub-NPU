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

    @Volatile
    private var cachedNpuLdPath: String? = null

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

        val dspPath = "$nativeDir;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/odm/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp"

        var resolvedLdPath = nativeDir
        if (config.backend == "npu") {
            val probed = probeNpuLdLibraryPath(serverBin, nativeDir, dspPath)
            if (probed == null) {
                EngineEventBus.log(
                    "NPU HTP0 unavailable (SDK=${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}). Switch backend to CPU in Model Settings."
                )
                return false
            }
            resolvedLdPath = probed
        }

        val pb = ProcessBuilder(cmd)
        pb.directory(File(nativeDir))
        pb.redirectErrorStream(true)

        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = resolvedLdPath
        env["ADSP_LIBRARY_PATH"] = dspPath
        env["CDSP_LIBRARY_PATH"] = dspPath
        env["GGML_HEXAGON_LIBHTP_DIR"] = nativeDir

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
                            if (l.contains("HTP") || l.contains("ggml-hex") || l.contains("Ledger") ||
                                l.contains("listening") || l.contains("dlopen", ignoreCase = true) ||
                                l.contains("fastrpc", ignoreCase = true) || l.contains("cdsp", ignoreCase = true) ||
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

    private fun probeNpuLdLibraryPath(serverBin: File, nativeDir: String, dspPath: String): String? {
        cachedNpuLdPath?.let { cached ->
            if (runDeviceProbe(serverBin, nativeDir, cached, dspPath, verboseHexagon = false).contains("HTP0")) {
                return cached
            }
            cachedNpuLdPath = null
        }

        val candidates = listOf(
            "nativeDir-only" to nativeDir,
            "native+vendor" to "$nativeDir:/vendor/lib64",
            "native+system+vendor" to "$nativeDir:/system/lib64:/vendor/lib64",
            "native+vendor+odm+system" to "$nativeDir:/vendor/lib64:/odm/lib64:/system/lib64"
        )

        for ((label, ldPath) in candidates) {
            val out = runDeviceProbe(serverBin, nativeDir, ldPath, dspPath, verboseHexagon = false)
            if (out.contains("HTP0")) {
                cachedNpuLdPath = ldPath
                val htpLine = out.lineSequence().firstOrNull { it.contains("HTP0") }?.trim() ?: "HTP0"
                EngineEventBus.log("NPU probe OK [$label]: $htpLine")
                return ldPath
            }
        }

        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE
        EngineEventBus.log(
            "NPU auto-probe failed across all 4 LD_LIBRARY_PATH profiles (SoC=$soc, SDK=${android.os.Build.VERSION.SDK_INT}). Running diagnostic..."
        )
        for ((label, ldPath) in listOf(candidates.first(), candidates.last())) {
            val diag = runDeviceProbe(serverBin, nativeDir, ldPath, dspPath, verboseHexagon = true)
            val lines = diag.lineSequence()
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() && (
                        it.contains("ggml-hex", ignoreCase = true) ||
                            it.contains("dlopen", ignoreCase = true) ||
                            it.contains("failed", ignoreCase = true) ||
                            it.contains("error", ignoreCase = true) ||
                            it.contains("denied", ignoreCase = true) ||
                            it.contains("cannot", ignoreCase = true) ||
                            it.contains("HTP")
                        )
                }
                .take(4)
                .toList()
            if (lines.isEmpty()) {
                EngineEventBus.log("[diag/$label] no hexagon error output (${diag.trim().take(160)})")
            } else {
                for (line in lines) {
                    EngineEventBus.log("[diag/$label] $line")
                }
            }
        }
        return null
    }

    private fun runDeviceProbe(
        serverBin: File,
        nativeDir: String,
        ldPath: String,
        dspPath: String,
        verboseHexagon: Boolean
    ): String {
        return try {
            val pb = ProcessBuilder(listOf(serverBin.absolutePath, "--list-devices"))
            pb.directory(File(nativeDir))
            pb.redirectErrorStream(true)
            val env = pb.environment()
            env["LD_LIBRARY_PATH"] = ldPath
            env["ADSP_LIBRARY_PATH"] = dspPath
            env["CDSP_LIBRARY_PATH"] = dspPath
            env["GGML_HEXAGON_LIBHTP_DIR"] = nativeDir
            if (verboseHexagon) {
                env["GGML_BACKEND_PATH"] = File(nativeDir, "libggml-hexagon.so").absolutePath
                env["GGML_HEXAGON_VERBOSE"] = "1"
            }
            val p = pb.start()
            val sb = StringBuilder()
            val readerThread = Thread({
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            sb.append(line).append('\n')
                        }
                    }
                } catch (_: Exception) {
                }
            }, "npu-probe-reader")
            readerThread.start()
            if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly()
            }
            readerThread.join(1000)
            sb.toString()
        } catch (e: Exception) {
            "probe exception: ${e.message}"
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
