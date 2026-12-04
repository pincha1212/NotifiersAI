package com.lector.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechHumanizerTest {

    @Test
    fun `cleanTextForSpeech normalizes urls emails and abbreviations`() {
        val raw = "Hola msg de info aprox. 10 min https://example.com/a/b"
        val cleaned = SpeechHumanizer.cleanTextForSpeech(raw)

        assertFalse(cleaned.contains("https://"))
        assertTrue(cleaned.contains("un enlace web"))
        assertTrue(cleaned.contains("mensaje"))
        assertTrue(cleaned.contains("información"))
        assertTrue(cleaned.contains("aproximadamente"))
        assertTrue(cleaned.contains("minutos"))
    }

    @Test
    fun `buildNaturalSegments creates conversational lead and pause for messaging apps`() {
        val segments = SpeechHumanizer.buildNaturalSegments(
            appName = "WhatsApp",
            title = "Sofía",
            body = "Llego en 5 min.",
            naturalPhrasing = true,
            isFollowUpFromSameApp = false
        )

        val spoken = segments.filterIsInstance<SpeechSegment.Spoken>().map { it.text }
        val pauses = segments.filterIsInstance<SpeechSegment.Pause>()

        assertEquals("En WhatsApp, Sofía te escribió:", spoken.first())
        assertEquals("Llego en 5 minutos.", spoken.last())
        assertTrue(pauses.isNotEmpty())
    }

    @Test
    fun `buildNaturalSegments avoids repeating app boilerplate on follow up`() {
        val segments = SpeechHumanizer.buildNaturalSegments(
            appName = "Telegram",
            title = "Carlos",
            body = "¿Ya saliste?",
            naturalPhrasing = true,
            isFollowUpFromSameApp = true
        )

        val spoken = segments.filterIsInstance<SpeechSegment.Spoken>().map { it.text }
        assertEquals("También en Telegram, Carlos:", spoken.first())
    }
}
