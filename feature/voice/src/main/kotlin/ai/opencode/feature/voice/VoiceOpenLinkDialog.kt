package ai.opencode.feature.voice

import ai.opencode.core.R as CoreR
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.server.clienttools.ClientToolCall
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The consent card for `open_url` in text: the agent asks, the person taps Open or Not Now.
 * Outside a call the phone shows this dialog instead of the call's row.
 */
@Composable
fun VoiceOpenLinkDialog(call: ClientToolCall, onOpen: () -> Unit, onNotNow: () -> Unit) {
    val link = VoiceOpenLinkFeature.link(call)
    val url = (link as? VoiceOpenLinkFeature.Link.Valid)?.url
    OpenCodeAlertDialog(
        onDismissRequest = onNotNow,
        title = { Text(VoiceOpenLinkFeature.cardTitle(call.title)) },
        text = {
            if (url != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(VoiceOpenLinkFeature.displayHost(url), style = OpenCodeTextStyles.headline, color = OpenCodeTheme.colors.text)
                    Text(
                        url.toString(),
                        style = OpenCodeTextStyles.footnote,
                        color = OpenCodeTheme.colors.secondaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Text(call.url.orEmpty(), style = OpenCodeTextStyles.footnote, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        confirmButton = {
            TextButton(onClick = onOpen) { Text(stringResource(R.string.voice_open_link_open)) }
        },
        dismissButton = {
            TextButton(onClick = onNotNow) { Text(stringResource(CoreR.string.common_not_now)) }
        },
    )
}
