package ai.opencode.feature.composer.plusmenu

import android.app.Activity
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Requests [permissions] from [activity] and returns once the system answered (on resume, or after
 * [IMMEDIATE_ANSWER_MS] when it answers without a screen). Called from a non-composable camera
 * helper with only the Activity and Lifecycle: `androidx.activity` is on the classpath via
 * `libs.androidx.activity.compose`, but its result registry needs a Compose launcher.
 *
 * Residual: the timer assumes a prompt that answers without showing a screen settles within
 * [IMMEDIATE_ANSWER_MS]; a slow device can resume the caller before the user answers.
 */
internal suspend fun requestPermissionsAndAwait(activity: Activity, lifecycle: Lifecycle, permissions: Array<String>) {
    withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var paused = false
            lateinit var observer: LifecycleEventObserver
            fun finish() {
                lifecycle.removeObserver(observer)
                handler.removeCallbacksAndMessages(null)
                if (continuation.isActive) continuation.resume(Unit)
            }
            observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> paused = true
                    Lifecycle.Event.ON_RESUME -> if (paused) finish()
                    Lifecycle.Event.ON_DESTROY -> finish()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            continuation.invokeOnCancellation {
                handler.post {
                    lifecycle.removeObserver(observer)
                    handler.removeCallbacksAndMessages(null)
                }
            }
            activity.requestPermissions(permissions, PERMISSION_REQUEST_CODE)
            handler.postDelayed({ if (!paused) finish() }, IMMEDIATE_ANSWER_MS)
        }
    }
}

private const val PERMISSION_REQUEST_CODE = 0x0C4D
private const val IMMEDIATE_ANSWER_MS = 700L
