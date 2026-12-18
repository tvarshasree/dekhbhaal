package com.dekhbhaal.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Non-negotiable: the shed phone never produces an alarm sound. The shed code and the local
 * database layer must not reference any API that plays sound, vibrates or posts notifications.
 * (P0-3 adds the shed's silent status notification; that file will get its own sound == null test.)
 */
class ShedSilenceTest {

    private val forbidden = listOf(
        "MediaPlayer", "SoundPool", "Ringtone", "ToneGenerator", "AudioTrack", "AudioManager",
        "Vibrator", "VibrationEffect", "NotificationManager", "NotificationCompat", "NotificationChannel",
    )

    private val roots = listOf(
        "src/main/java/com/dekhbhaal/app/shed",
        "src/main/java/com/dekhbhaal/app/data/db",
    )

    @Test
    fun shedCodeHasNoSoundVibrationOrNotificationApis() {
        val files = roots.map(::File).flatMap { root ->
            assertTrue("missing source root $root", root.isDirectory)
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        }
        assertTrue("no shed sources found", files.isNotEmpty())
        val offenders = files.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                val code = line.substringBefore("//")
                forbidden.firstOrNull { Regex("""\b$it\b""").containsMatchIn(code) }
                    ?.let { "${file.path}:${i + 1}: $it" }
            }
        }
        assertTrue("Shed code must stay silent:\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }
}
