package com.homycdev.baton.ui.screens.lab

/*
 * Which Lab section the list is in, from the key of the first visible item (pure, unit-tested). The collapsed top bar
 * shows it, so the section headers can scroll away instead of sticking under the bar.
 */

/** The section a list item belongs to, or null above the first section (hero, notes). */
internal fun labSectionOf(key: Any?, noun: String): String? {
    val k = key as? String ?: return null
    return when {
        k.startsWith("phone") -> "This $noun"
        k.startsWith("gallery") || k == "tier-caption" || k.startsWith("group-") || k.startsWith("signature-") -> "Signatures"
        k.startsWith("playground") -> "Envelope playground"
        k.startsWith("system") -> "System feel"
        k.startsWith("texture") -> "Streaming texture"
        k.startsWith("adb") || k == "end" -> "From a computer"
        else -> null
    }
}
