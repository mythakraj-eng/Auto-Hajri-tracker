package com.autohajri.tracker

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/**
 * V11.17 Master-Only Human Voice & Smooth Audio Engine.
 * Eliminates robotic/jerky TTS by:
 * 1. Playing a short chime cleanly FIRST (650ms) -> 220ms breath pause -> smooth voice (zero overlap)
 * 2. Requesting proper AudioFocus (ducking background audio cleanly)
 * 3. Offering 3 natural voice tiers:
 *    - Studio Human AI Voice (bundled Kore .ogg clips for Hindi & Indian English)
 *    - Google Neural HD TTS (explicitly binds com.google.android.tts + selects highest-quality neural voice + pitch/rate)
 *    - User's own Custom Recorded Voice / MP3 file
 */
class MasterReminderVoiceEngine(private val context: Context) {

    data class VoiceOption(
        val name: String,
        val label: String,
        val qualityTag: String,
        val isNetwork: Boolean
    )

    private val app = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var ringtone: Ringtone? = null
    private var mediaPlayer: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var released = false

    fun playAlertSequence(
        message: String,
        cfg: MasterHourlyReminderStore.Config,
        onFinished: () -> Unit
    ) {
        if (released) return
        requestAudioFocus()

        val afterChime: () -> Unit = {
            if (!released) {
                if (cfg.speakAloud) {
                    playHumanVoice(message, cfg, onFinished)
                } else {
                    abandonAudioFocus()
                    onFinished()
                }
            }
        }

        if (cfg.playChime) {
            playShortCleanChime(afterChime)
        } else {
            afterChime()
        }
    }

    private fun playShortCleanChime(onDone: () -> Unit) {
        val played = runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            val r = RingtoneManager.getRingtone(app, uri)
            if (r != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    r.audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                }
                ringtone = r
                r.play()
                // Stop chime cleanly after 650ms, then wait 220ms breath pause before voice starts
                mainHandler.postDelayed({
                    runCatching { ringtone?.stop() }
                    ringtone = null
                    mainHandler.postDelayed({ if (!released) onDone() }, 220L)
                }, 650L)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        if (!played) {
            mainHandler.post { if (!released) onDone() }
        }
    }

    private fun playHumanVoice(
        message: String,
        cfg: MasterHourlyReminderStore.Config,
        onFinished: () -> Unit
    ) {
        if (released) return

        // Tier 1: User's Custom Audio / Recorded Voice File
        if (cfg.voiceSource == MasterHourlyReminderStore.VOICE_CUSTOM_AUDIO && cfg.customAudioUri.isNotBlank()) {
            if (playCustomUri(Uri.parse(cfg.customAudioUri), onFinished)) {
                return
            }
        }

        // Tier 2: Bundled Studio Human Kore Voice (.ogg) when Studio mode is active and using default message
        val isDefaultMsg = message.trim().equals(MasterHourlyReminderStore.DEFAULT_MESSAGE_TEXT, ignoreCase = true)
        if (cfg.voiceSource == MasterHourlyReminderStore.VOICE_STUDIO_HUMAN && isDefaultMsg) {
            val rawRes = if (cfg.ttsLanguage == MasterHourlyReminderStore.LANG_EN_IN) {
                R.raw.v1117_master_hourly_en
            } else {
                R.raw.v1117_master_hourly_hi
            }
            if (playRawResource(rawRes, onFinished)) {
                return
            }
        }

        // Tier 3: Google Neural HD TTS for custom text or explicit Neural TTS mode
        speakWithGoogleNeuralTts(message, cfg, onFinished)
    }

    private fun playRawResource(rawResId: Int, onFinished: () -> Unit): Boolean {
        return runCatching {
            val afd = app.resources.openRawResourceFd(rawResId) ?: return false
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            mp.setOnCompletionListener {
                runCatching { it.release() }
                if (mediaPlayer === it) mediaPlayer = null
                abandonAudioFocus()
                mainHandler.post { if (!released) onFinished() }
            }
            mp.setOnErrorListener { player, _, _ ->
                runCatching { player.release() }
                if (mediaPlayer === player) mediaPlayer = null
                abandonAudioFocus()
                mainHandler.post { if (!released) onFinished() }
                true
            }
            mp.prepare()
            mediaPlayer = mp
            mp.start()
            true
        }.getOrDefault(false)
    }

    private fun playCustomUri(uri: Uri, onFinished: () -> Unit): Boolean {
        return runCatching {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(app, uri)
            mp.setOnCompletionListener {
                runCatching { it.release() }
                if (mediaPlayer === it) mediaPlayer = null
                abandonAudioFocus()
                mainHandler.post { if (!released) onFinished() }
            }
            mp.setOnErrorListener { player, _, _ ->
                runCatching { player.release() }
                if (mediaPlayer === player) mediaPlayer = null
                abandonAudioFocus()
                mainHandler.post { if (!released) onFinished() }
                true
            }
            mp.prepare()
            mediaPlayer = mp
            mp.start()
            true
        }.getOrDefault(false)
    }

    private fun speakWithGoogleNeuralTts(
        rawText: String,
        cfg: MasterHourlyReminderStore.Config,
        onFinished: () -> Unit
    ) {
        val naturalText = normalizeNaturalSpeech(rawText)
        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS && !released) {
                val engine = tts ?: return@OnInitListener
                val targetLocale = targetLocaleFor(cfg.ttsLanguage)
                engine.language = targetLocale

                val chosenVoice = pickBestHumanVoice(engine, targetLocale, cfg.selectedVoiceName)
                if (chosenVoice != null) {
                    runCatching { engine.voice = chosenVoice }
                }

                engine.setSpeechRate(cfg.ttsSpeechRate.coerceIn(0.65f, 1.4f))
                engine.setPitch(cfg.ttsPitch.coerceIn(0.75f, 1.3f))
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        abandonAudioFocus()
                        mainHandler.post { if (!released) onFinished() }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        abandonAudioFocus()
                        mainHandler.post { if (!released) onFinished() }
                    }
                })
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                }
                engine.speak(naturalText, TextToSpeech.QUEUE_FLUSH, params, "master_human_tts")
            } else {
                abandonAudioFocus()
                mainHandler.post { if (!released) onFinished() }
            }
        }

        // Explicitly bind Google Speech Services (Neural HD) first; fallback to system default
        tts = runCatching {
            TextToSpeech(app, listener, GOOGLE_TTS_PKG)
        }.getOrElse {
            TextToSpeech(app, listener)
        }
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null,
                    AudioManager.STREAM_ALARM,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    fun release() {
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { mediaPlayer?.stop(); mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        abandonAudioFocus()
    }

    companion object {
        private const val GOOGLE_TTS_PKG = "com.google.android.tts"

        fun targetLocaleFor(langCode: String): Locale =
            if (langCode == MasterHourlyReminderStore.LANG_EN_IN) Locale("en", "IN") else Locale("hi", "IN")

        fun normalizeNaturalSpeech(raw: String): String {
            return raw.trim()
                .replace("&", " and ")
                .replace("•", ", ")
                .replace("—", ", ")
                .replace(" - ", ", ")
                .replace(Regex("\\s+"), " ")
        }

        fun pickBestHumanVoice(engine: TextToSpeech, targetLocale: Locale, preferredName: String): Voice? {
            val all = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
            if (all.isEmpty()) return null

            if (preferredName.isNotBlank()) {
                val exact = all.firstOrNull { it.name == preferredName }
                if (exact != null) return exact
            }

            val langMatches = all.filter { v ->
                val loc = v.locale ?: return@filter false
                loc.language.equals(targetLocale.language, ignoreCase = true) &&
                    (targetLocale.country.isBlank() || loc.country.equals(targetLocale.country, ignoreCase = true))
            }.ifEmpty {
                all.filter { it.locale?.language.equals(targetLocale.language, ignoreCase = true) }
            }

            if (langMatches.isEmpty()) return null

            return langMatches.maxByOrNull { scoreVoice(it) }
        }

        private fun scoreVoice(v: Voice): Int {
            var score = v.quality // 100..500 (QUALITY_VERY_HIGH = 500, QUALITY_HIGH = 400)
            val n = v.name.lowercase(Locale.US)
            val features = runCatching { v.features.orEmpty() }.getOrDefault(emptySet())
            if (features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) {
                score -= 400
            }
            if (n.contains("-x-") || n.contains("neural") || n.contains("wavenet")) score += 120
            if (n.contains("network") || v.isNetworkConnectionRequired) score += 60
            if (n.contains("local") && v.quality >= Voice.QUALITY_HIGH) score += 45
            if (v.latency <= Voice.LATENCY_NORMAL) score += 20
            return score
        }

        fun queryInstalledVoices(
            context: Context,
            langCode: String,
            onLoaded: (List<VoiceOption>) -> Unit
        ) {
            val app = context.applicationContext
            val main = Handler(Looper.getMainLooper())
            val targetLocale = targetLocaleFor(langCode)
            var ttsRef: TextToSpeech? = null
            val initListener = TextToSpeech.OnInitListener { status ->
                val results = mutableListOf<VoiceOption>()
                if (status == TextToSpeech.SUCCESS) {
                    val all = runCatching { ttsRef?.voices?.toList().orEmpty() }.getOrDefault(emptyList())
                    val matching = all.filter { v ->
                        val loc = v.locale ?: return@filter false
                        loc.language.equals(targetLocale.language, ignoreCase = true)
                    }.sortedByDescending { scoreVoice(it) }

                    matching.forEachIndexed { idx, v ->
                        val features = runCatching { v.features.orEmpty() }.getOrDefault(emptySet())
                        if (!features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) {
                            val qualityTag = when {
                                v.quality >= Voice.QUALITY_VERY_HIGH -> "Neural HD"
                                v.quality >= Voice.QUALITY_HIGH -> "High Quality"
                                else -> "Standard"
                            }
                            val country = v.locale?.country?.ifBlank { "" } ?: ""
                            val shortCode = v.name.substringAfterLast("-x-", v.name).take(14)
                            val label = "${v.locale?.displayLanguage ?: langCode} ${if (country.isNotBlank()) "($country)" else ""} #${idx + 1} · $shortCode"
                            results.add(
                                VoiceOption(
                                    name = v.name,
                                    label = label.trim(),
                                    qualityTag = qualityTag,
                                    isNetwork = v.isNetworkConnectionRequired
                                )
                            )
                        }
                    }
                }
                runCatching { ttsRef?.shutdown() }
                main.post { onLoaded(results) }
            }
            ttsRef = runCatching {
                TextToSpeech(app, initListener, GOOGLE_TTS_PKG)
            }.getOrElse {
                TextToSpeech(app, initListener)
            }
        }
    }
}
