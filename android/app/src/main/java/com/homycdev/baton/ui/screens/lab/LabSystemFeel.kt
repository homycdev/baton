package com.homycdev.baton.ui.screens.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homycdev.baton.haptics.Effect
import com.homycdev.baton.haptics.HapticsLab
import com.homycdev.baton.haptics.performSystemHaptic
import com.homycdev.baton.ui.theme.groupedItemShape

/** VibrationAttributes.USAGE_TOUCH (API 33); a literal so lint does not flag an inlined newer constant. */
private const val USAGE_TOUCH = 18

/** VibrationAttributes.USAGE_GESTURE_INPUT (SDK 36.1). */
private const val USAGE_GESTURE_INPUT = 98

/** One moment, two voices: a Compose / system haptic and the Baton signature for the same thing. */
private class FeelPair(
    val label: String,
    val caption: String,
    val type: HapticFeedbackType,
    /** The HapticFeedbackConstants value Compose maps [type] to (ui 1.11.4 PlatformHapticFeedback). */
    val constant: Int,
    val usage: Int,
    val baton: Effect,
)

private val FeelPairs = listOf(
    FeelPair("Confirm", "An action completed", HapticFeedbackType.Confirm, 16, USAGE_TOUCH, Effect.Approve),
    FeelPair("Reject", "An action refused", HapticFeedbackType.Reject, 17, USAGE_TOUCH, Effect.Deny),
    FeelPair("Toggle on", "A switch turned on", HapticFeedbackType.ToggleOn, 21, USAGE_TOUCH, Effect.Tick),
    FeelPair("Segment tick", "A slider passed a notch", HapticFeedbackType.SegmentTick, 26, USAGE_GESTURE_INPUT, Effect.Detent),
    FeelPair(
        "Threshold", "A gesture reached its trigger point",
        HapticFeedbackType.GestureThresholdActivate, 23, USAGE_GESTURE_INPUT, Effect.Armed,
    ),
    FeelPair("Long press", "A touch was held", HapticFeedbackType.LongPress, 0, USAGE_TOUCH, Effect.Press),
    FeelPair("Keyboard tap", "A key was pressed", HapticFeedbackType.KeyboardTap, 3, USAGE_TOUCH, Effect.Texture),
)

/**
 * Android's own haptics next to Baton's: Compose LocalHapticFeedback or (Android 16 QPR2) a
 * HapticFeedbackRequest carrying a usage through View.performSystemHaptic, versus the Baton
 * signature for the same moment. Plus the opt-in Android 17 QPR2 MultisensoryManager tokens.
 */
@Composable
internal fun SystemFeelSection(
    lab: HapticsLab,
    player: LabPlayer,
    viewRequest: Boolean,
    onViewRequestChange: (Boolean) -> Unit,
    tokens: Boolean,
    onTokensChange: (Boolean) -> Unit,
    onPlayBaton: (Effect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val feedback = LocalHapticFeedback.current
    val view = LocalView.current
    val requestAvailable = lab.supportsFeedbackRequest
    val useRequest = viewRequest && requestAvailable

    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Android side", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        ) {
            ToggleButton(
                checked = !useRequest,
                onCheckedChange = { if (it) onViewRequestChange(false) },
                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                modifier = Modifier.weight(1f),
            ) { Text("Compose feedback", maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 14.sp)) }
            ToggleButton(
                checked = useRequest,
                onCheckedChange = { if (it) onViewRequestChange(true) },
                enabled = requestAvailable,
                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                modifier = Modifier
                    .weight(1f)
                    .semantics { if (!requestAvailable) stateDescription = "Needs Android 16 QPR2" },
            ) { Text("Feedback request", maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 14.sp)) }
        }
        Text(
            when {
                useRequest -> "HapticFeedbackRequest with a usage (touch or gesture input), Android 16 QPR2."
                requestAvailable -> "Compose LocalHapticFeedback: OEM-tuned, follows the touch feedback setting."
                else -> "Compose LocalHapticFeedback. HapticFeedbackRequest arrives with Android 16 QPR2."
            },
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp),
        )

        FeelPairs.forEachIndexed { i, pair ->
            Surface(shape = groupedItemShape(i, FeelPairs.size), color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .heightIn(min = 64.dp)
                        .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(pair.label, style = MaterialTheme.typography.titleSmall)
                        Text(pair.caption, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                    OutlinedButton(
                        onClick = {
                            if (useRequest) view.performSystemHaptic(pair.constant, pair.usage) else feedback.performHapticFeedback(pair.type)
                            player.kick(0.7f, 0.8f)
                        },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.SmallContentPadding,
                    ) { Text("Android") }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = { onPlayBaton(pair.baton) },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.SmallContentPadding,
                    ) { Text(pair.baton.title) }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        val tokensOn = tokens && lab.tokensAvailable
        Surface(shape = MaterialTheme.shapes.large, color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            // One switch node for TalkBack: the row's text is its label.
            Row(
                Modifier
                    .toggleable(value = tokensOn, enabled = lab.tokensAvailable, role = Role.Switch, onValueChange = onTokensChange)
                    .heightIn(min = 64.dp)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Sensors, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text("Android 17 system tokens", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (lab.tokensAvailable) {
                            "Baton buttons play MultisensoryManager tokens where a signature has one. May also play a sound."
                        } else {
                            "MultisensoryManager tokens arrive with Android 17 QPR2."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(checked = tokensOn, onCheckedChange = null, enabled = lab.tokensAvailable)
            }
        }
    }
}
