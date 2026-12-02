package ture.mwdrive.car

/**
 * Words for the Android Auto dashboard: plain, friendly, never technical (a child should get it).
 * Pure so it can be unit-tested.
 */
object DashText {
    /** FxDebug.source while demo mode drives the engine. */
    const val DEMO = "Demo"

    /** Live driving numbers are only meaningful when they come from the car (or the phone's test drive / demo). */
    fun hasDriveData(source: String) = source == "OBD" || source == "Simulator" || source == DEMO

    /** Big state word on the screen, from the FX brain's label. */
    fun friendlyState(label: String): String = when {
        label.contains("brake", ignoreCase = true) -> "BRAKING!"
        label.startsWith("Shift", ignoreCase = true) -> "GEAR SHIFT!"
        label.startsWith("Kick", ignoreCase = true) -> "GO GO GO!"
        label.contains("MAX", ignoreCase = false) -> "MAX POWER!"
        label.startsWith("Full throttle", ignoreCase = true) -> "FULL GAS!"
        label.startsWith("Pulling", ignoreCase = true) -> "LET'S GO"
        label.startsWith("Stopped", ignoreCase = true) -> "STOPPED"
        label.startsWith("Cruising", ignoreCase = true) -> "CRUISING"
        label.isBlank() -> "READY"
        else -> label.uppercase()
    }

    /** One short sentence about what the music is doing right now. */
    fun explain(label: String): String = when (friendlyState(label)) {
        "BRAKING!" -> "The music goes quiet while you brake"
        "GEAR SHIFT!" -> "The music punches with every gear"
        "GO GO GO!", "FULL GAS!", "MAX POWER!" -> "The music roars with the engine"
        "LET'S GO" -> "The music wakes up as you speed up"
        "STOPPED" -> "The music rests while you wait"
        "CRUISING" -> "The music is playing normally"
        else -> "The music follows your driving"
    }

    /** Car connection badge: (lit?, text). */
    fun carBadge(source: String, connected: Boolean): Pair<Boolean, String> = when {
        source == DEMO -> true to "Demo drive"
        source == "Simulator" -> true to "Test drive"
        connected -> true to "Car connected"
        else -> false to "Car not connected"
    }

    /** Pane row about the car: title + text. */
    fun carRow(source: String, connected: Boolean, obdStatus: String, speedKmh: Float): Pair<String, String> = when {
        source == DEMO -> "Demo drive" to "Pretend driving · ${speedKmh.toInt()} km/h"
        source == "Simulator" -> "Test drive" to "Driving on the phone · ${speedKmh.toInt()} km/h"
        connected -> "Car connected" to "${speedKmh.toInt()} km/h"
        obdStatus.isBlank() || obdStatus == "Off" -> "Car not connected" to "Pick your car's adapter in MW Drive on the phone"
        obdStatus.startsWith("Connecting") || obdStatus.startsWith("Looking") -> "Connecting to the car…" to "Make sure the engine is on"
        else -> "Car not connected" to "Trying again…"
    }

    /** The Spotify effect status in plain words. */
    fun musicLine(status: String): String = when {
        status.isBlank() || status == "Off" || status == "Not set up" -> "Open MW Drive on your phone to set up"
        status.startsWith("Active") -> "Music effects on"
        status.startsWith("Waiting") -> "Play a song in Spotify"
        status.contains("isn't installed") -> "Spotify isn't installed"
        status.startsWith("Lost control") -> "Another app is using the music, trying again"
        status.contains("global output") -> "Music effects may not work, check the phone"
        status.startsWith("Couldn't") -> "Music effects paused, trying again"
        else -> "Music effects starting…"
    }

    fun nowPlaying(title: String, artist: String, trackAccess: Boolean = true): Pair<String, String> {
        // without notification access we can't see Spotify at all: say so, never "Nothing playing"
        if (!trackAccess) return NO_ACCESS
        val t = title.trim()
        if (t.isEmpty() || t == "Nothing playing") return "Nothing playing" to "Start a song in Spotify"
        return t to (if (artist.isBlank()) "Spotify" else artist.trim())
    }

    val NO_ACCESS = "Can't see what's playing" to "Turn on track info access in the MW Drive phone app"
    val NO_EFFECT_ACCESS = "Music effects can't run" to "Effect access is missing: finish setup in the MW Drive phone app"

    /** Second line of the car's home screen: a missing-setup warning first, else what Play does. */
    fun homeStatus(effectAccess: Boolean): Pair<String, String> =
        if (!effectAccess) NO_EFFECT_ACCESS else "Stopped" to "Play starts the visualizer and the music effects"

    fun readout(value: Float?): String = if (value == null) "—" else value.toInt().toString()

    fun shorten(s: String, max: Int): String {
        val one = s.replace('\n', ' ').trim()
        return if (one.length <= max) one else one.take(max - 1).trimEnd() + "…"
    }
}
