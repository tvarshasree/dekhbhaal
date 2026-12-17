package com.dekhbhaal.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the Hindi/English requirement and the "never claim a confirmed power failure" rule.
 * Unit tests run with the module directory (android/app) as the working directory.
 */
class StringResourcesTest {

    private data class Res(val value: String, val translatable: Boolean)

    private fun load(path: String): Map<String, Res> {
        val file = File(path)
        assertTrue("Missing $path", file.exists())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val el = nodes.item(i) as Element
            el.getAttribute("name") to Res(el.textContent, el.getAttribute("translatable") != "false")
        }
    }

    private val english = load("src/main/res/values/strings.xml")
    private val hindi = load("src/main/res/values-hi/strings.xml")

    @Test
    fun everyTranslatableEnglishStringHasHindi() {
        val missing = english.filterValues { it.translatable }.keys - hindi.keys
        assertTrue("Missing Hindi strings: $missing", missing.isEmpty())
    }

    @Test
    fun hindiHasNoExtraOrUntranslatableKeys() {
        val extra = hindi.keys - english.filterValues { it.translatable }.keys
        assertTrue("Hindi keys not in English (or marked translatable=false): $extra", extra.isEmpty())
    }

    @Test
    fun noStringIsBlank() {
        val blank = (english + hindi.mapKeys { "hi:${it.key}" }).filterValues { it.value.isBlank() }.keys
        assertTrue("Blank strings: $blank", blank.isEmpty())
    }

    @Test
    fun formatArgumentsMatch() {
        val placeholder = Regex("%(\\d+\\$)?[sdf]")
        for ((key, en) in english) {
            val hi = hindi[key] ?: continue
            assertEquals(
                "Format arguments differ for '$key'",
                placeholder.findAll(en.value).map { it.value }.sorted().toList(),
                placeholder.findAll(hi.value).map { it.value }.sorted().toList(),
            )
        }
    }

    @Test
    fun noStringClaimsAConfirmedPowerFailure() {
        val forbidden = listOf(
            "power failure", "power cut", "power outage", "mains failure", "power is off",
            "बिजली चली गई", "बिजली कट गई", "बिजली कटौती हुई",
        )
        val offenders = (english + hindi.mapKeys { "hi:${it.key}" }).filter { (_, res) ->
            forbidden.any { res.value.contains(it, ignoreCase = true) }
        }.keys
        assertTrue("Strings claiming a confirmed power failure: $offenders", offenders.isEmpty())
    }
}
