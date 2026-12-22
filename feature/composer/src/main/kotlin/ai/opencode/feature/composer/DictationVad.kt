package ai.opencode.feature.composer

import kotlin.math.sqrt

/**
 * Voice detector for dictated audio (16 kHz mono PCM16, already converted before it
 * reaches the recogniser). It decides which blocks are streamed to Parla's partial
 * socket and when a spoken stretch ended ([Output.endpoint]).
 *
 * Independent from the call VAD: dictation keeps a longer hangover so a pause inside
 * a sentence doesn't close the segment, and a short pre-roll so resuming after a
 * silence doesn't clip the first syllable.
 */
internal class DictationVad(
    private val sampleRate: Int = SAMPLE_RATE,
    private val threshold: Double = SPEECH_RMS,
    private val hangoverMs: Int = HANGOVER_MS,
    private val preRollMs: Int = PRE_ROLL_MS,
) {
    /** What the caller sends to the recogniser for one block: [audio] in order, then the endpoint. */
    class Output(val audio: List<ShortArray>, val endpoint: Boolean)

    private var speaking = false
    private var silenceMs = 0.0
    private val pending = ArrayDeque<ShortArray>()
    private var pendingSamples = 0
    private val preRollSamples = sampleRate * preRollMs / 1000

    fun accept(samples: ShortArray): Output {
        if (samples.isEmpty()) return Output(emptyList(), endpoint = false)
        val speech = rms(samples) >= threshold
        val durationMs = samples.size * 1000.0 / sampleRate
        if (!speaking) {
            if (!speech) {
                bufferPreRoll(samples)
                return Output(emptyList(), endpoint = false)
            }
            val audio = ArrayList<ShortArray>(pending.size + 1)
            audio.addAll(pending)
            pending.clear()
            pendingSamples = 0
            audio.add(samples)
            speaking = true
            silenceMs = 0.0
            return Output(audio, endpoint = false)
        }
        if (speech) {
            silenceMs = 0.0
            return Output(listOf(samples), endpoint = false)
        }
        val silence = silenceMs + durationMs
        if (silence < hangoverMs) {
            silenceMs = silence
            return Output(listOf(samples), endpoint = false)
        }
        speaking = false
        silenceMs = 0.0
        bufferPreRoll(samples)
        return Output(emptyList(), endpoint = true)
    }

    private fun bufferPreRoll(samples: ShortArray) {
        if (preRollSamples <= 0) return
        pending.addLast(samples.copyOf())
        pendingSamples += samples.size
        while (pendingSamples > preRollSamples && pending.isNotEmpty()) {
            val excess = pendingSamples - preRollSamples
            val head = pending.first()
            if (head.size <= excess) {
                pending.removeFirst()
                pendingSamples -= head.size
            } else {
                pending.removeFirst()
                pending.addFirst(head.copyOfRange(excess, head.size))
                pendingSamples -= excess
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000

        /** RMS of normalized samples above which a block counts as speech (about −30 dBFS). */
        const val SPEECH_RMS = 0.030

        /** Silence after speech before the segment closes. */
        const val HANGOVER_MS = 700

        /** Audio kept before speech resumes, so the onset isn't clipped. */
        const val PRE_ROLL_MS = 300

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
