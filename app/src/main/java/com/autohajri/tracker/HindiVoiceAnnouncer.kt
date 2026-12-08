package com.autohajri.tracker

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.annotation.RawRes
import java.util.Locale

/**
 * V12.1 Loudest Studio Hindi Voice Engine (Kore Voice + STREAM_ALARM Max Volume):
 * - Zero extra permissions (100% Google Play Protect clean).
 * - Plays broadcast-amplified Kore Hindi studio clips on STREAM_ALARM at 100% max volume
 *   so announcements cut cleanly through 90 dB factory loom noise even on Silent/Vibrate.
 * - Loops TAP IN / TAP OUT continuously until the worker taps, then immediately says Thank You!
 */
object HindiVoiceAnnouncer {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activePlayer: MediaPlayer? = null
    private var loopRunnable: Runnable? = null
    private var savedAlarmVolume: Int = -1
    private var isLooping: Boolean = false
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false

    private fun boostAlarmVolumeToMax(context: Context) {
        runCatching {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (savedAlarmVolume < 0) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (maxVol > 0) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
            }
        }
    }

    private fun restoreAlarmVolume(context: Context) {
        runCatching {
            if (savedAlarmVolume >= 0) {
                val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0)
                savedAlarmVolume = -1
            }
        }
    }

    private fun releasePlayerOnly() {
        runCatching {
            activePlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
        activePlayer = null
    }

    fun stopAll(context: Context? = null) {
        isLooping = false
        loopRunnable?.let { mainHandler.removeCallbacks(it) }
        loopRunnable = null
        releasePlayerOnly()
        if (context != null) {
            restoreAlarmVolume(context)
        }
    }

    /**
     * Starts repeating a studio Hindi voice clip at 100% max alarm volume until stopAll() is called.
     */
    fun startLoudRepeatingLoop(context: Context, @RawRes rawResId: Int, gapMs: Long = 3500L) {
        val appCtx = context.applicationContext
        stopAll()
        isLooping = true
        boostAlarmVolumeToMax(appCtx)

        fun playIteration() {
            if (!isLooping) return
            releasePlayerOnly()
            runCatching {
                val mp = MediaPlayer()
                val afd = appCtx.resources.openRawResourceFd(rawResId) ?: return
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                mp.setVolume(1.0f, 1.0f)
                mp.setOnCompletionListener {
                    releasePlayerOnly()
                    if (isLooping) {
                        val next = Runnable { playIteration() }
                        loopRunnable = next
                        mainHandler.postDelayed(next, gapMs)
                    }
                }
                mp.setOnErrorListener { _, _, _ ->
                    releasePlayerOnly()
                    false
                }
                mp.prepare()
                activePlayer = mp
                mp.start()
            }
        }

        mainHandler.post { playIteration() }
    }

    /**
     * Stops any active loop and immediately plays a single loud studio Hindi voice clip (e.g., Thank You or Guard Warning).
     */
    fun playOnceMaxLoud(context: Context, @RawRes rawResId: Int, onDone: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        isLooping = false
        loopRunnable?.let { mainHandler.removeCallbacks(it) }
        loopRunnable = null
        releasePlayerOnly()
        boostAlarmVolumeToMax(appCtx)

        mainHandler.post {
            runCatching {
                val mp = MediaPlayer()
                val afd = appCtx.resources.openRawResourceFd(rawResId) ?: return@runCatching
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                mp.setVolume(1.0f, 1.0f)
                mp.setOnCompletionListener {
                    releasePlayerOnly()
                    restoreAlarmVolume(appCtx)
                    onDone?.invoke()
                }
                mp.setOnErrorListener { _, _, _ ->
                    releasePlayerOnly()
                    restoreAlarmVolume(appCtx)
                    onDone?.invoke()
                    false
                }
                mp.prepare()
                activePlayer = mp
                mp.start()
            }.onFailure {
                restoreAlarmVolume(appCtx)
                onDone?.invoke()
            }
        }
    }

    /**
     * Speaks dynamic Hindi status (e.g. when a worker taps a specific date on the calendar card).
     */
    fun speakDynamicHindi(context: Context, hindiText: String) {
        val appCtx = context.applicationContext
        if (tts != null && ttsReady) {
            speakTtsNow(hindiText)
            return
        }
        runCatching {
            tts = TextToSpeech(appCtx) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale("hi", "IN")
                    tts?.setSpeechRate(0.95f)
                    ttsReady = true
                    speakTtsNow(hindiText)
                }
            }
        }
    }

    private fun speakTtsNow(hindiText: String) {
        runCatching {
            val engine = tts ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                engine.speak(hindiText, TextToSpeech.QUEUE_FLUSH, null, "ah_hi_${System.currentTimeMillis()}")
            } else {
                @Suppress("DEPRECATION")
                engine.speak(hindiText, TextToSpeech.QUEUE_FLUSH, null)
            }
        }
    }
}
