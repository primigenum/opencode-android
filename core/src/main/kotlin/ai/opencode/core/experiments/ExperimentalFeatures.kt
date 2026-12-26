package ai.opencode.core.experiments

import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.experimental

/**
 * The Experimental settings groups, in `:core` beside the registry itself. The typealiases let code
 * import everything experimental from this package.
 */
typealias ExperimentalFeature = ai.opencode.core.sharing.ExperimentalFeature
typealias ExperimentalFeatures = ai.opencode.core.sharing.ExperimentalFeatures
typealias ExperimentalGroup = ai.opencode.core.sharing.ExperimentalGroup

/** One experimental feature's switch: `experimental-<raw>`, off by default. */
val ExperimentalFeature.key: SharedKey<Boolean> get() = experimentalKeys.getValue(this)

private val experimentalKeys: Map<ExperimentalFeature, SharedKey<Boolean>> =
    ExperimentalFeature.entries.associateWith { experimental(it) }

/** SF Symbol name. */
val ExperimentalFeature.systemImage: String get() = symbol
