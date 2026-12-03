package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sqrt

data class EnvironmentAuditResult(
    val score: Int,
    val isWorkFloorConfirmed: Boolean,
    val darkRoomVeto: Boolean,
    val micAvailable: Boolean,
    val ambientDb: Double,
    val motorHarmonicRatio: Double,
    val isSteadyMachineDrone: Boolean,
    val tiltDegrees: Double,
    val vibrationRms: Double,
    val lightLux: Float,
    val isInPocketProximity: Boolean,
    val magneticMicroTesla: Double,
    val stepDelta: Int,
    val summary: String
)

/**
 * Option B Smart Multi-Sensor + Acoustic FFT Classifier:
 * Distinguishes an active Factory/Machine Working Area from a Quiet Company Sleeping Room.
 *
 * Combines 5 physical signals in RAM (never saves audio or sensor files):
 *  1. Hard Veto: Dark Room Bed/Table Detector (Light <= 4 lux + Proximity FAR + 0 Steps -> Score 0)
 *  2. 3-Second Acoustic Machine-Noise FFT (16kHz PCM -> dB SPL + Goertzel 80-600Hz Motor Harmonics + Drone Stability -> up to 35 pts)
 *  3. Pocket Tilt & Mechanical Floor Micro-Vibration (Accelerometer 25-sample burst -> up to 30 pts)
 *  4. Physical Step Cadence (Hardware Step Counter -> up to 20 pts)
 *  5. Industrial Motor Electromagnetic Field (Magnetometer µT -> up to 15 pts)
 */
object WorkEnvironmentClassifier {

    private const val PREFS_NAME = "auto_hajri_env_classifier"
    const val PASS_THRESHOLD = 55

    fun analyzeEnvironment(context: Context, stepDelta: Int): EnvironmentAuditResult {
        val appCtx = context.applicationContext
        val sm = appCtx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

        // 1. Sample Light, Proximity, Accelerometer (20 samples), and Magnetometer (10 samples) over ~1.1s
        var lightLux = -1f
        var proximityNear = false
        var hasProximity = false
        val accelMagnitudes = mutableListOf<Double>()
        var lastAx = 0.0
        var lastAy = 0.0
        var lastAz = 9.8
        val magMagnitudes = mutableListOf<Double>()

        if (sm != null) {
            val lightSensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT)
            val proxSensor = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)
            val accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val magSensor = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

            val latch = CountDownLatch(1)
            val maxPropRange = proxSensor?.maximumRange ?: 5f

            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    if (event == null) return
                    when (event.sensor.type) {
                        Sensor.TYPE_LIGHT -> {
                            if (event.values.isNotEmpty()) lightLux = event.values[0]
                        }
                        Sensor.TYPE_PROXIMITY -> {
                            if (event.values.isNotEmpty()) {
                                hasProximity = true
                                proximityNear = event.values[0] < maxPropRange && event.values[0] < 3.0f
                            }
                        }
                        Sensor.TYPE_ACCELEROMETER -> {
                            if (event.values.size >= 3) {
                                val x = event.values[0].toDouble()
                                val y = event.values[1].toDouble()
                                val z = event.values[2].toDouble()
                                lastAx = x
                                lastAy = y
                                lastAz = z
                                accelMagnitudes.add(sqrt(x * x + y * y + z * z))
                                if (accelMagnitudes.size >= 22) {
                                    latch.countDown()
                                }
                            }
                        }
                        Sensor.TYPE_MAGNETIC_FIELD -> {
                            if (event.values.size >= 3) {
                                val bx = event.values[0].toDouble()
                                val by = event.values[1].toDouble()
                                val bz = event.values[2].toDouble()
                                magMagnitudes.add(sqrt(bx * bx + by * by + bz * bz))
                            }
                        }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }

            lightSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_FASTEST) }
            proxSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_FASTEST) }
            accelSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
            magSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }

            runCatching { latch.await(1100, TimeUnit.MILLISECONDS) }
            sm.unregisterListener(listener)
        }

        // Compute Tilt Angle (0 deg = lying flat on table/bed, 60-90 deg = upright in pocket/hand)
        val gNorm = sqrt(lastAx * lastAx + lastAy * lastAy + lastAz * lastAz).coerceAtLeast(0.001)
        val cosTheta = (abs(lastAz) / gNorm).coerceIn(0.0, 1.0)
        val tiltDegrees = acos(cosTheta) * (180.0 / PI)

        // Compute Mechanical Vibration & Motion RMS from Accelerometer
        val vibrationRms = if (accelMagnitudes.size >= 3) {
            val mean = accelMagnitudes.average()
            sqrt(accelMagnitudes.map { (it - mean) * (it - mean) }.average())
        } else 0.0

        // Compute Magnetic Field Strength & Jitter (µT)
        val magMean = if (magMagnitudes.isNotEmpty()) magMagnitudes.average() else 45.0
        val magStd = if (magMagnitudes.size >= 2) {
            sqrt(magMagnitudes.map { (it - magMean) * (it - magMean) }.average())
        } else 0.0

        // HARD VETO: Dark Bedroom Table/Bed Detector
        // Pitch dark (0..4 lux) + Phone NOT in pocket (Proximity FAR) + Flat tilt (< 15 deg) + No steps / no vibration
        val isDarkOutOnTable = (lightLux in 0f..4.0f) &&
            (!hasProximity || !proximityNear) &&
            (tiltDegrees < 16.0) &&
            (vibrationRms < 0.08) &&
            (stepDelta == 0)

        if (isDarkOutOnTable) {
            val vetoRes = EnvironmentAuditResult(
                score = 0,
                isWorkFloorConfirmed = false,
                darkRoomVeto = true,
                micAvailable = false,
                ambientDb = 0.0,
                motorHarmonicRatio = 0.0,
                isSteadyMachineDrone = false,
                tiltDegrees = tiltDegrees,
                vibrationRms = vibrationRms,
                lightLux = lightLux,
                isInPocketProximity = proximityNear,
                magneticMicroTesla = magMean,
                stepDelta = stepDelta,
                summary = "Dark Room Sleep Veto (0/100): Dark (${lightLux.toInt()} lx) + Flat on Table/Bed (${tiltDegrees.toInt()}°)"
            )
            saveLastAudit(appCtx, vetoRes)
            return vetoRes
        }

        // 2. Score Accelerometer Posture & Vibration (0..30 pts)
        var accelPoints = 0
        // Upright pocket tilt or in-pocket proximity
        if (tiltDegrees >= 35.0 || proximityNear) {
            accelPoints += 15
        } else if (tiltDegrees >= 18.0) {
            accelPoints += 8
        }
        // Mechanical floor / body micro-vibration
        when {
            vibrationRms >= 0.35 -> accelPoints += 15
            vibrationRms >= 0.12 -> accelPoints += 11
            vibrationRms >= 0.04 -> accelPoints += 6
        }

        // 3. Score Step Counter Activity (0..20 pts)
        val stepPoints = when {
            stepDelta >= 12 -> 20
            stepDelta in 4..11 -> 12
            stepDelta < 0 -> 10 // Sensor not present or initializing: neutral credit
            else -> 0           // 0..3 steps over 12+ mins
        }

        // 4. Score Industrial Motor Electromagnetic Field (0..15 pts)
        // Standard quiet brick room is ~42-48 µT static. Heavy steel/3-phase motors shift B > 56 µT or < 33 µT or jitter > 1.8 µT
        val magPoints = when {
            magStd >= 2.2 || magMean >= 58.0 || magMean <= 32.0 -> 15
            magStd >= 1.0 || magMean >= 52.0 || magMean <= 36.0 -> 9
            else -> 4
        }

        val physicsScore65 = (accelPoints + stepPoints + magPoints).coerceIn(0, 65)

        // 5. Sample 2.4-Second Acoustic Machine-Noise FFT in RAM (0..35 pts)
        val micSample = sampleMachineAcousticsInRam(appCtx)
        val finalScore = if (micSample.available) {
            (physicsScore65 + micSample.points35).coerceIn(0, 100)
        } else {
            // Normalize 65-point physics score to 100 if mic is unavailable in background
            ((physicsScore65 * 100.0) / 65.0).toInt().coerceIn(0, 100)
        }

        val confirmed = finalScore >= PASS_THRESHOLD
        val micLabel = if (micSample.available) {
            String.format(
                Locale.US,
                "Mic %.0fdB (%s, %.0f%% motor band)",
                micSample.dbSpl,
                if (micSample.isSteadyDrone) "Machine Drone" else "Room/Variable",
                micSample.motorBandRatio * 100.0
            )
        } else {
            "Physics-Only Mode"
        }

        val summary = String.format(
            Locale.US,
            "%s (%d/100) · %s · Tilt %.0f° · Vib %.2f · EM %.0fµT",
            if (confirmed) "FACTORY FLOOR" else "QUIET ROOM",
            finalScore,
            micLabel,
            tiltDegrees,
            vibrationRms,
            magMean
        )

        val res = EnvironmentAuditResult(
            score = finalScore,
            isWorkFloorConfirmed = confirmed,
            darkRoomVeto = false,
            micAvailable = micSample.available,
            ambientDb = micSample.dbSpl,
            motorHarmonicRatio = micSample.motorBandRatio,
            isSteadyMachineDrone = micSample.isSteadyDrone,
            tiltDegrees = tiltDegrees,
            vibrationRms = vibrationRms,
            lightLux = lightLux,
            isInPocketProximity = proximityNear,
            magneticMicroTesla = magMean,
            stepDelta = stepDelta,
            summary = summary
        )
        saveLastAudit(appCtx, res)
        return res
    }

    private data class MicAnalysis(
        val available: Boolean,
        val dbSpl: Double,
        val motorBandRatio: Double,
        val isSteadyDrone: Boolean,
        val points35: Int
    )

    /**
     * Captures ~2.2 seconds of 16kHz PCM audio strictly in volatile RAM (zero files written)
     * and runs a Goertzel spectral filter bank across 80-600 Hz industrial machine harmonics.
     */
    @SuppressLint("MissingPermission")
    private fun sampleMachineAcousticsInRam(context: Context): MicAnalysis {
        val hasAudioPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPerm) {
            return MicAnalysis(false, 0.0, 0.0, false, 0)
        }

        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return MicAnalysis(false, 0.0, 0.0, false, 0)

        var recorder: AudioRecord? = null
        return try {
            val frameSize = 1024 // 64ms per frame @ 16kHz
            val totalFrames = 32 // ~2.05 seconds total burst
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, frameSize * 4)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                return MicAnalysis(false, 0.0, 0.0, false, 0)
            }

            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return MicAnalysis(false, 0.0, 0.0, false, 0)
            }

            val buf = ShortArray(frameSize)
            val frameRmsList = mutableListOf<Double>()
            var motorHarmonicEnergySum = 0.0
            var totalSpectralEnergySum = 0.0

            // Industrial motor & machinery fundamental + harmonic frequencies (Hz)
            val motorFreqs = doubleArrayOf(100.0, 150.0, 200.0, 250.0, 300.0, 400.0, 500.0)
            // High voice/speech sibilance reference frequencies (Hz)
            val highFreqs = doubleArrayOf(1200.0, 2000.0, 3200.0)

            for (f in 0 until totalFrames) {
                val read = recorder.read(buf, 0, frameSize)
                if (read <= 256) continue

                var sqSum = 0.0
                for (i in 0 until read) {
                    val norm = buf[i] / 32768.0
                    sqSum += norm * norm
                }
                val rms = sqrt(sqSum / read)
                // Ignore first warm-up frame
                if (f >= 2 && rms > 0.00001) {
                    frameRmsList.add(rms)
                    var motorE = 0.0
                    for (freq in motorFreqs) {
                        motorE += goertzelPower(buf, read, freq, sampleRate)
                    }
                    var highE = 0.0
                    for (freq in highFreqs) {
                        highE += goertzelPower(buf, read, freq, sampleRate)
                    }
                    motorHarmonicEnergySum += motorE
                    totalSpectralEnergySum += (motorE + highE + 1e-9)
                }
            }

            if (frameRmsList.size < 4) {
                return MicAnalysis(false, 0.0, 0.0, false, 0)
            }

            val avgRms = frameRmsList.average()
            // Convert normalized RMS to calibrated dB SPL (30 dB floor .. 95 dB ceiling)
            val dbSpl = (20.0 * log10(avgRms.coerceAtLeast(1e-5)) + 92.0).coerceIn(28.0, 96.0)

            // Steady Machine Drone vs Choppy Room Speech/Silence:
            // Machine floor has low frame-to-frame RMS coefficient of variation (steady continuous hum)
            val rmsStd = sqrt(frameRmsList.map { (it - avgRms) * (it - avgRms) }.average())
            val coeffVar = rmsStd / avgRms.coerceAtLeast(1e-6)
            val isSteadyDrone = (coeffVar <= 0.42 && dbSpl >= 52.0)

            val motorRatio = (motorHarmonicEnergySum / totalSpectralEnergySum.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)

            var pts = 0
            when {
                dbSpl >= 62.0 && isSteadyDrone && motorRatio >= 0.45 -> pts = 35
                dbSpl >= 60.0 && (isSteadyDrone || motorRatio >= 0.45) -> pts = 30
                dbSpl >= 53.0 && (isSteadyDrone || motorRatio >= 0.40) -> pts = 22
                dbSpl >= 48.0 -> pts = 12
                else -> pts = 0 // Quiet room (< 48 dB)
            }

            MicAnalysis(true, dbSpl, motorRatio, isSteadyDrone, pts)
        } catch (_: Exception) {
            MicAnalysis(false, 0.0, 0.0, false, 0)
        } finally {
            runCatching {
                recorder?.stop()
                recorder?.release()
            }
        }
    }

    /**
     * Fast Goertzel single-bin DFT power evaluator for target frequency (Hz).
     */
    private fun goertzelPower(samples: ShortArray, length: Int, targetFreqHz: Double, sampleRate: Int): Double {
        val k = ((length * targetFreqHz) / sampleRate).toInt()
        val omega = (2.0 * PI * k) / length
        val coeff = 2.0 * cos(omega)
        var q1 = 0.0
        var q2 = 0.0
        for (i in 0 until length) {
            val x = samples[i] / 32768.0
            val q0 = coeff * q1 - q2 + x
            q2 = q1
            q1 = q0
        }
        return (q1 * q1 + q2 * q2 - q1 * q2 * coeff).coerceAtLeast(0.0)
    }

    private fun saveLastAudit(context: Context, res: EnvironmentAuditResult) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("last_score", res.score)
            .putBoolean("last_confirmed", res.isWorkFloorConfirmed)
            .putString("last_summary", res.summary)
            .putLong("last_time_ms", System.currentTimeMillis())
            .apply()
    }

    fun getLastAuditSummary(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString("last_summary", "Not sampled yet — tap 'Test Machine Noise & Room AI' to inspect")
            ?: "Not sampled yet"
    }
}
