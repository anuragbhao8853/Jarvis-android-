package app.voicehelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Foreground microphone service that stays active with the screen locked,
 * listens for "Hey Jarvis", parses commands via the server API, and launches
 * apps or WhatsApp messages directly.
 */
class JarvisVoiceService : Service(), TextToSpeech.OnInitListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var awaitingCommand = false
    private var running = false

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
        acquirePartialWakeLock()
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) {
            running = true
            startListening()
        }
        return START_STICKY
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
        }
    }

    private fun startForegroundCompat() {
        val channelId = "jarvis_voice_channel"
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Jarvis Voice Control",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Jarvis is listening")
            .setContentText("Say \"Hey Jarvis\" followed by a command")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquirePartialWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis::VoiceLock").apply {
            acquire(10 * 60 * 60 * 1000L) // Up to 10 hours
        }
    }

    private fun wakeScreenBriefly() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val screenLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "Jarvis::WakeScreen"
        )
        screenLock.acquire(4_000L)
    }

    private fun startListening() {
        if (!running || !SpeechRecognizer.isRecognitionAvailable(this)) return

        mainHandler.post {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(listener)
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                }
                startListening(intent)
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val heard = matches?.firstOrNull()?.trim().orEmpty()
            handleTranscript(heard)
            restartSoon()
        }

        override fun onError(error: Int) {
            restartSoon(650L)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun restartSoon(delayMs: Long = 300L) {
        if (!running) return
        mainHandler.postDelayed({ startListening() }, delayMs)
    }

    private fun handleTranscript(raw: String) {
        if (raw.isEmpty()) return
        val lower = raw.lowercase(Locale.ROOT)

        if (awaitingCommand) {
            awaitingCommand = false
            processCommand(raw)
            return
        }

        val wakeIdx = lower.indexOf("hey jarvis")
        if (wakeIdx >= 0) {
            wakeScreenBriefly()
            val remainder = raw.substring(wakeIdx + "hey jarvis".length).trim(' ', ',', '.')
            if (remainder.length >= 2) {
                processCommand(remainder)
            } else {
                awaitingCommand = true
                speak("Yes, I am listening.")
            }
        }
    }

    private fun processCommand(command: String) {
        worker.execute {
            val serverResult = callServerCommandApi(command)
            if (serverResult != null) {
                mainHandler.post { executeParsedIntent(serverResult) }
            } else {
                mainHandler.post { executeLocalFallback(command) }
            }
        }
    }

    private fun callServerCommandApi(command: String): JSONObject? {
        return try {
            val url = URL("$SERVER_BASE_URL/api/command")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 7_000
                readTimeout = 10_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }

            val payload = JSONObject().put("command", command).toString()
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun executeParsedIntent(data: JSONObject) {
        val intentType = data.optString("intent")
        val reply = data.optString("reply", "Done.")

        when (intentType) {
            "whatsapp_message" -> {
                val name = data.optString("contactName")
                val phone = data.optString("phoneNumber").ifBlank { findContactPhone(name) }
                val message = data.optString("message")
                sendWhatsApp(phone, message)
            }

            "open_app" -> {
                val appName = data.optString("appName")
                val appUrl = data.optString("appUrl")
                if (!openInstalledApp(appName) && appUrl.startsWith("http")) {
                    openUrl(appUrl)
                }
            }

            "make_call" -> {
                val name = data.optString("contactName")
                val phone = data.optString("phoneNumber").ifBlank { findContactPhone(name) }
                if (phone.isNotBlank()) {
                    val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$phone"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(callIntent)
                }
            }

            "set_timer" -> {
                val secs = data.optInt("durationSeconds", 60)
                val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(timerIntent)
            }

            "youtube_search" -> {
                val q = Uri.encode(data.optString("query"))
                openUrl("https://www.youtube.com/results?search_query=$q")
            }

            "maps_search" -> {
                val q = Uri.encode(data.optString("query"))
                openUrl("https://www.google.com/maps/search/?api=1&query=$q")
            }

            "web_search" -> {
                val q = Uri.encode(data.optString("query"))
                openUrl("https://www.google.com/search?q=$q")
            }
        }

        speak(reply)
    }

    private fun executeLocalFallback(command: String) {
        val lower = command.lowercase(Locale.ROOT)
        if (lower.startsWith("open ")) {
            val target = command.substring(5).trim()
            if (openInstalledApp(target)) speak("Opening $target") else speak("Could not find $target")
        } else if (lower.contains("whatsapp")) {
            val msg = command.substringAfter("saying", command.substringAfter("message", "")).trim()
            sendWhatsApp("", msg)
            speak("Opening WhatsApp.")
        }
    }

    private fun sendWhatsApp(rawPhone: String, message: String) {
        val digits = rawPhone.replace(Regex("[^\\d]"), "")
        val encoded = Uri.encode(message)
        val uri = if (digits.isNotEmpty()) {
            Uri.parse("https://api.whatsapp.com/send?phone=$digits&text=$encoded")
        } else {
            Uri.parse("https://api.whatsapp.com/send?text=$encoded")
        }

        JarvisAccessibilityService.armAutoSend()
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            openUrl(uri.toString())
        }
    }

    private fun openInstalledApp(appName: String): Boolean {
        val target = appName.lowercase(Locale.ROOT).trim()
        val pm = packageManager
        val launchable = pm.getInstalledApplications(0)
        val match = launchable.firstOrNull { info ->
            val label = pm.getApplicationLabel(info).toString().lowercase(Locale.ROOT)
            label == target || label.contains(target)
        } ?: return false

        val intent = pm.getLaunchIntentForPackage(match.packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        return true
    }

    private fun findContactPhone(nameQuery: String): String {
        if (nameQuery.isBlank()) return ""
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$nameQuery%")
        contentResolver.query(
            uri,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            selection,
            args,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getString(0) ?: ""
            }
        }
        return ""
    }

    private fun openUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    private fun speak(text: String) {
        if (text.isBlank()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis-reply")
    }

    override fun onDestroy() {
        running = false
        mainHandler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        tts?.shutdown()
        worker.shutdownNow()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 4201
        // Replace with your deployed Jarvis web app URL
        private const val SERVER_BASE_URL = "https://ais-pre-flcid7mxlpg3lwrlt5kfbj-620096681498.asia-southeast1.run.app"
    }
}
