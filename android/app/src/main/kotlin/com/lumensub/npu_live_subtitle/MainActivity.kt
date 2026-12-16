package com.lumensub.npu_live_subtitle

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.io.File

class MainActivity : FlutterActivity() {
    companion object {
        private const val METHOD_CHANNEL = "com.lumensub.npu_live_subtitle/engine"
        private const val EVENT_CHANNEL = "com.lumensub.npu_live_subtitle/events"
        private const val REQ_MEDIA_PROJECTION = 1001
        private const val REQ_PERMISSIONS = 1002
        private const val REQ_PICK_GGUF = 1003
    }

    private var pendingStartResult: MethodChannel.Result? = null
    private var pendingStartConfig: EngineConfig? = null
    private var pendingPickResult: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        EventChannel(flutterEngine.dartExecutor.binaryMessenger, EVENT_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    EngineEventBus.eventSink = events
                }

                override fun onCancel(arguments: Any?) {
                    EngineEventBus.eventSink = null
                }
            })

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, METHOD_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getPermissionsStatus" -> {
                        result.success(
                            mapOf(
                                "overlay" to Settings.canDrawOverlays(this),
                                "mic" to (ContextCompat.checkSelfPermission(
                                    this, Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED),
                                "storage" to hasAllFilesAccess(),
                                "accessibility" to WindowMonitorService.isConnected,
                                "running" to SubtitleForegroundService.isServiceRunning
                            )
                        )
                    }

                    "checkFiles" -> {
                        val args = call.arguments as? Map<*, *>
                        val llmPath = args?.get("llmModelPath") as? String ?: ""
                        val modelDir = File(llmPath).parentFile ?: File("/sdcard/Download/Nanbeige-Ledger")
                        val ggufs = modelDir.listFiles { f ->
                            f.isFile && f.name.endsWith(".gguf", ignoreCase = true) && !f.name.contains("LoRA", true) && !f.name.contains("Decode-r8", true)
                        }?.map { it.absolutePath }?.sorted() ?: emptyList()
                        result.success(
                            mapOf(
                                "llmExists" to File(llmPath).exists(),
                                "asrModelExists" to true,
                                "asrTokensExists" to true,
                                "vadExists" to true,
                                "ggufModels" to ggufs
                            )
                        )
                    }

                    "requestBasicPermissions" -> {
                        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            perms.add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        ActivityCompat.requestPermissions(this, perms.toTypedArray(), REQ_PERMISSIONS)
                        result.success(true)
                    }

                    "openOverlaySettings" -> {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                        result.success(true)
                    }

                    "openStorageSettings" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                            startActivity(intent)
                        }
                        result.success(true)
                    }

                    "openAccessibilitySettings" -> {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        result.success(true)
                    }

                    "pickGgufFile" -> {
                        pendingPickResult = result
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        startActivityForResult(intent, REQ_PICK_GGUF)
                    }

                    "openUrl" -> {
                        val url = (call.arguments as? String).orEmpty()
                        if (url.isNotBlank()) {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (_: Exception) {
                            }
                        }
                        result.success(true)
                    }

                    "checkPathsExist" -> {
                        val paths = (call.arguments as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                        val map = HashMap<String, Boolean>(paths.size)
                        for (p in paths) {
                            map[p] = p.isNotBlank() && File(p).exists()
                        }
                        result.success(map)
                    }

                    "startEngine" -> {
                        @Suppress("UNCHECKED_CAST")
                        val map = (call.arguments as? Map<String, Any?>) ?: emptyMap()
                        val cfg = EngineConfig.fromMap(map)
                        if (cfg.audioSource == "playback") {
                            pendingStartConfig = cfg
                            pendingStartResult = result
                            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
                        } else {
                            launchForegroundService(cfg, 0, null)
                            result.success(true)
                        }
                    }

                    "stopEngine" -> {
                        val intent = Intent(this, SubtitleForegroundService::class.java).apply {
                            action = SubtitleForegroundService.ACTION_STOP
                        }
                        startService(intent)
                        result.success(true)
                    }

                    "updateRuntimeConfig" -> {
                        @Suppress("UNCHECKED_CAST")
                        val map = (call.arguments as? Map<String, Any?>) ?: emptyMap()
                        SubtitleForegroundService.instance?.updateRuntimeConfig(EngineConfig.fromMap(map))
                        result.success(true)
                    }

                    "refreshGlossary" -> {
                        result.success(true)
                    }

                    "listGlossaries" -> {
                        val db = GlossaryPresetDb(this)
                        result.success(db.listAll().map { it.toMap() })
                    }

                    "saveGlossary" -> {
                        val args = call.arguments as? Map<*, *>
                        val id = args?.get("id") as? String
                        val name = (args?.get("name") as? String).orEmpty()
                        val content = (args?.get("content") as? String).orEmpty()
                        val saved = GlossaryPresetDb(this).save(id, name, content)
                        result.success(saved.toMap())
                    }

                    "deleteGlossary" -> {
                        val id = (call.arguments as? String).orEmpty()
                        GlossaryPresetDb(this).delete(id)
                        result.success(true)
                    }

                    "generateGlossary" -> {
                        val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any>()
                        val topic = (args["topic"] as? String).orEmpty()
                        val targetLang = (args["targetLang"] as? String) ?: "zh"
                        val cloudBase = (args["cloudApiBase"] as? String).orEmpty()
                        val cloudKey = (args["cloudApiKey"] as? String).orEmpty()
                        val cloudModel = (args["cloudModel"] as? String).orEmpty()
                        val exaKey = (args["exaApiKey"] as? String).orEmpty()
                        @Suppress("UNCHECKED_CAST")
                        val localCfg = EngineConfig.fromMap((args["engineConfig"] as? Map<String, Any?>) ?: emptyMap())

                        Thread {
                            val mgr = GlossaryManager(this, LocalTranslator())
                            val (preset, status) = mgr.generatePresetWithCloudOrLocal(
                                topic = topic,
                                targetLang = targetLang,
                                cloudApiBase = cloudBase,
                                cloudApiKey = cloudKey,
                                cloudModel = cloudModel,
                                exaApiKey = exaKey,
                                localConfig = localCfg
                            )
                            runOnUiThread {
                                result.success(
                                    mapOf(
                                        "ok" to (preset != null),
                                        "status" to status,
                                        "preset" to preset?.toMap()
                                    )
                                )
                            }
                        }.start()
                    }

                    "testTranslate" -> {
                        val text = (call.arguments as? String)
                            ?: "刻々帝の力を使えば、時間を操ることができるわ。"
                        val intent = Intent(this, SubtitleForegroundService::class.java).apply {
                            action = SubtitleForegroundService.ACTION_TEST_TRANSLATE
                            putExtra("text", text)
                        }
                        startService(intent)
                        result.success(true)
                    }

                    "exportSubtitles" -> {
                        val path = SubtitleForegroundService.instance?.exportSubtitles() ?: ""
                        result.success(path)
                    }

                    "clearHistory" -> {
                        SubtitleForegroundService.instance?.clearHistory()
                        result.success(true)
                    }

                    else -> result.notImplemented()
                }
            }
    }

    private fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    private fun launchForegroundService(cfg: EngineConfig, projCode: Int, projData: Intent?) {
        SubtitleForegroundService.pendingConfig = cfg
        SubtitleForegroundService.pendingProjectionResultCode = projCode
        SubtitleForegroundService.pendingProjectionData = projData
        val intent = Intent(this, SubtitleForegroundService::class.java).apply {
            action = SubtitleForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            val cfg = pendingStartConfig
            val res = pendingStartResult
            pendingStartConfig = null
            pendingStartResult = null
            if (cfg != null) {
                if (resultCode == Activity.RESULT_OK && data != null) {
                    launchForegroundService(cfg, resultCode, data)
                    res?.success(true)
                } else {
                    res?.success(false)
                }
            }
        } else if (requestCode == REQ_PICK_GGUF) {
            val res = pendingPickResult
            pendingPickResult = null
            if (resultCode == Activity.RESULT_OK && data?.data != null) {
                res?.success(resolveDocumentUriToPath(data.data!!))
            } else {
                res?.success(null)
            }
        }
    }

    private fun resolveDocumentUriToPath(uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        try {
            val docId = android.provider.DocumentsContract.getDocumentId(uri)
            if (docId.startsWith("raw:")) {
                return docId.removePrefix("raw:")
            }
            val split = docId.split(":")
            if (split.size >= 2) {
                val type = split[0]
                val rel = split.drop(1).joinToString(":")
                if (type.equals("primary", ignoreCase = true)) {
                    return "/sdcard/$rel"
                }
            }
        } catch (_: Exception) {
        }
        return uri.path
    }
}
