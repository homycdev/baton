package com.homycdev.baton.ui.screens.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.ui.components.CodeBlock
import com.homycdev.baton.ui.components.compactCount
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.theme.BatonCode
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** "Info" sheet: where the session runs, how, and what it has cost so far. */
@Composable
internal fun SessionDetailsSheet(
    entry: SessionEntry,
    machine: MachineState?,
    onCopy: (text: String, label: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val session = entry.session
    val agentInfo = machine?.info?.agents?.get(session.agent)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = sessionTitle(session),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
            )
            Spacer(Modifier.size(8.dp))
            DetailRow("Computer", entry.machineName + if (entry.online) "" else " (offline)")
            if (session.cwd.isNotBlank()) DetailRow("Folder", shortPath(session.cwd), mono = true, onCopy = { onCopy(session.cwd, "Folder") })
            session.gitBranch?.takeIf { it.isNotBlank() }?.let { DetailRow("Branch", it, mono = true) }
            DetailRow(
                "Agent",
                listOfNotNull(session.agent.displayName, agentInfo?.version?.takeIf { it.isNotBlank() }).joinToString(" "),
            )
            session.model?.takeIf { it.isNotBlank() }?.let { DetailRow("Model", it) }
            session.mode?.takeIf { it.isNotBlank() }?.let {
                DetailRow("Mode", modeLabel(session.agent, it, modeChoices(session.agent, agentInfo)))
            }
            DetailRow(
                "Started from",
                originLabel(session.origin) + when (session.control) {
                    Control.Managed -> " · controlled by Baton"
                    Control.Observed -> if (session.capabilities.nudge) " · observed, accepts nudges" else " · observed, view only"
                    Control.History -> " · history"
                },
            )
            if (session.createdAt > 0) {
                DetailRow("Created", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault()).format(Date(session.createdAt)))
            }
            session.usage?.let { usage ->
                val tokens = listOfNotNull(
                    usage.inputTokens?.let { "${compactCount(it)} in" },
                    usage.outputTokens?.let { "${compactCount(it)} out" },
                ).joinToString(" · ")
                if (tokens.isNotEmpty()) DetailRow("Tokens", tokens)
                usage.contextPercent?.let { DetailRow("Context used", "${it.toInt().coerceIn(0, 100)}%") }
                usage.costUsd?.let { DetailRow("Cost", "$" + String.format(Locale.US, "%.2f", it)) }
            }
            DetailRow("Session ID", session.id, mono = true, onCopy = { onCopy(session.id, "Session ID") })
            val resume = session.resumeCommand
            if (!resume.isNullOrBlank()) {
                Text(
                    text = "Continue on the computer",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp),
                )
                CodeBlock(
                    code = resume,
                    showTail = false,
                    language = "bash",
                    label = "Resume command",
                    textStyle = BatonCode.small,
                    modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, mono: Boolean = false, onCopy: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onCopy != null) Modifier.clickable(role = Role.Button, onClickLabel = "Copy $label", onClick = onCopy) else Modifier)
            .heightIn(min = 48.dp)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.width(112.dp),
        )
        Text(
            text = value,
            style = if (mono) BatonCode.small else MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (onCopy != null) {
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}
