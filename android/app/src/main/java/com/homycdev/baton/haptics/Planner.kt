package com.homycdev.baton.haptics

/**
 * Chooses how to render each signature on one device. Pure Kotlin (no Android calls), so the
 * engine and the Haptics Lab share it and JVM tests can drive it with a synthetic [DeviceHaptics].
 */
internal class Planner(private val device: DeviceHaptics) {

    /** Every plan this device can render for [effect], best first ([forced] = only that tier). */
    fun candidates(effect: Effect, forced: Tier? = null): List<Plan> {
        val spec = SignatureBook.spec(effect)
        val order = if (forced != null) listOf(forced) else spec.order
        return order.mapNotNull { planFor(spec, it) }
    }

    /** The plan for [tier], or null when the spec has no such recipe or the device cannot play it. */
    fun planFor(spec: Spec, tier: Tier): Plan? {
        if (!device.hasVibrator) return null
        return when (tier) {
            Tier.Timeline -> spec.timeline?.takeIf { device.timeline }?.let { TimelinePlan(it) }
            Tier.Envelope -> spec.envelope?.takeIf { device.envelopes }?.let { EnvelopePlan(it) }
            Tier.Primitives ->
                if (device.apiLevel >= 31) {
                    spec.primitives.firstOrNull { candidate -> candidate.all { device.supportsPrimitive(it.id) } }
                        ?.let { PrimitivePlan(it) }
                } else {
                    null
                }
            Tier.Waveform -> spec.wave?.takeIf { device.amplitudeControl }?.let { WaveformPlan(it) }
            Tier.Predefined -> spec.predefined?.takeIf { device.apiLevel >= 29 }?.let { PredefinedPlan(it) }
            Tier.Basic -> spec.legacy?.let { LegacyPlan(it) }
            Tier.None -> null
        }
    }

    /** The recipe Baton designed for [tier], whether or not this device can play it (Lab curves). */
    fun designFor(spec: Spec, tier: Tier): Plan? = when (tier) {
        Tier.Timeline -> spec.timeline?.let { TimelinePlan(it) }
        Tier.Envelope -> spec.envelope?.let { EnvelopePlan(it) }
        Tier.Primitives -> spec.primitives.firstOrNull()?.let { PrimitivePlan(it) }
        Tier.Waveform -> spec.wave?.let { WaveformPlan(it) }
        Tier.Predefined -> spec.predefined?.let { PredefinedPlan(it) }
        Tier.Basic -> spec.legacy?.let { LegacyPlan(it) }
        Tier.None -> null
    }

    /** Plain-language reason why [tier] cannot play [spec] on this device; null when it can. */
    fun reason(spec: Spec, tier: Tier): String? {
        if (!device.hasVibrator) return "This device has no vibrator"
        if (planFor(spec, tier) != null) return null
        if (designFor(spec, tier) == null) {
            return when (tier) {
                Tier.Basic -> "Too subtle for an on/off motor, so Baton keeps it silent"
                Tier.Predefined -> "No system effect fits ${spec.effect.title}"
                else -> "Baton has no ${tier.label.lowercase()} recipe for ${spec.effect.title}"
            }
        }
        return when (tier) {
            Tier.Timeline -> "Needs the Android 17 QPR2 timeline API"
            Tier.Envelope ->
                if (device.apiLevel < 36) "Needs Android 16 envelope support" else "This vibrator has no envelope support"
            Tier.Primitives ->
                if (device.apiLevel < 31) {
                    "Needs Android 12 composition primitives"
                } else {
                    val missing = spec.primitives
                        .map { candidate -> candidate.map { it.id }.distinct().filterNot(device::supportsPrimitive) }
                        .minByOrNull { it.size }
                        .orEmpty()
                    "This vibrator lacks " + missing.joinToString { PrimitiveId.name(it) }
                }
            Tier.Waveform -> "Needs amplitude control"
            Tier.Predefined -> "Needs Android 10"
            Tier.Basic, Tier.None -> "Not available"
        }
    }
}
