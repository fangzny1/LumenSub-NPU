package com.lumensub.npu_live_subtitle

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

data class OverlaySubtitleEntry(
    val timestampMs: Long,
    val original: String,
    val translated: String
)

class SubtitleOverlayManager(
    private val context: Context,
    private val onRequestGlossaries: () -> List<GlossaryPreset>,
    private val onGlossarySelected: (GlossaryPreset?) -> Unit,
    private val onModeCycled: (String) -> Unit,
    private val onHistoryToggled: (Boolean) -> Unit,
    private val onScreenshotClicked: () -> Unit,
    private val onExportClicked: () -> Unit,
    private val onStopClicked: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = context.getSharedPreferences("lumensub_overlay", Context.MODE_PRIVATE)

    private var rootFrame: FrameLayout? = null
    private var bgDrawable: GradientDrawable? = null
    private var headerBar: LinearLayout? = null
    private var dividerView: View? = null
    private var resizeHandleView: TextView? = null
    private var statusView: TextView? = null
    private var glossaryBtn: TextView? = null
    private var glossaryPickerScroll: ScrollView? = null
    private var glossaryPickerBox: LinearLayout? = null
    private var modeBtn: TextView? = null
    private var historyBtn: TextView? = null
    private var scrollView: ScrollView? = null
    private var historyContainer: LinearLayout? = null
    private var liveOriginalView: TextView? = null
    private var liveTranslatedView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    @Volatile
    private var displayMode: String = "bilingual"

    @Volatile
    private var showHistory: Boolean = false

    @Volatile
    private var bgOpacity: Float = 0.88f

    @Volatile
    private var textOpacity: Float = 1.0f

    @Volatile
    private var controlsOpacity: Float = 0.95f

    @Volatile
    private var glossaryLabel: String = ""

    @Volatile
    private var activeGlossaryId: String = ""

    private var pickerOpen: Boolean = false

    private val historyItems = ArrayList<OverlaySubtitleEntry>()
    private var currentOriginal: String = ""
    private var currentTranslated: String = "Waiting for speech..."

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        context.resources.displayMetrics
    ).toInt()

    private fun orientKey(): String {
        val isLand = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (isLand) "land" else "port"
    }

    private fun loadClampedBounds(): IntArray {
        val dm = context.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val k = orientKey()
        val maxW = (sw - dp(16)).coerceAtLeast(dp(220))
        val maxH = (sh * 0.65f).toInt().coerceAtLeast(dp(120))
        val defaultW = (sw * if (k == "land") 0.65f else 0.90f).toInt().coerceIn(dp(220), maxW)

        val w = prefs.getInt("w_$k", defaultW).coerceIn(dp(220), maxW)
        val rawH = prefs.getInt("h_$k", WindowManager.LayoutParams.WRAP_CONTENT)
        val h = if (rawH == WindowManager.LayoutParams.WRAP_CONTENT) {
            if (showHistory) dp(200).coerceAtMost(maxH) else WindowManager.LayoutParams.WRAP_CONTENT
        } else {
            rawH.coerceIn(dp(90), maxH)
        }
        val maxAbsX = ((sw - w) / 2).coerceAtLeast(0)
        val x = prefs.getInt("x_$k", 0).coerceIn(-maxAbsX, maxAbsX)
        val y = prefs.getInt("y_$k", dp(64)).coerceIn(0, (sh - dp(100)).coerceAtLeast(0))
        return intArrayOf(w, h, x, y)
    }

    private fun saveBounds(p: WindowManager.LayoutParams) {
        val k = orientKey()
        prefs.edit()
            .putInt("w_$k", p.width)
            .putInt("h_$k", p.height)
            .putInt("x_$k", p.x)
            .putInt("y_$k", p.y)
            .apply()
    }

    /** Called automatically when screen rotates (landscape <-> portrait) so overlay NEVER goes off-screen! */
    fun onScreenConfigChanged() {
        mainHandler.post {
            val frame = rootFrame ?: return@post
            val p = layoutParams ?: return@post
            val b = loadClampedBounds()
            p.width = b[0]
            p.height = b[1]
            p.x = b[2]
            p.y = b[3]
            try {
                windowManager.updateViewLayout(frame, p)
            } catch (_: Exception) {
            }
        }
    }

    fun show(
        initialBadge: String,
        mode: String,
        historyEnabled: Boolean,
        activeGlossaryIdInit: String,
        activeGlossaryName: String,
        bgAlpha: Float = 0.88f,
        textAlpha: Float = 1.0f,
        ctrlAlpha: Float = 0.95f
    ) {
        displayMode = mode
        showHistory = historyEnabled
        activeGlossaryId = activeGlossaryIdInit
        glossaryLabel = activeGlossaryName
        bgOpacity = bgAlpha.coerceIn(0f, 1f)
        textOpacity = textAlpha.coerceIn(0.2f, 1f)
        controlsOpacity = ctrlAlpha.coerceIn(0.15f, 1f)
        pickerOpen = false
        mainHandler.post {
            if (!Settings.canDrawOverlays(context)) {
                EngineEventBus.log("Overlay permission not granted; running without floating window")
                return@post
            }
            if (rootFrame != null) {
                statusView?.text = initialBadge
                glossaryBtn?.text = formatGlossaryChip(glossaryLabel)
                applyDisplayMode()
                rebuildHistoryViews()
                onScreenConfigChanged()
                return@post
            }

            val b = loadClampedBounds()

            val bg = GradientDrawable().apply {
                setColor(Color.argb(226, 15, 18, 25))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(110, 95, 165, 255))
            }

            val frame = FrameLayout(context).apply { background = bg }

            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(12))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }

            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(4))
            }

            val tvStatus = TextView(context).apply {
                text = initialBadge
                setTextColor(Color.parseColor("#8CC8FF"))
                textSize = 10.5f
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val btnGlossary = makeChipButton(formatGlossaryChip(glossaryLabel), "#F5D08A", "#332A1A") {
                toggleGlossaryPicker()
            }

            val btnMode = makeChipButton(modeLabel(displayMode), "#D2E8FF", "#22364D") {
                val next = when (displayMode) {
                    "bilingual" -> "translated"
                    "translated" -> "original"
                    else -> "bilingual"
                }
                displayMode = next
                applyDisplayMode()
                onModeCycled(next)
            }

            val btnHistory = makeChipButton(
                if (showHistory) "☰ ON" else "☰",
                if (showHistory) "#7EE787" else "#B0BEC5",
                if (showHistory) "#1B3A24" else "#232832"
            ) {
                showHistory = !showHistory
                updateHistoryButtonStyle()
                adjustHeightForHistory()
                rebuildHistoryViews()
                onHistoryToggled(showHistory)
            }

            val btnShot = makeChipButton("📷", "#E6EDF3", "#232832") {
                onScreenshotClicked()
            }

            val btnExport = makeChipButton("⤓", "#D2E8FF", "#232832") {
                onExportClicked()
            }

            val btnClose = makeChipButton("✕", "#FF9A9A", "#3A1F24") {
                onStopClicked()
            }

            header.addView(tvStatus)
            header.addView(btnGlossary)
            header.addView(btnMode)
            header.addView(btnHistory)
            header.addView(btnShot)
            header.addView(btnExport)
            header.addView(btnClose)

            val divider = View(context).apply {
                setBackgroundColor(Color.argb(45, 255, 255, 255))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    bottomMargin = dp(6)
                }
            }

            // Inline scrollable glossary dropdown drawer (hidden until 📚 tapped)
            val pickerBg = GradientDrawable().apply {
                setColor(Color.argb(245, 22, 27, 36))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.argb(110, 245, 208, 138))
            }
            val pickerBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(4), dp(6), dp(4))
            }
            val pickerScroll = ScrollView(context).apply {
                background = pickerBg
                visibility = View.GONE
                isVerticalScrollBarEnabled = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(140)
                ).apply {
                    bottomMargin = dp(6)
                }
                addView(pickerBox)
            }

            val sv = ScrollView(context).apply {
                isVerticalScrollBarEnabled = true
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            }

            val bodyCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val histBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

            val tvOrig = TextView(context).apply {
                text = currentOriginal
                setTextColor(Color.parseColor("#B8C4D0"))
                textSize = 13f
                setPadding(0, dp(2), 0, dp(2))
            }

            val tvTrans = TextView(context).apply {
                text = currentTranslated
                setTextColor(Color.WHITE)
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setShadowLayer(4f, 0f, 1f, Color.BLACK)
                setPadding(0, 0, dp(18), dp(2))
            }

            bodyCol.addView(histBox)
            bodyCol.addView(tvOrig)
            bodyCol.addView(tvTrans)
            sv.addView(bodyCol)

            container.addView(header)
            container.addView(divider)
            container.addView(pickerScroll)
            container.addView(sv)
            frame.addView(container)

            val resizeHandle = TextView(context).apply {
                text = "◢"
                setTextColor(Color.argb(180, 140, 200, 255))
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(6), dp(5), dp(3))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                )
            }
            frame.addView(resizeHandle)

            val params = WindowManager.LayoutParams(
                b[0],
                b[1],
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = b[2]
                y = b[3]
            }

            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            header.setOnTouchListener { _, event ->
                val dm = context.resources.displayMetrics
                val maxAbsX = ((dm.widthPixels - params.width) / 2).coerceAtLeast(0)
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startX = params.x
                        startY = params.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = (startX + (event.rawX - downX).toInt()).coerceIn(-maxAbsX, maxAbsX)
                        params.y = (startY + (event.rawY - downY).toInt()).coerceIn(0, (dm.heightPixels - dp(80)).coerceAtLeast(0))
                        try { windowManager.updateViewLayout(frame, params) } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        saveBounds(params)
                        true
                    }
                    else -> false
                }
            }

            var rDownX = 0f
            var rDownY = 0f
            var startW = 0
            var startH = 0
            resizeHandle.setOnTouchListener { _, event ->
                val dm = context.resources.displayMetrics
                val maxW = (dm.widthPixels - dp(12)).coerceAtLeast(dp(220))
                val maxH = (dm.heightPixels * 0.65f).toInt().coerceAtLeast(dp(120))
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        rDownX = event.rawX
                        rDownY = event.rawY
                        startW = frame.width.coerceAtLeast(dp(220))
                        startH = frame.height.coerceAtLeast(dp(92))
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.width = (startW + (event.rawX - rDownX).toInt()).coerceIn(dp(220), maxW)
                        params.height = (startH + (event.rawY - rDownY).toInt()).coerceIn(dp(90), maxH)
                        val maxAbsX = ((dm.widthPixels - params.width) / 2).coerceAtLeast(0)
                        params.x = params.x.coerceIn(-maxAbsX, maxAbsX)
                        try { windowManager.updateViewLayout(frame, params) } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        saveBounds(params)
                        true
                    }
                    else -> false
                }
            }

            try {
                windowManager.addView(frame, params)
                rootFrame = frame
                bgDrawable = bg
                headerBar = header
                dividerView = divider
                resizeHandleView = resizeHandle
                statusView = tvStatus
                glossaryBtn = btnGlossary
                glossaryPickerScroll = pickerScroll
                glossaryPickerBox = pickerBox
                modeBtn = btnMode
                historyBtn = btnHistory
                scrollView = sv
                historyContainer = histBox
                liveOriginalView = tvOrig
                liveTranslatedView = tvTrans
                layoutParams = params
                applyOpacity()
                applyDisplayMode()
                rebuildHistoryViews()
            } catch (e: Exception) {
                EngineEventBus.log("Overlay addView failed: ${e.message}")
            }
        }
    }

    private fun makeChipButton(label: String, textColor: String, bgColor: String, onClick: () -> Unit): TextView {
        val bg = GradientDrawable().apply {
            setColor(Color.parseColor(bgColor))
            cornerRadius = dp(6).toFloat()
        }
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(textColor))
            textSize = 10.5f
            background = bg
            setPadding(dp(5), dp(2), dp(5), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun formatGlossaryChip(name: String): String {
        return if (name.isBlank()) "📚▾" else "📚${name.take(5)}▾"
    }

    private fun toggleGlossaryPicker() {
        val scroll = glossaryPickerScroll ?: return
        val box = glossaryPickerBox ?: return
        pickerOpen = !pickerOpen
        if (!pickerOpen) {
            scroll.visibility = View.GONE
            return
        }
        val items = onRequestGlossaries()
        box.removeAllViews()

        fun addOptionRow(id: String, title: String, preset: GlossaryPreset?) {
            val isSelected = (id == activeGlossaryId)
            val row = TextView(context).apply {
                text = if (isSelected) "✓  $title" else "    $title"
                setTextColor(Color.parseColor(if (isSelected) "#7EE787" else "#E6EDF3"))
                textSize = 13f
                setPadding(dp(8), dp(7), dp(8), dp(7))
                if (isSelected) {
                    setBackgroundColor(Color.argb(60, 86, 211, 100))
                }
                setOnClickListener {
                    activeGlossaryId = id
                    glossaryLabel = preset?.name.orEmpty()
                    glossaryBtn?.text = formatGlossaryChip(glossaryLabel)
                    pickerOpen = false
                    scroll.visibility = View.GONE
                    onGlossarySelected(preset)
                }
            }
            box.addView(row)
        }

        addOptionRow("", "无语料 / None", null)
        for (p in items) {
            addOptionRow(p.id, p.name, p)
        }

        val visibleRows = (items.size + 1).coerceIn(1, 4)
        val lp = scroll.layoutParams
        lp.height = dp(visibleRows * 34 + 10)
        scroll.layoutParams = lp
        scroll.visibility = View.VISIBLE
    }

    private fun modeLabel(mode: String): String = when (mode) {
        "original" -> "ORIG"
        "translated" -> "TR"
        else -> "BI"
    }

    private fun updateHistoryButtonStyle() {
        val btn = historyBtn ?: return
        btn.text = if (showHistory) "☰ ON" else "☰"
        btn.setTextColor(Color.parseColor(if (showHistory) "#7EE787" else "#B0BEC5"))
        (btn.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (showHistory) "#1B3A24" else "#232832")
        )
    }

    private fun adjustHeightForHistory() {
        val frame = rootFrame ?: return
        val params = layoutParams ?: return
        val maxH = (context.resources.displayMetrics.heightPixels * 0.60f).toInt()
        if (showHistory && (params.height == WindowManager.LayoutParams.WRAP_CONTENT || params.height < dp(180))) {
            params.height = dp(210).coerceAtMost(maxH)
            try { windowManager.updateViewLayout(frame, params) } catch (_: Exception) {}
        } else if (!showHistory) {
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            try { windowManager.updateViewLayout(frame, params) } catch (_: Exception) {}
        }
        saveBounds(params)
    }

    private fun applyDisplayMode() {
        modeBtn?.text = modeLabel(displayMode)
        liveOriginalView?.visibility = if (displayMode == "translated") View.GONE else View.VISIBLE
        liveTranslatedView?.visibility = if (displayMode == "original") View.GONE else View.VISIBLE
        rebuildHistoryViews()
    }

    fun updateGlossaryChip(name: String) {
        glossaryLabel = name
        mainHandler.post {
            glossaryBtn?.text = formatGlossaryChip(name)
        }
    }

    private fun applyOpacity() {
        val bgA = (bgOpacity * 255f).toInt().coerceIn(0, 255)
        val strokeA = (bgOpacity * 120f).toInt().coerceIn(0, 255)
        bgDrawable?.apply {
            setColor(Color.argb(bgA, 15, 18, 25))
            setStroke(dp(1), Color.argb(strokeA, 95, 165, 255))
        }
        headerBar?.alpha = controlsOpacity
        dividerView?.alpha = controlsOpacity * bgOpacity
        resizeHandleView?.alpha = controlsOpacity
        scrollView?.alpha = textOpacity
    }

    fun setOptions(
        mode: String,
        historyEnabled: Boolean,
        activeId: String,
        activeGlossaryName: String,
        bgAlpha: Float = bgOpacity,
        textAlpha: Float = textOpacity,
        ctrlAlpha: Float = controlsOpacity
    ) {
        mainHandler.post {
            val histChanged = (showHistory != historyEnabled)
            displayMode = mode
            showHistory = historyEnabled
            activeGlossaryId = activeId
            glossaryLabel = activeGlossaryName
            bgOpacity = bgAlpha.coerceIn(0f, 1f)
            textOpacity = textAlpha.coerceIn(0.2f, 1f)
            controlsOpacity = ctrlAlpha.coerceIn(0.15f, 1f)
            glossaryBtn?.text = formatGlossaryChip(activeGlossaryName)
            applyOpacity()
            updateHistoryButtonStyle()
            if (histChanged) adjustHeightForHistory()
            applyDisplayMode()
        }
    }

    fun updateBadge(badge: String) {
        mainHandler.post { statusView?.text = badge }
    }

    fun updateSubtitle(original: String, translated: String) {
        mainHandler.post {
            currentOriginal = original
            if (translated.isNotEmpty()) currentTranslated = translated
            liveOriginalView?.text = currentOriginal
            liveTranslatedView?.text = currentTranslated
            if (showHistory) scrollView?.post { scrollView?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    fun appendHistory(entry: OverlaySubtitleEntry) {
        mainHandler.post {
            historyItems.add(entry)
            if (historyItems.size > 120) historyItems.removeAt(0)
            if (showHistory) rebuildHistoryViews()
        }
    }

    fun clearHistory() {
        mainHandler.post {
            historyItems.clear()
            rebuildHistoryViews()
        }
    }

    private fun rebuildHistoryViews() {
        val box = historyContainer ?: return
        box.removeAllViews()
        if (!showHistory || historyItems.isEmpty()) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        val count = historyItems.size
        val endIdx = if (count > 0 && historyItems.last().original == currentOriginal) count - 1 else count
        val startIdx = (endIdx - 40).coerceAtLeast(0)
        for (i in startIdx until endIdx) {
            val item = historyItems[i]
            val itemCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(2), 0, dp(5))
            }
            if (displayMode != "translated" && item.original.isNotBlank()) {
                itemCol.addView(TextView(context).apply {
                    text = item.original
                    setTextColor(Color.parseColor("#8A96A3"))
                    textSize = 11.5f
                })
            }
            if (displayMode != "original" && item.translated.isNotBlank()) {
                itemCol.addView(TextView(context).apply {
                    text = item.translated
                    setTextColor(Color.parseColor("#DCE4EC"))
                    textSize = 14f
                })
            }
            box.addView(itemCol)
        }
        scrollView?.post { scrollView?.fullScroll(View.FOCUS_DOWN) }
    }

    fun getCurrentSubtitleSnapshot(): Triple<String, String, String> {
        return Triple(currentOriginal, currentTranslated, displayMode)
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        mainHandler.post {
            rootFrame?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun hide() {
        mainHandler.post {
            val v = rootFrame
            rootFrame = null
            bgDrawable = null
            headerBar = null
            dividerView = null
            resizeHandleView = null
            statusView = null
            glossaryBtn = null
            glossaryPickerScroll = null
            glossaryPickerBox = null
            pickerOpen = false
            modeBtn = null
            historyBtn = null
            scrollView = null
            historyContainer = null
            liveOriginalView = null
            liveTranslatedView = null
            layoutParams = null
            if (v != null) {
                try { windowManager.removeView(v) } catch (_: Exception) {}
            }
        }
    }
}
