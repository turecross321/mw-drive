package ture.mwdrive.car

import kotlin.math.PI
import kotlin.random.Random

/**
 * Anime speed lines: thin wedges pointing at the visualizer from beyond the screen edges. Each one flashes for a
 * fraction of a second at a random angle and is replaced, which gives the jittery hand-drawn rush. Faster =
 * more lines, reaching further in, longer-lived streaks replaced quicker.
 *
 * Pure state (no drawing) so it can be tested; [FxRenderer] turns it into tapered, palette-coloured wedges.
 */
class SpeedLines(val capacity: Int = 72, private val rnd: Random = Random(7)) {
    val angle = FloatArray(capacity)     // radians
    val width = FloatArray(capacity)     // wedge half-width at the outer edge, radians
    val reach = FloatArray(capacity)     // inner tip, as a share of the distance to the farthest corner (smaller = deeper)
    val alpha = FloatArray(capacity)     // 0..1 right now
    val tone = IntArray(capacity)        // which palette colour (0..TONES-1)
    private val age = FloatArray(capacity)
    private val life = FloatArray(capacity)
    var active = 0; private set

    /** [k] 0..1: how much speed-line there is (0 = none). [punch] 0..1 extra on launch / boost. */
    fun step(dt: Float, k: Float, punch: Float) {
        val want = (capacity * (k * k * 0.85f + punch * 0.4f)).toInt().coerceIn(0, capacity)
        active = want
        for (i in 0 until capacity) {
            if (i >= want) { alpha[i] = 0f; age[i] = life[i]; continue }
            age[i] += dt
            if (age[i] >= life[i]) spawn(i, k, punch)
            val t = age[i] / life[i]
            // snap in, linger, fade
            alpha[i] = (if (t < 0.15f) t / 0.15f else 1f - (t - 0.15f) / 0.85f).coerceIn(0f, 1f)
        }
    }

    private fun spawn(i: Int, k: Float, punch: Float) {
        angle[i] = rnd.nextFloat() * (2f * PI.toFloat())
        width[i] = 0.004f + rnd.nextFloat() * (0.006f + 0.008f * k)
        val deep = (k * 0.75f + punch * 0.25f).coerceIn(0f, 1f)
        reach[i] = (0.92f - 0.42f * deep + (rnd.nextFloat() - 0.5f) * 0.22f).coerceIn(0.38f, 0.97f)
        tone[i] = rnd.nextInt(TONES)
        life[i] = 0.07f + rnd.nextFloat() * (0.16f - 0.06f * k)
        age[i] = rnd.nextFloat() * life[i] * 0.3f
    }

    companion object { const val TONES = 3 }
}
