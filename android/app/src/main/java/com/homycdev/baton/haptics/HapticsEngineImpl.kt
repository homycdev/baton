package com.homycdev.baton.haptics

import android.content.Context

// CONTRACT STUB (owner: haptics). Keep the constructor signature; replace the body.
class HapticsEngineImpl(context: Context) : HapticEngine {
    override val capabilities: HapticCapabilities = NoHaptics.capabilities
    override var enabled: Boolean = true
    override var intensity: Float = 1f
    override fun play(signature: HapticSignature) = Unit
    override fun curve(signature: HapticSignature): List<Pair<Long, Float>> = emptyList()
}
