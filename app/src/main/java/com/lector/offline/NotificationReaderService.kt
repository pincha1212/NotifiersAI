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
import java.util.Locale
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
    private const val MAX_HISTORY_SIZE = 10

    private val _history = MutableStateFlow<List<ReadNotification>>(emptyList())
    val history: StateFlow<List<ReadNotification>> = _history.asStateFlow()

    private val _isReadingEnabled = MutableStateFlow(true)
    val isReadingEnabled: StateFlow<Boolean> = _isReadingEnabled.asStateFlow()

    private val _isListenerConnected = MutableStateFlow(false)
    val isListenerConnected: StateFlow<Boolean> = _isListenerConnected.asStateFlow()

    fun syncPreferences(context: Context) {
        val enabled = isReadingEnabledPersisted(context)
        _isReadingEnabled.value = enabled
    }

    fun isReadingEnabledPersisted(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_READING_ENABLED, true)
    }

    fun setReadingEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_READING_ENABLED, enabled).apply()
        _isReadingEnabled.value = enabled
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
    private val pendingUtterances = mutableListOf<String>()
    private val utteranceCounter = AtomicLong(0L)

    private var lastSignature: String? = null
    private var lastPostedAtMillis: Long = 0L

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
            @Suppress("DEPRECATION")
            val spanishLocale = Locale("es", "ES")
            val langResult = engine.setLanguage(spanishLocale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                engine.setLanguage(Locale.getDefault())
            }
            isTtsReady = true
            flushPendingUtterances()
        } else {
            isTtsReady = false
            synchronized(pendingUtterances) {
                pendingUtterances.clear()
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

        val spokenText = buildSpokenMessage(appName = appName, title = title, body = bodyText)
        enqueueSpeech(spokenText)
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

    private fun buildSpokenMessage(appName: String, title: String, body: String): String {
        return buildString {
            append("Notificación de ")
            append(appName)
            if (title.isNotBlank() && !title.equals(appName, ignoreCase = true)) {
                append(". ")
                append(title)
            }
            append(". ")
            append(body)
        }
    }

    private fun enqueueSpeech(message: String) {
        if (!isTtsReady) {
            synchronized(pendingUtterances) {
                pendingUtterances.add(message)
            }
            return
        }
        speakWithQueueAdd(message)
    }

    private fun flushPendingUtterances() {
        val itemsToSpeak: List<String>
        synchronized(pendingUtterances) {
            itemsToSpeak = pendingUtterances.toList()
            pendingUtterances.clear()
        }
        itemsToSpeak.forEach { speakWithQueueAdd(it) }
    }

    private fun speakWithQueueAdd(message: String) {
        val utteranceId = "lector_notif_${utteranceCounter.incrementAndGet()}"
        textToSpeech?.speak(message, TextToSpeech.QUEUE_ADD, null, utteranceId)
    }

    override fun onDestroy() {
        NotificationReaderStore.setListenerConnected(false)
        synchronized(pendingUtterances) {
            pendingUtterances.clear()
        }
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
        isTtsReady = false
        super.onDestroy()
    }

    companion object {
        private const val DUPLICATE_WINDOW_MS = 2000L
    }
}
