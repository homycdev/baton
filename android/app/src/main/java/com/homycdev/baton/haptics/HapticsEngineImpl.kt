package com.homycdev.baton.haptics

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.roundToInt

/**
 * Baton's haptics engine. Renders each [HapticSignature] with the richest tier the phone supports:
 * SDK 37.2 timeline -> API 36 envelope -> API 31 primitives -> amplitude waveform -> predefined ->
 * on/off (the per-signature order lives in [SignatureBook]).
 *
 * Threading: [play], [textureDelta] and the Haptics Lab hooks may be called from any thread and
 * never block. On the caller's thread they only read volatile flags, look up (or build once) a
 * cached VibrationEffect and take a short lock for arbitration. Every Vibrator, PowerManager and
 * MultisensoryManager binder call runs on one daemon worker thread, and nothing thrown there
 * reaches the caller. Construct it once, before notification channels are created.
 */
class HapticsEngineImpl(context: Context) : HapticEngine {

    private val app: Context = context.applicationContext
    private val vibrator: Vibrator? = HapticsProbe.vibrator(app)
    private val timeline: Timeline372? = if (Build.VERSION.SDK_INT >= 37) Timeline372.createOrNull() else null
    private val multisensory: Multisensory372? = if (Build.VERSION.SDK_INT >= 37) Multisensory372.createOrNull(app) else null
    private val power: PowerManager? = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()

    internal val device: DeviceHaptics = HapticsProbe.probe(vibrator, timeline, multisensory != null)
    internal val planner = Planner(device)
    internal val factory = EffectFactory(device, timeline)

    override val capabilities: HapticCapabilities = device.toCapabilities()

    @Volatile
    override var enabled: Boolean = true

    /** 0.2..1.0 from AppSettings.hapticIntensity. */
    @Volatile
    override var intensity: Float = 1f
        set(value) {
            field = if (value.isNaN()) 1f else value.coerceIn(0f, 1f)
        }

    /** AppSettings.streamingTexture. */
    @Volatile
    internal var textureEnabled: Boolean = true

    /** Spontaneous alerts play in-app only while Baton is visible; notifications cover the rest. */
    @Volatile
    internal var alertsOnlyWhenVisible: Boolean = true

    /** Haptics Lab: force one tier for every signature (null = automatic). */
    @Volatile
    internal var forcedTier: Tier? = null

    /** Haptics Lab experiment: play SDK 37.2 MultisensoryManager tokens where a signature maps to one. */
    @Volatile
    internal var systemTokens: Boolean = false

    internal val multisensoryAvailable: Boolean get() = multisensory != null

    /** One thread; a short queue that drops the oldest request, because a late vibration is a wrong one. */
    private val worker = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(QUEUE_SIZE),
        { r -> Thread(r, "baton-haptics").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    /** Built effects per (effect, forced tier, intensity step); [UNRENDERABLE] marks a miss. */
    private val rendered = AtomicReferenceArray<Rendered>(Effect.entries.size * TIER_SLOTS * STEPS)
    private val lastPlayedAt = LongArray(Effect.entries.size)
    private var busyUntil = 0L
    private var busyPriority = Int.MIN_VALUE

    @Volatile
    private var appVisible = false

    @Volatile
    private var texturePlan: TexturePlan? = null

    private val texture = TextureGovernor(emit = { level -> emitGrain(level, lab = false) })
    private val labTexture = TextureGovernor(emit = { level -> emitGrain(level, lab = true) })

    private class Rendered(val plan: Plan?, val effect: VibrationEffect?, val durationMs: Long)

    private class TexturePlan(val forced: Tier?, val plan: Plan?, val durationMs: Long)

    init {
        // Never start a grain before the previous one ends (LOW_TICK is ~12 ms on Pixels, 100 ms on the emulator).
        val grainGap = maxOf(90L, device.primitiveMs(PrimitiveId.LOW_TICK) + 20L)
        texture.minIntervalMs = grainGap
        labTexture.minIntervalMs = grainGap
        NotificationVibrations.attach(device)
        observeVisibility()
    }

    override fun play(signature: HapticSignature) = play(signature.toEffect())

    /** Same as play(HapticSignature.Message); kept for callers written before Message joined the contract. */
    fun playMessage() = play(Effect.Message)

    /** Call for every text delta of the session that is on screen; the governor thins it out. */
    fun textureDelta(chars: Int) {
        if (!enabled || !textureEnabled || !device.hasVibrator || !appVisible) return
        texture.onDelta(chars)
    }

    fun cancel() {
        val v = vibrator ?: return
        worker.execute {
            try {
                v.cancel()
            } catch (_: RuntimeException) {
                // best effort: nothing to cancel, or the vibrator service is gone
            }
        }
    }

    override fun curve(signature: HapticSignature): List<Pair<Long, Float>> =
        trace(signature.toEffect()).map { it.tMs to it.intensity }

    internal fun play(effect: Effect) {
        if (!enabled || !device.hasVibrator) return
        if (effect == Effect.Texture) {
            textureDelta(1)
            return
        }
        val spec = SignatureBook.spec(effect)
        if (!visibleFor(spec.usage)) return
        val r = render(effect, forcedTier)
        val token = spec.token
        val tokens = multisensory
        if (systemTokens && token != null && tokens != null) {
            if (admit(spec, r?.durationMs ?: TOKEN_MS)) playToken(tokens, token, r?.effect, spec.usage, policy = true)
            return
        }
        val vib = r?.effect ?: return
        if (!admit(spec, r.durationMs)) return
        dispatch(vib, spec.usage, policy = true)
    }

    /** Haptics Lab preview: no debounce or visibility rules, USAGE_TOUCH; honours forcedTier and systemTokens. */
    internal fun playForLab(effect: Effect) {
        if (!enabled || !device.hasVibrator) return
        if (effect == Effect.Texture) {
            emitGrain(0.25f, lab = true)
            return
        }
        val spec = SignatureBook.spec(effect)
        val r = render(effect, forcedTier)
        val token = spec.token
        val tokens = multisensory
        if (systemTokens && token != null && tokens != null) {
            playToken(tokens, token, r?.effect, Usage.Touch, policy = false)
            return
        }
        dispatch(r?.effect ?: return, Usage.Touch, policy = false)
    }

    /** Haptics Lab: plays [plan] exactly as built (gain 1, USAGE_TOUCH). False when it cannot be built here. */
    internal fun playPlan(plan: Plan): Boolean {
        if (!enabled || !device.hasVibrator) return false
        val vib = try {
            factory.build(plan, 1f)
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot build a ${plan.tier} preview", t)
            null
        } ?: return false
        dispatch(vib, Usage.Touch, policy = false)
        return true
    }

    /** Haptics Lab texture simulator: its own governor, so it works while streaming texture is off. */
    internal fun labTextureDelta(chars: Int): Float? {
        if (!enabled || !device.hasVibrator) return null
        return labTexture.onDelta(chars)
    }

    internal fun labTextureReset() = labTexture.reset()

    internal fun labTextureFatigued(): Boolean = labTexture.fatigued()

    /** The curve of what [effect] plays right now (forcedTier honoured). */
    internal fun trace(effect: Effect): List<TracePoint> {
        val forced = forcedTier
        val plan = render(effect, forced)?.plan ?: planner.candidates(effect, forced).firstOrNull() ?: return emptyList()
        return factory.trace(plan)
    }

    /** One Haptics Lab gallery row for [effect] rendered on [tier] (null = automatic). */
    internal fun labRow(effect: Effect, tier: Tier?): LabRow {
        val spec = SignatureBook.spec(effect)
        val r = render(effect, tier)
        val plan = r?.plan
        if (plan != null) return LabRow(effect, plan.tier, factory.trace(plan), r.durationMs, playable = true, reason = null)
        val design = if (tier != null) {
            planner.designFor(spec, tier)
        } else {
            spec.order.firstNotNullOfOrNull { planner.designFor(spec, it) }
        }
        val reason = when {
            !device.hasVibrator -> "This device has no vibrator"
            tier != null -> planner.reason(spec, tier) ?: "This phone could not build the ${tier.label.lowercase()} version"
            else -> "This phone cannot play ${effect.title}"
        }
        val trace = design?.let(factory::trace).orEmpty()
        return LabRow(effect, tier ?: design?.tier, trace, trace.lastOrNull()?.tMs ?: 0L, playable = false, reason = reason)
    }

    /** Plain-language reasons why something may not be felt. Makes binder calls: call it off the main thread. */
    internal fun statusNotes(): List<StatusNote> = buildList {
        if (!device.hasVibrator) {
            add(StatusNote.NoVibrator)
            return@buildList
        }
        if (!enabled) add(StatusNote.HapticsOff)
        if (runCatching { power?.isPowerSaveMode == true }.getOrDefault(false)) add(StatusNote.BatterySaver)
        if (systemTouchFeedbackOff()) add(StatusNote.TouchFeedbackOff)
        if (ringerSilent()) add(StatusNote.SilentMode)
        if (!textureEnabled) add(StatusNote.TextureOff)
    }

    /** Builds (and caches per forced tier and intensity step) the first plan that renders without error. */
    private fun render(effect: Effect, forced: Tier?): Rendered? {
        val step = (intensity * (STEPS - 1)).roundToInt().coerceIn(0, STEPS - 1)
        val slot = (effect.ordinal * TIER_SLOTS + (forced?.ordinal ?: AUTO_SLOT)) * STEPS + step
        rendered.get(slot)?.let { return it.takeIf { r -> r.effect != null } }
        var result = UNRENDERABLE
        for (plan in planner.candidates(effect, forced)) {
            val vib = try {
                factory.build(plan, step / (STEPS - 1f))
            } catch (t: Throwable) {
                Log.w(TAG, "Cannot build ${effect.name} on ${plan.tier}", t)
                null
            } ?: continue
            result = Rendered(plan, vib, factory.durationMs(plan))
            break
        }
        rendered.set(slot, result)
        return result.takeIf { it.effect != null }
    }

    private fun currentTexturePlan(): TexturePlan {
        val forced = forcedTier
        texturePlan?.let { if (it.forced == forced) return it }
        val plan = planner.candidates(Effect.Texture, forced).firstOrNull()
        return TexturePlan(forced, plan, plan?.let(factory::durationMs) ?: 0L).also { texturePlan = it }
    }

    /** Called by a governor (inside its lock; lock order is governor -> engine). */
    private fun emitGrain(level: Float, lab: Boolean) {
        val tp = currentTexturePlan()
        val plan = tp.plan ?: return
        val vib = try {
            factory.grain(plan, (level * intensity).coerceIn(0f, 1f))
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot build a texture grain", t)
            null
        } ?: return
        if (lab) {
            dispatch(vib, Usage.Media, policy = false)
            return
        }
        val spec = SignatureBook.spec(Effect.Texture)
        if (!admit(spec, tp.durationMs)) return
        dispatch(vib, spec.usage, policy = true)
    }

    /** Cheap visibility rule on the caller's thread (screen and power checks happen on the worker). */
    private fun visibleFor(usage: Usage): Boolean = when (usage) {
        Usage.Touch -> true
        Usage.Media -> appVisible
        Usage.Notification -> !alertsOnlyWhenVisible || appVisible
    }

    /** Worker thread only: these are binder calls. */
    private fun policyAllows(usage: Usage): Boolean {
        val pm = power ?: return true
        // Android ignores TOUCH, MEDIA and NOTIFICATION vibrations in Battery Saver anyway.
        if (pm.isPowerSaveMode) return false
        val screenOn = pm.isInteractive
        return when (usage) {
            Usage.Touch -> true
            Usage.Media -> screenOn
            Usage.Notification -> !alertsOnlyWhenVisible || screenOn
        }
    }

    /** Debounce per signature, and never let a minor signature cut off a more important one. */
    @Synchronized
    private fun admit(spec: Spec, durationMs: Long): Boolean {
        val now = SystemClock.uptimeMillis()
        val i = spec.effect.ordinal
        if (lastPlayedAt[i] != 0L && now - lastPlayedAt[i] < spec.minIntervalMs) return false
        if (now < busyUntil && spec.priority < busyPriority) return false
        lastPlayedAt[i] = now
        busyUntil = now + durationMs
        busyPriority = spec.priority
        return true
    }

    private fun dispatch(effect: VibrationEffect, usage: Usage, policy: Boolean) {
        val v = vibrator ?: return
        worker.execute {
            try {
                if (!policy || policyAllows(usage)) vibrateNow(v, effect, usage)
            } catch (t: Throwable) {
                Log.w(TAG, "vibrate failed", t)
            }
        }
    }

    /** MultisensoryManager threading is undocumented: on any failure, Baton's own effect plays instead. */
    private fun playToken(tokens: Multisensory372, token: Int, fallback: VibrationEffect?, usage: Usage, policy: Boolean) {
        val v = vibrator ?: return
        worker.execute {
            try {
                if (policy && !policyAllows(usage)) return@execute
                val played = Build.VERSION.SDK_INT >= 37 && tokens.play(token)
                if (!played && fallback != null) vibrateNow(v, fallback, usage)
            } catch (t: Throwable) {
                Log.w(TAG, "token $token failed", t)
            }
        }
    }

    private fun vibrateNow(v: Vibrator, effect: VibrationEffect, usage: Usage) {
        if (Build.VERSION.SDK_INT >= 33) Api33.vibrate(v, effect, usage) else legacyVibrate(v, effect, usage)
    }

    @Suppress("DEPRECATION")
    private fun legacyVibrate(v: Vibrator, effect: VibrationEffect, usage: Usage) {
        val audioUsage = when (usage) {
            Usage.Touch -> AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
            Usage.Media -> AudioAttributes.USAGE_MEDIA
            Usage.Notification -> AudioAttributes.USAGE_NOTIFICATION
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(audioUsage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        v.vibrate(effect, attrs)
    }

    private fun observeVisibility() {
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                appVisible = true
            }

            override fun onStop(owner: LifecycleOwner) {
                appVisible = false
                texture.reset()
                labTexture.reset()
            }
        }
        val register = Runnable {
            try {
                ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
            } catch (t: Throwable) {
                appVisible = true // without a process lifecycle, assume visible rather than never vibrating
                Log.w(TAG, "No process lifecycle", t)
            }
        }
        val main = Looper.getMainLooper()
        if (Looper.myLooper() == main) register.run() else Handler(main).post(register)
    }

    @Suppress("DEPRECATION")
    private fun systemTouchFeedbackOff(): Boolean = runCatching {
        Settings.System.getInt(app.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0
    }.getOrDefault(false)

    /** Silent ringer mode mutes NOTIFICATION-usage vibrations (Knock, Chime, Alarm outside the Lab). */
    private fun ringerSilent(): Boolean = runCatching {
        app.getSystemService(AudioManager::class.java)?.ringerMode == AudioManager.RINGER_MODE_SILENT
    }.getOrDefault(false)

    @RequiresApi(33)
    private object Api33 {
        fun vibrate(v: Vibrator, effect: VibrationEffect, usage: Usage) {
            val u = when (usage) {
                Usage.Touch -> VibrationAttributes.USAGE_TOUCH
                Usage.Media -> VibrationAttributes.USAGE_MEDIA
                Usage.Notification -> VibrationAttributes.USAGE_NOTIFICATION
            }
            v.vibrate(effect, VibrationAttributes.createForUsage(u))
        }
    }

    private companion object {
        const val TAG = "BatonHaptics"
        const val QUEUE_SIZE = 16
        const val STEPS = 21
        const val TOKEN_MS = 150L
        val AUTO_SLOT = Tier.entries.size
        val TIER_SLOTS = Tier.entries.size + 1
        val UNRENDERABLE = Rendered(null, null, 0L)
    }
}
