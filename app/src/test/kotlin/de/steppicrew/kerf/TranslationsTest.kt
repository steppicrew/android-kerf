package de.steppicrew.kerf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the translations. A missing key falls back to English without a word, a stale one is
 * left over from a rename, and a lost placeholder crashes or shows the wrong value at run time.
 * Every language is complete: strings.xml and privacy.xml alike.
 */
class TranslationsTest {
    private val res = File("src/main/res")
    private val files = listOf("strings.xml", "privacy.xml")

    private val stringPattern = Regex("""<string name="([^"]+)"([^>]*)>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
    private val placeholder = Regex("""%\d+\$[sd]""")

    private fun strings(file: File): Map<String, String> =
        stringPattern
            .findAll(file.readText())
            .filterNot { "translatable=\"false\"" in it.groupValues[2] }
            .associate { it.groupValues[1] to it.groupValues[3] }

    private fun languageFolders(): List<File> =
        res
            .listFiles()
            .orEmpty()
            .filter { it.name.startsWith("values-") && File(it, "strings.xml").exists() }
            .sortedBy { it.name }

    @Test
    fun `every language has exactly the default keys, with the same placeholders`() {
        for (name in files) {
            val defaults = strings(File(res, "values/$name"))
            for (folder in languageFolders()) {
                val file = File(folder, name)
                assertTrue("${folder.name} lacks $name", file.exists())
                val translated = strings(file)
                assertEquals("${folder.name}/$name: missing keys", emptySet<String>(), defaults.keys - translated.keys)
                assertEquals("${folder.name}/$name: unknown or untranslatable keys", emptySet<String>(), translated.keys - defaults.keys)
                for ((key, text) in defaults) {
                    val expected = placeholder.findAll(text).map { it.value }.toSortedSet()
                    val actual = placeholder.findAll(translated.getValue(key)).map { it.value }.toSortedSet()
                    assertEquals("${folder.name}/$name: placeholders of $key", expected, actual)
                }
            }
        }
    }

    @Test
    fun `the language lists agree with the translations`() {
        val folders = languageFolders().map { it.name.removePrefix("values-") }.toSet()
        val config =
            Regex("""<locale android:name="([^"]+)"""")
                .findAll(File(res, "xml/locales_config.xml").readText())
                .map { it.groupValues[1].replace("-", "-r") }
                .toSet()
        assertEquals("locales_config.xml vs values-* folders", folders + "en", config)
        val build = File("build.gradle.kts").readText()
        val filters = Regex("""localeFilters \+=\s*listOf\(([^)]*)\)""").find(build)!!.groupValues[1]
        val listed = Regex("\"([^\"]+)\"").findAll(filters).map { it.groupValues[1] }.toSet()
        assertEquals("localeFilters vs values-* folders", folders + "en", listed)
    }
}
