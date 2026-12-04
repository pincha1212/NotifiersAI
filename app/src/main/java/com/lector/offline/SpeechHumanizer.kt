package com.lector.offline

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

data class VoiceSettings(
    val speechRate: Float = DEFAULT_SPEECH_RATE,
    val pitch: Float = DEFAULT_PITCH,
    val naturalPhrasing: Boolean = true,
    val selectedVoiceName: String? = null
) {
    companion object {
        const val DEFAULT_SPEECH_RATE = 0.96f
        const val DEFAULT_PITCH = 1.02f
    }
}

data class OfflineVoiceOption(
    val name: String,
    val displayLabel: String,
    val localeTag: String,
    val quality: Int
)

sealed interface SpeechSegment {
    data class Spoken(val text: String) : SpeechSegment
    data class Pause(val durationMillis: Long) : SpeechSegment
}

object SpeechHumanizer {

    private val urlRegex = Regex("""https?://\S+|www\.\S+""", RegexOption.IGNORE_CASE)
    private val emailRegex = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val repeatedPunctuationRegex = Regex("""([!?.,;:])\1{2,}""")
    private val decorativeSymbolsRegex = Regex("""[*_~`|•●▪▫▶►◆◇★☆✔✓✕✖️🔥💯✨🎉🥳👍👏❤️🙏🤣😂😭😍🥰😘😊]+""")
    private val multiSpaceRegex = Regex("""\s{2,}""")
    private val mentionRegex = Regex("""@([A-Za-z0-9_.-]+)""")
    private val hashtagRegex = Regex("""#([A-Za-z0-9_áéíóúñÁÉÍÓÚÑ]+)""")

    private val abbreviations = listOf(
        Regex("""\baprox\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "aproximadamente",
        Regex("""\bUd\.?(?=\s|$)""") to "usted",
        Regex("""\bUds\.?(?=\s|$)""") to "ustedes",
        Regex("""\bsr\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "señor",
        Regex("""\bsra\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "señora",
        Regex("""\bdr\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "doctor",
        Regex("""\bdra\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "doctora",
        Regex("""\btel\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "teléfono",
        Regex("""\binfo\b""", RegexOption.IGNORE_CASE) to "información",
        Regex("""\bmsg\b""", RegexOption.IGNORE_CASE) to "mensaje",
        Regex("""\bmin\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "minutos",
        Regex("""\bhs\.?(?=\s|$)""", RegexOption.IGNORE_CASE) to "horas",
        Regex("""\bq\b""", RegexOption.IGNORE_CASE) to "que",
        Regex("""\bporfa\b""", RegexOption.IGNORE_CASE) to "por favor",
        Regex("""\btmb\b""", RegexOption.IGNORE_CASE) to "también",
        Regex("""\bxq\b""", RegexOption.IGNORE_CASE) to "porque"
    )

    private val messagingHints = setOf(
        "whatsapp", "telegram", "signal", "mensajes", "messages", "messenger",
        "instagram", "discord", "slack", "teams", "viber"
    )

    private val mailHints = setOf(
        "gmail", "outlook", "correo", "mail", "spark", "proton"
    )

    fun buildNaturalSegments(
        appName: String,
        title: String,
        body: String,
        naturalPhrasing: Boolean,
        isFollowUpFromSameApp: Boolean = false
    ): List<SpeechSegment> {
        val cleanApp = cleanTextForSpeech(appName).ifBlank { appName }
        val cleanTitle = cleanTextForSpeech(title)
        val cleanBody = cleanTextForSpeech(body)

        if (!naturalPhrasing) {
            val segments = mutableListOf<SpeechSegment>()
            segments += SpeechSegment.Spoken("Notificación de $cleanApp.")
            if (cleanTitle.isNotBlank() && !cleanTitle.equals(cleanApp, ignoreCase = true)) {
                segments += SpeechSegment.Pause(140L)
                segments += SpeechSegment.Spoken("$cleanTitle.")
            }
            if (cleanBody.isNotBlank()) {
                segments += SpeechSegment.Pause(160L)
                segments += SpeechSegment.Spoken(ensureTerminalPunctuation(cleanBody))
            }
            return segments
        }

        val segments = mutableListOf<SpeechSegment>()
        val lowerApp = cleanApp.lowercase(Locale.ROOT)
        val hasDistinctTitle = cleanTitle.isNotBlank() && !cleanTitle.equals(cleanApp, ignoreCase = true)

        val leadIn = when {
            isFollowUpFromSameApp && hasDistinctTitle ->
                "También en $cleanApp, $cleanTitle:"
            isFollowUpFromSameApp ->
                "Otro aviso de $cleanApp."
            messagingHints.any { lowerApp.contains(it) } && hasDistinctTitle ->
                "En $cleanApp, $cleanTitle te escribió:"
            messagingHints.any { lowerApp.contains(it) } ->
                "Nuevo mensaje en $cleanApp."
            mailHints.any { lowerApp.contains(it) } && hasDistinctTitle ->
                "Correo en $cleanApp de $cleanTitle."
            hasDistinctTitle ->
                "Aviso de $cleanApp. $cleanTitle."
            else ->
                "Aviso de $cleanApp."
        }

        segments += SpeechSegment.Spoken(leadIn)

        if (cleanBody.isNotBlank()) {
            segments += SpeechSegment.Pause(210L)
            val clauses = splitIntoProsodicChunks(cleanBody)
            clauses.forEachIndexed { index, clause ->
                segments += SpeechSegment.Spoken(ensureTerminalPunctuation(clause))
                if (index < clauses.lastIndex) {
                    segments += SpeechSegment.Pause(150L)
                }
            }
        }

        return segments
    }

    fun cleanTextForSpeech(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.trim()
        text = urlRegex.replace(text, "un enlace web")
        text = emailRegex.replace(text, "una dirección de correo")
        text = mentionRegex.replace(text, "$1")
        text = hashtagRegex.replace(text, "$1")
        text = decorativeSymbolsRegex.replace(text, " ")
        text = repeatedPunctuationRegex.replace(text, "$1")
        abbreviations.forEach { (pattern, replacement) ->
            text = pattern.replace(text, replacement)
        }
        text = text.replace("\n", ". ")
        text = multiSpaceRegex.replace(text, " ")
        return text.trim().trimStart('.', ',', ';', ':').trim()
    }

    private fun splitIntoProsodicChunks(text: String): List<String> {
        if (text.length <= 90) return listOf(text)
        val rawParts = text.split(Regex("""(?<=[.!?])\s+"""))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return if (rawParts.isEmpty()) listOf(text) else rawParts
    }

    private fun ensureTerminalPunctuation(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return trimmed
        val lastChar = trimmed.last()
        return if (lastChar == '.' || lastChar == '!' || lastChar == '?') {
            trimmed
        } else {
            "$trimmed."
        }
    }

    fun getAvailableOfflineSpanishVoices(tts: TextToSpeech?): List<OfflineVoiceOption> {
        val voices = runCatching { tts?.voices }.getOrNull().orEmpty()
        return voices
            .asSequence()
            .filter { voice -> isUsableOfflineSpanishVoice(voice) }
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenBy { it.latency }
                    .thenByDescending { it.locale.country.equals("ES", ignoreCase = true) }
                    .thenBy { it.name }
            )
            .mapIndexed { index, voice ->
                val qualityText = when {
                    voice.quality >= Voice.QUALITY_VERY_HIGH -> "Alta definición"
                    voice.quality >= Voice.QUALITY_HIGH -> "Alta calidad"
                    else -> "Estándar"
                }
                val region = voice.locale.displayCountry.ifBlank { voice.locale.toLanguageTag() }
                OfflineVoiceOption(
                    name = voice.name,
                    displayLabel = "Voz ${index + 1} · $region ($qualityText)",
                    localeTag = voice.locale.toLanguageTag(),
                    quality = voice.quality
                )
            }
            .distinctBy { it.name }
            .toList()
    }

    fun applyBestVoiceAndProsody(
        tts: TextToSpeech,
        settings: VoiceSettings
    ): String {
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
        val offlineSpanishVoices = voices
            .filter { isUsableOfflineSpanishVoice(it) }
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenBy { it.latency }
                    .thenByDescending { it.locale.country.equals("ES", ignoreCase = true) }
            )

        val chosenVoice = settings.selectedVoiceName?.let { preferredName ->
            offlineSpanishVoices.firstOrNull { it.name == preferredName }
        } ?: offlineSpanishVoices.firstOrNull()

        val activeLabel: String = if (chosenVoice != null) {
            tts.voice = chosenVoice
            chosenVoice.locale.toLanguageTag()
        } else {
            @Suppress("DEPRECATION")
            val spanishLocale = Locale("es", "ES")
            val langResult = tts.setLanguage(spanishLocale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                val fallback = Locale.getDefault()
                tts.setLanguage(fallback)
                fallback.toLanguageTag()
            } else {
                spanishLocale.toLanguageTag()
            }
        }

        tts.setSpeechRate(settings.speechRate.coerceIn(0.70f, 1.35f))
        tts.setPitch(settings.pitch.coerceIn(0.80f, 1.20f))
        return activeLabel
    }

    private fun isUsableOfflineSpanishVoice(voice: Voice): Boolean {
        if (voice.isNetworkConnectionRequired) return false
        val notInstalled = voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
        if (notInstalled) return false
        return voice.locale.language.equals("es", ignoreCase = true)
    }
}
