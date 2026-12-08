package com.example.graphos

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import java.util.UUID

/** Small wrapper around SharedPreferences: identity, pairing tokens and tool settings. */
class Prefs(context: Context) : LinkIdentity {
    private val app = context.applicationContext
    private val p = app.getSharedPreferences("graphos", Context.MODE_PRIVATE)

    /** Random id that identifies this phone to computers it pairs with. */
    override val deviceId: String
        get() {
            p.getString("device_id", null)?.let { return it }
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            p.edit().putString("device_id", id).apply()
            return id
        }

    /** Name shown on the computer when pairing, e.g. "Pixel 8". */
    override val deviceName: String
        get() {
            val user = Settings.Global.getString(app.contentResolver, "device_name")
            val name = if (!user.isNullOrBlank()) user else {
                val model = Build.MODEL ?: "Android"
                val maker = Build.MANUFACTURER ?: ""
                if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()
            }
            return name.replace(Regex("\\s+"), " ").take(40)
        }

    override fun token(computerId: String): String? = p.getString("token_$computerId", null)
    override fun setToken(computerId: String, token: String) = p.edit().putString("token_$computerId", token).apply()
    override fun clearToken(computerId: String) = p.edit().remove("token_$computerId").apply()

    // ---- drawing tools ----
    fun color(tool: DrawingView.Tool): Int = p.getInt("color_${tool.name}", defaultColor(tool))
    fun setColor(tool: DrawingView.Tool, color: Int) = p.edit().putInt("color_${tool.name}", color).apply()

    /** Brush width in "pixels on a 1080p screen". */
    fun width(tool: DrawingView.Tool): Float = p.getFloat("width_${tool.name}", defaultWidth(tool))
    fun setWidth(tool: DrawingView.Tool, w: Float) = p.edit().putFloat("width_${tool.name}", w).apply()

    var tool: DrawingView.Tool
        get() = runCatching { DrawingView.Tool.valueOf(p.getString("tool", "PEN")!!) }.getOrDefault(DrawingView.Tool.PEN)
        set(v) = p.edit().putString("tool", v.name).apply()

    override var previewOn: Boolean
        get() = p.getBoolean("preview_on", true)
        set(v) = p.edit().putBoolean("preview_on", v).apply()

    /** Pinch-to-zoom on the canvas (off until the user turns it on). */
    var zoomOn: Boolean
        get() = p.getBoolean("zoom_on", false)
        set(v) = p.edit().putBoolean("zoom_on", v).apply()

    /** Tell the pen apart from a resting hand (see PalmArbiter). */
    var palmRejection: Boolean
        get() = p.getBoolean("palm_rejection", true)
        set(v) = p.edit().putBoolean("palm_rejection", v).apply()

    /** Testing aid: circle each touch with its palm score. */
    var showTouches: Boolean
        get() = p.getBoolean("show_touches", false)
        set(v) = p.edit().putBoolean("show_touches", v).apply()

    /** Pen tablet mode: pressure sent for fingers / rubber pens (0..1). */
    var fingerPressure: Float
        get() = p.getFloat("finger_pressure", 0.6f)
        set(v) = p.edit().putFloat("finger_pressure", v).apply()

    /** Pen tablet mode: fingers / rubber pens press lighter when moving fast. */
    var pressureFromSpeed: Boolean
        get() = p.getBoolean("pressure_from_speed", false)
        set(v) = p.edit().putBoolean("pressure_from_speed", v).apply()

    /** Show the left / right click buttons under the touchpad. */
    var clickButtons: Boolean
        get() = p.getBoolean("click_buttons", true)
        set(v) = p.edit().putBoolean("click_buttons", v).apply()

    /** 0.05..1 opacity of the screen preview behind the drawing (1 = a full mirror). */
    var previewOpacity: Float
        get() = p.getFloat("preview_opacity", 0.35f)
        set(v) = p.edit().putFloat("preview_opacity", v).apply()

    override val previewSharp: Boolean get() = previewOpacity >= SHARP_PREVIEW

    companion object {
        /** From this opacity on the computer sends a higher-quality preview. */
        const val SHARP_PREVIEW = 0.75f
    }

    private fun defaultColor(tool: DrawingView.Tool) = when (tool) {
        DrawingView.Tool.HIGHLIGHTER -> Color.parseColor("#FFD60A")
        else -> Color.parseColor("#FF3B30")
    }

    private fun defaultWidth(tool: DrawingView.Tool) = when (tool) {
        DrawingView.Tool.HIGHLIGHTER -> 26f
        DrawingView.Tool.ERASER -> 40f
        else -> 5f
    }
}
