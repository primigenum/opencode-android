package ai.opencode.feature.session

import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.server.R as ServerR
import ai.opencode.server.model.AgentDisplayName
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Instant

internal data class SubagentStatus(
    val agent: String?,
    val busy: Long?,
    val idle: Long?,
)

/** Match the collapsed composer height so opening a child keeps the transcript in place. */
@Composable
internal fun SubagentComposerBar(
    session: SubagentStatus,
    isRunning: Boolean,
    isPaused: Boolean,
    modelLabel: String,
    onMainSession: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    Column(modifier.fillMaxWidth().background(colors.canvas).semantics { testTag = "subagent-composer-bar" }) {
        HorizontalDivider(thickness = Dp.Hairline, color = colors.border)
        Row(
            Modifier.fillMaxWidth().heightIn(min = ComposerTunables.barHeight.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (isRunning) {
                AgentActivityGlyph(AgentActivitySource.Running, Modifier.clearAndSetSemantics {}, size = 20.dp, isPaused = isPaused)
            } else {
                OpenCodeIcon(SFSymbol.Checkmark, contentDescription = null, size = 20.dp, tint = colors.secondaryText)
            }
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                Text(
                    AgentDisplayName.of(session.agent) ?: stringResource(ServerR.string.server_notice_source_subagent),
                    style = OpenCodeTextStyles.subheadline,
                    fontWeight = FontWeight.Medium,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val status = stringResource(if (isRunning) R.string.session_activity_running_description else R.string.session_status_done)
                val busy = session.busy
                val idle = session.idle
                val seconds = when {
                    busy == null -> null
                    isRunning && (idle == null || busy > idle) -> elapsedSeconds(Instant.ofEpochMilli(busy), null, isPaused)
                    !isRunning && idle != null && idle >= busy -> (idle - busy) / 1000
                    else -> null
                }
                val model = modelLabel.ifEmpty { null }
                val duration = seconds?.let(ShellElapsedTimeFormat::compact)
                Text(
                    listOfNotNull(status, duration, model).joinToString(" · "),
                    modifier = Modifier.clearAndSetSemantics {
                        val spoken = seconds?.let(ShellElapsedTimeFormat::spoken)
                        contentDescription = listOfNotNull(status, spoken, model).joinToString(", ")
                    },
                    style = OpenCodeTextStyles.caption1.copy(fontFeatureSettings = "tnum"),
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onMainSession != null) {
                Row(
                    Modifier
                        .clickable(role = Role.Button, onClick = onMainSession)
                        .openCodeTapTarget()
                        .background(colors.userBubble, OpenCodeShape.control)
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OpenCodeIcon(SFSymbol.ChevronLeft, contentDescription = null, size = 16.dp, tint = colors.text)
                    Text(
                        stringResource(R.string.session_subagent_main_session),
                        style = OpenCodeTextStyles.footnote,
                        fontWeight = FontWeight.Medium,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
