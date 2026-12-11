package com.homycdev.baton.ui.components

import android.content.Context
import com.homycdev.baton.AppContainer
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.security.SecureConfirm
import com.homycdev.baton.ui.screens.session.sessionRequestScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one place approvals are answered from the UI (Home cards, session dock, sheets):
 * device-credential confirmation for high-risk allows (setting), the bridge call, and the
 * Approve / Deny / Alarm haptic.
 */
suspend fun respondToApproval(
    context: Context,
    container: AppContainer,
    entry: ApprovalEntry,
    decision: String,
    message: String? = null,
    answers: Map<String, String>? = null,
): Result<Unit> {
    val approval = entry.approval
    val allowing = decision != Decision.DENY
    if (allowing && approval.risk == Risk.High && container.settings.settings.value.confirmHighRisk) {
        val ok = SecureConfirm.confirm(
            context,
            title = "Allow a high-risk action?",
            subtitle = approval.summary.take(140),
        )
        if (!ok) return Result.failure(BatonException("cancelled", "Not confirmed"))
    }
    val result = container.repository.respond(entry.machineId, approval.id, decision, message, answers)
    container.haptics.play(
        when {
            result.isFailure -> HapticSignature.Alarm
            allowing -> HapticSignature.Approve
            else -> HapticSignature.Deny
        },
    )
    return result
}

/**
 * "Deny and stop": once the denial has gone through (the approval left the pending list), interrupt
 * the session's turn. Runs outside the card's composition, which ends when the approval resolves.
 * When the denial doesn't go through within a while, nothing is interrupted.
 */
fun stopAfterDeny(container: AppContainer, entry: ApprovalEntry) {
    sessionRequestScope.launch {
        val resolved = withTimeoutOrNull(StopAfterDenyTimeoutMs) {
            container.repository.approvals.first { list -> list.none { it.key == entry.key } }
        }
        if (resolved != null) {
            container.repository.interrupt(entry.machineId, entry.approval.sessionId)
                .onFailure { container.haptics.play(HapticSignature.Alarm) }
        }
    }
}

private const val StopAfterDenyTimeoutMs = 20_000L
