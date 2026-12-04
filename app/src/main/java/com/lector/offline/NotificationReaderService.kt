package com.lector.offline

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class ReadNotification(
    val id: String,
    val appName: String,
    val packageName: String,
    val title: String,
    val text: String,
    val timestampMillis: Long
)

object NotificationReaderStore {
    private const val PREFS_NAME = "lector_offline_prefs"
    private const val KEY_READING_ENABLED = "reading_enabled"
    private const val KEY_SPEECH_RATE = "voice_speech_rate"
    private const val KEY_PITCH = "voice_pitch"
    private const val KEY_NATURAL_PHRASING = "voice_natural_phrasing"
    private const val KEY_SELECTED_VOICE = "voice_selected_name"
    private const val MAX_HISTORY_SIZE = 10

    private val _history = MutableStateFlow<List<ReadNotification>>(emptyList())
    val history: StateFlow<List<ReadNotification>> = _history.asStateFlow()

    private val _isReadingEnabled = MutableStateFlow(true)
    val isReadingEnabled: StateFlow<Boolean> = _isReadingEnabled.asStateFlow()

    private val _isListenerConnected = MutableStateFlow(false)
    val isListenerConnected: StateFlow<Boolean> = _isListenerConnected.asStateFlow()

    private val _voiceSettings = MutableStateFlow(VoiceSettings())
    val voiceSettings: StateFlow<VoiceSettings> = _voiceSettings.asStateFlow()

    fun syncPreferences(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _isReadingEnabled.value = prefs.getBoolean(KEY_READING_ENABLED, true)
        _voiceSettings.value = VoiceSettings(
            speechRate = prefs.getFloat(KEY_SPEECH_RATE, VoiceSettings.DEFAULT_SPEECH_RATE),
            pitch = prefs.getFloat(KEY_PITCH, VoiceSettings.DEFAULT_PITCH),
            naturalPhrasing = prefs.getBoolean(KEY_NATURAL_PHRASING, true),
            selectedVoiceName = prefs.getString(KEY_SELECTED_VOICE, null)
        )
    }

    fun isReadingEnabledPersisted(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_READING_ENABLED, true)
    }

    fun getVoiceSettingsPersisted(context: Context): VoiceSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return VoiceSettings(
            speechRate = prefs.getFloat(KEY_SPEECH_RATE, VoiceSettings.DEFAULT_SPEECH_RATE),
            pitch = prefs.getFloat(KEY_PITCH, VoiceSettings.DEFAULT_PITCH),
            naturalPhrasing = prefs.getBoolean(KEY_NATURAL_PHRASING, true),
            selectedVoiceName = prefs.getString(KEY_SELECTED_VOICE, null)
        )
    }

    fun setReadingEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_READING_ENABLED, enabled).apply()
        _isReadingEnabled.value = enabled
    }

    fun setSpeechRate(context: Context, rate: Float) {
        val clamped = rate.coerceIn(0.70f, 1.35f)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putFloat(KEY_SPEECH_RATE, clamped).apply()
        _voiceSettings.update { it.copy(speechRate = clamped) }
    }

    fun setPitch(context: Context, pitch: Float) {
        val clamped = pitch.coerceIn(0.80f, 1.20f)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putFloat(KEY_PITCH, clamped).apply()
        _voiceSettings.update { it.copy(pitch = clamped) }
    }

    fun setNaturalPhrasing(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_NATURAL_PHRASING, enabled).apply()
        _voiceSettings.update { it.copy(naturalPhrasing = enabled) }
    }

    fun setSelectedVoiceName(context: Context, voiceName: String?) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (voiceName == null) remove(KEY_SELECTED_VOICE)
            else putString(KEY_SELECTED_VOICE, voiceName)
        }.apply()
        _voiceSettings.update { it.copy(selectedVoiceName = voiceName) }
    }

    fun setListenerConnected(connected: Boolean) {
        _isListenerConnected.value = connected
    }

    fun recordNotification(entry: ReadNotification) {
        _history.update { current ->
            (listOf(entry) + current).take(MAX_HISTORY_SIZE)
        }
    }

    fun clearHistory() {
        _history.value = emptyList()
    }
}

class NotificationReaderService : NotificationListenerService(), TextToSpeech.OnInitListener {

    private var textToSpeech: TextToSpeech? = null
    private var isTtsReady = false
    private val pendingSegments = mutableListOf<List<SpeechSegment>>()
    private val utteranceCounter = AtomicLong(0L)

    private var lastSignature: String? = null
    private var lastPostedAtMillis: Long = 0L
    private var lastAppPackage: String? = null
    private var lastAppSpokenAtMillis: Long = 0L

    override fun onCreate() {
        super.onCreate()
        NotificationReaderStore.syncPreferences(applicationContext)
        textToSpeech = TextToSpeech(applicationContext, this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationReaderStore.syncPreferences(applicationContext)
        NotificationReaderStore.setListenerConnected(true)
    }

    override fun onListenerDisconnected() {
        NotificationReaderStore.setListenerConnected(false)
        super.onListenerDisconnected()
    }

    override fun onInit(status: Int) {
        val engine = textToSpeech ?: return
        if (status == TextToSpeech.SUCCESS) {
            val settings = NotificationReaderStore.getVoiceSettingsPersisted(applicationContext)
            SpeechHumanizer.applyBestVoiceAndProsody(engine, settings)
            isTtsReady = true
            flushPendingSegments()
        } else {
            isTtsReady = false
            synchronized(pendingSegments) {
                pendingSegments.clear()
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (!NotificationReaderStore.isReadingEnabledPersisted(applicationContext)) return
        if (sbn.packageName == packageName) return

        val notification = sbn.notification ?: return

        // Descartar notificaciones persistentes / en curso
        if (sbn.isOngoing || (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) {
            return
        }

        // Descartar resúmenes de grupo
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
            return
        }

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()
            ?.trim()
            .orEmpty()

        val standardText = extras.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()
            ?.trim()
            .orEmpty()

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?.toString()
            ?.trim()
            .orEmpty()

        val bodyText = standardText.ifBlank { bigText }

        // Descartar notificaciones con texto vacío
        if (bodyText.isBlank()) return

        val now = System.currentTimeMillis()
        val signature = "${sbn.packageName}|$title|$bodyText"
        if (signature == lastSignature && (now - lastPostedAtMillis) < DUPLICATE_WINDOW_MS) {
            return
        }
        lastSignature = signature
        lastPostedAtMillis = now

        val isFollowUp = sbn.packageName == lastAppPackage &&
            (now - lastAppSpokenAtMillis) < FOLLOW_UP_WINDOW_MS
        lastAppPackage = sbn.packageName
        lastAppSpokenAtMillis = now

        val appName = resolveAppName(sbn.packageName)

        NotificationReaderStore.recordNotification(
            ReadNotification(
                id = UUID.randomUUID().toString(),
                appName = appName,
                packageName = sbn.packageName,
                title = title,
                text = bodyText,
                timestampMillis = now
            )
        )

        val settings = NotificationReaderStore.getVoiceSettingsPersisted(applicationContext)
        val segments = SpeechHumanizer.buildNaturalSegments(
            appName = appName,
            title = title,
            body = bodyText,
            naturalPhrasing = settings.naturalPhrasing,
            isFollowUpFromSameApp = isFollowUp
        )
        enqueueSegments(segments)
    }

    private fun resolveAppName(targetPackage: String): String {
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    targetPackage,
                    PackageManager.ApplicationInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(targetPackage, 0)
            }
            packageManager.getApplicationLabel(appInfo).toString().ifBlank { targetPackage }
        } catch (_: PackageManager.NameNotFoundException) {
            targetPackage
        }
    }

    private fun enqueueSegments(segments: List<SpeechSegment>) {
        if (!isTtsReady) {
            synchronized(pendingSegments) {
                pendingSegments.add(segments)
            }
            return
        }
        speakSegmentsWithQueueAdd(segments)
    }

    private fun flushPendingSegments() {
        val queued: List<List<SpeechSegment>>
        synchronized(pendingSegments) {
            queued = pendingSegments.toList()
            pendingSegments.clear()
        }
        queued.forEach { speakSegmentsWithQueueAdd(it) }
    }

    private fun speakSegmentsWithQueueAdd(segments: List<SpeechSegment>) {
        val engine = textToSpeech ?: return
        val settings = NotificationReaderStore.getVoiceSettingsPersisted(applicationContext)
        SpeechHumanizer.applyBestVoiceAndProsody(engine, settings)

        segments.forEach { segment ->
            val utteranceId = "lector_notif_${utteranceCounter.incrementAndGet()}"
            when (segment) {
                is SpeechSegment.Spoken -> {
                    engine.speak(segment.text, TextToSpeech.QUEUE_ADD, null, utteranceId)
                }
                is SpeechSegment.Pause -> {
                    engine.playSilentUtterance(
                        segment.durationMillis,
                        TextToSpeech.QUEUE_ADD,
                        utteranceId
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        NotificationReaderStore.setListenerConnected(false)
        synchronized(pendingSegments) {
            pendingSegments.clear()
        }
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
        isTtsReady = false
        super.onDestroy()
    }

    companion object {
        private const val DUPLICATE_WINDOW_MS = 2000L
        private const val FOLLOW_UP_WINDOW_MS = 25_000L
    }
}
