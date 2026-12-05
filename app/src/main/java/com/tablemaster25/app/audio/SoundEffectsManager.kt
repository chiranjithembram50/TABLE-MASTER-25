package com.tablemaster25.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

class SoundEffectsManager(private val context: Context) {
    private val scope = CoroutineScope(Dispatchers.Default)

    @Volatile var soundEnabled: Boolean = true
    @Volatile var hapticsEnabled: Boolean = true
    @Volatile var musicEnabled: Boolean = false

    private var musicJob: Job? = null

    fun playCorrect() {
        if (soundEnabled) {
            playNotes(listOf(523.25 to 70, 659.25 to 70, 783.99 to 110))
        }
        vibrate(25)
    }

    fun playWrong() {
        if (soundEnabled) {
            playNotes(listOf(280.0 to 90, 210.0 to 140))
        }
        vibrate(55)
    }

    fun playVictory() {
        if (soundEnabled) {
            playNotes(listOf(523.25 to 80, 659.25 to 80, 783.99 to 80, 1046.5 to 180))
        }
        vibrate(40)
    }

    fun playPop() {
        if (soundEnabled) {
            playNotes(listOf(880.0 to 45))
        }
        vibrate(15)
    }

    fun setBackgroundMusic(enabled: Boolean) {
        musicEnabled = enabled
        if (enabled && musicJob == null) {
            musicJob = scope.launch {
                val melody = listOf(261.63, 329.63, 392.0, 329.63, 293.66, 349.23, 440.0, 392.0)
                var idx = 0
                while (isActive && musicEnabled) {
                    playTone(melody[idx % melody.size], 220, volume = 0.08f)
                    idx++
                    delay(320)
                }
            }
        } else if (!enabled) {
            musicJob?.cancel()
            musicJob = null
        }
    }

    private fun playNotes(notes: List<Pair<Double, Int>>) {
        scope.launch {
            for ((freq, durMs) in notes) {
                playTone(freq, durMs, volume = 0.22f)
            }
        }
    }

    private fun playTone(freqHz: Double, durationMs: Int, volume: Float) {
        runCatching {
            val sampleRate = 22050
            val numSamples = (sampleRate * durationMs) / 1000
            val samples = ShortArray(numSamples)
            for (i in 0 until numSamples) {
                val envelope = 1.0 - (i.toDouble() / numSamples)
                val angle = 2.0 * PI * i * freqHz / sampleRate
                samples[i] = (sin(angle) * Short.MAX_VALUE * volume * envelope).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            Thread.sleep(durationMs.toLong() + 15L)
            track.stop()
            track.release()
        }
    }

    private fun vibrate(ms: Long) {
        if (!hapticsEnabled) return
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
}
