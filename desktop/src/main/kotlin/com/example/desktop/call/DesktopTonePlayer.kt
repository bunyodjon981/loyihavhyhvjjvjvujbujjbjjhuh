package com.example.desktop.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlin.math.PI
import kotlin.math.sin

class DesktopTonePlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    fun startRingback() {
        stopAll()
        activeJob = scope.launch {
            while (isActive) {
                playSineTone(freqHz = 425.0, durationMs = 950, amplitude = 0.18)
                delay(1950)
            }
        }
    }

    fun startIncomingRingtone() {
        stopAll()
        activeJob = scope.launch {
            while (isActive) {
                playDualTone(freq1 = 523.25, freq2 = 659.25, durationMs = 350, amplitude = 0.25)
                delay(120)
                playDualTone(freq1 = 659.25, freq2 = 783.99, durationMs = 450, amplitude = 0.25)
                delay(1100)
            }
        }
    }

    fun stopAll() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun playSineTone(freqHz: Double, durationMs: Int, amplitude: Double) {
        playDualTone(freqHz, freqHz, durationMs, amplitude)
    }

    private fun playDualTone(freq1: Double, freq2: Double, durationMs: Int, amplitude: Double) {
        val sampleRate = 16000f
        val format = AudioFormat(sampleRate, 16, 1, true, false)
        var line: SourceDataLine? = null
        try {
            line = AudioSystem.getSourceDataLine(format)
            line.open(format)
            line.start()
            val totalSamples = (sampleRate * durationMs / 1000f).toInt()
            val buf = ByteArray(totalSamples * 2)
            for (i in 0 until totalSamples) {
                val t = i / sampleRate
                val fade = when {
                    i < 240 -> i / 240.0
                    i > totalSamples - 240 -> (totalSamples - i) / 240.0
                    else -> 1.0
                }
                val sample = ((sin(2.0 * PI * freq1 * t) + sin(2.0 * PI * freq2 * t)) * 0.5) *
                    amplitude * fade * Short.MAX_VALUE
                val s = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buf[i * 2] = (s and 0xFF).toByte()
                buf[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            line.write(buf, 0, buf.size)
            line.drain()
        } catch (_: Exception) {
        } finally {
            runCatching {
                line?.stop()
                line?.close()
            }
        }
    }
}
