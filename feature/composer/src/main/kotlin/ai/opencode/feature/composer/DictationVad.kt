package ai.opencode.feature.composer

import kotlin.math.sqrt

/**
 * Endpoint detector for dictated audio (16 kHz mono PCM16, already converted before it
 * reaches the recogniser): after speech, [hangoverMs] of silence closes the segment.
 *
 * Independent from the call VAD: dictation keeps a longer hangover so a pause inside a
 * sentence doesn't close the segment.
 */
internal class DictationVad(
    private val sampleRate: Int = SAMPLE_RATE,
    private val threshold: Double = SPEECH_RMS,
    private val hangoverMs: Int = HANGOVER_MS,
) {
    private var speaking = false
    private var silenceMs = 0.0

    /** True when a spoken stretch ends after [hangoverMs] of silence. */
    fun accept(samples: ShortArray): Boolean {
        if (samples.isEmpty()) return false
        val speech = rms(samples) >= threshold
        if (!speaking) {
            if (speech) {
                speaking = true
                silenceMs = 0.0
            }
            return false
        }
        if (speech) {
            silenceMs = 0.0
            return false
        }
        silenceMs += samples.size * 1000.0 / sampleRate
        if (silenceMs < hangoverMs) return false
        speaking = false
        silenceMs = 0.0
        return true
    }

    companion object {
        const val SAMPLE_RATE = 16_000

        /** RMS of normalized samples above which a block counts as speech (about −46 dBFS). */
        const val SPEECH_RMS = 0.005

        /** Silence after speech before the segment closes. */
        const val HANGOVER_MS = 700

        fun rms(samples: ShortArray): Double {
            if (samples.isEmpty()) return 0.0
            var sumSquares = 0.0
            for (sample in samples) {
                val normalized = sample / 32768.0
                sumSquares += normalized * normalized
            }
            return sqrt(sumSquares / samples.size)
        }
    }
}
