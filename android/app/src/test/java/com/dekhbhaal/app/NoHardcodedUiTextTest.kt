package com.dekhbhaal.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Lint's HardcodedText only checks XML layouts. This catches string literals passed to
 * Compose text parameters, so every visible word goes through strings.xml (and gets Hindi).
 */
class NoHardcodedUiTextTest {

    private val patterns = listOf(
        Regex("""\bText\(\s*"[^"]*[A-Za-zऀ-ॿ]"""),
        Regex("""\b(text|title|message|description|label|contentDescription)\s*=\s*"[^"]*[A-Za-zऀ-ॿ]"""),
    )

    @Test
    fun composeCodeHasNoLiteralUiText() {
        val offenders = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { i, line ->
                    val code = line.substringBefore("//")
                    if (patterns.any { it.containsMatchIn(code) }) "${file.path}:${i + 1}: ${line.trim()}" else null
                }
            }
            .toList()
        assertTrue("Hard-coded UI text found:\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }
}
