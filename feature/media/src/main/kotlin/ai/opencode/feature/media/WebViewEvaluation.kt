package ai.opencode.feature.media

import android.webkit.WebView
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/** Runs [script] in this page and returns its result; JavaScript's `null` is no result. */
internal suspend fun WebView.evaluateSuspending(script: String): String? = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(script) { value ->
        if (continuation.isActive) continuation.resume(value?.takeIf { it != "null" })
    }
}
