package com.homycdev.baton.ui.components

import android.content.Context
import com.homycdev.baton.AppContainer
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.security.SecureConfirm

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
