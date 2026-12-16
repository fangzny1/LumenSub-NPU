package com.lumensub.npu_live_subtitle

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SubtitleForegroundService : Service() {

    companion object {
        private const val TAG = "LumenSub"
        const val CHANNEL_ID = "lumensub_npu_channel"
        const val NOTIF_ID = 202612
        const val ACTION_START = "com.lumensub.ACTION_START"
        const val ACTION_STOP = "com.lumensub.ACTION_STOP"
        const val ACTION_REFRESH_GLOSSARY = "com.lumensub.ACTION_REFRESH_GLOSSARY"
        const val ACTION_TEST_TRANSLATE = "com.lumensub.ACTION_TEST_TRANSLATE"

        @Volatile
        var pendingConfig: EngineConfig = EngineConfig()

        @Volatile
        var pendingProjectionResultCode: Int = 0

        @Volatile
        var pendingProjectionData: Intent? = null

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var instance: SubtitleForegroundService? = null
            private set
    }

    private data class AsrJob(val samples: FloatArray, val isInterim: Boolean)
    private data class TranslateJob(val text: String, val isInterim: Boolean)

    private val running = AtomicBoolean(false)
    private lateinit var llamaManager: LlamaProcessManager
    private lateinit var translator: LocalTranslator
    private lateinit var glossaryManager: GlossaryManager
    private lateinit var overlayManager: SubtitleOverlayManager

    private var mediaProjection: MediaProjection? = null
    private var projectionCallbackRegistered: Boolean = false
    private var persistentVd: android.hardware.display.VirtualDisplay? = null
    private var persistentReader: android.media.ImageReader? = null
    private var persistentVdW: Int = 0
    private var persistentVdH: Int = 0
    private var audioRecord: AudioRecord? = null
    private var vad: Vad? = null
    private var recognizer: OfflineRecognizer? = null

    private val asrQueue = LinkedBlockingQueue<AsrJob>(4)
    private val translateQueue = LinkedBlockingQueue<TranslateJob>(2)
    private val sessionHistory = ArrayList<OverlaySubtitleEntry>()
    private val llmBusy = AtomicBoolean(false)

    private var activeConfig = EngineConfig()
    private var audioThread: Thread? = null
    private var asrThread: Thread? = null
    private var translateThread: Thread? = null
    @Volatile
    private var lastAsrMs: Long = 0L
    @Volatile
    private var lastInterimSource: String = ""
    @Volatile
    private var lastInterimTranslated: String = ""

    override fun onCreate() {
        super.onCreate()
        instance = this
        llamaManager = LlamaProcessManager(this)
        translator = LocalTranslator()
        glossaryManager = GlossaryManager(this, translator)
        overlayManager = SubtitleOverlayManager(
            context = this,
            onRequestGlossaries = { glossaryManager.db.listAll() },
            onGlossarySelected = { chosen ->
                val id = chosen?.id.orEmpty()
                glossaryManager.selectById(id)
                activeConfig = activeConfig.copy(activeGlossaryId = id)
                overlayManager.updateBadge(buildBadge(0L))
                EngineEventBus.emit("ui_sync", mapOf("activeGlossaryId" to id))
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    val label = chosen?.name ?: "None"
                    android.widget.Toast.makeText(this, "Glossary: $label", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            onModeCycled = { newMode ->
                activeConfig = activeConfig.copy(displayMode = newMode)
                EngineEventBus.emit("ui_sync", mapOf("displayMode" to newMode))
            },
            onHistoryToggled = { enabled ->
                activeConfig = activeConfig.copy(showHistory = enabled)
                EngineEventBus.emit("ui_sync", mapOf("showHistory" to enabled))
            },
            onScreenshotClicked = { captureSubtitleScreenshot() },
            onExportClicked = { exportSubtitles() },
            onStopClicked = { stopEverything() }
        )
        createNotificationChannel()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayManager.onScreenConfigChanged()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
            ACTION_TEST_TRANSLATE -> {
                val sample = intent.getStringExtra("text")
                    ?: "刻々帝の力を使えば、時間を操ることができるわ。"
                enqueueTranslate(sample)
                return START_STICKY
            }
            ACTION_START, null -> {
                activeConfig = pendingConfig
                startInForeground(activeConfig.audioSource == "playback" && pendingProjectionData != null)
                startPipeline()
                return START_STICKY
            }
        }
        return START_STICKY
    }

    private fun startInForeground(withMediaProjection: Boolean) {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("LumenSub NPU")
            .setContentText("${activeConfig.backend.uppercase()} · ${activeConfig.contextSize} ctx · Running")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (withMediaProjection) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notif, types)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startPipeline() {
        if (!running.compareAndSet(false, true)) {
            logInfo("Service already running")
            return
        }
        isServiceRunning = true
        lastAsrMs = 0L
        translator.resetHistory()
        glossaryManager.selectById(activeConfig.activeGlossaryId)
        asrQueue.clear()
        translateQueue.clear()

        overlayManager.show(
            buildBadge(0L),
            activeConfig.displayMode,
            activeConfig.showHistory,
            activeConfig.activeGlossaryId,
            glossaryManager.currentName,
            activeConfig.bgOpacity,
            activeConfig.textOpacity,
            activeConfig.controlsOpacity
        )
        EngineEventBus.state(running = true, llmReady = false, asrReady = false, statusText = "Starting NPU LLM...")

        Thread({
            val llmOk = if (activeConfig.modelType == "cloud") {
                logInfo("Using Cloud LLM (${activeConfig.cloudModel}), skipping local llama-server")
                true
            } else {
                llamaManager.start(activeConfig)
            }
            if (!llmOk || !running.get()) {
                EngineEventBus.state(false, false, false, "LLM failed to start")
                stopEverything()
                return@Thread
            }
            EngineEventBus.state(true, true, false, "Loading SenseVoice + VAD...")

            val asrOk = initAsr(activeConfig)
            val modeTag = if (activeConfig.modelType == "cloud") {
                "Cloud (${activeConfig.cloudModel.take(18)})"
            } else {
                "${activeConfig.backend.uppercase()} ${activeConfig.contextSize}"
            }
            EngineEventBus.state(
                true,
                true,
                asrOk,
                if (asrOk) "Live ($modeTag)" else "LLM Ready (ASR missing)"
            )

            startTranslateWorker()
            if (asrOk) {
                startAsrWorker()
                startAudioLoop()
            } else {
                overlayManager.updateSubtitle(
                    "ASR model not found in ${activeConfig.asrDirPath}",
                    "NPU LLM is READY! You can test translation from the app."
                )
            }
        }, "pipeline-bootstrap").start()
    }

    private fun initAsr(config: EngineConfig): Boolean {
        return try {
            val dir = File(config.asrDirPath)
            val extModel = File(dir, "model.int8.onnx")
            val extTokens = File(dir, "tokens.txt")
            val extVad = File(dir, "silero_vad.onnx")
            val useExternal = config.asrDirPath.isNotBlank() &&
                extModel.exists() && extTokens.exists() && extVad.exists()

            val assetMgr = if (useExternal) null else this.assets
            val vadPath = if (useExternal) extVad.absolutePath else "asr/silero_vad.onnx"
            val modelPath = if (useExternal) extModel.absolutePath else "asr/model.int8.onnx"
            val tokensPath = if (useExternal) extTokens.absolutePath else "asr/tokens.txt"

            // Configurable low-latency VAD
            val vadCfg = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = vadPath,
                    threshold = config.vadThreshold,
                    minSilenceDuration = config.vadMinSilenceSec,
                    minSpeechDuration = 0.16f,
                    windowSize = 512,
                    maxSpeechDuration = config.vadMaxSpeechSec
                ),
                sampleRate = 16000,
                numThreads = 2,
                provider = "cpu",
                debug = false
            )
            vad = Vad(assetManager = assetMgr, config = vadCfg)

            val lang = if (config.sourceLang == "auto") "" else config.sourceLang
            val svCfg = OfflineSenseVoiceModelConfig(
                model = modelPath,
                language = lang,
                useInverseTextNormalization = true
            )
            val modelCfg = OfflineModelConfig(
                senseVoice = svCfg,
                tokens = tokensPath,
                numThreads = 4,
                debug = false,
                provider = "cpu"
            )
            val recCfg = OfflineRecognizerConfig(modelConfig = modelCfg)
            recognizer = OfflineRecognizer(assetManager = assetMgr, config = recCfg)
            logInfo(
                if (useExternal) "SenseVoice + VAD loaded from external: ${dir.absolutePath}"
                else "SenseVoice + VAD loaded from built-in APK assets"
            )
            true
        } catch (e: Exception) {
            logInfo("ASR init failed: ${e.message}")
            false
        }
    }

    /** Stage 1: Dedicated non-blocking Audio Capture + Silero VAD + 0.85s live interim buffer */
    private fun startAudioLoop() {
        audioThread = Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {
            }
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            val recorder = createAudioRecord(sampleRate, minBuf * 2)
            if (recorder == null) {
                logInfo("Failed to create AudioRecord")
                return@Thread
            }
            audioRecord = recorder

            val windowSize = 512
            val pcmBuf = ShortArray(windowSize)
            val floatBuf = FloatArray(windowSize)

            // Rolling speech buffer for ~1.0s interim live caption preview while user is still speaking
            val interimCap = sampleRate * 4
            val interimBuf = FloatArray(interimCap)
            var interimLen = 0
            var lastInterimMs = 0L

            try {
                recorder.startRecording()
                logInfo("Audio capture started (${activeConfig.audioSource})")
                while (running.get()) {
                    val read = recorder.read(pcmBuf, 0, windowSize)
                    if (read <= 0) continue
                    for (i in 0 until read) {
                        floatBuf[i] = pcmBuf[i] / 32768.0f
                    }
                    val chunk = if (read == windowSize) floatBuf else floatBuf.copyOf(read)
                    val v = vad ?: break
                    v.acceptWaveform(chunk)

                    if (v.isSpeechDetected()) {
                        val copyLen = read.coerceAtMost(interimCap - interimLen)
                        if (copyLen > 0) {
                            System.arraycopy(chunk, 0, interimBuf, interimLen, copyLen)
                            interimLen += copyLen
                        }
                        val now = System.currentTimeMillis()
                        val intervalMs = activeConfig.interimIntervalMs.toLong()
                        val minSamples = (sampleRate * (intervalMs / 1000.0)).toInt().coerceAtLeast(6400)
                        if (activeConfig.speculativeInterim && interimLen >= minSamples &&
                            now - lastInterimMs >= intervalMs && asrQueue.isEmpty()
                        ) {
                            lastInterimMs = now
                            asrQueue.offer(AsrJob(interimBuf.copyOf(interimLen), isInterim = true))
                        }
                    } else {
                        interimLen = 0
                    }

                    while (!v.empty()) {
                        val seg = v.front()
                        v.pop()
                        interimLen = 0
                        val samples = seg.samples
                        if (samples.size < 2800) continue
                        // Drop stale interim jobs so final segment runs immediately
                        asrQueue.removeIf { it.isInterim }
                        if (asrQueue.remainingCapacity() == 0) {
                            asrQueue.poll()
                        }
                        asrQueue.offer(AsrJob(samples, isInterim = false))
                    }
                }
            } catch (e: Exception) {
                logInfo("Audio loop error: ${e.message}")
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {
                }
                audioRecord = null
            }
        }, "stage1-audio-vad").also { it.start() }
    }

    /** Stage 2: Dedicated SenseVoice ASR worker */
    private fun startAsrWorker() {
        asrThread = Thread({
            while (running.get()) {
                val job = try {
                    asrQueue.poll(250, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                val t0 = System.currentTimeMillis()
                val text = decodeSpeech(job.samples)
                val asrMs = System.currentTimeMillis() - t0
                if (!passesMinLength(text, activeConfig.minChars)) continue

                lastAsrMs = asrMs
                if (job.isInterim) {
                    // Instantly show partial ASR text AND speculatively translate if NPU is idle!
                    overlayManager.updateSubtitle("⋯ $text", "")
                    EngineEventBus.subtitle("⋯ $text", "", false, 0L, 0.0)
                    if (activeConfig.speculativeInterim && passesMinLength(text, (activeConfig.minChars + 2).coerceAtLeast(4)) &&
                        !llmBusy.get() && translateQueue.isEmpty()
                    ) {
                        translateQueue.offer(TranslateJob(text, isInterim = true))
                    }
                } else {
                    logInfo("ASR (${asrMs}ms, ${job.samples.size / 16}ms audio): $text")
                    enqueueTranslate(text)
                }
            }
        }, "stage2-asr-sensevoice").also { it.start() }
    }

    private fun enqueueTranslate(text: String) {
        // Drop any pending interim job so final sentence runs immediately
        translateQueue.removeIf { it.isInterim }
        while (translateQueue.remainingCapacity() == 0) {
            translateQueue.poll()
        }
        translateQueue.offer(TranslateJob(text, isInterim = false))
    }

    private fun normalizeForDedup(s: String): String =
        s.replace(Regex("[\\s\\p{Punct}。、，！？…「」『』]"), "").lowercase()

    /** Effective length filter: CJK/Kana/Hangul = 1.0, Latin/digits = 0.5, punctuation/spaces ignored */
    private fun passesMinLength(s: String, minChars: Int): Boolean {
        val stripped = normalizeForDedup(s)
        if (stripped.isEmpty()) return false
        var score = 0.0
        for (ch in stripped) {
            score += if (ch.code <= 0x024F) 0.5 else 1.0
        }
        return score >= minChars.toDouble()
    }

    /** Stage 3: Dedicated NPU streaming translation worker (with speculative interim reuse) */
    private fun startTranslateWorker() {
        translateThread = Thread({
            while (running.get()) {
                val job = try {
                    translateQueue.poll(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                val line = job.text

                // 0ms cache hit if final text matches what we already speculatively translated!
                if (!job.isInterim && lastInterimTranslated.isNotBlank() &&
                    normalizeForDedup(line) == normalizeForDedup(lastInterimSource)
                ) {
                    val reused = lastInterimTranslated
                    val entry = OverlaySubtitleEntry(System.currentTimeMillis(), line, reused)
                    synchronized(sessionHistory) { sessionHistory.add(entry) }
                    overlayManager.appendHistory(entry)
                    overlayManager.updateSubtitle(line, reused)
                    overlayManager.updateBadge(buildBadge(1L))
                    EngineEventBus.subtitle(line, reused, true, 1L, 0.0)
                    lastInterimSource = ""
                    lastInterimTranslated = ""
                    continue
                }

                if (!job.isInterim) {
                    overlayManager.updateSubtitle(line, "")
                }

                llmBusy.set(true)
                val (translated, latencyMs, tps) = try {
                    translator.translateStreaming(
                        sourceText = line,
                        glossary = glossaryManager.currentGlossary,
                        config = activeConfig
                    ) { partial ->
                        val prefix = if (job.isInterim) "⋯ " else ""
                        overlayManager.updateSubtitle("$prefix$line", partial)
                        EngineEventBus.subtitle("$prefix$line", partial, false, 0L, 0.0)
                    }
                } finally {
                    llmBusy.set(false)
                }

                if (translated.isNotBlank()) {
                    if (job.isInterim) {
                        lastInterimSource = line
                        lastInterimTranslated = translated
                        overlayManager.updateSubtitle("⋯ $line", translated)
                        overlayManager.updateBadge(buildBadge(latencyMs))
                        EngineEventBus.subtitle("⋯ $line", translated, false, latencyMs, tps)
                    } else {
                        lastInterimSource = ""
                        lastInterimTranslated = ""
                        val entry = OverlaySubtitleEntry(System.currentTimeMillis(), line, translated)
                        synchronized(sessionHistory) {
                            sessionHistory.add(entry)
                        }
                        overlayManager.appendHistory(entry)
                        logInfo("LLM (${latencyMs}ms, ${"%.1f".format(tps)} tok/s): $translated")
                        overlayManager.updateSubtitle(line, translated)
                        overlayManager.updateBadge(buildBadge(latencyMs))
                        EngineEventBus.subtitle(line, translated, true, latencyMs, tps)
                    }
                }
            }
        }, "stage3-npu-translate").also { it.start() }
    }

    private fun createAudioRecord(sampleRate: Int, bufferSize: Int): AudioRecord? {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        if (activeConfig.audioSource == "playback" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val data = pendingProjectionData
            if (data != null) {
                try {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val proj = mpm.getMediaProjection(pendingProjectionResultCode, data)
                        ?: throw IllegalStateException("MediaProjection returned null")
                    mediaProjection = proj
                    projectionCallbackRegistered = false
                    try {
                        proj.registerCallback(
                            object : MediaProjection.Callback() {},
                            android.os.Handler(android.os.Looper.getMainLooper())
                        )
                        projectionCallbackRegistered = true
                    } catch (_: Exception) {
                    }
                    val captureCfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                    val rec = AudioRecord.Builder()
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(bufferSize)
                        .setAudioPlaybackCaptureConfig(captureCfg)
                        .build()
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        logInfo("Using Android AudioPlaybackCapture (internal system audio)")
                        return rec
                    }
                    rec.release()
                } catch (e: Exception) {
                    logInfo("Internal audio capture failed (${e.message}), falling back to MIC")
                }
            } else {
                logInfo("No MediaProjection token, falling back to MIC")
            }
        }

        return try {
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) rec else {
                rec.release()
                null
            }
        } catch (e: Exception) {
            logInfo("MIC AudioRecord failed: ${e.message}")
            null
        }
    }

    private fun decodeSpeech(samples: FloatArray): String {
        val rec = recognizer ?: return ""
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, 16000)
            rec.decode(stream)
            val raw = rec.getResult(stream).text.trim()
            raw.replace(Regex("<\\|[^|]+\\|>"), "").trim()
        } catch (_: Exception) {
            ""
        } finally {
            stream.release()
        }
    }

    fun updateRuntimeConfig(newCfg: EngineConfig) {
        activeConfig = newCfg
        glossaryManager.selectById(newCfg.activeGlossaryId)
        overlayManager.setOptions(
            newCfg.displayMode,
            newCfg.showHistory,
            newCfg.activeGlossaryId,
            glossaryManager.currentName,
            newCfg.bgOpacity,
            newCfg.textOpacity,
            newCfg.controlsOpacity
        )
        overlayManager.updateBadge(buildBadge(0L))
    }

    fun clearHistory() {
        synchronized(sessionHistory) {
            sessionHistory.clear()
        }
        overlayManager.clearHistory()
    }

    private fun captureSubtitleScreenshot() {
        val proj = mediaProjection
        if (proj == null) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(
                    this,
                    "Screenshot requires System Internal Audio (MediaProjection) mode",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            return
        }

        val (origText, transText, mode) = overlayManager.getCurrentSubtitleSnapshot()

        Thread({
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            try {
                // Hide overlay briefly so captured frame has zero black-box artifact
                overlayManager.setTemporarilyHidden(true)
                Thread.sleep(110)

                val dm = resources.displayMetrics
                val w = dm.widthPixels
                val h = dm.heightPixels
                val dpi = dm.densityDpi

                // Reuse a single persistent VirtualDisplay to avoid Android 15 killing MediaProjection on vd.release()!
                synchronized(this) {
                    if (persistentVd == null) {
                        if (!projectionCallbackRegistered) {
                            try {
                                proj.registerCallback(object : MediaProjection.Callback() {}, mainHandler)
                                projectionCallbackRegistered = true
                            } catch (_: Exception) {
                            }
                        }
                        val reader = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)
                        persistentReader = reader
                        persistentVd = proj.createVirtualDisplay(
                            "LumenSubShot",
                            w, h, dpi,
                            android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            reader.surface,
                            null,
                            null
                        )
                        persistentVdW = w
                        persistentVdH = h
                    } else if (persistentVdW != w || persistentVdH != h) {
                        val oldReader = persistentReader
                        val newReader = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)
                        persistentVd?.resize(w, h, dpi)
                        persistentVd?.surface = newReader.surface
                        persistentReader = newReader
                        persistentVdW = w
                        persistentVdH = h
                        try { oldReader?.close() } catch (_: Exception) {}
                    }
                }

                val reader = persistentReader
                // Drain stale frame then wait for a fresh clean frame without the overlay
                try { reader?.acquireLatestImage()?.close() } catch (_: Exception) {}
                Thread.sleep(60)

                var img: android.media.Image? = null
                val deadline = System.currentTimeMillis() + 1500L
                while (img == null && System.currentTimeMillis() < deadline) {
                    img = reader?.acquireLatestImage()
                    if (img == null) Thread.sleep(30)
                }

                overlayManager.setTemporarilyHidden(false)

                if (img == null) {
                    mainHandler.post {
                        android.widget.Toast.makeText(this, "Capture timed out", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@Thread
                }

                val plane = img.planes[0]
                val buf = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * w
                val rawBmp = android.graphics.Bitmap.createBitmap(
                    w + rowPadding / pixelStride,
                    h,
                    android.graphics.Bitmap.Config.ARGB_8888
                )
                rawBmp.copyPixelsFromBuffer(buf)
                img.close()

                val finalBmp = android.graphics.Bitmap.createBitmap(rawBmp, 0, 0, w, h)
                if (finalBmp != rawBmp) rawBmp.recycle()

                drawSubtitleBannerOnBitmap(finalBmp, origText, transText, mode)

                val outDir = File("/sdcard/Pictures/LumenSub")
                if (!outDir.exists()) outDir.mkdirs()
                val sdf = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                val outFile = File(outDir, "LumenSub_${sdf.format(java.util.Date())}.png")
                java.io.FileOutputStream(outFile).use { fos ->
                    finalBmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 95, fos)
                }
                finalBmp.recycle()

                android.media.MediaScannerConnection.scanFile(
                    this,
                    arrayOf(outFile.absolutePath),
                    arrayOf("image/png"),
                    null
                )
                logInfo("Screenshot saved: ${outFile.absolutePath}")
                mainHandler.post {
                    android.widget.Toast.makeText(this, "Saved: ${outFile.name}", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                logInfo("Screenshot error: ${e.message}")
                mainHandler.post {
                    android.widget.Toast.makeText(this, "Screenshot failed: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            } finally {
                overlayManager.setTemporarilyHidden(false)
            }
        }, "subtitle-screenshot").start()
    }

    private fun drawSubtitleBannerOnBitmap(
        bmp: android.graphics.Bitmap,
        origText: String,
        transText: String,
        mode: String
    ) {
        val showOrig = mode != "translated" && origText.isNotBlank()
        val showTrans = mode != "original" && transText.isNotBlank()
        if (!showOrig && !showTrans) return

        val canvas = android.graphics.Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val scale = (minOf(w, h) / 1080f).coerceIn(0.75f, 1.5f)
        val padH = 36f * scale
        val padV = 22f * scale
        val maxTextW = (w * 0.86f - padH * 2).toInt().coerceAtLeast(200)

        val origPaint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.parseColor("#CBD5E1")
            textSize = 32f * scale
        }
        val transPaint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 44f * scale
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setShadowLayer(6f * scale, 0f, 2f * scale, android.graphics.Color.BLACK)
        }

        val origLayout = if (showOrig) {
            android.text.StaticLayout.Builder.obtain(origText, 0, origText.length, origPaint, maxTextW)
                .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                .build()
        } else null

        val transLayout = if (showTrans) {
            android.text.StaticLayout.Builder.obtain(transText, 0, transText.length, transPaint, maxTextW)
                .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                .build()
        } else null

        val gap = if (origLayout != null && transLayout != null) 12f * scale else 0f
        val contentH = (origLayout?.height ?: 0) + (transLayout?.height ?: 0) + gap
        val boxW = w * 0.88f
        val boxH = contentH + padV * 2
        val left = (w - boxW) / 2f
        val bottom = h - 48f * scale
        val top = (bottom - boxH).coerceAtLeast(20f)

        val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(205, 14, 17, 23)
        }
        val rect = android.graphics.RectF(left, top, left + boxW, bottom)
        canvas.drawRoundRect(rect, 22f * scale, 22f * scale, bgPaint)

        var y = top + padV
        val textLeft = (w - maxTextW) / 2f
        if (origLayout != null) {
            canvas.save()
            canvas.translate(textLeft, y)
            origLayout.draw(canvas)
            canvas.restore()
            y += origLayout.height + gap
        }
        if (transLayout != null) {
            canvas.save()
            canvas.translate(textLeft, y)
            transLayout.draw(canvas)
            canvas.restore()
        }
    }

    fun exportSubtitles(): String {
        val snapshot = synchronized(sessionHistory) { sessionHistory.toList() }
        if (snapshot.isEmpty()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(this, "No subtitles to export yet", android.widget.Toast.LENGTH_SHORT).show()
            }
            return ""
        }
        return try {
            val sdfFile = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            val sdfTime = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            val outDir = File("/sdcard/Download")
            if (!outDir.exists()) outDir.mkdirs()
            val outFile = File(outDir, "LumenSub_${sdfFile.format(java.util.Date())}.txt")
            val sb = StringBuilder()
            for (item in snapshot) {
                val ts = sdfTime.format(java.util.Date(item.timestampMs))
                sb.append("[$ts]\n")
                if (item.original.isNotBlank()) sb.append("SRC: ").append(item.original).append('\n')
                if (item.translated.isNotBlank()) sb.append("TR : ").append(item.translated).append('\n')
                sb.append('\n')
            }
            outFile.writeText(sb.toString(), Charsets.UTF_8)
            val path = outFile.absolutePath
            logInfo("Exported ${snapshot.size} lines to $path")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(this, "Exported: $path", android.widget.Toast.LENGTH_LONG).show()
            }
            path
        } catch (e: Exception) {
            logInfo("Export failed: ${e.message}")
            ""
        }
    }

    private fun buildBadge(llmMs: Long): String {
        val mode = if (activeConfig.modelType == "cloud") {
            "CLOUD"
        } else {
            buildString {
                append(activeConfig.backend.uppercase())
                append(" ")
                append(activeConfig.contextSize / 1024)
                append("K")
                if (activeConfig.shouldEnableLedger) append("+L")
            }
        }
        val timing = buildString {
            if (lastAsrMs > 0) append(" · ASR ${lastAsrMs}ms")
            if (llmMs > 0) append(" · LLM ${llmMs}ms")
        }
        return "$mode$timing"
    }

    private fun logInfo(msg: String) {
        Log.i(TAG, msg)
        EngineEventBus.log(msg)
    }

    private fun stopEverything() {
        running.set(false)
        isServiceRunning = false
        overlayManager.hide()

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { persistentVd?.release() } catch (_: Exception) {}
        persistentVd = null
        try { persistentReader?.close() } catch (_: Exception) {}
        persistentReader = null
        persistentVdW = 0
        persistentVdH = 0

        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null

        try { vad?.release() } catch (_: Exception) {}
        vad = null

        try { recognizer?.release() } catch (_: Exception) {}
        recognizer = null

        llamaManager.stop()
        EngineEventBus.state(running = false, llmReady = false, asrReady = false, statusText = "Stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopEverything()
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LumenSub NPU Live Subtitle",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }
}
