package com.homycdev.baton.ui.screens.computer

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

private val Outer = 24.dp
private val Inner = 6.dp

private fun ProjectGroup.glyph(open: Boolean): ImageVector = when {
    isOther -> Icons.Rounded.Inventory2
    path != null && isHomeFolder(path) -> Icons.Rounded.Home
    open -> Icons.Rounded.FolderOpen
    else -> Icons.Rounded.Folder
}

/**
 * The head of a project section: folder glyph, project name, "3 chats · 1 working · 2m", the
 * shortened folder path, a "+" that starts a session in that folder and the collapse chevron.
 * It is the first segment of the section's grouped list ([joined]) and becomes a round card when
 * the section is closed (corners spring between the two).
 */
@Composable
internal fun ProjectHeader(
    group: ProjectGroup,
    expanded: Boolean,
    joined: Boolean,
    now: Long,
    canStart: Boolean,
    onToggle: () -> Unit,
    onNewSession: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = LocalBatonColors.current
    val motion = MaterialTheme.motionScheme
    val bottom by animateDpAsState(if (joined) Inner else Outer, motion.defaultSpatialSpec(), label = "projectCorner")
    val turn by animateFloatAsState(if (expanded) 180f else 0f, motion.defaultSpatialSpec(), label = "projectChevron")
    val shape = RoundedCornerShape(topStart = Outer, topEnd = Outer, bottomStart = bottom, bottomEnd = bottom)
    val summary = buildList {
        add(projectSummary(group))
        relativeTime(group.lastActivity, now).takeIf { it.isNotEmpty() }?.let(::add)
    }.joinToString(" · ")
    val live = group.working > 0 || group.needsYou > 0
    val glyphContainer = when {
        group.needsYou > 0 -> colors.waiting.copy(alpha = 0.18f)
        group.working > 0 -> scheme.primaryContainer
        else -> scheme.secondaryContainer
    }
    val glyphTint = when {
        group.needsYou > 0 -> colors.waiting
        group.working > 0 -> scheme.onPrimaryContainer
        else -> scheme.onSecondaryContainer
    }
    val newLabel = "New session in ${group.name}"

    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .clickable(
                onClickLabel = if (expanded) "Collapse ${group.name}" else "Expand ${group.name}",
                role = Role.Button,
                onClick = onToggle,
            )
            .semantics {
                heading()
                stateDescription = if (expanded) "Expanded" else "Collapsed"
                if (canStart) {
                    customActions = listOf(
                        CustomAccessibilityAction(newLabel) {
                            onNewSession()
                            true
                        },
                    )
                }
            }
            .heightIn(min = 72.dp)
            .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(44.dp)
                .background(glyphContainer, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(group.glyph(expanded), contentDescription = null, tint = glyphTint, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = group.name,
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (live) scheme.onSurface else scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            group.path?.let { path ->
                Text(
                    text = shortPath(path),
                    style = BatonCode.tiny,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
        }
        if (canStart) {
            IconButton(onClick = onNewSession) {
                Icon(Icons.Rounded.Add, contentDescription = newLabel)
            }
        }
        Icon(
            Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier
                .padding(start = if (canStart) 0.dp else 8.dp, end = 8.dp)
                .size(24.dp)
                .rotate(turn),
        )
    }
}
