package ai.opencode.server.model

import ai.opencode.server.internal.ElementSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** What approving a request grants, when its action says more than its resources. */
sealed interface OpenCodePermissionDetail {

    /** Where an artifact would be published. A field the server left out is null. */
    data class ArtifactPublish(
        val title: String? = null,
        val provider: String? = null,
        val destination: String? = null,
        val visibility: Visibility? = null,
    ) : OpenCodePermissionDetail {
        sealed interface Visibility {
            data object Local : Visibility
            data object Private : Visibility
            data object Public : Visibility
            data class Unknown(val raw: String) : Visibility

            companion object {
                fun of(raw: String): Visibility = when (raw) {
                    "local" -> Local
                    "private" -> Private
                    "public" -> Public
                    else -> Unknown(raw)
                }
            }
        }
    }

    /** Access outside the project. The scope is the request's own, whatever command asked for it. */
    sealed interface ExternalDirectory : OpenCodePermissionDetail {
        /** The server couldn't tell which directories a command reaches. */
        data object Anywhere : ExternalDirectory
        data class Within(val patterns: List<String>) : ExternalDirectory
    }

    companion object {
        internal fun parse(action: String, resources: List<String>, metadata: Map<String, OpenCodeJSONValue>): OpenCodePermissionDetail? =
            when (action) {
                "artifact_publish" -> artifactPublish(metadata)
                "external_directory" -> externalDirectory(resources)
                else -> null
            }

        private fun artifactPublish(metadata: Map<String, OpenCodeJSONValue>): ArtifactPublish? = ArtifactPublish(
            title = metadata.text("title"),
            provider = metadata.text("provider"),
            destination = metadata.text("destination"),
            visibility = metadata.text("visibility")?.let(ArtifactPublish.Visibility::of),
        ).takeIf { it != ArtifactPublish() }

        private fun externalDirectory(resources: List<String>): ExternalDirectory? = when {
            resources.isEmpty() -> null
            "*" in resources -> ExternalDirectory.Anywhere
            else -> ExternalDirectory.Within(resources)
        }
    }
}

/** Approval covers every later run of the automation, unattended, whatever its action. */
data class OpenCodePermissionAutomation(val name: String?, val trigger: Trigger?, val work: Work?) {
    sealed interface Trigger {
        data class At(val at: String, val timeZone: String? = null) : Trigger
        data class Every(val interval: String, val timeZone: String? = null) : Trigger
        data class Cron(val expression: String, val timeZone: String? = null) : Trigger
        data class Event(val server: String, val event: String, val args: Map<String, OpenCodeJSONValue> = emptyMap()) : Trigger
    }

    sealed interface Work {
        data class Shell(val command: String) : Work
        data class Code(val code: String, val tools: List<String> = emptyList()) : Work
    }

    companion object {
        internal fun parse(metadata: Map<String, OpenCodeJSONValue>): OpenCodePermissionAutomation? {
            if (metadata["unattended"] != OpenCodeJSONValue.Bool(true)) return null
            val command = metadata["command"]?.string?.takeIf { it.isNotBlank() }
            val code = metadata["code"]?.string?.takeIf { it.isNotBlank() }
            val work = when {
                command != null -> Work.Shell(command)
                code != null -> Work.Code(
                    code,
                    (metadata["tools"] as? OpenCodeJSONValue.Array)?.values.orEmpty().mapNotNull { it.string?.permissionText },
                )
                else -> null
            }
            return OpenCodePermissionAutomation(metadata.text("automation"), metadata["trigger"]?.obj?.let(::trigger), work)
        }

        private fun trigger(trigger: Map<String, OpenCodeJSONValue>): Trigger? {
            val timeZone = trigger.text("tz")
            return when (trigger["type"]?.string) {
                "at" -> trigger.text("at")?.let { Trigger.At(it, timeZone) }
                "every" -> trigger.text("every")?.let { Trigger.Every(it, timeZone) }
                "cron" -> trigger.text("cron")?.let { Trigger.Cron(it, timeZone) }
                "event" -> {
                    val server = trigger.text("server") ?: return null
                    val event = trigger.text("event") ?: return null
                    Trigger.Event(server, event, trigger["args"]?.obj.orEmpty())
                }
                else -> null
            }
        }
    }
}

internal fun parseFilePreviews(resources: List<String>, metadata: Map<String, OpenCodeJSONValue>): List<OpenCodePermissionRequest.FilePreview> {
    val entries = (metadata["files"] as? OpenCodeJSONValue.Array)?.values?.map { it.obj } ?: return emptyList()
    val names = entries.map { entry -> entry?.get("file")?.string?.takeIf { it.isNotBlank() } }
    val unnamed = unclaimedResource(resources, names)
    return entries.mapIndexedNotNull { index, entry ->
        val patch = entry?.get("patch")?.string?.nonEmpty ?: return@mapIndexedNotNull null
        OpenCodePermissionRequest.FilePreview(names[index] ?: unnamed ?: "", patch)
    }
}

/** `resources` needn't match `metadata.files` in order or length, so only a lone leftover is safe to borrow. */
private fun unclaimedResource(resources: List<String>, names: List<String?>): String? {
    if (names.count { it == null } != 1) return null
    val named = names.filterNotNull().toSet()
    val candidates = resources.toSet()
    if (!candidates.containsAll(named) || candidates.any { it.isBlank() || '*' in it }) return null
    return (candidates - named).singleOrNull()
}

private fun Map<String, OpenCodeJSONValue>.text(key: String): String? = this[key]?.string?.permissionText

internal val String.permissionText: String? get() = trimmedWhitespace().nonEmpty

internal object PermissionMessageSerializer : ElementSerializer<String?>(
    decode = { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content?.permissionText },
    encode = { it?.permissionText?.let(::JsonPrimitive) ?: JsonNull },
)
