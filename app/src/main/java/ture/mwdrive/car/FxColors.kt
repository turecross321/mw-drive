package ture.mwdrive.car

import android.graphics.Color

/** Palette + colour helpers for the dashboard. */
object FxColors {
    val ORANGE = Color.rgb(255, 138, 31)
    val RED = Color.rgb(239, 56, 80)
    val ICE = Color.rgb(76, 201, 240)
    val GREY = Color.rgb(120, 126, 136)
    val GREEN = Color.rgb(64, 220, 140)
    val YELLOW = Color.rgb(255, 214, 10)

    /** Closed rainbow for sweep/linear gradients. */
    val RAINBOW = intArrayOf(
        Color.rgb(255, 0, 110), Color.rgb(255, 120, 0), Color.rgb(255, 220, 0), Color.rgb(0, 230, 120),
        Color.rgb(0, 200, 255), Color.rgb(120, 80, 255), Color.rgb(255, 0, 110),
    )

    /** Accent tint by state (an accent next to the rainbow, not the only colour). */
    fun stateTint(label: String): Int = when {
        label.contains("brake", ignoreCase = true) -> ICE
        label.startsWith("Stopped") -> GREY
        label.startsWith("Full") || label.startsWith("Kick") || label.startsWith("Shift") -> RED
        else -> ORANGE
    }

    private val hsvTmp = FloatArray(3)

    /** HSV -> ARGB without allocating (render thread only). */
    fun hsv(h: Float, s: Float, v: Float): Int {
        hsvTmp[0] = ((h % 360f) + 360f) % 360f; hsvTmp[1] = s; hsvTmp[2] = v
        return Color.HSVToColor(hsvTmp)
    }

    fun lerp(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt(),
    )

    fun alpha(c: Int, a: Int) = Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
}
