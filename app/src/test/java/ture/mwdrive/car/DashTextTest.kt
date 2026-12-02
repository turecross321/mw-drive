package ture.mwdrive.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DashTextTest {
    private val technical = Regex("""\b(Hz|kHz|dB|Q|rpm|OBD|pass|low-pass|high-pass|session|source)\b""", RegexOption.IGNORE_CASE)

    @Test fun friendlyStates() {
        assertEquals("BRAKING!", DashText.friendlyState("Hard brake hit"))
        assertEquals("GEAR SHIFT!", DashText.friendlyState("Shift!"))
        assertEquals("GO GO GO!", DashText.friendlyState("Kick-in!"))
        assertEquals("MAX POWER!", DashText.friendlyState("Full throttle · MAX"))
        assertEquals("FULL GAS!", DashText.friendlyState("Full throttle"))
        assertEquals("LET'S GO", DashText.friendlyState("Pulling away"))
        assertEquals("STOPPED", DashText.friendlyState("Stopped"))
        assertEquals("CRUISING", DashText.friendlyState("Cruising"))
        assertEquals("READY", DashText.friendlyState(""))
    }

    @Test fun noTechnicalWords() {
        val labels = listOf("Hard brake hit", "Shift!", "Kick-in!", "Full throttle", "Pulling away", "Stopped", "Cruising")
        val texts = labels.flatMap { listOf(DashText.friendlyState(it), DashText.explain(it)) } +
            listOf("OBD", "Simulator", "Demo", "-").flatMap { src ->
                listOf(true, false).flatMap { conn ->
                    listOf("Off", "Connecting…", "Disconnected: timeout on 010D", "Connected (fast mode)").flatMap { st ->
                        DashText.carRow(src, conn, st, 72f).toList() + DashText.carBadge(src, conn).second
                    }
                }
            } +
            listOf("", "Off", "Active on Spotify (session 3481, dumpsys)", "Waiting for Spotify to play…",
                "Couldn't attach to session 12: x", "Using the global output (may have no effect)",
                "Lost control of Spotify's audio (another equalizer app?) — retrying").map { DashText.musicLine(it) }
        for (t in texts) assertFalse(technical.containsMatchIn(t), "technical word in \"$t\"")
    }

    @Test fun carTexts() {
        assertEquals(true to "Car connected", DashText.carBadge("OBD", true))
        assertEquals(false to "Car not connected", DashText.carBadge("-", false))
        assertEquals(true to "Demo drive", DashText.carBadge("Demo", false))
        assertEquals("Car connected" to "72 km/h", DashText.carRow("OBD", true, "Connected", 72f))
        assertTrue(DashText.carRow("-", false, "Off", 0f).second.contains("phone"))
        assertEquals("Music effects on", DashText.musicLine("Active on Spotify (session 3481, dumpsys)"))
    }

    @Test fun placeholdersNeverBlank() {
        assertEquals("Nothing playing" to "Start a song in Spotify", DashText.nowPlaying("", ""))
        assertEquals("Song" to "Artist", DashText.nowPlaying("Song", "Artist"))
        // no notification access: say so, even if a stale title is around
        assertEquals(DashText.NO_ACCESS, DashText.nowPlaying("", "", trackAccess = false))
        assertEquals(DashText.NO_ACCESS, DashText.nowPlaying("Song", "Artist", trackAccess = false))
        // no effect access: the car's home screen warns instead of the normal "Stopped" line
        assertEquals(DashText.NO_EFFECT_ACCESS, DashText.homeStatus(effectAccess = false))
        assertEquals("Stopped", DashText.homeStatus(effectAccess = true).first)
        assertEquals("—", DashText.readout(null))
        assertEquals("abcd…", DashText.shorten("abcdefgh", 5))
    }
}
