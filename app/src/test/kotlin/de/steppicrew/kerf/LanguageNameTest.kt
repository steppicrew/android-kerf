package de.steppicrew.kerf

import de.steppicrew.kerf.ui.languageName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class LanguageNameTest {
    @Test
    fun `codes become names, bibliographic ones too`() {
        assertEquals("German", languageName("ger", Locale.ENGLISH))
        assertEquals("Deutsch", languageName("deu", Locale.GERMAN))
        assertEquals("Französisch", languageName("fre", Locale.GERMAN))
        assertEquals("English", languageName("eng", Locale.ENGLISH))
        assertEquals("Portuguese (Brazil)", languageName("pt-BR", Locale.ENGLISH))
    }

    @Test
    fun `unknown codes stay, missing ones are null`() {
        assertEquals("qaa", languageName("qaa", Locale.ENGLISH))
        assertNull(languageName(null, Locale.ENGLISH))
    }
}
