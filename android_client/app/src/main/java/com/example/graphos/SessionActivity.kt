package com.example.graphos

import android.annotation.SuppressLint
import android.content.Intent
import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.graphos.databinding.ActivitySessionBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Drawing / touchpad screen while connected to a computer. */
class SessionActivity : AppCompatActivity(), DrawingView.Listener {
    private lateinit var b: ActivitySessionBinding
    private lateinit var prefs: Prefs
    private var wifiLock: WifiManager.WifiLock? = null
    private enum class Mode { DRAW, TABLET, TOUCHPAD }
    private var mode = Mode.DRAW
    private val touchpadMode get() = mode == Mode.TOUCHPAD
    private var drawTool = DrawingView.Tool.PEN  // the draw-mode tool, restored after tablet mode
    private var locked = false
    private val dp by lazy { resources.displayMetrics.density }

    private val palette = intArrayOf(
        Color.WHITE, Color.parseColor("#1C1C1E"), Color.parseColor("#FF3B30"), Color.parseColor("#FF9500"),
        Color.parseColor("#FFD60A"), Color.parseColor("#34C759"), Color.parseColor("#5AC8FA"),
        Color.parseColor("#0A84FF"), Color.parseColor("#BF5AF2"), Color.parseColor("#FF2D55"),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySessionBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, b.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        b.drawing.listener = this
        b.drawing.previewOpacity = prefs.previewOpacity
        b.zoomButton.isChecked = prefs.zoomOn
        b.drawing.palmRejection = prefs.palmRejection
        b.drawing.showTouches = prefs.showTouches
        b.drawing.zoomEnabled = prefs.zoomOn
        setupToolbar()
        selectTool(prefs.tool)
        updatePreviewButton()

        b.touchpad.onCommand = { Link.sendMouse(it) }
        holdButton(b.leftClick, 0)
        holdButton(b.rightClick, 1)
        b.clickButtons.visibility = if (prefs.clickButtons) View.VISIBLE else View.GONE

        onBackPressedDispatcher.addCallback(this) {
            if (locked) toast(R.string.still_locked) else leave()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { Link.state.collect { onState(it) } }
                launch { Link.frame.collect { b.drawing.preview = if (prefs.previewOn) it else null } }
                launch { Link.remoteCleared.collect { b.drawing.clearLocal() } }
                launch { Link.caps.collect { b.drawing.canRetract = "retract" in it } }
                launch { Link.notes.collect { Toast.makeText(this@SessionActivity, it, Toast.LENGTH_LONG).show() } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Discovery.start(this)  // notices if the computer's address changes
    }

    override fun onStop() {
        super.onStop()
        Discovery.stop()
    }

    override fun onResume() {
        super.onResume()
        // Keep Wi-Fi out of power-save while drawing: power-save batches packets and causes lag.
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                   else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "graphos:session").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (locked) unpin()
    }

    override fun onPause() {
        super.onPause()
        wifiLock?.release()
        wifiLock = null
    }

    // ------------------------------------------------------------------
    private fun onState(s: Link.State) {
        val color = when (s) {
            is Link.State.Connected -> {
                b.drawing.screenAspect = s.screenW.toFloat() / s.screenH.coerceAtLeast(1)
                R.color.good
            }
            is Link.State.Failed, Link.State.Idle -> {
                if (locked) unpin()  // otherwise the computer list would stay pinned
                finish()
                return
            }
            else -> R.color.warn
        }
        b.statusDot.background.mutate().setTint(ContextCompat.getColor(this, color))
    }

    private fun leave() {
        Link.disconnect()
        finish()
    }

    // ------------------------------------------------------------------
    // toolbar
    // ------------------------------------------------------------------
    private fun setupToolbar() {
        b.toolPen.setOnClickListener { selectTool(DrawingView.Tool.PEN) }
        b.toolLine.setOnClickListener { selectTool(DrawingView.Tool.LINE) }
        b.toolHighlighter.setOnClickListener { selectTool(DrawingView.Tool.HIGHLIGHTER) }
        b.toolEraser.setOnClickListener { selectTool(DrawingView.Tool.ERASER) }
        b.toolPointer.setOnClickListener { selectTool(DrawingView.Tool.POINTER) }
        b.colorButton.setOnClickListener { showColors() }
        b.sizeButton.setOnClickListener { showSizes() }
        b.undoButton.setOnClickListener { if (mode == Mode.TABLET) Link.sendMouse("K mod+z") else b.drawing.undo() }
        b.redoButton.setOnClickListener { Link.sendMouse("K mod+shift+z") }
        b.brushSmallerButton.setOnClickListener { Link.sendMouse("K bracketleft") }
        b.brushBiggerButton.setOnClickListener { Link.sendMouse("K bracketright") }
        b.drawing.fingerPressure = prefs.fingerPressure
        b.drawing.pressureFromSpeed = prefs.pressureFromSpeed
        b.clearButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.clear_title)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.clear) { _, _ -> b.drawing.clear() }
                .show()
        }
        b.previewButton.setOnClickListener { showPreviewSettings() }
        b.zoomButton.setOnClickListener {
            prefs.zoomOn = b.zoomButton.isChecked
            b.drawing.zoomEnabled = prefs.zoomOn
        }
        b.modeButton.setOnClickListener { showModes() }
        b.settingsButton.setOnClickListener {
            when (mode) {
                Mode.TOUCHPAD -> showTouchpadSettings()
                Mode.TABLET -> showTabletSettings()
                Mode.DRAW -> showDrawSettings()
            }
        }
        b.disconnectButton.setOnClickListener { leave() }
        b.lockButton.setOnClickListener {
            if (locked) {
                b.lockButton.isChecked = true  // a tap doesn't unlock: hold it
                toast(R.string.still_locked)
            } else {
                setLocked(true)
            }
        }
        b.lockButton.setOnLongClickListener {
            if (locked) setLocked(false)
            locked.not()
        }
        b.statusDot.setOnClickListener {
            val s = Link.state.value
            val text = when (s) {
                is Link.State.Connected -> "Connected to ${s.name}"
                is Link.State.Reconnecting -> "Reconnecting to ${s.name}…"
                else -> "Connecting…"
            }
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
        for (v in listOf(b.toolPen, b.toolLine, b.toolHighlighter, b.toolEraser, b.toolPointer, b.undoButton, b.clearButton,
                         b.redoButton, b.brushSmallerButton, b.brushBiggerButton,
                         b.previewButton, b.zoomButton, b.settingsButton, b.modeButton, b.lockButton,
                         b.disconnectButton)) {
            TooltipCompat.setTooltipText(v, v.contentDescription)
        }
    }

    /**
     * Locked: Back does nothing and Disconnect is off, and the app is pinned so that Home and
     * Recents don't leave it either (Android asks to confirm pinning). Holding the lock unlocks.
     */
    private fun setLocked(on: Boolean) {
        locked = on
        b.lockButton.isChecked = on
        b.lockButton.setIconResource(if (on) R.drawable.ic_lock else R.drawable.ic_lock_open)
        b.lockButton.contentDescription = getString(if (on) R.string.unlock else R.string.lock)
        TooltipCompat.setTooltipText(b.lockButton, b.lockButton.contentDescription)
        b.disconnectButton.isEnabled = !on
        b.disconnectButton.alpha = if (on) 0.3f else 1f
        if (on) {
            runCatching { startLockTask() }
            toast(R.string.locked_now)
        } else {
            unpin()
            toast(R.string.unlocked)
        }
    }

    private fun unpin() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) runCatching { stopLockTask() }
    }

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun selectTool(tool: DrawingView.Tool) {
        prefs.tool = tool
        b.drawing.tool = tool
        b.toolPen.isChecked = tool == DrawingView.Tool.PEN
        b.toolLine.isChecked = tool == DrawingView.Tool.LINE
        b.toolHighlighter.isChecked = tool == DrawingView.Tool.HIGHLIGHTER
        b.toolEraser.isChecked = tool == DrawingView.Tool.ERASER
        b.toolPointer.isChecked = tool == DrawingView.Tool.POINTER
        applyStyle()
    }

    /** Pushes the colour/size of the current tool into the canvas and the toolbar. */
    private fun applyStyle() {
        val tool = b.drawing.tool
        val drawingTool = tool != DrawingView.Tool.POINTER
        var color = prefs.color(tool)
        if (tool == DrawingView.Tool.HIGHLIGHTER) color = (color and 0x00FFFFFF) or 0x66000000  // translucent
        val width = prefs.width(tool)
        if (drawingTool) b.drawing.style = DrawingView.Style(color, width / 1080f, tool)

        val showColor = tool == DrawingView.Tool.PEN || tool == DrawingView.Tool.LINE ||
            tool == DrawingView.Tool.HIGHLIGHTER
        b.colorButton.alpha = if (showColor) 1f else 0.3f
        b.colorButton.isEnabled = showColor
        b.colorDot.color = prefs.color(tool).let { if (tool == DrawingView.Tool.ERASER) Color.WHITE else it }
        b.sizeButton.alpha = if (drawingTool) 1f else 0.3f
        b.sizeButton.isEnabled = drawingTool
        b.sizeDot.color = Color.WHITE
        b.sizeDot.fraction = (width / 40f).coerceIn(0.15f, 1f)
    }

    private fun setPreviewOn(on: Boolean) {
        prefs.previewOn = on
        Link.setPreview(on, prefs.previewSharp)
        if (!on) b.drawing.preview = null
        updatePreviewButton()
    }

    private fun updatePreviewButton() {
        b.previewButton.setIconResource(if (prefs.previewOn) R.drawable.ic_visibility else R.drawable.ic_visibility_off)
    }

    /** Draw on the screen / pen tablet / touchpad. */
    private fun showModes() {
        lateinit var window: PopupWindow
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun row(m: Mode, icon: Int, title: Int, detail: Int) {
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val pad = (8 * dp).toInt()
                setPadding(pad, pad, pad * 2, pad)
                isClickable = true
                background = ContextCompat.getDrawable(context, R.drawable.rail_bg).takeIf { m == mode }
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    setColorFilter(ContextCompat.getColor(context, R.color.text_primary))
                    layoutParams = LinearLayout.LayoutParams((28 * dp).toInt(), (28 * dp).toInt()).apply { marginEnd = (12 * dp).toInt() }
                })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(context).apply { setText(title); setTextColor(ContextCompat.getColor(context, R.color.text_primary)) })
                    addView(TextView(context).apply { setText(detail); setTextColor(ContextCompat.getColor(context, R.color.text_secondary)) })
                })
                setOnClickListener {
                    window.dismiss()
                    if (m == Mode.TABLET && "tablet" !in Link.caps.value) {
                        Toast.makeText(this@SessionActivity, R.string.tablet_needs_update, Toast.LENGTH_LONG).show()
                    } else {
                        setMode(m)
                    }
                }
            })
        }
        row(Mode.DRAW, R.drawable.ic_draw, R.string.mode_draw, R.string.mode_draw_detail)
        row(Mode.TABLET, R.drawable.ic_stylus, R.string.mode_tablet, R.string.mode_tablet_detail)
        row(Mode.TOUCHPAD, R.drawable.ic_touchpad_mouse, R.string.touchpad, R.string.mode_touchpad_detail)
        window = popup(b.modeButton, box, toRight = false)
    }

    private fun setMode(m: Mode) {
        if (m == mode) return
        if (mode == Mode.DRAW) drawTool = b.drawing.tool
        mode = m
        val touchpad = m == Mode.TOUCHPAD
        val tablet = m == Mode.TABLET
        b.touchpadPanel.visibility = if (touchpad) View.VISIBLE else View.GONE
        b.drawing.visibility = if (touchpad) View.INVISIBLE else View.VISIBLE  // keep its size and strokes
        b.drawing.tabletMode = tablet
        b.leftRail.visibility = if (touchpad) View.INVISIBLE else View.VISIBLE
        // tablet: the app on the computer has its own brushes, colours and sizes
        for (v in listOf(b.toolLine, b.toolHighlighter, b.toolPointer, b.colorButton, b.sizeButton)) {
            v.visibility = if (tablet) View.GONE else View.VISIBLE
        }
        for (v in listOf(b.redoButton, b.brushSmallerButton, b.brushBiggerButton)) {
            v.visibility = if (tablet) View.VISIBLE else View.GONE
        }
        b.clearButton.visibility = if (m == Mode.DRAW) View.VISIBLE else View.GONE
        for (v in listOf(b.undoButton, b.previewButton, b.zoomButton)) {
            v.visibility = if (touchpad) View.GONE else View.VISIBLE
        }
        when (m) {
            Mode.TABLET -> {
                if (b.drawing.tool != DrawingView.Tool.ERASER) selectTool(DrawingView.Tool.PEN)
                Toast.makeText(this, R.string.tablet_hint, Toast.LENGTH_LONG).show()
            }
            Mode.DRAW -> selectTool(drawTool)
            Mode.TOUCHPAD -> Unit
        }
        b.modeButton.setIconResource(
            when (m) {
                Mode.DRAW -> R.drawable.ic_draw
                Mode.TABLET -> R.drawable.ic_stylus
                Mode.TOUCHPAD -> R.drawable.ic_touchpad_mouse
            },
        )
    }

    private fun showTabletSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(settingSwitch(R.string.palm_rejection, R.string.palm_rejection_detail, prefs.palmRejection) {
            prefs.palmRejection = it
            b.drawing.palmRejection = it
        })
        box.addView(TextView(this).apply {
            setText(R.string.finger_pressure)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setPadding(0, (6 * dp).toInt(), 0, 0)
        })
        box.addView(Slider(this).apply {
            valueFrom = 0.1f
            valueTo = 1f
            value = prefs.fingerPressure.coerceIn(0.1f, 1f)
            setLabelFormatter { "${(it * 100).roundToInt()}%" }
            layoutParams = LinearLayout.LayoutParams((280 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            addOnChangeListener { _, v, _ ->
                prefs.fingerPressure = v
                b.drawing.fingerPressure = v
            }
        })
        box.addView(settingSwitch(R.string.pressure_from_speed, R.string.stylus_pressure_note, prefs.pressureFromSpeed) {
            prefs.pressureFromSpeed = it
            b.drawing.pressureFromSpeed = it
        })
        popup(b.settingsButton, box, toRight = false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun holdButton(button: MaterialButton, mouseButton: Int) {
        // press = button down, release = button up: lets you drag with the other finger
        button.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    Link.sendMouse("MB $mouseButton 1")
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    Link.sendMouse("MB $mouseButton 0")
                }
            }
            true
        }
    }

    // ------------------------------------------------------------------
    // pop-ups
    // ------------------------------------------------------------------
    private fun popup(anchor: View, content: View, toRight: Boolean = true): PopupWindow {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.rail_bg)
            val p = (14 * dp).toInt()
            setPadding(p, p, p, p)
            addView(content)
        }
        return PopupWindow(card, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 12 * dp
            card.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val loc = IntArray(2)
            anchor.getLocationInWindow(loc)
            val x = if (toRight) loc[0] + anchor.width + (8 * dp).toInt() else loc[0] - card.measuredWidth - (8 * dp).toInt()
            val y = (loc[1] + anchor.height / 2 - card.measuredHeight / 2).coerceAtLeast((8 * dp).toInt())
            showAtLocation(b.root, Gravity.NO_GRAVITY, x, y)
        }
    }

    private fun showColors() {
        val tool = b.drawing.tool
        val grid = GridLayout(this).apply { columnCount = 5 }
        lateinit var window: PopupWindow
        for (c in palette) {
            val dot = DotView(this).apply {
                color = c
                selected2 = (prefs.color(tool) and 0xFFFFFF) == (c and 0xFFFFFF)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = (44 * dp).toInt()
                    height = (44 * dp).toInt()
                }
                setOnClickListener {
                    prefs.setColor(tool, c)
                    applyStyle()
                    window.dismiss()
                }
            }
            grid.addView(dot)
        }
        window = popup(b.colorButton, grid)
    }

    private fun showSizes() {
        val tool = b.drawing.tool
        val sample = DotView(this).apply {
            color = if (tool == DrawingView.Tool.ERASER) Color.WHITE else prefs.color(tool)
            layoutParams = LinearLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        fun updateSample(w: Float) {
            // approximate size as it appears on this canvas, capped to the box
            val px = b.drawing.pixelsFor(w / 1080f)
            sample.fraction = (px / (60 * dp)).coerceIn(0.05f, 1f)
        }
        val slider = Slider(this).apply {
            valueFrom = 1f
            valueTo = 80f
            stepSize = 1f
            value = prefs.width(tool).coerceIn(1f, 80f)
            layoutParams = LinearLayout.LayoutParams((240 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            addOnChangeListener { _, v, _ ->
                prefs.setWidth(tool, v)
                applyStyle()
                updateSample(v)
            }
        }
        updateSample(slider.value)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(sample)
            addView(slider)
        }
        popup(b.sizeButton, box)
    }

    /** Screen preview: on/off, and how visible it is, from faint to a full mirror. */
    private fun showPreviewSettings() {
        val white = ContextCompat.getColor(this, R.color.text_primary)
        val grey = ContextCompat.getColor(this, R.color.text_secondary)
        val toggle = MaterialSwitch(this).apply {
            setText(R.string.preview_show)
            setTextColor(white)
            isChecked = prefs.previewOn
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnCheckedChangeListener { _, on -> setPreviewOn(on) }
        }
        val label = TextView(this).apply {
            setText(R.string.preview_visibility)
            setTextColor(grey)
            setPadding(0, (10 * dp).toInt(), 0, 0)
        }
        val slider = Slider(this).apply {
            valueFrom = 0.05f
            valueTo = 1f
            value = prefs.previewOpacity.coerceIn(0.05f, 1f)
            layoutParams = LinearLayout.LayoutParams((260 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setLabelFormatter { "${(it * 100).roundToInt()}%" }
            addOnChangeListener { _, v, fromUser ->
                prefs.previewOpacity = v
                b.drawing.previewOpacity = v
                if (fromUser && !prefs.previewOn) toggle.isChecked = true  // moving the knob shows it
                Link.setPreview(prefs.previewOn, prefs.previewSharp)
            }
        }
        val ends = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val faint = TextView(context).apply {
                setText(R.string.preview_faint)
                setTextColor(grey)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val mirror = TextView(context).apply {
                setText(R.string.preview_mirror)
                setTextColor(grey)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            addView(faint)
            addView(mirror)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toggle)
            addView(label)
            addView(slider)
            addView(ends)
        }
        popup(b.previewButton, box, toRight = false)
    }

    /** A switch with a line of explanation under it, for the settings pop-ups. */
    private fun settingSwitch(title: Int, detail: Int?, on: Boolean, change: (Boolean) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(MaterialSwitch(this).apply {
            setText(title)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            isChecked = on
            layoutParams = LinearLayout.LayoutParams((280 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnCheckedChangeListener { _, v -> change(v) }
        })
        if (detail != null) box.addView(TextView(this).apply {
            setText(detail)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams((280 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, 0, 0, (8 * dp).toInt())
        })
        return box
    }

    private fun showDrawSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(settingSwitch(R.string.palm_rejection, R.string.palm_rejection_detail, prefs.palmRejection) {
            prefs.palmRejection = it
            b.drawing.palmRejection = it
        })
        box.addView(settingSwitch(R.string.show_touches, null, prefs.showTouches) {
            prefs.showTouches = it
            b.drawing.showTouches = it
        })
        lateinit var window: PopupWindow
        box.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.record_touches)
            setOnClickListener {
                window.dismiss()
                startActivity(Intent(this@SessionActivity, RecordTouchesActivity::class.java))
            }
        })
        window = popup(b.settingsButton, box, toRight = false)
    }

    private fun showTouchpadSettings() {
        val toggle = MaterialSwitch(this).apply {
            setText(R.string.click_buttons)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            isChecked = prefs.clickButtons
            layoutParams = LinearLayout.LayoutParams((280 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnCheckedChangeListener { _, on ->
                prefs.clickButtons = on
                b.clickButtons.visibility = if (on) View.VISIBLE else View.GONE
            }
        }
        val detail = TextView(this).apply {
            setText(R.string.click_buttons_detail)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams((280 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toggle)
            addView(detail)
        }
        popup(b.settingsButton, box, toRight = false)
    }

    // ------------------------------------------------------------------
    // DrawingView.Listener
    // ------------------------------------------------------------------
    override fun onDrawCommand(cmd: String) = Link.send(cmd)
    override fun onMouseCommand(cmd: String) = Link.sendMouse(cmd)
}
