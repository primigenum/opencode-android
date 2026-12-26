package ai.opencode.core.motion

import ai.opencode.core.tuning.Tunable
import ai.opencode.core.tuning.TuningStore
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec

/** `<key>.duration` and `<key>.bounce`. Reads as the core [MotionSpring] (exact Compose spring). */
class TunableSpring(key: String, label: String, duration: Double, bounce: Double) {
    val duration: Tunable<Double> = Tunable("$key.duration", "$label duration", default = duration, range = 0.05..2.0, step = 0.01)
    val bounce: Tunable<Double> = Tunable("$key.bounce", "$label bounce", default = bounce, range = -0.5..0.9, step = 0.01)

    val spring: MotionSpring get() = MotionSpring(duration.value, bounce.value)

    fun <T> spec(visibilityThreshold: T? = null): SpringSpec<T> = spring.spec(visibilityThreshold)

    fun <T> animation(reduceMotion: Boolean, delaySeconds: Double = 0.0, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        spring.animation(reduceMotion, delaySeconds, visibilityThreshold)
}

fun TuningStore.register(spring: TunableSpring) = register(spring.duration, spring.bounce)
