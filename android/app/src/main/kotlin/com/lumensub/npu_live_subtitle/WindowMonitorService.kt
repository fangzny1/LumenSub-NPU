package com.lumensub.npu_live_subtitle

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class WindowMonitorService : AccessibilityService() {

    companion object {
        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var lastPackage: String = ""
            private set

        @Volatile
        var lastTitle: String = ""
            private set

        @Volatile
        var onWindowChanged: ((pkg: String, title: String) -> Unit)? = null

        private val ignoredPackages = setOf(
            "com.lumensub.npu_live_subtitle",
            "com.android.systemui",
            "com.google.android.inputmethod.latin",
            "com.sohu.inputmethod.sogou",
            "com.baidu.input",
            "com.iflytek.inputmethod"
        )
    }

    private var lastEmitMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        EngineEventBus.log("Accessibility WindowMonitor connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg in ignoredPackages) return

        val now = System.currentTimeMillis()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastEmitMs < 2500L) {
            return
        }

        val candidateTitle = extractTitle(event)
        if (pkg != lastPackage || (candidateTitle.isNotBlank() && candidateTitle != lastTitle)) {
            lastPackage = pkg
            if (candidateTitle.isNotBlank()) {
                lastTitle = candidateTitle
            }
            lastEmitMs = now
            onWindowChanged?.invoke(lastPackage, lastTitle)
        }
    }

    private fun extractTitle(event: AccessibilityEvent): String {
        val fromEvent = event.text
            ?.mapNotNull { it?.toString()?.trim() }
            ?.firstOrNull { it.length in 4..80 }
        if (!fromEvent.isNullOrBlank()) return fromEvent

        val root = rootInActiveWindow ?: return ""
        return try {
            findBestTitleNode(root, 0).orEmpty()
        } catch (_: Exception) {
            ""
        } finally {
            try {
                root.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun findBestTitleNode(node: AccessibilityNodeInfo?, depth: Int): String? {
        if (node == null || depth > 5) return null
        val txt = node.text?.toString()?.trim()
        val id = node.viewIdResourceName.orEmpty().lowercase()
        if (!txt.isNullOrBlank() && txt.length in 4..90) {
            if (id.contains("title") || id.contains("video") || id.contains("url") || id.contains("name")) {
                return txt
            }
        }
        val count = node.childCount.coerceAtMost(12)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            val found = findBestTitleNode(child, depth + 1)
            try {
                child.recycle()
            } catch (_: Exception) {
            }
            if (!found.isNullOrBlank()) return found
        }
        return null
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        isConnected = false
        super.onDestroy()
    }
}
