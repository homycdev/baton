package com.homycdev.baton.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.system.NotificationText
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.screens.computer.projectNameOf
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

/**
 * One pending request in brief (avatar, "Claude wants to run a command", Computer › project, risk, the command): the
 * Inbox's "Waiting for you" and the requests beyond Home's full cards. A tap opens the session, where it is docked.
 * The computer and project never give way to the risk tag: with large text the tag moves to its own line.
 */
@Composable
internal fun RequestRow(entry: ApprovalEntry, now: Long, shape: Shape, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val a = entry.approval
    val title = NotificationText.approvalTitle(a)
    val project = entry.session?.let(::projectNameOf)
    val line = NotificationText.approvalText(a)
    val code = a.kind == ApprovalKind.Command
    val showRisk = a.kind != ApprovalKind.Question && a.kind != ApprovalKind.Plan
    val spoken = buildString {
        append(title).append(". ")
        append(listOfNotNull(entry.machineName.ifBlank { null }, project).joinToString(", ")).append(". ")
        append(line.take(160))
        if (showRisk) append(". ").append(NotificationText.riskLabel(a.risk))
        append(". ").append(relativeTimeLong(a.createdAt, now))
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .clickable(onClickLabel = "Open to answer", role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = spoken
                role = Role.Button
                onClick(label = "Open to answer") {
                    onClick()
                    true
                }
            }
            .heightIn(min = 64.dp)
            .padding(start = 12.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        AgentAvatar(a.agent, status = SessionStatus.Waiting, size = 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(relativeTime(a.createdAt, now), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    whereText(entry.machineName, project),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showRisk) RiskTag(a.risk)
            }
            if (line.isNotBlank()) {
                Text(
                    if (code) "$ $line" else line,
                    style = if (code) BatonCode.small else MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = if (code) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Risk in words and shape, never colour alone. */
@Composable
internal fun RiskTag(risk: Risk, modifier: Modifier = Modifier) {
    val color: Color = LocalBatonColors.current.risk(risk)
    val glyph = when (risk) {
        Risk.Low -> MaterialShapes.Circle
        Risk.Medium -> MaterialShapes.Diamond
        Risk.High -> MaterialShapes.Burst
    }.toShape()
    Row(
        modifier
            .background(color.copy(alpha = 0.14f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).background(color, glyph))
        Spacer(Modifier.width(5.dp))
        Text(NotificationText.riskLabel(risk), style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}
