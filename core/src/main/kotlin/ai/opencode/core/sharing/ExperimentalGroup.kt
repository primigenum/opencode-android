package ai.opencode.core.sharing

import ai.opencode.core.R
import ai.opencode.core.strings.localized

/** Settings › Experimental's sections, in order, all open. */
enum class ExperimentalGroup {
    composer, calls, drawer, transcript;

    val id: String get() = name

    val title: String
        get() = when (this) {
            composer -> localized(R.string.core_experiment_group_composer_title)
            calls -> localized(R.string.core_experiment_group_calls_title)
            transcript -> localized(R.string.core_experiment_group_transcript_title)
            drawer -> localized(R.string.core_experiment_group_drawer_title)
        }

    /** The group's experiments, in Settings order. */
    val features: List<ExperimentalFeature>
        get() = ExperimentalFeature.allCases.filter { it.group == this }
}
