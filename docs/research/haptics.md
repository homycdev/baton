# Baton research: Pixel haptics

| | |
|---|---|
| Topic | Pixel haptics: capability detection, the new vibration APIs (Android 16, 16 QPR2, 17 QPR2), a tiered engine, notification-channel vibration, Compose integration, Haptics Lab |
| Date | 2026-12-11 |
| Applies to | `android/` module `com.homycdev.baton`: minSdk 26, targetSdk 36, compileSdk `release(36) { minorApiLevel = 1 }`, AGP 9.1.1, Kotlin 2.4.21, Compose BOM 2026.06.01 (compose-ui 1.11.4), material3 1.5.0-alpha18, core-ktx 1.18.0, lifecycle 2.10.0, JDK 17 |
| Contract | `haptics/HapticEngine.kt` is kept unchanged. The three stubs owned by haptics (`HapticsEngineImpl`, `NotificationVibrations`, `HapticsLabScreen`) get full bodies with the same signatures. |
| Status | Implementation-ready. All code below compiles, passes lint and unit tests, and was run on an API 35 emulator. Feel and per-Pixel support are UNVERIFIED until the code runs on the user's phone (section 10). |

## How this was verified

| Check | Result |
|---|---|
| Compile | A scratch Gradle project used Baton's exact toolchain: AGP 9.1.1, Kotlin 2.4.21 with the compose plugin, BOM 2026.06.01, material3 1.5.0-alpha18, core-ktx 1.18.0, lifecycle-process and lifecycle-runtime-compose 2.10.0, coroutines 1.11.0, compileSdk 36.1, minSdk 26, JDK 17, built offline. `:app:compileDebugKotlin` gave **BUILD SUCCESSFUL with 0 Kotlin warnings**. Every Kotlin file in this doc is byte-identical to what compiled. |
| Lint | `:app:lintDebug` with all default checks: **0 errors**. NewApi, InlinedApi and WrongConstant pass, including the 36.1 minor-level `NewApi` check. The one warning was the scratch manifest's missing icon. |
| Unit tests | `SignatureBookTest`: **8/8 pass** on the plain JVM. It checks every recipe against the platform rules (≤16 envelope points, ≥20 ms per point, envelopes end at intensity 0, timelines do not overlap, scales within 0..1, durations fit their role). It also checks that signatures are pairwise distinct and that the texture governor thins out a firehose of text deltas. |
| Device run | Android 15 (API 35) emulator with the mock vibrator HAL. It ran every signature on every tier through `playForLab`, created 4 notification channels through `NotificationVibrations.apply` (API 35 `setVibrationEffect`), and ran the real path: arbitration, debounce and 200 texture deltas. Final clean run: **82 vibrations, all `finished`, 0 `cancelled_superseded`, 0 `ignored_*`**. The 62 TOUCH entries match the expected Lab matrix exactly: Auto 14, Primitives 14, Waveform 14, Predefined 13, Basic 7. Timeline and Envelope correctly resolve to nothing on API 35. There was 1 NOTIFICATION entry: the Chime. The engine dropped the Tick and the repeated Chime that followed it, as designed. There were 19 MEDIA texture grains. |
| Lab screen | The Haptics Lab composable rendered on the emulator: the capability card, tier chips and signature rows with curves. The play button drew the playhead and produced the vibration shown in `dumpsys`. |
| Not verified | No Pixel was attached, and no API 36, 36.1 or 37.x system image or platform is installed (only `platforms;android-36`, `android-36.1` and an API 35 image). Installing more needs the user's approval. So the envelope tier, the 37.2 timeline and tokens, and every "how it feels" claim are design intent, not measured. |

## 0. TL;DR for implementers

1. **Copy the files in section 3.7** into `android/app/src/main/java/com/homycdev/baton/...`, using the paths in each code block header. Add `testImplementation("junit:junit:4.13.2")` and the test in section 3.8.
2. **Wire it as in section 3.9.** `DefaultAppContainer` builds exactly one `HapticsEngineImpl(applicationContext)` and builds it before creating notification channels. Settings drive `enabled`, `intensity` (0.2..1.0) and `textureEnabled`.
3. **Channels (section 4):** call `NotificationVibrations.apply(channel, signature)` before `createNotificationChannel`. Use versioned ids (`approvals.v1`, ...), because a channel's vibration is frozen once it is created.
4. **Compose (section 5):** use `LocalHaptics.current.play(HapticSignature.X)` for every Baton signature, plus `rememberHapticClick`, `rememberSwipeHaptics` and `StreamingTexture`. Never fire `LocalHapticFeedback` and a Baton signature for the same gesture.
5. **"Enable the new Pixel vibration API".** Baton uses each layer the phone has:
   - **API 36** (Android 16): `VibrationEffect.BasicEnvelopeBuilder`, envelopes defined by intensity and sharpness. Used directly; this is the Envelope tier.
   - **36.1** (Android 16 QPR2): `View.performHapticFeedback(HapticFeedbackRequest)` with a `VibrationAttributes` usage. Used directly through `View.performSystemHaptic`.
   - **37.2** (Android 17 QPR2): `VibrationEffect.Builder` timelines (presets and envelopes on one timeline, with framework fallback), `MultisensoryManager` audio-haptic tokens, and `VibrationEffectInflater` / `VibrationEffect.parseFromXml`.
     - Used today through a small reflection bridge (`Api372.kt`), because Baton compiles against 36.1. These are public SDK members, so hidden-API rules do not apply.
     - Section 8 has the direct-call code for when compileSdk moves to 37.2. That move needs the user's OK to install `platforms;android-37.2`.
6. **Do not use** `WaveformEnvelopeBuilder`. It has no fallback, it is silent where the frequency range is unsupported, and its ranges vary by Pixel model. Use `BasicEnvelopeBuilder`, which is perceptual and portable.

## 1. Capability matrix and runtime detection

### 1.1 What each API level unlocks

Every "since" value below comes from `platforms/android-36.1/data/api-versions.xml`. The 37.2 rows come from the live reference and the 37.2 API diff.

| Capability | Since | Runtime check used by Baton | Baton tier | Behaviour when unsupported |
|---|---|---|---|---|
| On/off pattern `VibrationEffect.createWaveform(long[] timings, int repeat)` | 26 | `Vibrator.hasVibrator()` | Basic | n/a |
| Amplitude waveform `createWaveform(long[] timings, int[] amplitudes, int repeat)`, amplitudes 0..255 or `DEFAULT_AMPLITUDE` (-1) | 26 | `Vibrator.hasAmplitudeControl()` | Waveform | Without amplitude control, any non-zero amplitude plays at full strength. Baton skips the tier on such devices. |
| Predefined `createPredefined(EFFECT_CLICK=0 / DOUBLE_CLICK=1 / TICK=2 / HEAVY_CLICK=5)` | 29 | `areEffectsSupported(...)` (30) returns `VIBRATION_EFFECT_SUPPORT_{UNKNOWN=0,YES=1,NO=2}` | Predefined | The system falls back to a generic pattern. |
| Composition primitives CLICK(1), QUICK_RISE(4), SLOW_RISE(5), QUICK_FALL(6), TICK(7) | 30 | `arePrimitivesSupported(int...)` (30) | (not used on 30) | **One unsupported primitive makes the whole composition silent.** |
| Primitives THUD(2), SPIN(3), LOW_TICK(8); `getPrimitiveDurations(int...)` | 31 | `arePrimitivesSupported` plus durations (0 = unsupported) | Primitives | Same as above. Baton gates the Primitives tier at API 31. |
| `VibratorManager` (`Context.VIBRATOR_MANAGER_SERVICE`) | 31 | `SDK_INT >= 31` | probe | Below 31, use the deprecated `Context.VIBRATOR_SERVICE`. |
| `Vibrator.vibrate(VibrationEffect, VibrationAttributes)`, `VibrationAttributes.createForUsage(int)`, `USAGE_MEDIA` | 33 | `SDK_INT >= 33` | dispatch | Below 33, use `vibrate(VibrationEffect, AudioAttributes)` (deprecated in 33). |
| `getResonantFrequency()`, `getQFactor()` | 34 | NaN means unknown | info | n/a |
| `NotificationChannel.setVibrationEffect(VibrationEffect)` / `getVibrationEffect()` | 35 | `SDK_INT >= 35` | channels | Below 35 only `setVibrationPattern(long[])`, on/off only. |
| Envelopes: `BasicEnvelopeBuilder`, `WaveformEnvelopeBuilder`, `areEnvelopeEffectsSupported()`, `getEnvelopeEffectInfo()`, `getFrequencyProfile()` (FOAM) | 36 | `areEnvelopeEffectsSupported()` | Envelope | **No fallback**: the effect does not play. |
| `VibrationEffect.createRepeatingEffect(effect)` / `(preamble, repeating)`; `Composition.addPrimitive(int, float, int, int delayType)`; `DELAY_TYPE_PAUSE` / `DELAY_TYPE_RELATIVE_START_OFFSET` | 36 | `SDK_INT >= 36` | not used | n/a |
| `Build.VERSION.SDK_INT_FULL`, `Build.VERSION_CODES_FULL` | 36 | `SDK_INT >= 36` **first**: the field does not exist on 35 and below (`NoSuchFieldError`) | all | n/a |
| `HapticFeedbackRequest` (+`Builder`), `View.performHapticFeedback(HapticFeedbackRequest)`, `VibrationAttributes.USAGE_GESTURE_INPUT = 98`, `VERSION_CODES_FULL.BAKLAVA_1 = 3600001` | **36.1** | `SDK_INT >= 36 && SDK_INT_FULL >= BAKLAVA_1` | system haptics | Fall back to `performHapticFeedback(int)`. |
| `VibrationEffect.Builder`, `.Preset`, `.Envelope`, `.Event`, `.VibrationParseException`; `VibrationEffect.getEvents()`, `parseFromXml(InputStream)`; `Vibrator.isPresetSupported(int)`, `getPresetDuration(int)`; `android.view.VibrationEffectInflater`; `android.os.multisensory.MultisensoryManager`; `VERSION_CODES_FULL.CINNAMON_BUN_2` | **37.2** | `SDK_INT >= 36 && SDK_INT_FULL >= 3_700_002` and the reflection lookups resolve | Timeline (+ tokens) | Builder effects get **framework fallback** for presets and basic envelopes. Waveform envelopes inside a Builder still have none. |

Nothing haptics-related changed in API 37.0 (Android 17) relative to 36.1. The 37 API diff lists `VibrationAttributes.USAGE_GESTURE_INPUT` as "added" only because that report compares against 36.0. `api-versions.xml` says `since="36.1"`.

### 1.2 What to expect on Pixels

- **37.2 availability:** Android 17 QPR2 (SDK 37.2) reached AOSP on 2026-12-03 and ships to Pixel 6a through Pixel 11.
- **Expected per-model hardware (UNVERIFIED):** Pixels use LRA actuators with full primitive support. Google's WHC 2025 tutorial "Android Haptics: API and Implementation on Pixel" (Khalil, Kulczak, Tan) describes Pixel's FOAM, which is calibrated per device, and the basic-envelope pipeline. So expect `Tier.Envelope` or `Tier.Timeline` on recent Pixels. No Pixel was available to confirm a per-model list.
- **Measure, don't assume.** The Haptics Lab "This phone" card shows the probed values, and so does `adb shell dumpsys vibrator_manager`. Look for `capabilities = [...]`, `supportedPrimitives = [...]` and `frequencyProfile = ...` in the `VibratorInfo` block. Section 6.3 shows a captured example.

### 1.3 Runtime detection

`HapticsProbe.probe()` makes a handful of binder calls once, in the engine constructor, and produces `DeviceHaptics`. That object picks plans and feeds the contract's `HapticCapabilities` (`tier` is one of `"Timeline"`, `"Envelope"`, `"Primitives"`, `"Waveform"`, `"Predefined"`, `"Basic"`, `"None"`). The full source is in section 3.7 (`HapticsProbe.kt`). Rules it follows:

- **Version-split helpers.** Each API level's calls live in a `@RequiresApi(N)` object (`Api30`, `Api31`, `Api34`, `Api36`), and every call is wrapped in `runCatching`. A vendor binder failure downgrades the tier; it never crashes startup.
- **Constants passed inline** (`VibrationEffect.EFFECT_CLICK`, `Composition.PRIMITIVE_*`) rather than as a spread `IntArray`. Lint's `WrongConstant` check only accepts the `@IntDef` constants written inline.
- **`getEnvelopeEffectInfo()` is treated as nullable.** The 36/36.1 `android.jar` annotates it `@android.annotation.NonNull`, but the 37.2 reference says it returns "null if not supported". The probe calls `areEnvelopeEffectsSupported()` first and reads the info as nullable. `VibratorEnvelopeEffectInfo` getters return 0 when envelopes are unsupported; where envelopes are supported, devices guarantee a minimum point duration of ≤20 ms, at least 16 points, and a maximum point duration of ≥1 s.
- **`getFrequencyProfile()` is `@Nullable`.** It is null without frequency control. `getFrequencyRange(0.1f)` gives the band that reaches ≥0.1 g, which the Lab draws.
- **Resonance and Q factor:** `NaN` maps to `null`.
- **`SDK_INT_FULL` read safely.** It is read through `Sdk.full`, guarded by `SDK_INT >= 36`. Below 36 the value is synthesised as `SDK_INT * 100_000`.
- **37.2 support is decided by successful reflection** (`TimelineBridge.createOrNull()`, `MultisensoryBridge.createOrNull()`), not just by version. A missing member means the feature is off.

Example probe output from the API 35 emulator, logged by the debug probe in Appendix A:

```text
capabilities=HapticCapabilities(hasVibrator=true, hasAmplitudeControl=true, envelopeEffects=false, frequencyControl=false,
  resonantFrequencyHz=150.0, qFactor=11.0, minFrequencyHz=null, maxFrequencyHz=null,
  primitives=[CLICK, THUD, SPIN, QUICK_RISE, SLOW_RISE, QUICK_FALL, TICK, LOW_TICK], tier=Primitives, apiLevel=35)
device=DeviceHaptics(apiLevel=35, sdkFull=3500000, hasVibrator=true, amplitudeControl=true,
  primitives={1=true, 2=true, 3=true, 4=true, 5=true, 6=true, 7=true, 8=true},
  primitiveDurationsMs={1=100, 2=100, 3=100, 4=100, 5=100, 6=100, 7=100, 8=100},
  predefinedSupport={0=1, 1=2, 2=1, 5=2}, envelopes=false, ..., timeline=false, presetSupport={}, presetDurationsMs={}, multisensory=false)
```

The emulator's mock HAL reports **100 ms for every primitive**. Real Pixels report roughly CLICK 12, TICK 5, LOW_TICK 12, THUD 300, SPIN 150, QUICK_RISE 150, SLOW_RISE 500 and QUICK_FALL 100 ms. These are the Android "recommended primitive duration targets" that `VibrationEffect.getEvents()` also uses as estimates. Do not tune timing on an emulator.

## 2. Exact signatures with API levels

Notation: Java signatures as in the SDK. **Since** is the API level from `api-versions.xml` (36.1), or from the 37.2 API diff for the 37.2 rows.

- **36 and 36.1** were checked with `javap` against `platforms/android-36/android.jar` and `platforms/android-36.1/android.jar`.
- **37.x** was checked against the live reference and API diff (2026-12-11), because platform 37.x is not installed locally.

The **complete haptics delta between 36 and 36.1** (diff of the `javap` dumps) is: `android.os.vibrator.HapticFeedbackRequest`, `HapticFeedbackRequest.Builder`, `View.performHapticFeedback(HapticFeedbackRequest)`, `VibrationAttributes.USAGE_GESTURE_INPUT = 98`, and `Build.VERSION_CODES_FULL.BAKLAVA_1 = 3600001`.

### 2.1 Baseline (API 26 to 35) members Baton uses

| Class | Member | Since | Notes |
|---|---|---|---|
| `Vibrator` | `boolean hasVibrator()` | 11 | |
| | `boolean hasAmplitudeControl()` | 26 | |
| | `void vibrate(VibrationEffect vibe)` | 26 | Requires `VIBRATE`. "The app should be in the foreground." |
| | `void vibrate(VibrationEffect vibe, AudioAttributes attributes)` | 26, deprecated 33 | Baton's path below 33. |
| | `void vibrate(VibrationEffect vibe, VibrationAttributes attributes)` | 33 | Baton's path on 33+. Background apps need a ringtone, notification or alarm usage. |
| | `void cancel()` | 1 | Requires `VIBRATE`. |
| | `int[] areEffectsSupported(int... effectIds)` / `int areAllEffectsSupported(int...)` | 30 | Values: `VIBRATION_EFFECT_SUPPORT_UNKNOWN=0`, `_YES=1`, `_NO=2`. |
| | `boolean[] arePrimitivesSupported(int... primitiveIds)` / `boolean areAllPrimitivesSupported(int...)` | 30 | |
| | `int[] getPrimitiveDurations(int... primitiveIds)` | 31 | 0 = unsupported. |
| | `int getId()` | 31 | |
| | `float getResonantFrequency()` / `float getQFactor()` | 34 | `NaN` = unknown. |
| `VibratorManager` | `Vibrator getDefaultVibrator()`, `Vibrator getVibrator(int)`, `int[] getVibratorIds()`, `void vibrate(CombinedVibration[, VibrationAttributes])`, `void cancel()` | 31 | Obtain with `context.getSystemService(VibratorManager::class.java)`. |
| `Context` | `VIBRATOR_MANAGER_SERVICE` / `VIBRATOR_SERVICE` | 31 / 1 (deprecated 31) | |
| `VibrationEffect` | `static createOneShot(long milliseconds, int amplitude)` | 26 | amplitude 1..255 or `DEFAULT_AMPLITUDE` (-1). |
| | `static createWaveform(long[] timings, int repeat)` | 26 | Alternates off/on, starting with off. |
| | `static createWaveform(long[] timings, int[] amplitudes, int repeat)` | 26 | amplitude 0..255 or -1; a timing of 0 skips the pair. |
| | `static createPredefined(int effectId)` | 29 | `EFFECT_CLICK=0`, `EFFECT_DOUBLE_CLICK=1`, `EFFECT_TICK=2`, `EFFECT_HEAVY_CLICK=5` (all 29). |
| | `static Composition startComposition()` | 30 | |
| `VibrationEffect.Composition` | `addPrimitive(int)`, `addPrimitive(int, float scale)`, `addPrimitive(int, float scale, int delay)`; `VibrationEffect compose()` | 30 | delay = pause before this primitive (`DELAY_TYPE_PAUSE`). |
| | `PRIMITIVE_CLICK=1`, `QUICK_RISE=4`, `SLOW_RISE=5`, `QUICK_FALL=6`, `TICK=7` | 30 | |
| | `PRIMITIVE_THUD=2`, `SPIN=3`, `LOW_TICK=8` | 31 | |
| `VibrationAttributes` | `static createForUsage(int usage)` | 33 | `Builder().setUsage(int).setFlags(int, int).build()` since 30. |
| | `USAGE_UNKNOWN=0`, `USAGE_ALARM=17`, `USAGE_TOUCH=18`, `USAGE_RINGTONE=33`, `USAGE_PHYSICAL_EMULATION=34`, `USAGE_NOTIFICATION=49`, `USAGE_HARDWARE_FEEDBACK=50`, `USAGE_COMMUNICATION_REQUEST=65` | 30 | |
| | `USAGE_MEDIA=19`, `USAGE_ACCESSIBILITY=66` | 33 | |
| | `FLAG_BYPASS_INTERRUPTION_POLICY=1` | 30 | Needs a privileged permission; not for Baton. |
| `NotificationChannel` | `enableVibration(boolean)`, `setVibrationPattern(long[])`, `long[] getVibrationPattern()`, `boolean shouldVibrate()` | 26 | |
| | `setVibrationEffect(VibrationEffect)`, `VibrationEffect getVibrationEffect()` | **35** | The stub's KDoc says "Android 16+"; the API is 35 (Android 15). |
| `View` | `boolean performHapticFeedback(int)`, `performHapticFeedback(int, int flags)`, `setHapticFeedbackEnabled(boolean)`, `isHapticFeedbackEnabled()` | 3 | No `VIBRATE` permission needed. |
| `HapticFeedbackConstants` | `LONG_PRESS=0` (3), `VIRTUAL_KEY=1` (5), `KEYBOARD_TAP=3` (8), `KEYBOARD_PRESS=3`, `KEYBOARD_RELEASE=7`, `VIRTUAL_KEY_RELEASE=8`, `TEXT_HANDLE_MOVE=9` (27), `CLOCK_TICK=4` (21), `CONTEXT_CLICK=6` (23), `CONFIRM=16`, `REJECT=17`, `GESTURE_START=12`, `GESTURE_END=13` (30), `TOGGLE_ON=21`, `TOGGLE_OFF=22`, `GESTURE_THRESHOLD_ACTIVATE=23`, `GESTURE_THRESHOLD_DEACTIVATE=24`, `DRAG_START=25`, `SEGMENT_TICK=26`, `SEGMENT_FREQUENT_TICK=27`, `NO_HAPTICS=-1` (34) | as listed | `FLAG_IGNORE_VIEW_SETTING=1`; `FLAG_IGNORE_GLOBAL_SETTING=2` (deprecated 33). |

### 2.2 API 36 (Android 16, `BAKLAVA`)

| Class | Member | Notes |
|---|---|---|
| `VibrationEffect.BasicEnvelopeBuilder` | `BasicEnvelopeBuilder()` | |
| | `@NonNull BasicEnvelopeBuilder setInitialSharpness(float initialSharpness)` | 0..1. Optional; defaults to the first point's sharpness. |
| | `@NonNull BasicEnvelopeBuilder addControlPoint(float intensity, float sharpness, long durationMillis)` | intensity and sharpness 0..1; duration = ramp from the previous point. |
| | `@NonNull VibrationEffect build()` | **Throws `IllegalStateException` unless the last control point has intensity 0.** The effect always starts at intensity 0. |
| `VibrationEffect.WaveformEnvelopeBuilder` | `WaveformEnvelopeBuilder()`, `setInitialFrequencyHz(float)`, `addControlPoint(float amplitude, float frequencyHz, long durationMillis)`, `VibrationEffect build()` | Hardware-specific. **No fallback, even inside a 37.2 Builder.** Baton does not use it. |
| `Vibrator` | `boolean areEnvelopeEffectsSupported()` | Gate for both builders. |
| | `VibratorEnvelopeEffectInfo getEnvelopeEffectInfo()` | `@NonNull` in the 36/36.1 stubs; the 37.2 reference says "or null if not supported". Treat as nullable. |
| | `@Nullable VibratorFrequencyProfile getFrequencyProfile()` | null without frequency control. |
| `android.os.vibrator.VibratorEnvelopeEffectInfo` | `int getMaxSize()`, `long getMinControlPointDurationMillis()`, `long getMaxControlPointDurationMillis()`, `long getMaxDurationMillis()` | Each returns 0 if envelopes are unsupported. Where supported, devices guarantee ≥16 points, a minimum point duration of ≤20 ms, a maximum point duration of ≥1000 ms, and maxDuration = maxSize × maxPointDuration. |
| `android.os.vibrator.VibratorFrequencyProfile` | `float getMinFrequencyHz()`, `float getMaxFrequencyHz()`, `float getMaxOutputAccelerationGs()`, `float getOutputAccelerationGs(float frequencyHz)`, `@Nullable Range<Float> getFrequencyRange(float minOutputAccelerationGs)`, `@NonNull SparseArray<Float> getFrequenciesOutputAcceleration()` | This is the FOAM (frequency to output-acceleration map). |
| `VibrationEffect` | `static createRepeatingEffect(VibrationEffect effect)`, `static createRepeatingEffect(VibrationEffect preamble, VibrationEffect repeatingEffect)` | Each throws `IllegalArgumentException` if an input already repeats. |
| `VibrationEffect.Composition` | `addPrimitive(int primitiveId, float scale, int delay, int delayType)`; `DELAY_TYPE_PAUSE=0`, `DELAY_TYPE_RELATIVE_START_OFFSET=1` | |
| `Build.VERSION` | `int SDK_INT_FULL` | `NoSuchFieldError` on 35 and below. |
| `Build.VERSION_CODES_FULL` | `BAKLAVA=3600000` (and every older code, e.g. `VANILLA_ICE_CREAM=3500000`) | Encoding: `major * 100000 + minor`. |

### 2.3 API 36.1 (Android 16 QPR2, `BAKLAVA_1 = 3600001`)

| Class | Member | Notes |
|---|---|---|
| `android.os.vibrator.HapticFeedbackRequest` | `int getFeedbackConstant()`, `int getFlags()`, `int getUsage()` | final class; created only through the Builder. |
| `HapticFeedbackRequest.Builder` | `Builder(int constant)`, `Builder(@NonNull HapticFeedbackRequest request)`, `@NonNull Builder setFlags(int flags)`, `@NonNull Builder setUsage(int usage)`, `@NonNull HapticFeedbackRequest build()` | `constant` is a `HapticFeedbackConstants` value; `usage` is a `VibrationAttributes.USAGE_*`. |
| `View` | `boolean performHapticFeedback(@NonNull HapticFeedbackRequest request)` | |
| `VibrationAttributes` | `USAGE_GESTURE_INPUT = 98` | Haptic feedback for a user's gesture input that is not direct touch on a UI element, such as a touchscreen pinch or wearable hand gestures. |

**Lint and version guards for 36.1.** androidx `@RequiresApi` (1.10.0) has only `value`/`api` and cannot express a minor level. Lint accepts a 36.1 call only where it can see the guard `Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1`, so keep the call inline in that branch (see `SystemHaptics.kt`). Moving it into a `@RequiresApi(36)` helper produced `NewApi: Call requires API level 36.1` errors in the test run.

### 2.4 API 37 (Android 17, `CINNAMON_BUN`)

No haptics API changes relative to 36.1. The 37 diff's only vibration entry, `VibrationAttributes.USAGE_GESTURE_INPUT`, is a 36.1 member that the 36-based report lists again.

### 2.5 API 37.2 (Android 17 QPR2, `VERSION_CODES_FULL.CINNAMON_BUN_2`)

The 37.2 API diff (37.1 to 37.2) added these classes to `android.os`: `VibrationEffect.Builder`, `VibrationEffect.Envelope`, `VibrationEffect.Event`, `VibrationEffect.Preset` and `VibrationEffect.VibrationParseException`. It changed `VibrationEffect` (`getEvents()`, `parseFromXml(InputStream)`), `Vibrator` (`isPresetSupported(int)`, `getPresetDuration(int)`) and `Build.VERSION_CODES_FULL` (`CINNAMON_BUN_2`). It added `android.view.VibrationEffectInflater` and the package `android.os.multisensory`.

**Value of `CINNAMON_BUN_2`.** The diff page does not print it. Baton uses `3_700_002`, derived from the encoding verified on the 36.1 jar (`BAKLAVA_1=3600001`). That value is UNVERIFIED until compiled against 37.2.

**Developer-guide labelling.** The custom-haptics guide labels the Builder "Android 16 (26Q4)", but the reference and the API diff place it in 37.2. Gate on 37.2.

| Class | Member (verbatim from the reference) | Contract |
|---|---|---|
| `VibrationEffect.Builder` (`public static final`) | `Builder()` | Empty timeline. |
| | `Builder(VibrationEffect effect)` | Copies the effect's events. Throws `IllegalStateException` if the effect repeats and `NullPointerException` if it is null. `Builder(composition).build()` gives an old `Composition` **framework fallback**. |
| | `VibrationEffect.Builder addPreset(long startTimeMillis, VibrationEffect.Preset preset)` | Throws `IllegalArgumentException` on overlap. A preset counts as **1 ms** in the build-time overlap check. |
| | `VibrationEffect.Builder addEnvelope(long startTimeMillis, VibrationEffect.Envelope envelope)` | Throws `IllegalArgumentException` on overlap. Basic envelopes get fallback; waveform envelopes do not. |
| | `VibrationEffect.Builder addEvents(long startTimeShiftMillis, List<VibrationEffect.Event> events)` | Shifts a block of events (e.g. `otherEffect.getEvents()`). |
| | `VibrationEffect.Builder setRepeatingEffect(long startTimeMillis, VibrationEffect effect, long durationMillis)` | Pads each cycle with silence up to `durationMillis`. Nothing can be added after it. |
| | `VibrationEffect build()` | Can be called repeatedly. Throws `IllegalArgumentException` on validation failure and `IllegalStateException` if empty. |
| | (behaviour) | Events must be added in increasing start order. At playback, an event whose slot is still busy is **shifted later, not dropped**, so timing can drift. |
| `VibrationEffect.Preset` | `PRESET_CLICK=1`, `PRESET_TICK=7`, `PRESET_LOW_TICK=8` | Same ids as the matching primitives. |
| | `static Preset create(int presetId)`, `static Preset create(int presetId, float scale)` | `scale` 0..1, else `IllegalArgumentException`. |
| `VibrationEffect.Envelope` | `static Envelope create(VibrationEffect.BasicEnvelopeBuilder builder)`, `static Envelope create(VibrationEffect.WaveformEnvelopeBuilder builder)` | The waveform variant has no fallback. |
| `VibrationEffect.Event` | (class) | One event with a start time relative to the start of its composition. Members were not fetched (UNVERIFIED); Baton does not use them directly. |
| `VibrationEffect.VibrationParseException` | (class) | Thrown by `parseFromXml`. |
| `VibrationEffect` | `abstract List<VibrationEffect.Event> getEvents()` | Throws `IllegalStateException` for a repeating effect and `UnsupportedOperationException` for types that cannot be converted. Primitive start times use the estimates CLICK 12, TICK 5, LOW_TICK 12, SLOW_RISE 500, QUICK_RISE 150, QUICK_FALL 100, THUD 300, SPIN 150 ms. |
| | `static VibrationEffect parseFromXml(InputStream inputStream)` | Throws `VibrationParseException` and `IOException`. **May take seconds; call it on a worker thread.** |
| `Vibrator` | `boolean isPresetSupported(int presetId)` | |
| | `Duration getPresetDuration(int presetId)` | `java.time.Duration`. Throws `IllegalArgumentException` if the preset is unsupported. |
| `android.view.VibrationEffectInflater` (`public final`) | `static VibrationEffectInflater from(Context context)`; `VibrationEffect inflate(int resId)` | Inflates a vibration XML from resources (e.g. `res/xml/`). Throws `InflateException`. |
| `android.os.multisensory.MultisensoryManager` | `void playToken(int tokenConstant)` | Plays the token's audio-haptic feedback. Audio and haptics play together when the token defines both; tokens with only haptics play only haptics. **It may make a sound.** Permissions and threading are not documented (UNVERIFIED). Continuous-feedback sessions (`createContinuousFeedbackSession`, `ContinuousFeedbackSession`) are **hidden**. |
| | `TOKEN_FAILURE_HIGH_EMPHASIS=0`, `TOKEN_FAILURE=1`, `TOKEN_SUCCESS=2`, `TOKEN_START=3`, `TOKEN_PAUSE=4`, `TOKEN_STOP=5`, `TOKEN_CANCEL=6`, `TOKEN_SWITCH_ON=7`, `TOKEN_SWITCH_OFF=8`, `TOKEN_UNLOCK=9`, `TOKEN_LOCK=10`, `TOKEN_LONG_PRESS=11`, `TOKEN_SWIPE_INDICATOR_THRESHOLD_LIMIT=12`, `TOKEN_TAP_HIGH_EMPHASIS=13`, `TOKEN_TAP_MEDIUM_EMPHASIS=14`, `TOKEN_TAP_LOW_EMPHASIS=15`, `TOKEN_DRAG_INDICATOR_THRESHOLD_LIMIT=16`, `TOKEN_DRAG_INDICATOR_CONTINUOUS=17`, `TOKEN_DRAG_INDICATOR_DISCRETE=18`, `TOKEN_KEYPRESS_STANDARD=19`, `TOKEN_KEYPRESS_SPACEBAR=20`, `TOKEN_KEYPRESS_RETURN=21`, `TOKEN_KEYPRESS_DELETE=22` | Obtained with `context.getSystemService(MultisensoryManager::class.java)`. The `Context.*_SERVICE` constant name is UNVERIFIED. |

### 2.6 Vibration XML (for `adb shell cmd vibrator_manager xml`, and on 37.2 for `parseFromXml` and `VibrationEffectInflater`)

Tags and attributes come from AOSP `XmlConstants`; the snippets below were run on the API 35 emulator:

- Tags: `vibration-effect`, `vibration-select`, `predefined-effect`, `primitive-effect`, `vendor-effect`, `waveform-envelope-effect`, `basic-envelope-effect`, `waveform-effect`, `waveform-entry`, `repeating`, `control-point`.
- Attributes: `name`, `fallback`, `durationMs`, `amplitude` (0..255 or `default`), `frequencyHz`, `initialFrequencyHz`, `intensity`, `sharpness`, `initialSharpness`, `scale`, `delayMs`, `delayType`.

```xml
<!-- Verified on the API 35 emulator via `cmd vibrator_manager xml` -->
<vibration-effect><primitive-effect name="click" scale="0.7"/></vibration-effect>
<vibration-effect><waveform-effect><waveform-entry durationMs="20" amplitude="80"/><waveform-entry durationMs="30" amplitude="0"/></waveform-effect></vibration-effect>

<!-- API 36+ only. API 35 rejects it with "Error parsing vibration XML", as expected. The element
     and attribute names come from AOSP XmlConstants, but this exact nesting has not been accepted
     by a device yet (no API 36 image here): UNVERIFIED. -->

<vibration-effect>
  <basic-envelope-effect initialSharpness="0.5">
    <control-point intensity="1.0" sharpness="0.55" durationMs="20"/>
    <control-point intensity="0.0" sharpness="0.3" durationMs="60"/>
  </basic-envelope-effect>
</vibration-effect>
```

Whether 37.2 adds XML tags for Builder timelines (presets at absolute times) is UNVERIFIED. Baton builds timelines in code.

## 3. The tiered engine

### 3.1 Architecture

```text
callers: Compose UI (LocalHaptics), ApprovalActions.respondToApproval, ConnectionService, stream collectors
   |  play(HapticSignature) | playMessage() | textureDelta(chars) / streamDelta(chars)
   v
HapticsEngineImpl (one per process, thread-safe)
   |-- canFeelNow(usage)     Battery Saver -> nothing; MEDIA needs app visible + screen on;
   |                         NOTIFICATION needs visible + screen on (background alerts go through channels)
   |-- render(effect)        first plan in Spec.order that this device supports and that builds without error,
   |                         cached per (effect, forced tier, intensity step of 1/20)
   |      EffectFactory.build(plan, gain) -> VibrationEffect
   |-- admit(spec, ms)       per-signature debounce + "a minor signature never cuts off a more important one"
   v
single daemon thread "baton-haptics" -> Vibrator.vibrate(effect, VibrationAttributes.createForUsage(TOUCH|MEDIA|NOTIFICATION))
                                         (API 26-32: vibrate(effect, AudioAttributes))
```

### 3.2 Tiers

| Tier (`HapticCapabilities.tier`) | Since | Built with | Used when | Fallback if the device lacks it |
|---|---|---|---|---|
| `Timeline` | 37.2 | `VibrationEffect.Builder` + `Preset` + `Envelope.create(BasicEnvelopeBuilder)` via `TimelineBridge` | `SDK_INT_FULL >= 3_700_002` and reflection resolved | **Framework** maps unsupported presets and basic envelopes to fallbacks. |
| `Envelope` | 36 | `BasicEnvelopeBuilder` (intensity + sharpness) | `areEnvelopeEffectsSupported()` | none: silent, so Baton checks first |
| `Primitives` | 31 | `startComposition().addPrimitive(id, scale, delay)` | every primitive of a candidate is supported | none: **one unsupported primitive silences the whole effect**, so Baton tries the next candidate |
| `Waveform` | 26 | `createWaveform(timings, amplitudes, -1)` | `hasAmplitudeControl()` | n/a |
| `Predefined` | 29 | `createPredefined(EFFECT_*)` | API ≥ 29 | system generic pattern |
| `Basic` | 26 | `createWaveform(timings, -1)` (on/off) | always (when the signature has a legacy recipe) | n/a |

Design rules baked into `SignatureBook`:

1. **Each signature has its own tier order; there is no global ladder.**
   - **Transients prefer primitives.** Tick, Press, Detent, Armed, Deny, Texture and Message use the OEM-tuned 5..12 ms CLICK/TICK/LOW_TICK pulses. A basic envelope needs ≥20 ms per ramp, so its shortest click is about 40 ms and feels soft.
   - **Shaped signatures prefer the timeline, then envelopes.** These are Chime's swell, Alarm's rumble, and the Disconnect/Reconnect ramps.
   - **Composite signatures prefer the timeline.** Approve, Knock and Spark pair a crisp preset with an envelope tail.
2. **Every recipe obeys the platform rules, and unit tests enforce it.**
   - Envelopes: at most 16 points, each ≥20 ms, always ending at intensity 0.
   - Timelines: events in start order and non-overlapping, counting each preset's typical duration.
   - Primitives: ids 1..8 with scale 0..1.
   - Waveforms: amplitudes 0..255.
3. **Perceptual spacing** follows the developer guide. Gaps between discrete taps are ≥50 ms, and intensity steps are ≥1.4× apart (Tick 0.5 to Press 0.7; Deny 1.0 then 0.7).
4. **Gain (the user's intensity, 0.2..1.0).**
   - Envelope intensities and primitive/preset scales are multiplied by the gain.
   - Waveform amplitudes are multiplied by `sqrt(gain)`, because amplitude is linear drive and perceived strength is roughly logarithmic.
   - Predefined and on/off effects cannot be scaled.
   - The system's per-usage intensity setting scales the result again; `dumpsys` shows `VibrationScaler` factors 0.6/0.8/1.0/1.2/1.4.
5. **Usage per signature.**
   - `USAGE_TOUCH` for direct responses to the user's own input: Tick, Press, Detent, Armed, Approve, Deny, Spark.
   - `USAGE_NOTIFICATION` for spontaneous events: Knock, Chime, Alarm, Disconnect, Reconnect, Message.
   - `USAGE_MEDIA` for Texture, which accompanies on-screen motion.
   - The Lab previews everything as TOUCH so silent mode does not mute it.
   - Spark is TOUCH on the assumption that the user started the session from the phone. If a session started on the computer should spark, use NOTIFICATION (open question 7).
6. **In-app arbitration (`admit`).**
   - A re-trigger inside a signature's `minIntervalMs` is dropped.
   - While a Baton vibration is still playing (`busyUntil`, from the plan's traced duration), a lower-priority signature is dropped.
   - The platform applies its own arbitration on top (section 7, "Arbitration"). The emulator showed it: MEDIA grains became `ignored_for_higher_importance` while a NOTIFICATION Chime played, and overlapping same-importance grains became `cancelled_superseded`.
7. **37.2 system tokens are opt-in only** (`systemTokens`, a Haptics Lab toggle). A token can play sound and replaces Baton's own haptic identity, so the default is off (open question 6).

### 3.3 Signature catalogue: design intent

Durations are for a Pixel-class actuator, not the emulator's 100 ms mock primitives. "Channel" is the longer pocket variant used by notification channels (section 4).

| Signature | When | Intent and feel |
|---|---|---|
| **Tick** | Selection changed: chips, tabs, toggles, disarming a swipe | The lightest crisp tick (TICK 0.5, sharpness 0.9, about 5 ms), debounced to 30 ms so sweeping across chips never buzzes. |
| **Press** | Buttons and confirmations without semantic weight | A clean CLICK at 0.7, 1.4× Tick. Tells you a press registered and nothing more. |
| **Detent** | Approval swipe passes 35 % | A sharp ratchet notch (TICK 0.8, sharpness 1.0): "you're getting there". |
| **Armed** | Approval swipe passes 55 % (the commit point) | A full CLICK 1.0 that is rounder than Press (sharpness 0.6..0.7): "release now to commit". |
| **Approve** | `respondToApproval(allow)` | Rising confirmation, a "lift then lock": a soft 70 ms swell (QUICK_RISE 0.45, or envelope sharpness 0.55) resolving into a crisp CLICK 1.0. About 120 ms. |
| **Deny** | `respondToApproval(deny)` | Two soft, dull thuds (LOW_TICK 1.0 then 0.7, 90 ms apart, sharpness 0.15 then 0.05): a "nope-nope" that falls in energy. Never sharp, so it does not read as an error. |
| **Knock** | An agent needs approval | Knock-knock: two strong CLICKs 130 ms apart, each with a short low-sharpness ring-out on the timeline tier. Polite but unmistakable. The channel variant is knock-knock, pause, knock-knock (about 830 ms) so it is felt in a pocket. |
| **Chime** | An agent finished its turn | Swell and settle: three ascending taps (0.5, 0.7, 1.0 at 70 ms spacing) ending in a bright click with a soft 200 ms tail (QUICK_FALL 0.3, or an envelope decay). About 440 ms on the envelope tier. |
| **Alarm** | An error | A low hit followed by a decaying, rough rumble: intensities 1.0, 0.45, 0.75, 0.3, 0.55, 0.2 at sharpness ≤0.15, about 320 ms. Felt as wrong without being as loud as a ringtone. |
| **Spark** | A session started | Ignition: an accelerating triplet of ticks (0.35, 0.5, 0.7 at 25..30 ms gaps) into a bright CLICK, plus a short sparkle tail on the timeline tier. |
| **Texture** | Streaming output of the on-screen session | A feather-light, irregular LOW_TICK grain (level 0.10..0.32) at most every 90..113 ms with ±10 % strength jitter, like someone typing. The governor rules are in section 3.5. |
| **Disconnect** | Bridge connection lost | Power-down: a tick, then a ramp from bright to dull over 260..300 ms (TICK, then intensity 0.6 to 0.35 to 0, sharpness 0.6 to 0.3 to 0). |
| **Reconnect** | Connection restored | Power-up, the mirror of Disconnect: a dull-to-bright swell (sharpness 0.2 to 0.75) ending in a crisp tick. About 240 ms. |
| **Message** (engine-only) | A new message in a followed session | A "bloop": a medium click and a lighter tick 50 ms later. Quieter and shorter than Knock. Exposed as `HapticsEngineImpl.playMessage()` until the contract gets `HapticSignature.Message` (open question 3). |

### 3.4 Signature catalogue: exact recipes (generated from `SignatureBook.kt`)

These tables were generated from the compiled `SignatureBook` by a JVM test, so they match the code exactly. Notation:

- Envelope points are `(intensity, sharpness, ramp ms)`, after `init sharpness`.
- Waveform entries are `ms@amplitude`.
- `+N ms` on a primitive is the pause before it.
- Timeline events are `@start ms`.
- Primitives `#1`, `#2`, ... are alternative candidates: the first one whose primitives are all supported wins.

| Signature | Usage | Priority | Debounce | Tier order |
|---|---|---|---|---|
| Tick | Touch | 10 | 30 ms | Primitives → Timeline → Predefined → Waveform → Envelope |
| Press | Touch | 20 | 50 ms | Primitives → Timeline → Predefined → Waveform → Envelope |
| Detent | Touch | 25 | 60 ms | Primitives → Timeline → Predefined → Waveform → Envelope |
| Armed | Touch | 30 | 120 ms | Primitives → Timeline → Predefined → Waveform → Envelope |
| Approve | Touch | 60 | 300 ms | Timeline → Primitives → Envelope → Waveform → Predefined → Basic |
| Deny | Touch | 60 | 300 ms | Primitives → Timeline → Envelope → Waveform → Predefined → Basic |
| Knock | Notification | 80 | 1500 ms | Timeline → Primitives → Envelope → Waveform → Predefined → Basic |
| Chime | Notification | 70 | 1500 ms | Timeline → Envelope → Primitives → Waveform → Predefined → Basic |
| Alarm | Notification | 90 | 1500 ms | Timeline → Envelope → Primitives → Waveform → Predefined → Basic |
| Spark | Touch | 50 | 500 ms | Timeline → Primitives → Envelope → Waveform → Predefined → Basic |
| Texture | Media | 0 | 60 ms | Primitives → Timeline → Envelope → Waveform |
| Disconnect | Notification | 40 | 2000 ms | Timeline → Envelope → Primitives → Waveform → Predefined |
| Reconnect | Notification | 40 | 2000 ms | Timeline → Envelope → Primitives → Waveform → Predefined |
| Message | Notification | 35 | 800 ms | Primitives → Timeline → Envelope → Waveform → Predefined → Basic |

#### Tick

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_TICK 0.50 |
| Envelope (36) | init sharpness 0.90: (0.35, 0.90, 20) → (0.00, 0.90, 20) — **40 ms** |
| Primitives (31) #1 | TICK 0.50 |
| Primitives (31) #2 | CLICK 0.30 |
| Waveform (26) | 0@0, 10@140 — **10 ms** |
| Predefined (29) | EFFECT_TICK |
| 37.2 token (opt-in) | TOKEN_TAP_LOW_EMPHASIS |

#### Press

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_CLICK 0.70 |
| Envelope (36) | init sharpness 0.80: (0.70, 0.85, 20) → (0.00, 0.80, 25) — **45 ms** |
| Primitives (31) #1 | CLICK 0.70 |
| Primitives (31) #2 | TICK 1.00 |
| Waveform (26) | 0@0, 14@200 — **14 ms** |
| Predefined (29) | EFFECT_CLICK |
| 37.2 token (opt-in) | TOKEN_TAP_MEDIUM_EMPHASIS |

#### Detent

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_TICK 0.80 |
| Envelope (36) | init sharpness 1.00: (0.50, 1.00, 20) → (0.00, 1.00, 20) — **40 ms** |
| Primitives (31) #1 | TICK 0.80 |
| Primitives (31) #2 | CLICK 0.45 |
| Waveform (26) | 0@0, 12@170 — **12 ms** |
| Predefined (29) | EFFECT_TICK |
| 37.2 token (opt-in) | TOKEN_DRAG_INDICATOR_DISCRETE |

#### Armed

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_CLICK 1.00 |
| Envelope (36) | init sharpness 0.60: (1.00, 0.70, 20) → (0.00, 0.60, 30) — **50 ms** |
| Primitives (31) #1 | CLICK 1.00 |
| Waveform (26) | 0@0, 18@255 — **18 ms** |
| Predefined (29) | EFFECT_HEAVY_CLICK |
| 37.2 token (opt-in) | TOKEN_SWIPE_INDICATOR_THRESHOLD_LIMIT |

#### Approve

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 envelope [init sharpness 0.25: (0.45, 0.55, 70) → (0.00, 0.60, 20) — **90 ms**]; @95 PRESET_CLICK 1.00 |
| Envelope (36) | init sharpness 0.25: (0.45, 0.55, 70) → (1.00, 0.95, 20) → (0.00, 1.00, 30) — **120 ms** |
| Primitives (31) #1 | QUICK_RISE 0.45, CLICK 1.00 |
| Primitives (31) #2 | TICK 0.60, +60 ms CLICK 1.00 |
| Waveform (26) | 0@0, 20@50, 20@90, 20@140, 15@255 — **75 ms** |
| Predefined (29) | EFFECT_CLICK |
| Basic on/off (26) | [0, 35] |
| 37.2 token (opt-in) | TOKEN_SUCCESS |

#### Deny

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_LOW_TICK 1.00; @100 PRESET_LOW_TICK 0.70 |
| Envelope (36) | init sharpness 0.15: (0.80, 0.15, 20) → (0.00, 0.10, 50) → (0.00, 0.10, 40) → (0.55, 0.05, 20) → (0.00, 0.00, 60) — **190 ms** |
| Primitives (31) #1 | LOW_TICK 1.00, +90 ms LOW_TICK 0.70 |
| Primitives (31) #2 | TICK 0.90, +90 ms TICK 0.60 |
| Waveform (26) | 0@0, 35@150, 75@0, 30@90 — **140 ms** |
| Predefined (29) | EFFECT_HEAVY_CLICK |
| Basic on/off (26) | [0, 30, 80, 30] |
| 37.2 token (opt-in) | TOKEN_CANCEL |

#### Knock

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_CLICK 1.00; @12 envelope [init sharpness 0.30: (0.40, 0.30, 20) → (0.00, 0.20, 50) — **70 ms**]; @140 PRESET_CLICK 1.00; @152 envelope [init sharpness 0.30: (0.45, 0.30, 20) → (0.00, 0.20, 70) — **90 ms**] |
| Envelope (36) | init sharpness 0.50: (1.00, 0.55, 20) → (0.25, 0.35, 30) → (0.00, 0.30, 40) → (0.00, 0.30, 50) → (1.00, 0.55, 20) → (0.25, 0.35, 30) → (0.00, 0.30, 60) — **250 ms** |
| Primitives (31) #1 | CLICK 1.00, +130 ms CLICK 1.00 |
| Waveform (26) | 0@0, 30@255, 110@0, 30@255 — **170 ms** |
| Predefined (29) | EFFECT_DOUBLE_CLICK |
| Basic on/off (26) | [0, 40, 110, 40] |
| Channel envelope | init sharpness 0.40: (1.00, 0.45, 20) → (0.30, 0.35, 30) → (0.00, 0.30, 50) → (0.00, 0.30, 60) → (1.00, 0.45, 20) → (0.30, 0.35, 30) → (0.00, 0.30, 80) → (0.00, 0.30, 250) → (1.00, 0.45, 20) → (0.30, 0.35, 30) → (0.00, 0.30, 50) → (0.00, 0.30, 60) → (1.00, 0.45, 20) → (0.30, 0.35, 30) → (0.00, 0.30, 80) — **830 ms** |
| Channel primitives | CLICK 1.00, +130 ms CLICK 1.00, +350 ms CLICK 1.00, +130 ms CLICK 1.00 |
| Channel waveform | 0@0, 40@255, 100@0, 40@255, 350@0, 40@255, 100@0, 40@255 — **710 ms** |
| Channel pattern (26-34) | [0, 50, 100, 50, 350, 50, 100, 50] |

#### Chime

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_TICK 0.50; @70 PRESET_TICK 0.70; @140 PRESET_CLICK 1.00; @155 envelope [init sharpness 0.70: (0.40, 0.60, 20) → (0.00, 0.40, 200) — **220 ms**] |
| Envelope (36) | init sharpness 0.50: (0.35, 0.60, 20) → (0.00, 0.60, 30) → (0.00, 0.60, 40) → (0.55, 0.70, 20) → (0.00, 0.70, 30) → (0.00, 0.70, 40) → (1.00, 0.85, 20) → (0.35, 0.60, 80) → (0.00, 0.45, 160) — **440 ms** |
| Primitives (31) #1 | TICK 0.50, +70 ms TICK 0.70, +70 ms CLICK 1.00, +20 ms QUICK_FALL 0.30 |
| Primitives (31) #2 | TICK 0.50, +70 ms TICK 0.70, +70 ms CLICK 1.00 |
| Waveform (26) | 0@0, 15@100, 55@0, 18@160, 55@0, 25@255, 40@110, 60@50 — **268 ms** |
| Predefined (29) | EFFECT_CLICK |
| Basic on/off (26) | [0, 20, 60, 20, 60, 40] |
| Channel envelope | init sharpness 0.50: (0.35, 0.60, 20) → (0.00, 0.60, 30) → (0.00, 0.60, 40) → (0.55, 0.70, 20) → (0.00, 0.70, 30) → (0.00, 0.70, 40) → (1.00, 0.85, 20) → (0.35, 0.60, 80) → (0.00, 0.45, 160) — **440 ms** |
| Channel primitives | TICK 0.60, +70 ms TICK 0.80, +70 ms CLICK 1.00, +20 ms QUICK_FALL 0.40 |
| Channel waveform | 0@0, 25@140, 60@0, 30@200, 60@0, 45@255, 50@120, 70@60 — **340 ms** |
| Channel pattern (26-34) | [0, 30, 70, 30, 70, 60] |

#### Alarm

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_LOW_TICK 1.00; @15 envelope [init sharpness 0.10: (1.00, 0.15, 20) → (0.45, 0.05, 40) → (0.75, 0.10, 30) → (0.30, 0.05, 40) → (0.55, 0.10, 30) → (0.20, 0.00, 40) → (0.00, 0.00, 120) — **320 ms**] |
| Envelope (36) | init sharpness 0.10: (1.00, 0.15, 20) → (0.45, 0.05, 40) → (0.75, 0.10, 30) → (0.30, 0.05, 40) → (0.55, 0.10, 30) → (0.20, 0.00, 40) → (0.00, 0.00, 120) — **320 ms** |
| Primitives (31) #1 | THUD 1.00, +40 ms LOW_TICK 0.80, +40 ms LOW_TICK 0.60 |
| Primitives (31) #2 | LOW_TICK 1.00, +45 ms LOW_TICK 1.00, +45 ms LOW_TICK 0.80, +45 ms LOW_TICK 0.60 |
| Primitives (31) #3 | CLICK 1.00, +50 ms CLICK 0.70, +50 ms CLICK 0.50 |
| Waveform (26) | 0@0, 60@255, 25@60, 45@200, 25@50, 45@150, 25@40, 60@90 — **285 ms** |
| Predefined (29) | EFFECT_HEAVY_CLICK |
| Basic on/off (26) | [0, 80, 60, 120] |
| Channel envelope | init sharpness 0.10: (1.00, 0.15, 20) → (0.45, 0.05, 40) → (0.85, 0.10, 30) → (0.35, 0.05, 40) → (0.70, 0.10, 30) → (0.30, 0.05, 40) → (0.50, 0.10, 30) → (0.15, 0.00, 40) → (0.00, 0.00, 160) — **430 ms** |
| Channel primitives | THUD 1.00, +40 ms LOW_TICK 0.80, +40 ms LOW_TICK 0.60 |
| Channel waveform | 0@0, 80@255, 30@60, 60@210, 30@50, 60@170, 30@40, 90@110 — **380 ms** |
| Channel pattern (26-34) | [0, 100, 60, 150] |
| 37.2 token (opt-in) | TOKEN_FAILURE |

#### Spark

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_TICK 0.35; @30 PRESET_TICK 0.50; @60 PRESET_TICK 0.70; @100 PRESET_CLICK 1.00; @115 envelope [init sharpness 0.90: (0.30, 0.90, 20) → (0.00, 0.70, 80) — **100 ms**] |
| Envelope (36) | init sharpness 0.90: (0.30, 0.90, 20) → (0.10, 0.90, 20) → (0.45, 0.95, 20) → (0.10, 0.95, 20) → (1.00, 1.00, 20) → (0.00, 0.80, 60) — **160 ms** |
| Primitives (31) #1 | TICK 0.35, +25 ms TICK 0.50, +25 ms TICK 0.70, +40 ms CLICK 1.00 |
| Waveform (26) | 0@0, 8@70, 22@0, 8@110, 22@0, 10@150, 30@0, 20@255 — **120 ms** |
| Predefined (29) | EFFECT_CLICK |
| Basic on/off (26) | [0, 15, 30, 40] |
| 37.2 token (opt-in) | TOKEN_START |

#### Texture

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_LOW_TICK 0.20 |
| Envelope (36) | init sharpness 0.90: (0.20, 0.90, 20) → (0.00, 0.90, 20) — **40 ms** |
| Primitives (31) #1 | LOW_TICK 0.20 |
| Primitives (31) #2 | TICK 0.16 |
| Waveform (26) | 0@0, 12@80 — **12 ms** |

#### Disconnect

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_TICK 0.70; @20 envelope [init sharpness 0.60: (0.45, 0.45, 20) → (0.25, 0.20, 100) → (0.00, 0.00, 140) — **260 ms**] |
| Envelope (36) | init sharpness 0.70: (0.60, 0.60, 20) → (0.35, 0.30, 120) → (0.00, 0.00, 160) — **300 ms** |
| Primitives (31) #1 | QUICK_FALL 0.60, +60 ms LOW_TICK 0.50 |
| Primitives (31) #2 | TICK 0.80, +80 ms LOW_TICK 0.60 |
| Primitives (31) #3 | TICK 0.80, +80 ms TICK 0.50 |
| Waveform (26) | 0@0, 30@170, 30@110, 40@65, 50@30 — **150 ms** |
| Predefined (29) | EFFECT_TICK |

#### Reconnect

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 envelope [init sharpness 0.00: (0.30, 0.20, 90) → (0.55, 0.70, 70) → (0.00, 0.80, 20) — **180 ms**]; @190 PRESET_TICK 0.90 |
| Envelope (36) | init sharpness 0.00: (0.30, 0.20, 100) → (0.65, 0.75, 100) → (0.00, 0.85, 40) — **240 ms** |
| Primitives (31) #1 | LOW_TICK 0.50, +40 ms QUICK_RISE 0.50, TICK 0.90 |
| Primitives (31) #2 | LOW_TICK 0.60, +80 ms TICK 0.80 |
| Primitives (31) #3 | TICK 0.50, +80 ms TICK 0.80 |
| Waveform (26) | 0@0, 40@40, 40@80, 40@140, 20@220 — **140 ms** |
| Predefined (29) | EFFECT_CLICK |

#### Message

| Tier | Recipe (envelope points are (intensity, sharpness, ramp ms); waveform is ms@amplitude) |
|---|---|
| Timeline (37.2) | @0 PRESET_CLICK 0.55; @60 PRESET_TICK 0.35 |
| Envelope (36) | init sharpness 0.45: (0.60, 0.55, 20) → (0.00, 0.40, 40) → (0.00, 0.40, 30) → (0.25, 0.60, 20) → (0.00, 0.50, 30) — **140 ms** |
| Primitives (31) #1 | CLICK 0.55, +50 ms TICK 0.35 |
| Waveform (26) | 0@0, 20@150, 50@0, 12@70 — **82 ms** |
| Predefined (29) | EFFECT_TICK |
| Basic on/off (26) | [0, 25] |

### 3.5 Streaming texture governor

`TextureGovernor` turns a firehose of text deltas into a sparse texture. The policy:

- **At most one grain per `minIntervalMs`,** jittered ×0.85..×1.25 so it never feels mechanical. The engine sets `minIntervalMs = max(90, LOW_TICK duration + 20)`, which is 90 ms on a Pixel and 120 ms on the emulator's 100 ms mock primitive. Grains therefore never overlap, which the platform would otherwise report as `cancelled_superseded` (seen before this fix).
- **Strength follows the typing rate.** An EMA of characters per second (α 0.2) maps 0..400 chars/s onto level 0.10..0.32, with ±10 % jitter, then multiplies by the user's intensity.
- **Fatigue guard.** After 20 s of continuous streaming it thins to one grain per 600 ms. A pause over 1.5 s starts a new burst.
- **Budget.** 240 grains per rolling minute at most.
- **Only while visible.** Texture plays only while Baton is visible and the screen is on (`USAGE_MEDIA`), and only for the session on screen; the caller must not feed background sessions. `onStop` of the process lifecycle resets the governor.

The unit test drives 1,000 deltas over 10 s and asserts 70..115 grains, all within level 0.05..0.4.

### 3.6 How the engine answers the contract

| Contract member | Implementation |
|---|---|
| `capabilities` | `DeviceHaptics.toCapabilities()`: `tier` is `bestTier.label`, and `primitives` lists the supported names. |
| `enabled` | Gate for everything, including Lab previews. |
| `intensity` | 0..1 (settings provide 0.2..1.0), quantised to 1/20 for the render cache. |
| `play(signature)` | `HapticSignature.toEffect()` is an exhaustive `when`, so a new contract signature without a recipe fails compilation. Then canFeelNow, render, admit and dispatch. |
| `curve(signature)` | `trace()` of the plan this phone would play: a list of `(ms, intensity 0..1)`. Sharpness is available internally to colour the Lab curves. |

### 3.7 Source files

Copy these into Baton. Paths are relative to `android/app/src/main/java/com/homycdev/baton/`. `haptics/HapticEngine.kt` (the contract) stays as it is.

| File | Role | Listed in |
|---|---|---|
| `haptics/HapticsModel.kt` | ids, tiers, usages, recipe and plan types, `Sdk.full` | 3.7 |
| `haptics/SignatureBook.kt` | all recipes (the haptic language) | 3.7 |
| `haptics/HapticsProbe.kt` | capability detection, `DeviceHaptics` | 3.7 |
| `haptics/EffectFactory.kt` | plans to `VibrationEffect`; curves for the Lab | 3.7 |
| `haptics/TextureGovernor.kt` | streaming texture policy | 3.7 |
| `haptics/Api372.kt` | reflection bridge to the 37.2 Builder, presets and `MultisensoryManager` | 3.7 |
| `haptics/HapticsEngineImpl.kt` | **contract stub replaced**: the engine | 3.7 |
| `haptics/NotificationVibrations.kt` | **contract stub replaced**: channel vibration | 4 |
| `haptics/ComposeHaptics.kt` | `rememberHapticClick`, `SwipeHaptics`, `streamDelta`, `StreamingTexture` | 5 |
| `haptics/SystemHaptics.kt` | `View.performSystemHaptic` (36.1 `HapticFeedbackRequest`) | 5 |
| `ui/samples/ApprovalSwipeSample.kt` | compiled usage sample for the approval card (optional) | 5 |
| `ui/screens/lab/HapticsLabScreen.kt` | **contract stub replaced**: the Haptics Lab | 6 |
| `src/test/.../haptics/SignatureBookTest.kt` | recipe rule tests | 3.8 |

**`android/app/src/main/java/com/homycdev/baton/haptics/HapticsModel.kt`** (325 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.os.Build
import androidx.annotation.RequiresApi

/** SDK-level helpers that are safe on every API level >= 26 (minSdk). */
internal object Sdk {
    /** Build.VERSION_CODES_FULL encoding is major * 100_000 + minor. BAKLAVA_1 = Android 16 QPR2. */
    const val FULL_36_1: Int = 3_600_001

    /** CINNAMON_BUN_2 = Android 17 QPR2 (SDK 37.2). Not in the 36.1 stubs, so spelled out here. */
    const val FULL_37_2: Int = 3_700_002

    /**
     * Build.VERSION.SDK_INT_FULL. The field only exists on API 36+ (reading it earlier throws
     * NoSuchFieldError), so older releases get a synthesised major * 100_000 value.
     */
    val full: Int by lazy {
        if (Build.VERSION.SDK_INT >= 36) Api36.sdkIntFull() else Build.VERSION.SDK_INT * 100_000
    }

    @RequiresApi(36)
    private object Api36 {
        fun sdkIntFull(): Int = Build.VERSION.SDK_INT_FULL
    }
}

/** VibrationEffect.Composition.PRIMITIVE_* (THUD, SPIN and LOW_TICK need API 31). */
internal object PrimitiveId {
    const val CLICK = 1
    const val THUD = 2
    const val SPIN = 3
    const val QUICK_RISE = 4
    const val SLOW_RISE = 5
    const val QUICK_FALL = 6
    const val TICK = 7
    const val LOW_TICK = 8

    val ALL: IntArray = intArrayOf(CLICK, THUD, SPIN, QUICK_RISE, SLOW_RISE, QUICK_FALL, TICK, LOW_TICK)

    fun name(id: Int): String = when (id) {
        CLICK -> "CLICK"
        THUD -> "THUD"
        SPIN -> "SPIN"
        QUICK_RISE -> "QUICK_RISE"
        SLOW_RISE -> "SLOW_RISE"
        QUICK_FALL -> "QUICK_FALL"
        TICK -> "TICK"
        LOW_TICK -> "LOW_TICK"
        else -> "PRIMITIVE_$id"
    }

    /** Typical durations. Only used when Vibrator.getPrimitiveDurations is unavailable or 0. */
    fun estimateMs(id: Int): Int = when (id) {
        CLICK -> 12
        THUD -> 300
        SPIN -> 150
        QUICK_RISE -> 150
        SLOW_RISE -> 500
        QUICK_FALL -> 100
        TICK -> 5
        LOW_TICK -> 12
        else -> 20
    }

    /** Nominal "brightness" used only to colour Haptics Lab curves. */
    fun nominalSharpness(id: Int): Float = when (id) {
        CLICK -> 0.8f
        TICK -> 0.95f
        LOW_TICK -> 0.3f
        THUD -> 0.15f
        SPIN -> 0.6f
        QUICK_RISE -> 0.6f
        SLOW_RISE -> 0.5f
        QUICK_FALL -> 0.5f
        else -> 0.5f
    }
}

/** VibrationEffect.EFFECT_* (API 29). */
internal object PredefinedId {
    const val CLICK = 0
    const val DOUBLE_CLICK = 1
    const val TICK = 2
    const val HEAVY_CLICK = 5

    fun name(id: Int): String = when (id) {
        CLICK -> "EFFECT_CLICK"
        DOUBLE_CLICK -> "EFFECT_DOUBLE_CLICK"
        TICK -> "EFFECT_TICK"
        HEAVY_CLICK -> "EFFECT_HEAVY_CLICK"
        else -> "EFFECT_$id"
    }
}

/** VibrationEffect.Preset.PRESET_* (SDK 37.2). Same values as the matching primitives. */
internal object PresetId {
    const val CLICK = 1
    const val TICK = 7
    const val LOW_TICK = 8
}

/** android.os.multisensory.MultisensoryManager.TOKEN_* (SDK 37.2). */
internal object Token {
    const val FAILURE_HIGH_EMPHASIS = 0
    const val FAILURE = 1
    const val SUCCESS = 2
    const val START = 3
    const val PAUSE = 4
    const val STOP = 5
    const val CANCEL = 6
    const val SWITCH_ON = 7
    const val SWITCH_OFF = 8
    const val UNLOCK = 9
    const val LOCK = 10
    const val LONG_PRESS = 11
    const val SWIPE_INDICATOR_THRESHOLD_LIMIT = 12
    const val TAP_HIGH_EMPHASIS = 13
    const val TAP_MEDIUM_EMPHASIS = 14
    const val TAP_LOW_EMPHASIS = 15
    const val DRAG_INDICATOR_THRESHOLD_LIMIT = 16
    const val DRAG_INDICATOR_CONTINUOUS = 17
    const val DRAG_INDICATOR_DISCRETE = 18
    const val KEYPRESS_STANDARD = 19
    const val KEYPRESS_SPACEBAR = 20
    const val KEYPRESS_RETURN = 21
    const val KEYPRESS_DELETE = 22
}

/** Rendering tiers, richest first. Labels are what HapticCapabilities.tier shows. */
internal enum class Tier(val label: String) {
    /** SDK 37.2 VibrationEffect.Builder: presets + envelopes on one timeline, framework fallback. */
    Timeline("Timeline"),

    /** API 36 VibrationEffect.BasicEnvelopeBuilder (intensity + sharpness control points). */
    Envelope("Envelope"),

    /** API 31 VibrationEffect.Composition primitives (API 30 lacks THUD/SPIN/LOW_TICK). */
    Primitives("Primitives"),

    /** API 26 VibrationEffect.createWaveform(timings, amplitudes, -1); needs amplitude control. */
    Waveform("Waveform"),

    /** API 29 VibrationEffect.createPredefined (EFFECT_CLICK, ...). */
    Predefined("Predefined"),

    /** API 26 on/off VibrationEffect.createWaveform(timings, -1). */
    Basic("Basic"),

    None("None"),
}

/** Which user setting / platform policy a vibration falls under. */
internal enum class Usage {
    /** VibrationAttributes.USAGE_TOUCH: a direct response to the user's own touch. */
    Touch,

    /** VibrationAttributes.USAGE_MEDIA: an accompaniment to on-screen motion (streaming texture). */
    Media,

    /** VibrationAttributes.USAGE_NOTIFICATION: a spontaneous event that seeks attention. */
    Notification,
}

/** The engine's vocabulary: every HapticSignature plus extras that are not in the contract yet. */
internal enum class Effect(val signature: HapticSignature?) {
    Tick(HapticSignature.Tick),
    Press(HapticSignature.Press),
    Detent(HapticSignature.Detent),
    Armed(HapticSignature.Armed),
    Approve(HapticSignature.Approve),
    Deny(HapticSignature.Deny),
    Knock(HapticSignature.Knock),
    Chime(HapticSignature.Chime),
    Alarm(HapticSignature.Alarm),
    Spark(HapticSignature.Spark),
    Texture(HapticSignature.Texture),
    Disconnect(HapticSignature.Disconnect),
    Reconnect(HapticSignature.Reconnect),

    /** "Message arrived". Add HapticSignature.Message to the contract to expose it to callers. */
    Message(null);

    val title: String get() = signature?.label ?: name
    val blurb: String get() = signature?.description ?: "Bloop: a new message in a session you follow"
}

/** Exhaustive on purpose: adding a HapticSignature without a recipe fails compilation. */
internal fun HapticSignature.toEffect(): Effect = when (this) {
    HapticSignature.Tick -> Effect.Tick
    HapticSignature.Press -> Effect.Press
    HapticSignature.Detent -> Effect.Detent
    HapticSignature.Armed -> Effect.Armed
    HapticSignature.Approve -> Effect.Approve
    HapticSignature.Deny -> Effect.Deny
    HapticSignature.Knock -> Effect.Knock
    HapticSignature.Chime -> Effect.Chime
    HapticSignature.Alarm -> Effect.Alarm
    HapticSignature.Spark -> Effect.Spark
    HapticSignature.Texture -> Effect.Texture
    HapticSignature.Disconnect -> Effect.Disconnect
    HapticSignature.Reconnect -> Effect.Reconnect
}

/** Envelope control point: ramp to [intensity] / [sharpness] (both 0..1) over [ms]. */
internal data class EnvPoint(val intensity: Float, val sharpness: Float, val ms: Long)

/** A BasicEnvelopeBuilder recipe. Starts at intensity 0 and must end at intensity 0. */
internal data class EnvelopeRecipe(val initialSharpness: Float, val points: List<EnvPoint>) {
    init {
        require(points.isNotEmpty() && points.last().intensity == 0f) {
            "A basic envelope must end at intensity 0"
        }
    }
}

/** One composition primitive; [delayMs] is the pause before it (DELAY_TYPE_PAUSE). */
internal data class PrimitiveStep(val id: Int, val scale: Float, val delayMs: Int = 0)

/** createWaveform(timings, amplitudes, -1). Index 0 is the initial delay (amplitude 0). */
internal class WaveRecipe(val timings: LongArray, val amplitudes: IntArray) {
    init {
        require(timings.size == amplitudes.size) { "timings and amplitudes differ in length" }
    }

    /** On/off pattern (off, on, off, ...) for NotificationChannel.setVibrationPattern. */
    fun toOnOffPattern(): LongArray {
        val out = ArrayList<Long>()
        var on = false
        var acc = 0L
        for (i in timings.indices) {
            val segmentOn = amplitudes[i] > 0
            if (segmentOn == on) {
                acc += timings[i]
            } else {
                out += acc
                acc = timings[i]
                on = segmentOn
            }
        }
        out += acc
        return out.toLongArray()
    }
}

/** An element of an SDK 37.2 timeline, anchored at an absolute start time. */
internal sealed interface TimelineEvent {
    val startMs: Long
}

internal data class PresetAt(override val startMs: Long, val presetId: Int, val scale: Float) : TimelineEvent

internal data class EnvelopeAt(override val startMs: Long, val envelope: EnvelopeRecipe) : TimelineEvent

/** Richer, longer version of a signature for a notification channel (felt in a pocket). */
internal class ChannelVariant(
    val envelope: EnvelopeRecipe?,
    val primitives: List<PrimitiveStep>?,
    val wave: WaveRecipe?,
    val pattern: LongArray,
) {
    companion object {
        fun of(spec: Spec): ChannelVariant = ChannelVariant(
            envelope = spec.envelope,
            primitives = spec.primitives.firstOrNull(),
            wave = spec.wave,
            pattern = spec.legacy ?: spec.wave?.toOnOffPattern() ?: longArrayOf(0, 40),
        )
    }
}

/** Everything the engine needs to render one signature on any device. */
internal class Spec(
    val effect: Effect,
    val usage: Usage,
    /** Higher wins while another Baton vibration is still playing. */
    val priority: Int,
    /** Re-triggers closer than this are dropped (debounce / anti-buzz). */
    val minIntervalMs: Long,
    /** Tiers to try, in order; the first one this device supports wins. */
    val order: List<Tier>,
    val timeline: List<TimelineEvent>? = null,
    val envelope: EnvelopeRecipe? = null,
    /** Candidate compositions; the first whose primitives are all supported wins. */
    val primitives: List<List<PrimitiveStep>> = emptyList(),
    val wave: WaveRecipe? = null,
    val predefined: Int? = null,
    /** On/off timings starting with an off period; null = stay silent on such devices. */
    val legacy: LongArray? = null,
    val channel: ChannelVariant? = null,
    /** Optional SDK 37.2 MultisensoryManager token for the "system feel" experiment. */
    val token: Int? = null,
)

/** One concrete way to render a signature. */
internal sealed interface Plan {
    val tier: Tier
}

internal class TimelinePlan(val events: List<TimelineEvent>) : Plan {
    override val tier: Tier get() = Tier.Timeline
}

internal class EnvelopePlan(val recipe: EnvelopeRecipe) : Plan {
    override val tier: Tier get() = Tier.Envelope
}

internal class PrimitivePlan(val steps: List<PrimitiveStep>) : Plan {
    override val tier: Tier get() = Tier.Primitives
}

internal class WaveformPlan(val recipe: WaveRecipe) : Plan {
    override val tier: Tier get() = Tier.Waveform
}

internal class PredefinedPlan(val id: Int) : Plan {
    override val tier: Tier get() = Tier.Predefined
}

internal class LegacyPlan(val timings: LongArray) : Plan {
    override val tier: Tier get() = Tier.Basic
}

/** A sample of a signature's intensity curve for the Haptics Lab (sharpness colours it). */
internal data class TracePoint(val tMs: Long, val intensity: Float, val sharpness: Float)
```

**`android/app/src/main/java/com/homycdev/baton/haptics/SignatureBook.kt`** (315 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

/**
 * Baton's haptic language (DESIGN.md section 6), one recipe per rendering tier.
 *
 * Vocabulary:
 *  - rising contour = positive / coming alive; falling contour = negative / going away
 *  - high sharpness = crisp, precise, light; low sharpness = round, heavy, serious
 *  - rhythm is the identity: knock-knock (2 even), ti-ti-DING (3 rising), uh-uh (2 falling)
 *  - in-app feedback stays short (Tick 5 ms ... Chime 440 ms); channel variants are longer so
 *    they are felt in a pocket.
 *
 * Envelope points: (intensity 0..1, sharpness 0..1, ms to ramp there). Every point is >= 20 ms,
 * the minimum control-point duration every envelope-capable device must accept.
 * Primitive steps: (primitive, scale 0..1, pause before it in ms). Waveforms: (ms, amplitude 0..255).
 */
internal object SignatureBook {

    fun spec(effect: Effect): Spec = specs.getValue(effect)

    private val specs: Map<Effect, Spec> by lazy { Effect.entries.associateWith { build(it) } }

    /** Transients: OEM-tuned primitives beat 20 ms envelope ramps. Never on/off motors. */
    private val TRANSIENT = listOf(Tier.Primitives, Tier.Timeline, Tier.Predefined, Tier.Waveform, Tier.Envelope)

    /** Swell-plus-snap signatures: the timeline mixes both; otherwise crisp primitives first. */
    private val CRISP_FIRST = listOf(Tier.Timeline, Tier.Primitives, Tier.Envelope, Tier.Waveform, Tier.Predefined, Tier.Basic)

    /** Continuous signatures (rumbles, sweeps, bell tails): envelopes express them best. */
    private val ENVELOPE_FIRST = listOf(Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined, Tier.Basic)

    private fun build(effect: Effect): Spec = when (effect) {
        // Lightest crisp detent of a mechanical selector; must not tire during rapid changes.
        Effect.Tick -> Spec(
            effect, Usage.Touch, priority = 10, minIntervalMs = 30, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.TICK, 0.5f)),
            envelope = env(0.9f, pt(0.35f, 0.9f, 20), pt(0f, 0.9f, 20)),
            primitives = listOf(listOf(tick(0.5f)), listOf(click(0.3f))),
            wave = wave(0L to 0, 10L to 140),
            predefined = PredefinedId.TICK,
            token = Token.TAP_LOW_EMPHASIS,
        )

        // A firm, satisfying physical-button click; stronger than Tick, still under 20 ms.
        Effect.Press -> Spec(
            effect, Usage.Touch, priority = 20, minIntervalMs = 50, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.CLICK, 0.7f)),
            envelope = env(0.8f, pt(0.7f, 0.85f, 20), pt(0f, 0.8f, 25)),
            primitives = listOf(listOf(click(0.7f)), listOf(tick(1f))),
            wave = wave(0L to 0, 14L to 200),
            predefined = PredefinedId.CLICK,
            token = Token.TAP_MEDIUM_EMPHASIS,
        )

        // A precise notch under the finger at 35 % of the swipe: crisp, medium.
        Effect.Detent -> Spec(
            effect, Usage.Touch, priority = 25, minIntervalMs = 60, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.TICK, 0.8f)),
            envelope = env(1f, pt(0.5f, 1f, 20), pt(0f, 1f, 20)),
            primitives = listOf(listOf(tick(0.8f)), listOf(click(0.45f))),
            wave = wave(0L to 0, 12L to 170),
            predefined = PredefinedId.TICK,
            token = Token.DRAG_INDICATOR_DISCRETE,
        )

        // "Release now": the strongest single transient Baton plays. Scale 1.0 vs Press 0.7 (ratio > 1.4).
        Effect.Armed -> Spec(
            effect, Usage.Touch, priority = 30, minIntervalMs = 120, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.CLICK, 1f)),
            envelope = env(0.6f, pt(1f, 0.7f, 20), pt(0f, 0.6f, 30)),
            primitives = listOf(listOf(click(1f))),
            wave = wave(0L to 0, 18L to 255),
            predefined = PredefinedId.HEAVY_CLICK,
            token = Token.SWIPE_INDICATOR_THRESHOLD_LIMIT,
        )

        // Rising confirmation: a quick upward swell that snaps into a bright click. Optimistic, done.
        Effect.Approve -> Spec(
            effect, Usage.Touch, priority = 60, minIntervalMs = 300, order = CRISP_FIRST,
            timeline = listOf(
                envelopeAt(0, env(0.25f, pt(0.45f, 0.55f, 70), pt(0f, 0.6f, 20))),
                preset(95, PresetId.CLICK, 1f),
            ),
            envelope = env(0.25f, pt(0.45f, 0.55f, 70), pt(1f, 0.95f, 20), pt(0f, 1f, 30)),
            primitives = listOf(
                listOf(quickRise(0.45f), click(1f)),
                listOf(tick(0.6f), click(1f, after = 60)),
            ),
            wave = wave(0L to 0, 20L to 50, 20L to 90, 20L to 140, 15L to 255),
            predefined = PredefinedId.CLICK,
            legacy = longArrayOf(0, 35),
            token = Token.SUCCESS,
        )

        // "Uh-uh": two dull, low taps, the second weaker. Unmistakably no, never harsh.
        Effect.Deny -> Spec(
            effect, Usage.Touch, priority = 60, minIntervalMs = 300,
            order = listOf(Tier.Primitives, Tier.Timeline, Tier.Envelope, Tier.Waveform, Tier.Predefined, Tier.Basic),
            timeline = listOf(preset(0, PresetId.LOW_TICK, 1f), preset(100, PresetId.LOW_TICK, 0.7f)),
            envelope = env(
                0.15f,
                pt(0.8f, 0.15f, 20), pt(0f, 0.1f, 50), pt(0f, 0.1f, 40),
                pt(0.55f, 0.05f, 20), pt(0f, 0f, 60),
            ),
            primitives = listOf(
                listOf(lowTick(1f), lowTick(0.7f, after = 90)),
                listOf(tick(0.9f), tick(0.6f, after = 90)),
            ),
            wave = wave(0L to 0, 35L to 150, 75L to 0, 30L to 90),
            predefined = PredefinedId.HEAVY_CLICK,
            legacy = longArrayOf(0, 30, 80, 30),
            token = Token.CANCEL,
        )

        // Knock-knock: two firm, evenly weighted knocks, each with a short wooden "body".
        // The most salient in-app signature; nothing else uses two equal strong transients.
        Effect.Knock -> Spec(
            effect, Usage.Notification, priority = 80, minIntervalMs = 1_500, order = CRISP_FIRST,
            timeline = listOf(
                preset(0, PresetId.CLICK, 1f),
                envelopeAt(12, env(0.3f, pt(0.4f, 0.3f, 20), pt(0f, 0.2f, 50))),
                preset(140, PresetId.CLICK, 1f),
                envelopeAt(152, env(0.3f, pt(0.45f, 0.3f, 20), pt(0f, 0.2f, 70))),
            ),
            envelope = env(
                0.5f,
                pt(1f, 0.55f, 20), pt(0.25f, 0.35f, 30), pt(0f, 0.3f, 40), pt(0f, 0.3f, 50),
                pt(1f, 0.55f, 20), pt(0.25f, 0.35f, 30), pt(0f, 0.3f, 60),
            ),
            primitives = listOf(listOf(click(1f), click(1f, after = 130))),
            wave = wave(0L to 0, 30L to 255, 110L to 0, 30L to 255),
            predefined = PredefinedId.DOUBLE_CLICK,
            legacy = longArrayOf(0, 40, 110, 40),
            channel = ChannelVariant(
                // knock-knock ... knock-knock, rounder (lower sharpness = closer to resonance = more energy)
                envelope = env(
                    0.4f,
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 50), pt(0f, 0.3f, 60),
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 80),
                    pt(0f, 0.3f, 250),
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 50), pt(0f, 0.3f, 60),
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 80),
                ),
                primitives = listOf(click(1f), click(1f, after = 130), click(1f, after = 350), click(1f, after = 130)),
                wave = wave(0L to 0, 40L to 255, 100L to 0, 40L to 255, 350L to 0, 40L to 255, 100L to 0, 40L to 255),
                pattern = longArrayOf(0, 50, 100, 50, 350, 50, 100, 50),
            ),
        )

        // Ti-ti-DING: three rising notes, the last one settles like a small bell ("swell and settle").
        Effect.Chime -> Spec(
            effect, Usage.Notification, priority = 70, minIntervalMs = 1_500, order = ENVELOPE_FIRST,
            timeline = listOf(
                preset(0, PresetId.TICK, 0.5f),
                preset(70, PresetId.TICK, 0.7f),
                preset(140, PresetId.CLICK, 1f),
                envelopeAt(155, env(0.7f, pt(0.4f, 0.6f, 20), pt(0f, 0.4f, 200))),
            ),
            envelope = CHIME_ENVELOPE,
            primitives = listOf(
                listOf(tick(0.5f), tick(0.7f, after = 70), click(1f, after = 70), quickFall(0.3f, after = 20)),
                listOf(tick(0.5f), tick(0.7f, after = 70), click(1f, after = 70)),
            ),
            wave = wave(0L to 0, 15L to 100, 55L to 0, 18L to 160, 55L to 0, 25L to 255, 40L to 110, 60L to 50),
            predefined = PredefinedId.CLICK,
            legacy = longArrayOf(0, 20, 60, 20, 60, 40),
            channel = ChannelVariant(
                envelope = CHIME_ENVELOPE,
                primitives = listOf(tick(0.6f), tick(0.8f, after = 70), click(1f, after = 70), quickFall(0.4f, after = 20)),
                wave = wave(0L to 0, 25L to 140, 60L to 0, 30L to 200, 60L to 0, 45L to 255, 50L to 120, 70L to 60),
                pattern = longArrayOf(0, 30, 70, 30, 70, 60),
            ),
        )

        // Low rumble: a heavy hit, then a rough decaying "grrr" (intensity wobbling every 30-40 ms
        // at low sharpness). Serious, not panicky; clearly different from Deny by weight and length.
        Effect.Alarm -> Spec(
            effect, Usage.Notification, priority = 90, minIntervalMs = 1_500, order = ENVELOPE_FIRST,
            timeline = listOf(
                preset(0, PresetId.LOW_TICK, 1f),
                envelopeAt(15, ALARM_ENVELOPE),
            ),
            envelope = ALARM_ENVELOPE,
            primitives = listOf(
                listOf(thud(1f), lowTick(0.8f, after = 40), lowTick(0.6f, after = 40)),
                listOf(lowTick(1f), lowTick(1f, after = 45), lowTick(0.8f, after = 45), lowTick(0.6f, after = 45)),
                listOf(click(1f), click(0.7f, after = 50), click(0.5f, after = 50)),
            ),
            wave = wave(0L to 0, 60L to 255, 25L to 60, 45L to 200, 25L to 50, 45L to 150, 25L to 40, 60L to 90),
            predefined = PredefinedId.HEAVY_CLICK,
            legacy = longArrayOf(0, 80, 60, 120),
            channel = ChannelVariant(
                envelope = env(
                    0.1f,
                    pt(1f, 0.15f, 20), pt(0.45f, 0.05f, 40), pt(0.85f, 0.1f, 30), pt(0.35f, 0.05f, 40),
                    pt(0.7f, 0.1f, 30), pt(0.3f, 0.05f, 40), pt(0.5f, 0.1f, 30), pt(0.15f, 0f, 40),
                    pt(0f, 0f, 160),
                ),
                primitives = listOf(thud(1f), lowTick(0.8f, after = 40), lowTick(0.6f, after = 40)),
                wave = wave(0L to 0, 80L to 255, 30L to 60, 60L to 210, 30L to 50, 60L to 170, 30L to 40, 90L to 110),
                pattern = longArrayOf(0, 100, 60, 150),
            ),
            token = Token.FAILURE,
        )

        // Ignition: a fast crackle (gaps < 50 ms fuse into a "burr") that kicks into a bright pop.
        Effect.Spark -> Spec(
            effect, Usage.Touch, priority = 50, minIntervalMs = 500, order = CRISP_FIRST,
            timeline = listOf(
                preset(0, PresetId.TICK, 0.35f),
                preset(30, PresetId.TICK, 0.5f),
                preset(60, PresetId.TICK, 0.7f),
                preset(100, PresetId.CLICK, 1f),
                envelopeAt(115, env(0.9f, pt(0.3f, 0.9f, 20), pt(0f, 0.7f, 80))),
            ),
            envelope = env(
                0.9f,
                pt(0.3f, 0.9f, 20), pt(0.1f, 0.9f, 20), pt(0.45f, 0.95f, 20), pt(0.1f, 0.95f, 20),
                pt(1f, 1f, 20), pt(0f, 0.8f, 60),
            ),
            primitives = listOf(listOf(tick(0.35f), tick(0.5f, after = 25), tick(0.7f, after = 25), click(1f, after = 40))),
            wave = wave(0L to 0, 8L to 70, 22L to 0, 8L to 110, 22L to 0, 10L to 150, 30L to 0, 20L to 255),
            predefined = PredefinedId.CLICK,
            legacy = longArrayOf(0, 15, 30, 40),
            token = Token.START,
        )

        // One feather-light grain; TextureGovernor decides when and how strong (scale is replaced).
        Effect.Texture -> Spec(
            effect, Usage.Media, priority = 0, minIntervalMs = 60,
            order = listOf(Tier.Primitives, Tier.Timeline, Tier.Envelope, Tier.Waveform),
            timeline = listOf(preset(0, PresetId.LOW_TICK, 0.2f)),
            envelope = env(0.9f, pt(0.2f, 0.9f, 20), pt(0f, 0.9f, 20)),
            primitives = listOf(listOf(lowTick(0.2f)), listOf(tick(0.16f))),
            wave = wave(0L to 0, 12L to 80),
        )

        // Falling: intensity and sharpness sink together into a low settle. Informative, not alarming.
        Effect.Disconnect -> Spec(
            effect, Usage.Notification, priority = 40, minIntervalMs = 2_000,
            order = listOf(Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined),
            timeline = listOf(
                preset(0, PresetId.TICK, 0.7f),
                envelopeAt(20, env(0.6f, pt(0.45f, 0.45f, 20), pt(0.25f, 0.2f, 100), pt(0f, 0f, 140))),
            ),
            envelope = env(0.7f, pt(0.6f, 0.6f, 20), pt(0.35f, 0.3f, 120), pt(0f, 0f, 160)),
            primitives = listOf(
                listOf(quickFall(0.6f), lowTick(0.5f, after = 60)),
                listOf(tick(0.8f), lowTick(0.6f, after = 80)),
                listOf(tick(0.8f), tick(0.5f, after = 80)),
            ),
            wave = wave(0L to 0, 30L to 170, 30L to 110, 40L to 65, 50L to 30),
            predefined = PredefinedId.TICK,
        )

        // Rising: the mirror of Disconnect; a low swell that brightens and lands on a crisp tick.
        Effect.Reconnect -> Spec(
            effect, Usage.Notification, priority = 40, minIntervalMs = 2_000,
            order = listOf(Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined),
            timeline = listOf(
                envelopeAt(0, env(0f, pt(0.3f, 0.2f, 90), pt(0.55f, 0.7f, 70), pt(0f, 0.8f, 20))),
                preset(190, PresetId.TICK, 0.9f),
            ),
            envelope = env(0f, pt(0.3f, 0.2f, 100), pt(0.65f, 0.75f, 100), pt(0f, 0.85f, 40)),
            primitives = listOf(
                listOf(lowTick(0.5f), quickRise(0.5f, after = 40), tick(0.9f)),
                listOf(lowTick(0.6f), tick(0.8f, after = 80)),
                listOf(tick(0.5f), tick(0.8f, after = 80)),
            ),
            wave = wave(0L to 0, 40L to 40, 40L to 80, 40L to 140, 20L to 220),
            predefined = PredefinedId.CLICK,
        )

        // Bloop: a soft click with a tiny echo. Noticeable, polite.
        Effect.Message -> Spec(
            effect, Usage.Notification, priority = 35, minIntervalMs = 800,
            order = listOf(Tier.Primitives, Tier.Timeline, Tier.Envelope, Tier.Waveform, Tier.Predefined, Tier.Basic),
            timeline = listOf(preset(0, PresetId.CLICK, 0.55f), preset(60, PresetId.TICK, 0.35f)),
            envelope = env(
                0.45f,
                pt(0.6f, 0.55f, 20), pt(0f, 0.4f, 40), pt(0f, 0.4f, 30), pt(0.25f, 0.6f, 20), pt(0f, 0.5f, 30),
            ),
            primitives = listOf(listOf(click(0.55f), tick(0.35f, after = 50))),
            wave = wave(0L to 0, 20L to 150, 50L to 0, 12L to 70),
            predefined = PredefinedId.TICK,
            legacy = longArrayOf(0, 25),
        )
    }

    private val CHIME_ENVELOPE = env(
        0.5f,
        pt(0.35f, 0.6f, 20), pt(0f, 0.6f, 30), pt(0f, 0.6f, 40),
        pt(0.55f, 0.7f, 20), pt(0f, 0.7f, 30), pt(0f, 0.7f, 40),
        pt(1f, 0.85f, 20), pt(0.35f, 0.6f, 80), pt(0f, 0.45f, 160),
    )

    private val ALARM_ENVELOPE = env(
        0.1f,
        pt(1f, 0.15f, 20), pt(0.45f, 0.05f, 40), pt(0.75f, 0.1f, 30), pt(0.3f, 0.05f, 40),
        pt(0.55f, 0.1f, 30), pt(0.2f, 0f, 40), pt(0f, 0f, 120),
    )

    private fun pt(intensity: Float, sharpness: Float, ms: Long) = EnvPoint(intensity, sharpness, ms)
    private fun env(initialSharpness: Float, vararg points: EnvPoint) = EnvelopeRecipe(initialSharpness, points.toList())
    private fun preset(atMs: Long, id: Int, scale: Float) = PresetAt(atMs, id, scale)
    private fun envelopeAt(atMs: Long, envelope: EnvelopeRecipe) = EnvelopeAt(atMs, envelope)
    private fun click(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.CLICK, scale, after)
    private fun tick(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.TICK, scale, after)
    private fun lowTick(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.LOW_TICK, scale, after)
    private fun thud(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.THUD, scale, after)
    private fun quickRise(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.QUICK_RISE, scale, after)
    private fun quickFall(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.QUICK_FALL, scale, after)
    private fun wave(vararg steps: Pair<Long, Int>) =
        WaveRecipe(LongArray(steps.size) { steps[it].first }, IntArray(steps.size) { steps[it].second })
}
```

**`android/app/src/main/java/com/homycdev/baton/haptics/HapticsProbe.kt`** (238 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.vibrator.VibratorEnvelopeEffectInfo
import androidx.annotation.RequiresApi
import androidx.core.util.size

/** What this phone's vibrator can do. Probed once at startup (a handful of binder calls). */
internal data class DeviceHaptics(
    val apiLevel: Int,
    val sdkFull: Int,
    val hasVibrator: Boolean,
    val amplitudeControl: Boolean,
    /** API 31+: primitive id -> supported. Empty below 31 (Baton skips primitives on API 30). */
    val primitives: Map<Int, Boolean>,
    /** API 31+: primitive id -> duration in ms (0 = unsupported). */
    val primitiveDurationsMs: Map<Int, Int>,
    /** API 30+: predefined effect id -> Vibrator.VIBRATION_EFFECT_SUPPORT_{UNKNOWN,YES,NO}. */
    val predefinedSupport: Map<Int, Int>,
    /** API 36+: Vibrator.areEnvelopeEffectsSupported(). */
    val envelopes: Boolean,
    val envelopeMaxControlPoints: Int,
    val envelopeMinControlPointMs: Long,
    val envelopeMaxControlPointMs: Long,
    val envelopeMaxDurationMs: Long,
    /** API 34+ (NaN -> null). */
    val resonantFrequencyHz: Float?,
    val qFactor: Float?,
    /** API 36+ VibratorFrequencyProfile; null without frequency control. */
    val minFrequencyHz: Float?,
    val maxFrequencyHz: Float?,
    val maxOutputAccelerationGs: Float?,
    /** FOAM samples: (frequency Hz, max output acceleration g). */
    val foam: List<Pair<Float, Float>>,
    /** Frequencies that reach >= 0.1 g. */
    val usableRangeHz: Pair<Float, Float>?,
    /** SDK 37.2 timeline API reachable (VibrationEffect.Builder / Preset / Envelope). */
    val timeline: Boolean,
    /** SDK 37.2 Vibrator.isPresetSupported / getPresetDuration. */
    val presetSupport: Map<Int, Boolean>,
    val presetDurationsMs: Map<Int, Long>,
    /** SDK 37.2 MultisensoryManager present. */
    val multisensory: Boolean,
) {
    fun supportsPrimitive(id: Int): Boolean = primitives[id] == true

    fun primitiveMs(id: Int): Int = primitiveDurationsMs[id]?.takeIf { it > 0 } ?: PrimitiveId.estimateMs(id)

    fun presetMs(id: Int): Long = presetDurationsMs[id]?.takeIf { it > 0 } ?: primitiveMs(id).toLong()

    /** Shortest control point we may emit (VTS guarantees devices accept 20 ms). */
    val minPointMs: Long get() = envelopeMinControlPointMs.takeIf { it > 0 } ?: 20L

    val maxPointMs: Long get() = envelopeMaxControlPointMs.takeIf { it >= minPointMs } ?: Long.MAX_VALUE

    /** The richest tier this device can render (the Haptics Lab headline). */
    val bestTier: Tier
        get() = when {
            !hasVibrator -> Tier.None
            timeline -> Tier.Timeline
            envelopes -> Tier.Envelope
            supportsPrimitive(PrimitiveId.CLICK) && supportsPrimitive(PrimitiveId.TICK) -> Tier.Primitives
            amplitudeControl -> Tier.Waveform
            apiLevel >= 29 -> Tier.Predefined
            else -> Tier.Basic
        }

    fun toCapabilities(): HapticCapabilities = HapticCapabilities(
        hasVibrator = hasVibrator,
        hasAmplitudeControl = amplitudeControl,
        envelopeEffects = envelopes,
        frequencyControl = minFrequencyHz != null,
        resonantFrequencyHz = resonantFrequencyHz,
        qFactor = qFactor,
        minFrequencyHz = minFrequencyHz,
        maxFrequencyHz = maxFrequencyHz,
        primitives = PrimitiveId.ALL.filter { supportsPrimitive(it) }.map { PrimitiveId.name(it) },
        tier = bestTier.label,
        apiLevel = apiLevel,
    )
}

internal object HapticsProbe {

    /** The default vibrator: VibratorManager on API 31+, the deprecated service before. */
    fun vibrator(context: Context): Vibrator? =
        runCatching { if (Build.VERSION.SDK_INT >= 31) Api31.defaultVibrator(context) else legacyVibrator(context) }
            .getOrNull()

    @Suppress("DEPRECATION")
    private fun legacyVibrator(context: Context): Vibrator? =
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    fun probe(vibrator: Vibrator?, timeline: TimelineBridge?, multisensory: Boolean): DeviceHaptics {
        val api = Build.VERSION.SDK_INT
        val v = vibrator
        if (v == null || !runCatching { v.hasVibrator() }.getOrDefault(false)) return none(api, multisensory)

        val amplitude = runCatching { v.hasAmplitudeControl() }.getOrDefault(false)
        val predefined = if (Build.VERSION.SDK_INT >= 30) runCatching { Api30.predefined(v) }.getOrNull() else null
        val primitives = if (Build.VERSION.SDK_INT >= 31) runCatching { Api31.primitives(v) }.getOrNull() else null
        val resonance = if (Build.VERSION.SDK_INT >= 34) runCatching { Api34.resonance(v) }.getOrNull() else null
        val envelope = if (Build.VERSION.SDK_INT >= 36) runCatching { Api36.envelope(v) }.getOrNull() else null
        val frequency = if (Build.VERSION.SDK_INT >= 36) runCatching { Api36.frequency(v) }.getOrNull() else null
        val presetIds = intArrayOf(PresetId.CLICK, PresetId.TICK, PresetId.LOW_TICK)
        return DeviceHaptics(
            apiLevel = api,
            sdkFull = Sdk.full,
            hasVibrator = true,
            amplitudeControl = amplitude,
            primitives = primitives?.first.orEmpty(),
            primitiveDurationsMs = primitives?.second.orEmpty(),
            predefinedSupport = predefined.orEmpty(),
            envelopes = envelope?.supported == true,
            envelopeMaxControlPoints = envelope?.maxSize ?: 0,
            envelopeMinControlPointMs = envelope?.minPointMs ?: 0L,
            envelopeMaxControlPointMs = envelope?.maxPointMs ?: 0L,
            envelopeMaxDurationMs = envelope?.maxDurationMs ?: 0L,
            resonantFrequencyHz = resonance?.first,
            qFactor = resonance?.second,
            minFrequencyHz = frequency?.minHz,
            maxFrequencyHz = frequency?.maxHz,
            maxOutputAccelerationGs = frequency?.maxG,
            foam = frequency?.foam.orEmpty(),
            usableRangeHz = frequency?.usable,
            timeline = timeline != null,
            presetSupport = timeline?.let { t -> presetIds.associateWith { t.isPresetSupported(v, it) } }.orEmpty(),
            presetDurationsMs = timeline?.let { t -> presetIds.associateWith { t.presetDurationMs(v, it) ?: 0L } }.orEmpty(),
            multisensory = multisensory,
        )
    }

    private fun none(api: Int, multisensory: Boolean) = DeviceHaptics(
        apiLevel = api, sdkFull = Sdk.full, hasVibrator = false, amplitudeControl = false,
        primitives = emptyMap(), primitiveDurationsMs = emptyMap(), predefinedSupport = emptyMap(),
        envelopes = false, envelopeMaxControlPoints = 0, envelopeMinControlPointMs = 0L,
        envelopeMaxControlPointMs = 0L, envelopeMaxDurationMs = 0L, resonantFrequencyHz = null,
        qFactor = null, minFrequencyHz = null, maxFrequencyHz = null, maxOutputAccelerationGs = null,
        foam = emptyList(), usableRangeHz = null, timeline = false, presetSupport = emptyMap(),
        presetDurationsMs = emptyMap(), multisensory = multisensory,
    )

    @RequiresApi(30)
    private object Api30 {
        fun predefined(v: Vibrator): Map<Int, Int> {
            // Constants inline (not a spread array) so lint can check them against @IntDef.
            val support = v.areEffectsSupported(
                VibrationEffect.EFFECT_CLICK,
                VibrationEffect.EFFECT_DOUBLE_CLICK,
                VibrationEffect.EFFECT_TICK,
                VibrationEffect.EFFECT_HEAVY_CLICK,
            )
            val ids = intArrayOf(PredefinedId.CLICK, PredefinedId.DOUBLE_CLICK, PredefinedId.TICK, PredefinedId.HEAVY_CLICK)
            return ids.indices.associate { ids[it] to support[it] }
        }
    }

    @RequiresApi(31)
    private object Api31 {
        fun defaultVibrator(context: Context): Vibrator? =
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator

        fun primitives(v: Vibrator): Pair<Map<Int, Boolean>, Map<Int, Int>> {
            val supported = v.arePrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_SPIN,
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                VibrationEffect.Composition.PRIMITIVE_SLOW_RISE,
                VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            )
            val durations = v.getPrimitiveDurations(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_SPIN,
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                VibrationEffect.Composition.PRIMITIVE_SLOW_RISE,
                VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            )
            val ids = PrimitiveId.ALL // same order: CLICK(1) .. LOW_TICK(8)
            return ids.indices.associate { ids[it] to supported[it] } to ids.indices.associate { ids[it] to durations[it] }
        }
    }

    @RequiresApi(34)
    private object Api34 {
        fun resonance(v: Vibrator): Pair<Float?, Float?> =
            v.resonantFrequency.takeUnless { it.isNaN() } to v.qFactor.takeUnless { it.isNaN() }
    }

    @RequiresApi(36)
    internal object Api36 {
        class Envelope(val supported: Boolean, val maxSize: Int, val minPointMs: Long, val maxPointMs: Long, val maxDurationMs: Long)

        class Frequency(
            val minHz: Float,
            val maxHz: Float,
            val maxG: Float,
            val foam: List<Pair<Float, Float>>,
            val usable: Pair<Float, Float>?,
        )

        fun envelope(v: Vibrator): Envelope? {
            if (!v.areEnvelopeEffectsSupported()) return null
            // @NonNull in the 36/36.1 stubs, but the 37.2 reference says "null if not supported".
            val info: VibratorEnvelopeEffectInfo? = v.envelopeEffectInfo
            return Envelope(
                supported = true,
                maxSize = info?.maxSize ?: 0,
                minPointMs = info?.minControlPointDurationMillis ?: 0L,
                maxPointMs = info?.maxControlPointDurationMillis ?: 0L,
                maxDurationMs = info?.maxDurationMillis ?: 0L,
            )
        }

        fun frequency(v: Vibrator): Frequency? {
            val profile = v.frequencyProfile ?: return null
            val samples = profile.frequenciesOutputAcceleration
            val foam = (0 until samples.size).map { i -> samples.keyAt(i).toFloat() to (samples.valueAt(i) ?: 0f) }
            val range = profile.getFrequencyRange(0.1f)
            return Frequency(
                minHz = profile.minFrequencyHz,
                maxHz = profile.maxFrequencyHz,
                maxG = profile.maxOutputAccelerationGs,
                foam = foam,
                usable = range?.let { it.lower to it.upper },
            )
        }
    }
}
```

**`android/app/src/main/java/com/homycdev/baton/haptics/EffectFactory.kt`** (167 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.os.Build
import android.os.VibrationEffect
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** API 36 envelope construction shared by the Envelope tier, the timeline and channels. */
@RequiresApi(36)
internal object EnvelopeBuilders {
    fun basic(
        recipe: EnvelopeRecipe,
        gain: Float,
        minPointMs: Long,
        maxPointMs: Long = Long.MAX_VALUE,
    ): VibrationEffect.BasicEnvelopeBuilder {
        val builder = VibrationEffect.BasicEnvelopeBuilder()
            .setInitialSharpness(recipe.initialSharpness.coerceIn(0f, 1f))
        for (p in recipe.points) {
            builder.addControlPoint(
                (p.intensity * gain).coerceIn(0f, 1f),
                p.sharpness.coerceIn(0f, 1f),
                p.ms.coerceIn(minPointMs, maxPointMs),
            )
        }
        return builder
    }
}

/** API 31 compositions (Baton does not use primitives on API 30). */
@RequiresApi(31)
internal object Compositions {
    fun build(steps: List<PrimitiveStep>, gain: Float): VibrationEffect {
        val composition = VibrationEffect.startComposition()
        for (s in steps) composition.addPrimitive(s.id, (s.scale * gain).coerceIn(0f, 1f), s.delayMs)
        return composition.compose()
    }
}

/** Turns plans into VibrationEffects and into curves for the Haptics Lab. */
internal class EffectFactory(private val device: DeviceHaptics, private val timeline: TimelineBridge?) {

    /** [gain] is the user's intensity (0..1). Returns null when this API level cannot render [plan]. */
    fun build(plan: Plan, gain: Float): VibrationEffect? = when (plan) {
        is TimelinePlan ->
            if (Build.VERSION.SDK_INT >= 36 && timeline != null) {
                timeline.build(plan.events, gain, device.minPointMs, device.maxPointMs)
            } else {
                null
            }
        is EnvelopePlan ->
            if (Build.VERSION.SDK_INT >= 36) {
                EnvelopeBuilders.basic(plan.recipe, gain, device.minPointMs, device.maxPointMs).build()
            } else {
                null
            }
        is PrimitivePlan -> if (Build.VERSION.SDK_INT >= 31) Compositions.build(plan.steps, gain) else null
        is WaveformPlan -> VibrationEffect.createWaveform(plan.recipe.timings, amplitudes(plan.recipe.amplitudes, gain), -1)
        is PredefinedPlan -> if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(plan.id) else null
        is LegacyPlan -> VibrationEffect.createWaveform(plan.timings, -1)
    }

    /** One streaming-texture grain at [level] (0..1, already multiplied by the user's intensity). */
    fun grain(plan: Plan, level: Float): VibrationEffect? = when (plan) {
        is PrimitivePlan -> build(PrimitivePlan(plan.steps.map { it.copy(scale = level) }), 1f)
        is TimelinePlan -> build(TimelinePlan(plan.events.map { if (it is PresetAt) it.copy(scale = level) else it }), 1f)
        is EnvelopePlan -> {
            val r = plan.recipe
            val points = r.points.mapIndexed { i, p -> if (i == 0) p.copy(intensity = level) else p }
            build(EnvelopePlan(EnvelopeRecipe(r.initialSharpness, points)), 1f)
        }
        is WaveformPlan -> VibrationEffect.createOneShot(12, (level * 400f).roundToInt().coerceIn(30, 160))
        else -> null
    }

    /** Raw amplitudes are linear drive; perceived strength is roughly logarithmic, hence sqrt. */
    private fun amplitudes(source: IntArray, gain: Float): IntArray {
        val k = sqrt(gain.coerceIn(0f, 1f))
        return IntArray(source.size) { i ->
            val a = source[i]
            if (a <= 0) 0 else (a * k).roundToInt().coerceIn(1, 255)
        }
    }

    fun durationMs(plan: Plan): Long = trace(plan).lastOrNull()?.tMs ?: 0L

    /** Approximate intensity curve of what [plan] plays, for drawing and for arbitration. */
    fun trace(plan: Plan): List<TracePoint> {
        val out = ArrayList<TracePoint>()
        fun add(t: Long, intensity: Float, sharpness: Float) {
            out += TracePoint(t, intensity.coerceIn(0f, 1f), sharpness.coerceIn(0f, 1f))
        }
        fun envelope(start: Long, r: EnvelopeRecipe) {
            var t = start
            add(t, 0f, r.initialSharpness)
            for (p in r.points) {
                t += p.ms.coerceIn(device.minPointMs, device.maxPointMs)
                add(t, p.intensity, p.sharpness)
            }
        }
        fun pulse(start: Long, id: Int, scale: Float, durationMs: Long) {
            val d = durationMs.coerceAtLeast(2L)
            val s = PrimitiveId.nominalSharpness(id)
            when (id) {
                PrimitiveId.QUICK_RISE, PrimitiveId.SLOW_RISE -> {
                    add(start, 0f, s); add(start + d, scale, s); add(start + d + 1, 0f, s)
                }
                PrimitiveId.SPIN -> {
                    add(start, 0f, s); add(start + d / 2, scale, s); add(start + d, 0f, s)
                }
                PrimitiveId.THUD -> {
                    add(start, 0f, s); add(start + d / 10 + 1, scale, s); add(start + d, 0f, s)
                }
                else -> {
                    add(start, 0f, s); add(start + 1, scale, s); add(start + d, 0f, s)
                }
            }
        }
        when (plan) {
            is TimelinePlan -> for (e in plan.events.sortedBy { it.startMs }) {
                when (e) {
                    // Preset ids equal the primitive ids they correspond to.
                    is PresetAt -> pulse(e.startMs, e.presetId, e.scale, device.presetMs(e.presetId))
                    is EnvelopeAt -> envelope(e.startMs, e.envelope)
                }
            }
            is EnvelopePlan -> envelope(0L, plan.recipe)
            is PrimitivePlan -> {
                var t = 0L
                for (step in plan.steps) {
                    t += step.delayMs
                    val d = device.primitiveMs(step.id).toLong()
                    pulse(t, step.id, step.scale, d)
                    t += d
                }
            }
            is WaveformPlan -> {
                var t = 0L
                plan.recipe.timings.forEachIndexed { i, ms ->
                    val a = plan.recipe.amplitudes[i] / 255f
                    add(t, a, 0.5f)
                    t += ms
                    add(t, a, 0.5f)
                }
            }
            is PredefinedPlan -> when (plan.id) {
                PredefinedId.DOUBLE_CLICK -> {
                    pulse(0L, PrimitiveId.CLICK, 1f, 20L); pulse(100L, PrimitiveId.CLICK, 1f, 20L)
                }
                PredefinedId.HEAVY_CLICK -> pulse(0L, PrimitiveId.CLICK, 1f, 30L)
                PredefinedId.TICK -> pulse(0L, PrimitiveId.TICK, 0.6f, 10L)
                else -> pulse(0L, PrimitiveId.CLICK, 0.9f, 20L)
            }
            is LegacyPlan -> {
                var t = 0L
                plan.timings.forEachIndexed { i, ms ->
                    val a = if (i % 2 == 1) 1f else 0f
                    add(t, a, 0.5f)
                    t += ms
                    add(t, a, 0.5f)
                }
            }
        }
        return out
    }
}
```

**`android/app/src/main/java/com/homycdev/baton/haptics/TextureGovernor.kt`** (68 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.os.SystemClock
import kotlin.random.Random

/**
 * Turns a firehose of streaming text deltas into a sparse, organic "someone is typing" texture.
 *
 *  - at most one grain per [minIntervalMs] (~90 ms), jittered x0.85-x1.25 so it never feels mechanical
 *    (taps closer than ~50 ms fuse into a buzz; ~10 Hz is the ceiling for "discrete")
 *  - grain strength follows the typing rate (EMA of chars/s) inside a feather-light band
 *  - fatigue guard: after 20 s of continuous streaming, thin out to one grain per 600 ms
 *  - hard budget: 240 grains per rolling minute (~12 ms each on Pixels: at most ~3 s of actuator time
 *    per minute, ~1.2 s per minute once the fatigue guard kicks in)
 *  - a pause longer than 1.5 s starts a new burst (fresh fatigue clock)
 */
internal class TextureGovernor(
    private val emit: (level: Float) -> Unit,
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    private val random: Random = Random.Default,
) {
    var minIntervalMs: Long = 90L
    var fatigueAfterMs: Long = 20_000L
    var fatigueIntervalMs: Long = 600L
    var maxPerMinute: Int = 240
    var minLevel: Float = 0.10f
    var maxLevel: Float = 0.32f

    private var lastEmit = 0L
    private var nextGap = minIntervalMs
    private var burstStart = 0L
    private var lastDelta = 0L
    private var rateCps = 0f
    private val recent = ArrayDeque<Long>()

    @Synchronized
    fun onDelta(chars: Int) {
        val now = clock()
        if (lastDelta == 0L || now - lastDelta > 1_500L) {
            burstStart = now
            rateCps = 0f
        }
        val dt = (now - lastDelta).coerceAtLeast(16L)
        val instant = chars.coerceAtLeast(1) * 1000f / dt
        rateCps = if (rateCps == 0f) instant else rateCps * 0.8f + instant * 0.2f
        lastDelta = now

        val gap = if (now - burstStart > fatigueAfterMs) fatigueIntervalMs else nextGap
        if (now - lastEmit < gap) return
        while (recent.isNotEmpty() && now - recent.first() > 60_000L) recent.removeFirst()
        if (recent.size >= maxPerMinute) return

        val speed = (rateCps / 400f).coerceIn(0f, 1f) // ~400 chars/s = a fast code dump
        val jitter = 0.9f + random.nextFloat() * 0.2f // +-10 % strength
        val level = ((minLevel + (maxLevel - minLevel) * speed) * jitter).coerceIn(0f, 1f)
        lastEmit = now
        recent.addLast(now)
        nextGap = (minIntervalMs * (0.85f + random.nextFloat() * 0.4f)).toLong()
        emit(level)
    }

    @Synchronized
    fun reset() {
        lastDelta = 0L
        rateCps = 0f
        recent.clear()
    }
}
```

**`android/app/src/main/java/com/homycdev/baton/haptics/Api372.kt`** (113 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.annotation.RequiresApi
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * Reflection bridge to the Android 17 QPR2 (SDK 37.2) timeline API:
 * VibrationEffect.Builder, VibrationEffect.Preset, VibrationEffect.Envelope and
 * Vibrator.isPresetSupported / getPresetDuration.
 *
 * These are public SDK members, so reflection is not subject to hidden-API restrictions.
 * It exists only because the project compiles against 36.1; once compileSdk is
 * `release(37) { minorApiLevel = 2 }`, replace it with direct calls (see the doc's upgrade path).
 */
internal class TimelineBridge private constructor(
    private val newBuilder: Constructor<*>,
    private val addPreset: Method,
    private val addEnvelope: Method,
    private val build: Method,
    private val createPreset: Method,
    private val createEnvelope: Method,
    private val isPresetSupported: Method,
    private val getPresetDuration: Method,
) {
    /**
     * Builds one timeline effect. Events are anchored at absolute start times, must be added in
     * increasing order and must not overlap (presets count as 1 ms when Builder.build() checks).
     */
    @RequiresApi(36)
    fun build(events: List<TimelineEvent>, gain: Float, minPointMs: Long, maxPointMs: Long): VibrationEffect {
        var builder: Any = newBuilder.newInstance()
        for (event in events.sortedBy { it.startMs }) {
            builder = when (event) {
                is PresetAt -> {
                    val preset = createPreset.invoke(null, event.presetId, (event.scale * gain).coerceIn(0f, 1f))
                    addPreset.invoke(builder, event.startMs, preset)
                }
                is EnvelopeAt -> {
                    val basic = EnvelopeBuilders.basic(event.envelope, gain, minPointMs, maxPointMs)
                    addEnvelope.invoke(builder, event.startMs, createEnvelope.invoke(null, basic))
                }
            } ?: builder
        }
        return build.invoke(builder) as VibrationEffect
    }

    fun isPresetSupported(vibrator: Vibrator, presetId: Int): Boolean =
        runCatching { isPresetSupported.invoke(vibrator, presetId) as Boolean }.getOrDefault(false)

    /** Vibrator.getPresetDuration returns java.time.Duration and throws for unsupported presets. */
    fun presetDurationMs(vibrator: Vibrator, presetId: Int): Long? =
        runCatching { (getPresetDuration.invoke(vibrator, presetId) as java.time.Duration).toMillis() }.getOrNull()

    companion object {
        /** Non-null only on SDK_INT_FULL >= 37.2 when every member resolves. */
        fun createOrNull(): TimelineBridge? {
            if (Build.VERSION.SDK_INT < 36 || Sdk.full < Sdk.FULL_37_2) return null
            return runCatching { create() }.getOrNull()
        }

        // Public in SDK 37.2; lint only knows the 36.1 API surface and calls it private.
        @SuppressLint("PrivateApi")
        @RequiresApi(36)
        private fun create(): TimelineBridge {
            val builder = Class.forName("android.os.VibrationEffect\$Builder")
            val preset = Class.forName("android.os.VibrationEffect\$Preset")
            val envelope = Class.forName("android.os.VibrationEffect\$Envelope")
            val long = java.lang.Long.TYPE
            val int = Integer.TYPE
            val float = java.lang.Float.TYPE
            return TimelineBridge(
                newBuilder = builder.getConstructor(),
                addPreset = builder.getMethod("addPreset", long, preset),
                addEnvelope = builder.getMethod("addEnvelope", long, envelope),
                build = builder.getMethod("build"),
                createPreset = preset.getMethod("create", int, float),
                createEnvelope = envelope.getMethod("create", VibrationEffect.BasicEnvelopeBuilder::class.java),
                isPresetSupported = Vibrator::class.java.getMethod("isPresetSupported", int),
                getPresetDuration = Vibrator::class.java.getMethod("getPresetDuration", int),
            )
        }
    }
}

/**
 * Reflection bridge to android.os.multisensory.MultisensoryManager (SDK 37.2): system
 * audio-haptic "tokens" (SUCCESS, FAILURE, START, ...). A token may also play a sound.
 */
internal class MultisensoryBridge private constructor(
    private val manager: Any,
    private val playToken: Method,
) {
    fun play(token: Int): Boolean = runCatching { playToken.invoke(manager, token); true }.getOrDefault(false)

    companion object {
        @SuppressLint("PrivateApi") // public in SDK 37.2
        fun createOrNull(context: Context): MultisensoryBridge? {
            if (Build.VERSION.SDK_INT < 36 || Sdk.full < Sdk.FULL_37_2) return null
            return runCatching {
                @Suppress("UNCHECKED_CAST")
                val type = Class.forName("android.os.multisensory.MultisensoryManager") as Class<Any>
                val manager: Any = context.getSystemService(type) ?: return null
                MultisensoryBridge(manager, type.getMethod("playToken", Integer.TYPE))
            }.getOrNull()
        }
    }
}
```

**`android/app/src/main/java/com/homycdev/baton/haptics/HapticsEngineImpl.kt`** (291 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.content.Context
import android.media.AudioAttributes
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Baton's haptics engine. Renders each [HapticSignature] with the richest tier the phone supports:
 * SDK 37.2 timeline -> API 36 envelope -> API 31 primitives -> amplitude waveform -> predefined ->
 * on/off (the per-signature order lives in [SignatureBook]).
 *
 * Thread-safe; play() may be called from any thread. Vibrator binder calls run on one worker thread.
 */
class HapticsEngineImpl(context: Context) : HapticEngine {

    private val app: Context = context.applicationContext
    private val vibrator: Vibrator? = HapticsProbe.vibrator(app)
    private val timeline: TimelineBridge? = TimelineBridge.createOrNull()
    private val multisensory: MultisensoryBridge? = MultisensoryBridge.createOrNull(app)
    private val power: PowerManager? = app.getSystemService(PowerManager::class.java)

    internal val device: DeviceHaptics = HapticsProbe.probe(vibrator, timeline, multisensory != null)
    private val factory = EffectFactory(device, timeline)

    override val capabilities: HapticCapabilities = device.toCapabilities()

    @Volatile
    override var enabled: Boolean = true

    /** 0.2..1.0 from AppSettings.hapticIntensity. */
    @Volatile
    override var intensity: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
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

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "baton-haptics").apply { isDaemon = true } }
    private val rendered = ConcurrentHashMap<String, Rendered>()
    private val lastPlayedAt = LongArray(Effect.entries.size)
    private var busyUntil = 0L
    private var busyPriority = Int.MIN_VALUE

    @Volatile
    private var appVisible = false

    private val texture = TextureGovernor(emit = { level -> emitGrain(level, lab = false) })

    private class Rendered(val plan: Plan, val effect: VibrationEffect, val durationMs: Long)

    init {
        // Never start a grain before the previous one ends (LOW_TICK is ~12 ms on Pixels, 100 ms on the emulator).
        texture.minIntervalMs = maxOf(90L, device.primitiveMs(PrimitiveId.LOW_TICK) + 20L)
        NotificationVibrations.attach(device)
        Handler(Looper.getMainLooper()).post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    appVisible = true
                }

                override fun onStop(owner: LifecycleOwner) {
                    appVisible = false
                    texture.reset()
                }
            })
        }
    }

    override fun play(signature: HapticSignature) = play(signature.toEffect())

    /** "Message arrived" (not in HapticSignature yet). */
    fun playMessage() = play(Effect.Message)

    /** Call for every text delta of the session that is on screen; the governor thins it out. */
    fun textureDelta(chars: Int) {
        if (!enabled || !textureEnabled || vibrator == null || !device.hasVibrator) return
        if (!canFeelNow(Usage.Media)) return
        texture.onDelta(chars)
    }

    fun cancel() {
        val v = vibrator ?: return
        worker.execute { runCatching { v.cancel() } }
    }

    override fun curve(signature: HapticSignature): List<Pair<Long, Float>> =
        trace(signature.toEffect()).map { it.tMs to it.intensity }

    internal fun play(effect: Effect) {
        if (!enabled || vibrator == null || !device.hasVibrator) return
        if (effect == Effect.Texture) {
            textureDelta(1)
            return
        }
        val spec = SignatureBook.spec(effect)
        if (!canFeelNow(spec.usage)) return
        val token = spec.token
        val tokens = multisensory
        if (systemTokens && token != null && tokens != null) {
            if (admit(spec, 150L)) worker.execute { tokens.play(token) }
            return
        }
        val r = render(effect) ?: return
        if (!admit(spec, r.durationMs)) return
        dispatch(r.effect, spec.usage)
    }

    /** Haptics Lab preview: no debounce or visibility rules, and USAGE_TOUCH so silent mode does not mute it. */
    internal fun playForLab(effect: Effect) {
        if (!enabled || vibrator == null || !device.hasVibrator) return
        if (effect == Effect.Texture) {
            emitGrain(0.25f * intensity, lab = true)
            return
        }
        val spec = SignatureBook.spec(effect)
        val token = spec.token
        val tokens = multisensory
        if (systemTokens && token != null && tokens != null) {
            worker.execute { tokens.play(token) }
            return
        }
        val r = render(effect) ?: return
        dispatch(r.effect, Usage.Touch)
    }

    internal fun trace(effect: Effect, tier: Tier? = forcedTier): List<TracePoint> {
        val plan = if (tier == forcedTier) render(effect)?.plan else null
        return factory.trace(plan ?: candidatePlans(effect, tier).firstOrNull() ?: return emptyList())
    }

    internal fun planTier(effect: Effect, tier: Tier? = forcedTier): Tier? =
        if (tier == forcedTier) render(effect)?.plan?.tier else candidatePlans(effect, tier).firstOrNull()?.tier

    /** Plain-language reasons why something may not be felt, for the Haptics Lab. */
    internal fun statusNotes(): List<String> = buildList {
        if (!device.hasVibrator) add("This device reports no vibrator.")
        if (!enabled) add("Haptics are off in Baton settings.")
        if (power?.isPowerSaveMode == true) {
            add("Battery Saver is on: Android ignores touch, media and notification vibrations.")
        }
        if (systemTouchFeedbackOff()) add("System touch feedback is off: Android mutes touch-usage signatures.")
        if (!textureEnabled) add("Streaming texture is off in Baton settings.")
    }

    internal fun candidatePlans(effect: Effect, forced: Tier? = forcedTier): List<Plan> {
        val spec = SignatureBook.spec(effect)
        val order = if (forced != null) listOf(forced) else spec.order
        return order.mapNotNull { planFor(spec, it) }
    }

    private fun planFor(spec: Spec, tier: Tier): Plan? = when (tier) {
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

    /** Builds (and caches per intensity step) the first plan that renders without error. */
    private fun render(effect: Effect): Rendered? {
        val step = (intensity * 20f).roundToInt().coerceIn(0, 20)
        val forced = forcedTier
        val key = "${effect.name}/${forced?.name}/$step"
        rendered[key]?.let { return it }
        for (plan in candidatePlans(effect, forced)) {
            val vib = runCatching { factory.build(plan, step / 20f) }
                .onFailure { Log.w(TAG, "Cannot build $key on ${plan.tier}", it) }
                .getOrNull() ?: continue
            return Rendered(plan, vib, factory.durationMs(plan)).also { rendered[key] = it }
        }
        return null
    }

    private fun emitGrain(level: Float, lab: Boolean) {
        val spec = SignatureBook.spec(Effect.Texture)
        val plan = candidatePlans(Effect.Texture).firstOrNull() ?: return
        val vib = runCatching { factory.grain(plan, (level * if (lab) 1f else intensity).coerceIn(0f, 1f)) }
            .getOrNull() ?: return
        if (!lab && !admit(spec, factory.durationMs(plan))) return
        dispatch(vib, if (lab) Usage.Touch else spec.usage)
    }

    private fun canFeelNow(usage: Usage): Boolean {
        // The platform ignores TOUCH, MEDIA and NOTIFICATION usages in Battery Saver anyway.
        if (power?.isPowerSaveMode == true) return false
        val screenOn = power?.isInteractive != false
        return when (usage) {
            Usage.Touch -> true
            Usage.Media -> appVisible && screenOn
            Usage.Notification -> !alertsOnlyWhenVisible || (appVisible && screenOn)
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

    private fun dispatch(effect: VibrationEffect, usage: Usage) {
        val v = vibrator ?: return
        worker.execute {
            try {
                if (Build.VERSION.SDK_INT >= 33) Api33.vibrate(v, effect, usage) else legacyVibrate(v, effect, usage)
            } catch (t: Throwable) {
                Log.w(TAG, "vibrate failed", t)
            }
        }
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

    @Suppress("DEPRECATION")
    private fun systemTouchFeedbackOff(): Boolean = runCatching {
        Settings.System.getInt(app.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0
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
    }
}
```

### 3.8 Unit tests

Add `testImplementation("junit:junit:4.13.2")` to `app/build.gradle.kts`; it is already in the local Gradle cache, and a version catalog entry is fine too. Run `./gradlew :app:testDebugUnitTest`.

**`android/app/src/test/java/com/homycdev/baton/haptics/SignatureBookTest.kt`** (123 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM checks that every recipe satisfies the platform's rules before it reaches a device. */
class SignatureBookTest {

    private val specs = Effect.entries.map { SignatureBook.spec(it) }

    @Test
    fun everySignatureHasARecipe() {
        HapticSignature.entries.forEach { assertEquals(it, it.toEffect().signature) }
        specs.forEach { spec ->
            assertTrue("${spec.effect} has no tier order", spec.order.isNotEmpty())
            spec.order.forEach { tier ->
                val has = when (tier) {
                    Tier.Timeline -> spec.timeline != null
                    Tier.Envelope -> spec.envelope != null
                    Tier.Primitives -> spec.primitives.isNotEmpty()
                    Tier.Waveform -> spec.wave != null
                    Tier.Predefined -> spec.predefined != null
                    Tier.Basic -> spec.legacy != null
                    Tier.None -> false
                }
                assertTrue("${spec.effect} lists $tier without a recipe", has)
            }
        }
    }

    @Test
    fun envelopesAreValid() {
        val envelopes = specs.flatMap { spec ->
            listOfNotNull(spec.envelope, spec.channel?.envelope) +
                spec.timeline.orEmpty().filterIsInstance<EnvelopeAt>().map { it.envelope }
        }
        envelopes.forEach { e ->
            assertTrue("more than 16 control points", e.points.size <= 16)
            assertEquals("must end at intensity 0", 0f, e.points.last().intensity)
            assertTrue(e.initialSharpness in 0f..1f)
            e.points.forEach { p ->
                assertTrue("control point shorter than 20 ms: $p", p.ms >= 20)
                assertTrue(p.intensity in 0f..1f && p.sharpness in 0f..1f)
            }
        }
    }

    @Test
    fun timelinesDoNotOverlap() {
        specs.forEach { spec ->
            val events = spec.timeline ?: return@forEach
            assertEquals("${spec.effect}: events must be in start order", events.sortedBy { it.startMs }, events)
            events.zipWithNext().forEach { (a, b) ->
                // Builder.build() counts presets as 1 ms; real presets last ~5-12 ms, so leave that much room.
                val end = a.startMs + when (a) {
                    is PresetAt -> PrimitiveId.estimateMs(a.presetId).toLong()
                    is EnvelopeAt -> a.envelope.points.sumOf { it.ms }
                }
                assertTrue("${spec.effect}: ${b.startMs} starts before $end", b.startMs >= end)
            }
            events.filterIsInstance<PresetAt>().forEach { assertTrue(it.scale in 0f..1f) }
        }
    }

    @Test
    fun primitivesWaveformsAndPatternsAreValid() {
        specs.forEach { spec ->
            (spec.primitives + listOfNotNull(spec.channel?.primitives)).flatten().forEach {
                assertTrue("${spec.effect}: bad primitive $it", it.id in 1..8 && it.scale in 0f..1f && it.delayMs >= 0)
            }
            listOfNotNull(spec.wave, spec.channel?.wave).forEach { w ->
                assertTrue(w.amplitudes.all { it in 0..255 } && w.timings.all { it >= 0 } && w.timings.sum() > 0)
            }
            listOfNotNull(spec.legacy, spec.channel?.pattern).forEach { p ->
                assertTrue(p.all { it >= 0 } && p.sum() > 0)
            }
        }
    }

    @Test
    fun durationsFitTheirRole() {
        specs.forEach { spec ->
            val envelopeMs = spec.envelope?.points?.sumOf { it.ms } ?: 0L
            val limit = when (spec.effect) {
                Effect.Tick, Effect.Press, Effect.Detent, Effect.Armed, Effect.Texture -> 60L
                else -> 500L
            }
            assertTrue("${spec.effect} envelope lasts $envelopeMs ms", envelopeMs <= limit)
            val channelMs = spec.channel?.envelope?.points?.sumOf { it.ms } ?: 0L
            assertTrue("${spec.effect} channel lasts $channelMs ms", channelMs <= 1_000L)
        }
    }

    @Test
    fun signaturesAreDistinct() {
        val compositions = specs.filter { it.effect != Effect.Texture }.map { it.primitives.first() }
        assertEquals("two signatures share a composition", compositions.size, compositions.toSet().size)
        val envelopes = specs.mapNotNull { it.envelope }
        assertEquals("two signatures share an envelope", envelopes.size, envelopes.toSet().size)
    }

    @Test
    fun onOffPatternFromWaveform() {
        val w = WaveRecipe(longArrayOf(0, 30, 110, 30), intArrayOf(0, 255, 0, 255))
        assertEquals(listOf(0L, 30L, 110L, 30L), w.toOnOffPattern().toList())
        val merged = WaveRecipe(longArrayOf(0, 20, 20, 40), intArrayOf(0, 50, 90, 0))
        assertEquals(listOf(0L, 40L, 40L), merged.toOnOffPattern().toList())
    }

    @Test
    fun textureGovernorThinsAFirehose() {
        var now = 0L
        val grains = ArrayList<Float>()
        val governor = TextureGovernor(emit = { grains += it }, clock = { now })
        repeat(1_000) { // 10 s of deltas every 10 ms
            now += 10
            governor.onDelta(4)
        }
        assertTrue("too many grains: ${grains.size}", grains.size in 70..115)
        assertTrue(grains.all { it in 0.05f..0.4f })
    }
}
```

### 3.9 Wiring

This is a sketch: the container and settings APIs belong to other owners, so adapt the names. Required behaviour:

```kotlin
// DefaultAppContainer (owner: data). Keep a typed reference for the engine-only extras.
val hapticsImpl = HapticsEngineImpl(appContext)          // construct BEFORE creating notification channels
override val haptics: HapticEngine get() = hapticsImpl   // what LocalHaptics provides (MainActivity already does this)

init {
    appScope.launch {
        settingsRepository.settings.collect { s ->           // AppSettings
            hapticsImpl.enabled = s.hapticsEnabled
            hapticsImpl.intensity = s.hapticIntensity        // 0.2..1.0
            hapticsImpl.textureEnabled = s.streamingTexture
        }
    }
    NotificationChannels.createAll(appContext)               // section 4.3; uses NotificationVibrations.apply
}
```

- `ApprovalActions.respondToApproval` already calls `container.haptics.play(Alarm|Approve|Deny)` from a coroutine. `play` is non-blocking: the binder call runs on the engine's worker thread.
- `ConnectionService` (FGS): call `play(Disconnect)` / `play(Reconnect)` on state changes. They only play in-app while Baton is visible; in the background, post a `status` notification instead (no vibration).
- **Streaming:** the session screen calls `StreamingTexture(deltaLengths)` (section 5), or the repository calls `container.haptics.streamDelta(chars)` for the session on screen only.
- **"Message arrived":** `hapticsImpl.playMessage()`.
- The `internal` members (`device`, `forcedTier`, `systemTokens`, `playForLab`, `trace`, `planTier`, `statusNotes`) are for the Lab in the same module.

## 4. Notification-channel vibration

### 4.1 Platform rules (verified)

- **API 26..34:** only `NotificationChannel.setVibrationPattern(long[])`, an on/off pattern (off, on, off, ...) at default strength. Setting a valid pattern also enables vibration.
- **API 35+: `setVibrationEffect(VibrationEffect)`.**
  - Rich effects are allowed on a channel.
  - A channel's vibration can only be changed **before** `createNotificationChannel`. After that, the user owns it.
  - If the device cannot play the effect, the channel uses the default vibration but still stores the effect.
  - The developer docs advise against primitive compositions here because support varies by device. Baton follows the spirit of that: it only uses a composition after checking on-device that every primitive is supported, and otherwise uses an amplitude waveform.
  - `getVibrationEffect()` returns whichever of the two setters was called last.
- **Scaling and muting by the system.** The user's notification vibration intensity scales channel vibrations. Silent ringer mode blocks NOTIFICATION-usage vibration (AOSP `VibrationSettings`). Do Not Disturb applies through the notification policy; its exact app-op path is UNVERIFIED.

### 4.2 Baton policy

1. **Richest-first per device.** This is `NotificationVibrations.Api35.richEffect`, with gain fixed at 1 because the system applies the user's notification intensity:
   - on API 36 with envelope support, the pocket envelope;
   - otherwise, a composition, if all its primitives are supported;
   - otherwise, an amplitude waveform, if the device has amplitude control;
   - otherwise, the on/off `pattern`.
2. **Pocket variants are longer than the in-app signatures.** Knock plays twice with a 350 ms pause, Chime is stronger, Alarm is longer. A phone in a pocket attenuates short taps.
3. **Versioned channel ids** (`approvals.v1`). The vibration is frozen at creation, so changing a recipe requires a new id. Delete the old id afterwards. Deleting a channel drops the user's customisations for it, and Android counts deleted channels in the app's notification settings. Bump only when the recipe really changes.
4. **No double buzz.**
   - While Baton is visible (and the screen is on), the engine plays the in-app signature. The notification for the same event must then be suppressed, or posted with `NotificationCompat.Builder.setSilent(true)`; `setSilent(boolean)` exists in core 1.18.0.
   - While Baton is not visible, the engine plays nothing for NOTIFICATION-usage signatures, so only the channel vibrates (`alertsOnlyWhenVisible = true`).
   - Updates to an existing notification (progress, Live Updates) use `setOnlyAlertOnce(true)`.
5. **Ordering.** Construct `HapticsEngineImpl` before creating channels. `NotificationVibrations.apply` uses the probe result that the engine's constructor attaches. Without it, it falls back to the plain on/off pattern even on API 35+.

Channel map (DESIGN.md section 9; the ids gain a version suffix, see open question 5):

| Channel id | Importance | Vibration | API 35+ effect on a recent Pixel (expected) | API 26..34 pattern |
|---|---|---|---|---|
| `approvals.v1` | `IMPORTANCE_HIGH` | Knock (channel variant) | 15-point knock-knock … knock-knock envelope (about 830 ms) | `[0, 50, 100, 50, 350, 50, 100, 50]` |
| `completions.v1` | `IMPORTANCE_DEFAULT` | Chime (channel variant) | Chime envelope (440 ms) | `[0, 30, 70, 30, 70, 60]` |
| `errors.v1` | `IMPORTANCE_DEFAULT` | Alarm (channel variant) | 9-point rumble (about 430 ms) | `[0, 100, 60, 150]` |
| `status.v1` | `IMPORTANCE_LOW` | none (`enableVibration(false)`, no sound) | none | none |

On the API 35 emulator (no envelopes, all primitives supported), the created channels read back exactly as designed. This is `nm.getNotificationChannel(id).vibrationEffect`:

```text
channel probe.knock.v1  shouldVibrate=true effect=Composed{segments=[Primitive{primitive=CLICK, scale=1.0, delay=0}, Primitive{primitive=CLICK, scale=1.0, delay=130}, Primitive{primitive=CLICK, scale=1.0, delay=350}, Primitive{primitive=CLICK, scale=1.0, delay=130}], repeat=-1} pattern=null
channel probe.chime.v1  shouldVibrate=true effect=Composed{segments=[Primitive{primitive=TICK, scale=0.6, delay=0}, Primitive{primitive=TICK, scale=0.8, delay=70}, Primitive{primitive=CLICK, scale=1.0, delay=70}, Primitive{primitive=QUICK_FALL, scale=0.4, delay=20}], repeat=-1} pattern=null
channel probe.alarm.v1  shouldVibrate=true effect=Composed{segments=[Primitive{primitive=THUD, scale=1.0, delay=0}, Primitive{primitive=LOW_TICK, scale=0.8, delay=40}, Primitive{primitive=LOW_TICK, scale=0.6, delay=40}], repeat=-1} pattern=null
```

Whether a channel stores and plays a **basic envelope** effect on API 36+ is UNVERIFIED: there was no API 36 image. If a Pixel rejects it, `setVibrationEffect` throws inside `runCatching` and the code falls back to the pattern. If the Pixel accepts it but cannot play it, the platform plays its default vibration.

### 4.3 Channel creation (for the notifications owner)

```kotlin
// Call once at startup, after HapticsEngineImpl has been constructed.
object NotificationChannels {
    const val APPROVALS = "approvals.v1"
    const val COMPLETIONS = "completions.v1"
    const val ERRORS = "errors.v1"
    const val STATUS = "status.v1"

    fun createAll(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val approvals = NotificationChannel(APPROVALS, "Approvals", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "An agent is waiting for you to allow or deny an action"
            NotificationVibrations.apply(this, HapticSignature.Knock)
        }
        val completions = NotificationChannel(COMPLETIONS, "Completed turns", NotificationManager.IMPORTANCE_DEFAULT).apply {
            NotificationVibrations.apply(this, HapticSignature.Chime)
        }
        val errors = NotificationChannel(ERRORS, "Errors", NotificationManager.IMPORTANCE_DEFAULT).apply {
            NotificationVibrations.apply(this, HapticSignature.Alarm)
        }
        val status = NotificationChannel(STATUS, "Connection status", NotificationManager.IMPORTANCE_LOW).apply {
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannels(listOf(approvals, completions, errors, status))
        // When a recipe changes: bump the id above and delete the previous one, e.g. nm.deleteNotificationChannel("approvals.v0").
    }
}
```

`minSdk` is 26, so `NotificationChannel` needs no version check. `POST_NOTIFICATIONS` (already in the manifest) is a runtime permission on 33+.

**`android/app/src/main/java/com/homycdev/baton/haptics/NotificationVibrations.kt`** (65 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.app.NotificationChannel
import android.os.Build
import android.os.VibrationEffect
import androidx.annotation.RequiresApi

/**
 * Channel vibrations. A channel's vibration is frozen once createNotificationChannel() has been
 * called for its id, so call [apply] before creating the channel, and bump the channel id
 * (e.g. "approvals.v2") whenever a recipe here changes.
 */
object NotificationVibrations {

    @Volatile
    private var device: DeviceHaptics? = null

    /** Called by HapticsEngineImpl's constructor so channels can use the richest supported effect. */
    internal fun attach(device: DeviceHaptics) {
        this.device = device
    }

    /**
     * Give [channel] the vibration of [signature]: a rich VibrationEffect on API 35+
     * (NotificationChannel.setVibrationEffect was added in API 35), else an on/off pattern.
     * Also enables vibration.
     */
    fun apply(channel: NotificationChannel, signature: HapticSignature) {
        val spec = SignatureBook.spec(signature.toEffect())
        val variant = spec.channel ?: ChannelVariant.of(spec)
        channel.enableVibration(true)
        if (Build.VERSION.SDK_INT >= 35) {
            val effect = runCatching { Api35.richEffect(variant, device) }.getOrNull()
            if (effect != null && runCatching { Api35.set(channel, effect) }.isSuccess) return
        }
        channel.vibrationPattern = variant.pattern
    }

    @RequiresApi(35)
    private object Api35 {
        fun set(channel: NotificationChannel, effect: VibrationEffect) = channel.setVibrationEffect(effect)

        /**
         * Envelope (API 36, if the vibrator supports it) -> primitives (if all supported) ->
         * amplitude waveform. Null = use the plain pattern. Gain is always 1: the system applies
         * the user's notification vibration intensity itself.
         */
        fun richEffect(variant: ChannelVariant, d: DeviceHaptics?): VibrationEffect? {
            if (d == null || !d.hasVibrator) return null
            val envelope = variant.envelope
            if (Build.VERSION.SDK_INT >= 36 && d.envelopes && envelope != null) {
                return EnvelopeBuilders.basic(envelope, 1f, d.minPointMs, d.maxPointMs).build()
            }
            val primitives = variant.primitives
            if (primitives != null && primitives.all { d.supportsPrimitive(it.id) }) {
                return Compositions.build(primitives, 1f)
            }
            val wave = variant.wave
            if (wave != null && d.amplitudeControl) {
                return VibrationEffect.createWaveform(wave.timings, wave.amplitudes, -1)
            }
            return null
        }
    }
}
```

## 5. Compose integration

### 5.1 Three ways to make the phone vibrate, and when to use each

| | `LocalHaptics` (Baton engine, `Vibrator`) | `LocalHapticFeedback` (Compose UI 1.11.4) | `View.performSystemHaptic` (`SystemHaptics.kt`) |
|---|---|---|---|
| What it is | `staticCompositionLocalOf<HapticEngine> { NoHaptics }`, provided in `MainActivity` | `PlatformHapticFeedback(view)`, which calls `ViewCompat.performHapticFeedback(view, constant)` | `View.performHapticFeedback(int)`, or the 36.1 `HapticFeedbackRequest` with a usage |
| Vocabulary | 14 Baton signatures, envelopes, primitives, timelines | 13 `HapticFeedbackType`s (below) | any `HapticFeedbackConstants` value |
| Permission | `VIBRATE` (normal permission, already in the manifest) | none | none |
| Respects the touch-feedback setting | yes, for TOUCH usage (AOSP sets TOUCH intensity OFF when `HAPTIC_FEEDBACK_ENABLED=0`) | yes | yes |
| Customisable | fully | no (OEM-tuned) | no (OEM-tuned) |
| Thread | any; binder calls go to a worker | main (View) | main (View) |
| Use for | every Baton signature | built-in foundation behaviours only (text selection handles and long-press inside text fields do this themselves) | special cases where a system constant is exactly right |

**Rule: one source per gesture.** Material 3 1.5.0-alpha18 performs no haptics of its own (the only use is the TimePicker input-error path), so a Baton button that calls `rememberHapticClick` will not double up with M3. Do not also call `LocalHapticFeedback` on the same gesture.

**`LocalHapticFeedback` changed between Compose versions (verified in bytecode).**

- In compose-ui **1.10.4**, `ProvideAndroidCompositionLocals` installed `NoHapticFeedback` (a no-op) unless `HapticDefaults.isPremiumVibratorEnabled(context)` was true. That required API ≥31 and `areAllPrimitivesSupported(CLICK, TICK, THUD)`.
- In compose-ui **1.11.4** (Baton's BOM), `AndroidComposeView` always uses `PlatformHapticFeedback(view)`. `HapticDefaults` and `NoHapticFeedback` still exist but nothing references them.

So on Baton's version `LocalHapticFeedback` works on every device. If the BOM is ever downgraded below 1.11, it silently stops working on non-premium phones.

`HapticFeedbackType` to `HapticFeedbackConstants` mapping in 1.11.4 `PlatformHapticFeedback`:

| Type | Constant | Type | Constant |
|---|---|---|---|
| Confirm | 16 (`CONFIRM`) | SegmentFrequentTick | 27 |
| ContextClick | 6 | SegmentTick | 26 |
| GestureEnd | 13 | TextHandleMove | 9 |
| GestureThresholdActivate | 23 | ToggleOff | 22 |
| KeyboardTap | 3 | ToggleOn | 21 |
| LongPress | 0 | VirtualKey | 1 |
| Reject | 17 | | |

### 5.2 Patterns

- **Buttons and chips:** `Button(onClick = rememberHapticClick { vm.send() }) { ... }`. The default is `Press`; pass `HapticSignature.Tick` for chips, tabs and toggles.
- **Approval swipe:** `rememberSwipeHaptics()` with `SwipeHaptics.onDrag(signedFraction)`, as in the compiled sample `ApprovalSwipeCard` below.
  - Detent at 35 %, Armed at 55 % (also the commit threshold), and Tick on disarm, with 4 % hysteresis.
  - `SwipeToDismissBoxState.progress` is **1f while settled** in M3 1.5.0-alpha18, so derive the fraction from `requireOffset() / width`.
  - The release haptic (Approve/Deny) comes from `respondToApproval`.
- **Streaming:** `StreamingTexture(deltaLengths: Flow<Int>)` inside the session screen. Its `LaunchedEffect` stops when the screen leaves composition, and the engine additionally requires the app to be visible.
- **Non-UI callers:** `LocalHaptics` is only for composables. Everything else uses `container.haptics` (the same instance).
- **Previews and tests** get `NoHaptics` automatically from the CompositionLocal default.

**`android/app/src/main/java/com/homycdev/baton/haptics/ComposeHaptics.kt`** (86 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.flow.Flow
import kotlin.math.abs

/** Wraps [onClick] so it plays [signature] first. Use for buttons, chips and segmented buttons. */
@Composable
fun rememberHapticClick(signature: HapticSignature = HapticSignature.Press, onClick: () -> Unit): () -> Unit {
    val haptics = LocalHaptics.current
    val latest by rememberUpdatedState(onClick)
    return remember(haptics, signature) {
        {
            haptics.play(signature)
            latest()
        }
    }
}

/**
 * Swipe-to-decide haptics with hysteresis (DESIGN.md section 5): Detent when the drag crosses
 * [detentAt], Armed when it crosses [armAt], Tick when it falls back below [armAt] (disarmed).
 * Feed it the signed drag fraction (-1..1) from the card's draggable/anchored state; call
 * [reset] when the card settles. The release haptic (Approve / Deny) comes from respondToApproval.
 */
class SwipeHaptics(
    private val haptics: HapticEngine,
    private val detentAt: Float = 0.35f,
    private val armAt: Float = 0.55f,
    private val hysteresis: Float = 0.04f,
) {
    private var pastDetent = false

    var armed: Boolean = false
        private set

    fun onDrag(fraction: Float) {
        val f = abs(fraction)
        if (!pastDetent && f >= detentAt) {
            pastDetent = true
            haptics.play(HapticSignature.Detent)
        } else if (pastDetent && f < detentAt - hysteresis) {
            pastDetent = false
        }
        if (!armed && f >= armAt) {
            armed = true
            haptics.play(HapticSignature.Armed)
        } else if (armed && f < armAt - hysteresis) {
            armed = false
            haptics.play(HapticSignature.Tick)
        }
    }

    fun reset() {
        pastDetent = false
        armed = false
    }
}

@Composable
fun rememberSwipeHaptics(detentAt: Float = 0.35f, armAt: Float = 0.55f): SwipeHaptics {
    val haptics = LocalHaptics.current
    return remember(haptics, detentAt, armAt) { SwipeHaptics(haptics, detentAt, armAt) }
}

/**
 * Feed one text delta (its length in chars) of the session that is on screen. HapticsEngineImpl's
 * governor turns the stream into a sparse texture; through the bare contract it degrades to
 * play(Texture), which the same governor rate-limits.
 */
fun HapticEngine.streamDelta(chars: Int) {
    if (this is HapticsEngineImpl) textureDelta(chars) else play(HapticSignature.Texture)
}

/** Plays the streaming texture for [deltas] (chars per delta) while this composable is on screen. */
@Composable
fun StreamingTexture(deltas: Flow<Int>) {
    val haptics = LocalHaptics.current
    LaunchedEffect(deltas, haptics) {
        deltas.collect { haptics.streamDelta(it) }
    }
}
```

**`android/app/src/main/java/com/homycdev/baton/haptics/SystemHaptics.kt`** (23 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.os.Build
import android.os.vibrator.HapticFeedbackRequest
import android.view.View

/**
 * System haptic constants (HapticFeedbackConstants.*) on a View: no VIBRATE permission needed and
 * the touch-feedback setting is respected. On Android 16 QPR2+ (SDK 36.1) a HapticFeedbackRequest
 * can also carry a VibrationAttributes usage (e.g. USAGE_GESTURE_INPUT, 36.1).
 *
 * The 36.1 call stays inline in the guarded branch: androidx @RequiresApi cannot express a minor
 * version, so lint only accepts the call where it can see the SDK_INT_FULL check.
 */
fun View.performSystemHaptic(constant: Int, usage: Int? = null): Boolean {
    if (usage != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
        Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
    ) {
        val request = HapticFeedbackRequest.Builder(constant).setUsage(usage).build()
        return performHapticFeedback(request)
    }
    return performHapticFeedback(constant)
}
```

**`android/app/src/main/java/com/homycdev/baton/ui/samples/ApprovalSwipeSample.kt`** (74 lines, compiled as-is)

```kotlin
package com.homycdev.baton.ui.samples

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.rememberSwipeHaptics

/**
 * Sample: swipe right to approve, left to deny. Detent at 35 %, Armed at 55 % (which is also the
 * commit threshold), Tick when the user backs off. The release haptic (Approve / Deny) is played
 * by ApprovalActions.respondToApproval, which [onApprove] / [onDeny] are expected to call.
 */
@Composable
fun ApprovalSwipeCard(
    title: String,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val swipeHaptics = rememberSwipeHaptics()
    var widthPx by remember { mutableIntStateOf(0) }
    val state = rememberSwipeToDismissBoxState(positionalThreshold = { distance -> distance * 0.55f })

    // progress is 1f while settled, so derive the signed drag fraction from the offset instead.
    LaunchedEffect(state) {
        snapshotFlow {
            val w = widthPx
            if (w == 0) 0f else (runCatching { state.requireOffset() }.getOrDefault(0f) / w).coerceIn(-1f, 1f)
        }.collect { swipeHaptics.onDrag(it) }
    }

    SwipeToDismissBox(
        state = state,
        modifier = modifier.onSizeChanged { widthPx = it.width },
        backgroundContent = {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Approve", color = MaterialTheme.colorScheme.primary)
                Text("Deny", color = MaterialTheme.colorScheme.error)
            }
        },
        onDismiss = { value ->
            swipeHaptics.reset()
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> onApprove()
                SwipeToDismissBoxValue.EndToStart -> onDeny()
                SwipeToDismissBoxValue.Settled -> Unit
            }
        },
    ) {
        Card { Text(title, modifier = Modifier.padding(20.dp)) }
    }
}
```

## 6. Haptics Lab

### 6.1 Purpose

The Lab is a Settings sub-screen (`HapticsLabScreen(onBack)`, route owned by the UI agent). It serves three jobs:

1. **Show off** what this Pixel can do, which is the "new vibration API" story made visible.
2. **Let the user audition** every signature, including on forced lower tiers, to compare the envelope or timeline feel with the classic ones.
3. **Explain silence.** Battery Saver, touch feedback off, haptics disabled, no vibrator: each appears as a plain-language note.

The engine-side hooks are `internal` members of `HapticsEngineImpl`: `device`, `forcedTier`, `systemTokens`, `playForLab`, `trace`, `planTier`, `statusNotes`, `textureDelta`.

### 6.2 Layout (as built and rendered on the emulator)

1. **Large top app bar** "Haptics Lab", which collapses on scroll, with a back arrow.
2. **Notes card** (tertiary container), shown only when `statusNotes()` is non-empty. Example: "Battery Saver is on: Android ignores touch, media and notification vibrations."
3. **"This phone" card.** Rows:
   - Tier in use; Android (`API n · SDK_INT_FULL n`); Vibrator; Amplitude control;
   - Envelope effects (API 36), with points and point-duration limits when supported;
   - Timeline builder (SDK 37.2); Multisensory tokens (SDK 37.2);
   - Resonance (`Hz · Q`); Frequency range;
   - Primitives as chips with their reported durations (`CLICK 12 ms`, ...).
4. **"Output vs frequency" card,** only when a `VibratorFrequencyProfile` exists. It is a Canvas plot of the FOAM (g against Hz) with the ≥0.1 g band shaded, a resonance marker, and the caption "Where the actuator is strong. Envelope sharpness 0..1 spans the shaded band."
5. **"Render with"** filter chips: `Auto` plus every tier. Choosing one sets `engine.forcedTier`, so every row re-plans. A row the phone cannot render on that tier reads `not available · 0 ms`, and its play button is disabled.
6. **"System feel (Android 17 QPR2)" switch,** only when `MultisensoryManager` exists. It plays `MultisensoryManager` tokens where a signature has one, with the warning "May also play a sound."
7. **One row per signature (14):**
   - title and blurb;
   - a 56 dp curve of the traced intensity over time, its colour lerping from the tertiary colour (dull) to the primary colour (sharp) by sharpness;
   - a `Tier · N ms` label;
   - a tonal play button that animates a playhead across the curve while it plays.
8. **"Streaming texture" simulator:** a switch plus a 20..600 chars/s slider that drives `textureDelta`, so the governor can be felt.
9. **"From a computer" card** with copyable `adb` commands in monospace (section 6.3).

Leaving the screen (a `DisposableEffect`) resets `forcedTier` and `systemTokens`, so experiments never leak into the app.

On the API 35 emulator the screen rendered as described. It showed `Tier in use: Primitives`, `API 35 · SDK_INT_FULL 3500000`, envelope/timeline/tokens `no`, `Resonance 150 Hz · Q 11.0`, `no frequency control`, and the eight primitive chips at `100 ms` (emulator mock). Pressing Chime's play button drew the playhead and produced `effect | finished | duration: 566ms | usage: TOUCH | played: [Primitive=TICK(scale=0.50, delay=0ms),Primitive=TICK(scale=0.70, delay=70ms),...` in `dumpsys`.

### 6.3 Auditioning from a computer (syntax verified on the API 35 emulator)

```sh
# Capabilities (VibratorInfo: capabilities, supportedPrimitives with durations, frequencyProfile),
# settings (intensities per usage, battery saver, ringer mode) and "Recent vibrations" (what played, why ignored).
adb shell dumpsys vibrator_manager

# Every command and option of this Android version.
adb shell cmd vibrator_manager help

# Knock without rebuilding: CLICK, wait 130 ms, CLICK. -f ignores DND, -d labels the entry in dumpsys.
adb shell cmd vibrator_manager synced -f -d knock primitives 1 -w 130 1

# Any recipe as XML (tags in section 2.6).
adb shell cmd vibrator_manager xml -d probe '<vibration-effect><primitive-effect name="click" scale="0.7"/></vibration-effect>'

# Stop whatever is playing.
adb shell cmd vibrator_manager cancel
```

Other `cmd vibrator_manager` forms from `help` on API 35: `synced|combined|sequential`, `oneshot [-w] [-a] <dur> [<amp>]`, `waveform [-w] [-r idx] [-a] [-f] [-c] (dur [amp] [freq])...`, `prebaked [-w] [-b] <id>`, `primitives ([-w delay] <id>)...`, `feedback [-f] [-d desc] <constant>`; common options `-f`, `-B`, `-d`. Note that `feedback 16` (CONFIRM) issued from the shell was logged as `ignored_background ... usage: TOUCH`, because the shell is not a foreground app.

Excerpt of the `VibratorInfo` block on the emulator:

```text
VibratorInfo:
  id = 1
  capabilities = [ON_CALLBACK, PERFORM_CALLBACK, COMPOSE_EFFECTS, COMPOSE_PWLE_EFFECTS, ALWAYS_ON_CONTROL, AMPLITUDE_CONTROL, FREQUENCY_CONTROL, EXTERNAL_CONTROL, EXTERNAL_AMPLITUDE_CONTROL]
  supportedEffects = [CLICK, TICK]
  supportedPrimitives = [NOOP(0ms), CLICK(100ms), THUD(100ms), SPIN(100ms), QUICK_RISE(100ms), SLOW_RISE(100ms), QUICK_FALL(100ms), TICK(100ms), LOW_TICK(100ms)]
  primitiveDelayMax = 1000
  compositionSizeMax = 256
  pwleSizeMax = 126
  q-factor = 11.0
  frequencyProfile = FrequencyProfile{mFrequencyRange=[140.0, 160.0], mMinFrequency=140.0, mResonantFrequency=150.0, ...}
```

"Recent vibrations" lines look like this (fields separated by `|`):

```text
12-11 14:10:38.326 | effect | finished | duration: 566ms | start: 14:10:38.327 | end: 14:10:38.893 | scale: NONE (adaptive=1.00) | flags: 0 | usage: TOUCH | com.homycdev.baton.hapticscheck (uid=10148, deviceId=0) | reason: null | played: [Primitive=TICK(scale=0.50, delay=0ms), ...]
```

Statuses seen in this research: `finished`, `cancelled_superseded`, `ignored_for_higher_importance`, `ignored_background`.

**`android/app/src/main/java/com/homycdev/baton/ui/screens/lab/HapticsLabScreen.kt`** (423 lines, compiled as-is)

```kotlin
package com.homycdev.baton.ui.screens.lab

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.DeviceHaptics
import com.homycdev.baton.haptics.Effect
import com.homycdev.baton.haptics.HapticCapabilities
import com.homycdev.baton.haptics.HapticsEngineImpl
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.haptics.PrimitiveId
import com.homycdev.baton.haptics.Tier
import com.homycdev.baton.haptics.TracePoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.random.Random

/** Haptics Lab: what this phone can do, and every signature as a live curve you can feel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HapticsLabScreen(onBack: () -> Unit) {
    val haptics = LocalHaptics.current
    val engine = haptics as? HapticsEngineImpl
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var forced by remember { mutableStateOf<Tier?>(null) }
    var tokens by remember { mutableStateOf(false) }
    DisposableEffect(engine) {
        onDispose {
            engine?.forcedTier = null
            engine?.systemTokens = false
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("Haptics Lab") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val notes = engine?.statusNotes().orEmpty()
            if (notes.isNotEmpty()) item(key = "notes") { NotesCard(notes) }
            item(key = "caps") { CapabilityCard(haptics.capabilities, engine?.device) }
            val device = engine?.device
            if (device != null && device.foam.size > 1) item(key = "foam") { FoamCard(device) }
            if (engine != null) {
                item(key = "tiers") {
                    TierPicker(forced) {
                        forced = it
                        engine.forcedTier = it
                    }
                }
                if (engine.device.multisensory) {
                    item(key = "tokens") {
                        ToggleRow(
                            title = "System feel (Android 17 QPR2)",
                            subtitle = "Play MultisensoryManager tokens where a signature has one. May also play a sound.",
                            checked = tokens,
                        ) {
                            tokens = it
                            engine.systemTokens = it
                        }
                    }
                }
                items(Effect.entries.toList(), key = { it.name }) { effect ->
                    SignatureRow(engine, effect, forced)
                }
                item(key = "texture") { TextureSimulator(engine) }
            }
            item(key = "adb") { AdbCard() }
        }
    }
}

@Composable
private fun NotesCard(notes: List<String>) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            notes.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapabilityCard(caps: HapticCapabilities, device: DeviceHaptics?) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("This phone", style = MaterialTheme.typography.titleMedium)
            Fact("Tier in use", caps.tier)
            Fact("Android", "API ${caps.apiLevel}" + (device?.let { " · SDK_INT_FULL ${it.sdkFull}" } ?: ""))
            Fact("Vibrator", if (caps.hasVibrator) "yes" else "none")
            Fact("Amplitude control", yesNo(caps.hasAmplitudeControl))
            val envelopeDetail = device?.takeIf { it.envelopes }?.let {
                " · ${it.envelopeMaxControlPoints} points, ${it.envelopeMinControlPointMs}-${it.envelopeMaxControlPointMs} ms each, max ${it.envelopeMaxDurationMs} ms"
            } ?: ""
            Fact("Envelope effects (API 36)", yesNo(caps.envelopeEffects) + envelopeDetail)
            Fact("Timeline builder (SDK 37.2)", yesNo(device?.timeline == true))
            Fact("Multisensory tokens (SDK 37.2)", yesNo(device?.multisensory == true))
            Fact(
                "Resonance",
                caps.resonantFrequencyHz?.let { f0 ->
                    "%.0f Hz".format(f0) + (caps.qFactor?.let { q -> " · Q %.1f".format(q) } ?: "")
                } ?: "unknown",
            )
            val min = caps.minFrequencyHz
            val max = caps.maxFrequencyHz
            Fact("Frequency range", if (min != null && max != null) "%.0f-%.0f Hz".format(min, max) else "no frequency control")
            Text("Primitives", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PrimitiveId.ALL.forEach { id ->
                    val ms = device?.primitiveDurationsMs?.get(id)?.takeIf { it > 0 }
                    SuggestionChip(
                        onClick = {},
                        enabled = device?.supportsPrimitive(id) == true,
                        label = { Text(PrimitiveId.name(id) + (ms?.let { " $it ms" } ?: "")) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Fact(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun yesNo(value: Boolean) = if (value) "yes" else "no"

/** Frequency vs maximum output acceleration (FOAM), resonance marker and the >= 0.1 g band. */
@Composable
private fun FoamCard(device: DeviceHaptics) {
    val lineColor = MaterialTheme.colorScheme.primary
    val bandColor = MaterialTheme.colorScheme.primaryContainer
    val markColor = MaterialTheme.colorScheme.tertiary
    val points = remember(device) { device.foam.sortedBy { it.first } }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Output vs frequency", style = MaterialTheme.typography.titleMedium)
            Text(
                "Where the actuator is strong. Envelope sharpness 0..1 spans the shaded band.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Canvas(Modifier.fillMaxWidth().height(120.dp)) {
                val minHz = points.first().first
                val maxHz = points.last().first
                val peak = (device.maxOutputAccelerationGs ?: points.maxOf { it.second }).coerceAtLeast(0.01f)
                fun x(hz: Float) = (hz - minHz) / (maxHz - minHz).coerceAtLeast(1f) * size.width
                fun y(g: Float) = size.height - (g / peak).coerceIn(0f, 1f) * size.height
                device.usableRangeHz?.let { (lo, hi) ->
                    drawRect(bandColor, topLeft = Offset(x(lo), 0f), size = Size(x(hi) - x(lo), size.height), alpha = 0.6f)
                }
                val path = Path()
                points.forEachIndexed { i, (hz, g) -> if (i == 0) path.moveTo(x(hz), y(g)) else path.lineTo(x(hz), y(g)) }
                drawPath(path, lineColor, style = Stroke(width = 2.dp.toPx()))
                device.resonantFrequencyHz?.let { f0 ->
                    drawLine(markColor, Offset(x(f0), 0f), Offset(x(f0), size.height), strokeWidth = 1.5.dp.toPx())
                }
            }
            Text(
                "%.0f-%.0f Hz · peak %.2f g".format(
                    points.first().first,
                    points.last().first,
                    device.maxOutputAccelerationGs ?: points.maxOf { it.second },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TierPicker(selected: Tier?, onSelect: (Tier?) -> Unit) {
    val options: List<Tier?> = listOf(null, Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined, Tier.Basic)
    Column {
        Text("Render with", style = MaterialTheme.typography.labelLarge)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { tier ->
                FilterChip(
                    selected = selected == tier,
                    onClick = { onSelect(tier) },
                    label = { Text(tier?.label ?: "Auto") },
                )
            }
        }
    }
}

@Composable
private fun SignatureRow(engine: HapticsEngineImpl, effect: Effect, forced: Tier?) {
    val trace = remember(effect, forced) { engine.trace(effect, forced) }
    val tier = remember(effect, forced) { engine.planTier(effect, forced) }
    val durationMs = trace.lastOrNull()?.tMs ?: 0L
    val playhead = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(effect.title, style = MaterialTheme.typography.titleMedium)
                Text(effect.blurb, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                EnvelopeCurve(trace, playhead.value, Modifier.fillMaxWidth().height(56.dp))
                Spacer(Modifier.height(4.dp))
                Text(
                    "${tier?.label ?: "not available"} · $durationMs ms",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            FilledTonalIconButton(
                enabled = tier != null,
                onClick = {
                    engine.playForLab(effect)
                    scope.launch {
                        playhead.snapTo(0f)
                        playhead.animateTo(1f, tween(durationMillis = durationMs.toInt().coerceAtLeast(1), easing = LinearEasing))
                        playhead.snapTo(0f)
                    }
                },
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "Play ${effect.title}")
            }
        }
    }
}

/** Intensity over time; colour follows sharpness (tertiary = round/soft, primary = crisp/bright). */
@Composable
private fun EnvelopeCurve(trace: List<TracePoint>, playhead: Float, modifier: Modifier = Modifier) {
    val soft = MaterialTheme.colorScheme.tertiary
    val sharp = MaterialTheme.colorScheme.primary
    val baseline = MaterialTheme.colorScheme.outlineVariant
    val head = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawLine(baseline, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 1f)
        if (trace.size < 2) return@Canvas
        val total = trace.last().tMs.coerceAtLeast(1L).toFloat()
        fun x(t: Long) = t / total * w
        fun y(i: Float) = h - i * (h - 4f) - 2f
        val stops = trace
            .map { (it.tMs / total).coerceIn(0f, 1f) to lerp(soft, sharp, it.sharpness) }
            .distinctBy { it.first }
        val brush = if (stops.size >= 2) {
            Brush.horizontalGradient(*stops.toTypedArray(), startX = 0f, endX = w)
        } else {
            Brush.horizontalGradient(listOf(sharp, sharp))
        }
        val fill = Path().apply {
            moveTo(0f, h)
            trace.forEach { lineTo(x(it.tMs), y(it.intensity)) }
            lineTo(w, h)
            close()
        }
        drawPath(fill, brush, alpha = 0.25f)
        val line = Path()
        trace.forEachIndexed { i, p -> if (i == 0) line.moveTo(x(p.tMs), y(p.intensity)) else line.lineTo(x(p.tMs), y(p.intensity)) }
        drawPath(line, brush, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
        if (playhead > 0f) {
            val px = playhead * w
            drawLine(head.copy(alpha = 0.8f), Offset(px, 0f), Offset(px, h), strokeWidth = 2.dp.toPx())
        }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }
}

/** Feeds fake streaming deltas into the real governor so the texture can be tuned by feel. */
@Composable
private fun TextureSimulator(engine: HapticsEngineImpl) {
    var running by remember { mutableStateOf(false) }
    var charsPerSecond by remember { mutableFloatStateOf(120f) }
    LaunchedEffect(running) {
        while (running && isActive) {
            val gapMs = Random.nextLong(25, 70)
            delay(gapMs)
            engine.textureDelta((charsPerSecond * gapMs / 1000f).roundToInt().coerceAtLeast(1))
        }
    }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Streaming texture", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Simulates an agent typing at ${charsPerSecond.roundToInt()} chars/s",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = running, onCheckedChange = { running = it })
            }
            Slider(value = charsPerSecond, onValueChange = { charsPerSecond = it }, valueRange = 20f..600f)
        }
    }
}

@Composable
private fun AdbCard() {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("From a computer", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            SelectionContainer {
                Text(
                    ADB_HELP,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private val ADB_HELP = """
    # capabilities + "Recent vibrations" (what played, tier, scale, why ignored)
    adb shell dumpsys vibrator_manager
    # audition a knock without rebuilding (-f ignores DND)
    adb shell cmd vibrator_manager synced -f -d knock primitives 1 -w 130 1
    # audition an envelope (API 36+) or any recipe as XML
    adb shell cmd vibrator_manager xml -d probe '<vibration-effect><primitive-effect name="click"/></vibration-effect>'
""".trimIndent()
```

## 7. Pitfalls

| # | Pitfall | Effect | Baton's handling | Source |
|---|---|---|---|---|
| 1 | `VIBRATE` permission | `vibrate()`/`cancel()` without it throw `SecurityException`. `View.performHapticFeedback` needs no permission. | Already in the manifest (normal permission, auto-granted). | `Vibrator` reference; AOSP `VibratorManagerService.vibrateWithPermissionCheck` |
| 2 | User intensity settings | Per-usage intensities (touch, notification, media, ...) scale or mute vibrations. OFF gives `IGNORED_FOR_SETTINGS`. `Settings.System.HAPTIC_FEEDBACK_ENABLED = 0` turns TOUCH-usage intensity OFF. The master vibration switch mutes everything. There is no public API to read per-usage intensity. | Never compensate. The Lab reads `HAPTIC_FEEDBACK_ENABLED` (deprecated but readable) and explains it. Baton's own slider multiplies before the system scale (`VibrationScaler` factors 0.6..1.4 relative to the default level). | AOSP `VibrationSettings`; emulator `dumpsys` |
| 3 | Battery Saver | Every usage except RINGTONE, ALARM, COMMUNICATION_REQUEST, PHYSICAL_EMULATION and HARDWARE_FEEDBACK is ignored (`IGNORED_FOR_POWER`), for every app. | `canFeelNow` short-circuits; the Lab shows a note. | AOSP `VibrationSettings.shouldIgnoreVibration` |
| 4 | Battery cost | The actuator is cheap, but a streaming texture is continuous. | Governor budget: ≤240 grains per minute, ≈12 ms each, so ≤3 s of actuator time per minute and ≈1.2 s per minute in fatigue mode; plus visibility gating and a settings switch. | design |
| 5 | Background restrictions | If the uid is not foreground and the usage is not in {RINGTONE, ALARM, NOTIFICATION, COMMUNICATION_REQUEST, HARDWARE_FEEDBACK, PHYSICAL_EMULATION}, the result is `IGNORED_BACKGROUND`. So TOUCH and MEDIA from the background are dropped. A uid counts as foreground up to `PROCESS_STATE_IMPORTANT_FOREGROUND`, which includes a running foreground service; this comes from reading the source and was not run on a device. | Background alerts go through notification channels. With `ConnectionService` (FGS) running, Approve/Deny triggered from a notification action can still play as TOUCH. Without an FGS they are silently dropped; the notification's own UI is the feedback. | AOSP `VibrationSettings` |
| 6 | Screen off | A power-button screen-off cancels ongoing vibrations unless they are system-owned TOUCH, ACCESSIBILITY, PHYSICAL_EMULATION or HARDWARE_FEEDBACK. Timeout or inattentive sleep does not cancel. | Signatures are ≤1 s, so this is harmless. MEDIA texture also requires the screen to be on. | AOSP `VibrationSettings.shouldCancelVibrationOnScreenOff` |
| 7 | Silent ringer mode | Blocks RINGTONE and NOTIFICATION usages only. | In silent mode, in-app NOTIFICATION signatures (Knock, Chime, ...) are muted, which is deliberate. TOUCH (including Lab previews) and MEDIA still play. | AOSP `VibrationSettings` |
| 8 | Wireless charger | With the config `ignoreVibrationsOnWirelessCharger`, vibrations on a wireless charger give `IGNORED_ON_WIRELESS_CHARGER`. | Nothing to do. The config value appears in `dumpsys` under `VibrationConfig`. | AOSP; `dumpsys` |
| 9 | Arbitration | Importance: RINGTONE 5 > ALARM 4 > NOTIFICATION 3 > COMMUNICATION_REQUEST, ACCESSIBILITY 2 > HARDWARE_FEEDBACK, PHYSICAL_EMULATION 1 > MEDIA, TOUCH 0. UNKNOWN counts as RINGTONE if repeating, else TOUCH. A less important new vibration is `IGNORED_FOR_HIGHER_IMPORTANCE`. At equal importance the new one supersedes the old (`CANCELLED_SUPERSEDED`) unless the old one repeats. There is no per-app rate limit. | `admit()` debounces and protects important signatures from minor ones. Both platform outcomes were observed on the emulator. | AOSP `VibratorManagerService`; emulator |
| 10 | Rate-limiting streaming ticks | Calling `vibrate` per token means binder spam and supersede storms. | `TextureGovernor` and one worker thread. Callers pass deltas freely. | design; emulator |
| 11 | No fallback | One unsupported primitive silences a whole composition. Envelopes play nothing without support. Waveform envelopes play nothing even inside a 37.2 Builder. | Check support per candidate; skip `WaveformEnvelopeBuilder`. On 37.2, `Builder(composition).build()` adds framework fallback (section 8). | developer guide; Builder reference |
| 12 | Basic envelope rules | `build()` throws `IllegalStateException` unless the last point has intensity 0. Point durations outside the device limits fail. | Recipes end at 0 (enforced in `EnvelopeRecipe.init` and by the unit test). Durations are clamped to the device's min/max (defaults 20 ms / unbounded). Every point is ≥20 ms and there are ≤16 points (guaranteed by the platform). | developer guide; `VibratorEnvelopeEffectInfo` |
| 13 | `SDK_INT_FULL` | `NoSuchFieldError` on API ≤35. Lint needs the minor-version guard inline. | `Sdk.full` reads it only when `SDK_INT >= 36`. 36.1 calls are inlined behind the guard. | `api-versions.xml`; lint run |
| 14 | 37.2 by reflection | Lint reports `PrivateApi` because it only knows the 36.1 surface. The members are public SDK API, so hidden-API enforcement does not apply. R8 does not touch framework classes. | `@SuppressLint("PrivateApi")` with a comment; failure means the feature is off. Replace with direct calls after the compileSdk bump. | lint run |
| 15 | `getEnvelopeEffectInfo()` nullability | The stubs say `@NonNull`; the 37.2 docs say it may be null. | Read as nullable after `areEnvelopeEffectsSupported()`. | `javap -v`; reference |
| 16 | Emulator vibrator | The mock HAL claims everything (all primitives at 100 ms, PWLE, 140..160 Hz, Q 11) and produces no feel. | Use it for flow and `dumpsys` audits only. Tune on a Pixel. The texture interval adapts to the reported LOW_TICK duration. | emulator run |
| 17 | `LocalHapticFeedback` versions | compose-ui 1.10.x was a no-op on non-premium vibrators. 1.11.4 is not. | Baton uses its own engine for signatures anyway. | bytecode of ui 1.10.4 and 1.11.4 |
| 18 | Stub KDoc | `NotificationVibrations` stub says "Android 16+". `setVibrationEffect` is API **35**. | The implementation gates on 35. | `api-versions.xml` |
| 19 | Channel immutability | Vibration is frozen after `createNotificationChannel`; the user can change it. | Versioned ids; apply before creating. | `NotificationChannel` reference |
| 20 | Process death | "If your process exits, any vibration you started will stop." | Signatures are short; nothing to do. | `Vibrator` class doc |
| 21 | Privileged flags | `FLAG_BYPASS_INTERRUPTION_POLICY` requires privileged permissions. | Not used. | `VibrationAttributes` reference |
| 22 | API 26..32 dispatch | `VibrationAttributes.USAGE_MEDIA` is public only from 33. Below that, Baton passes `AudioAttributes.USAGE_MEDIA` for the texture, and how the platform maps it to a vibration usage there is UNVERIFIED. | The texture is optional and visibility-gated; low risk. | `api-versions.xml` |
| 23 | Primitive durations differ | CLICK is about 12 ms on a Pixel and 100 ms on the emulator. Timelines and `busyUntil` depend on it. | Plans and traces use `getPrimitiveDurations` and fall back to recommended targets. 37.2 timeline spacing uses preset durations when known. | reference; emulator |

## 8. Upgrade path: compile against SDK 37.2

The direct-call versions below are **UNVERIFIED** (not compiled): `platforms;android-37.2` is not installed, and the user must approve downloading it (`sdkmanager "platforms;android-37.2"`, revision 2 in the current list). AGP 9.1.1 support for `release(37) { minorApiLevel = 2 }` is also UNVERIFIED. The 36.1 form of that DSL is what Baton uses today. The signatures come from the live reference (section 2.5).

1. Build file: `compileSdk { version = release(37) { minorApiLevel = 2 } }`. Keep minSdk 26. targetSdk is a separate decision.
2. Replace `TimelineBridge` and `MultisensoryBridge` with direct calls. Keep the same call sites and guards:

```kotlin
// UNVERIFIED sketch for compileSdk 37.2. Lint cannot express minor levels in @RequiresApi; keep every
// call behind `Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2`
// (inline, or suppress NewApi on this object with a comment that the callers check the guard).
@RequiresApi(36)
internal object Timeline372 {
    fun build(events: List<TimelineEvent>, gain: Float, minPointMs: Long, maxPointMs: Long): VibrationEffect {
        val builder = VibrationEffect.Builder()
        for (e in events.sortedBy { it.startMs }) {
            when (e) {
                is PresetAt -> builder.addPreset(
                    e.startMs, VibrationEffect.Preset.create(e.presetId, (e.scale * gain).coerceIn(0f, 1f)),
                )
                is EnvelopeAt -> builder.addEnvelope(
                    e.startMs,
                    VibrationEffect.Envelope.create(EnvelopeBuilders.basic(e.envelope, gain, minPointMs, maxPointMs)),
                )
            }
        }
        return builder.build() // throws IllegalArgumentException on overlap: SignatureBookTest guards this
    }

    /** 37.2: give an old-style composition framework fallback (unsupported primitives map to fallbacks). */
    fun withFallback(composition: VibrationEffect): VibrationEffect = VibrationEffect.Builder(composition).build()

    fun presetSupported(v: Vibrator, id: Int): Boolean = v.isPresetSupported(id)
    fun presetMs(v: Vibrator, id: Int): Long? = runCatching { v.getPresetDuration(id).toMillis() }.getOrNull()
}

// MultisensoryManager (37.2). May also play a sound; keep it opt-in.
fun playSystemToken(context: Context, token: Int) {
    context.getSystemService(android.os.multisensory.MultisensoryManager::class.java)?.playToken(token)
}
```

3. **Optional: recipes as XML resources.** `res/xml/haptic_knock.xml`, inflated with `VibrationEffectInflater.from(context).inflate(R.xml.haptic_knock)` (on a worker thread; it throws `InflateException`). For downloaded or dynamic XML, use `VibrationEffect.parseFromXml(stream)`, which can take seconds, also off the main thread. It is UNVERIFIED that the inflater accepts exactly the `vibration-effect` schema of section 2.6. Baton's Kotlin recipes stay the source of truth either way, because they also run on API 26..37.1.
4. With direct calls available on 37.2, a further step is to wrap every Primitives-tier composition with `withFallback`. That removes the "one unsupported primitive means silence" risk on 37.2 devices.
5. Test on a 37.2 image. `system-images;android-37.2;google_apis_playstore_ps16k;arm64-v8a` is listed and needs approval to download. Better still, test on the user's Pixel, since emulators have no real feel.

## 9. Sources

Live documentation (fetched in this research, December 2026):

- Reference: `android.os.Vibrator`, `VibrationEffect`, `VibrationEffect.Builder`, `VibrationEffect.Preset`, `VibrationEffect.Envelope`, `android.os.vibrator.VibratorEnvelopeEffectInfo`, `android.os.multisensory.MultisensoryManager`, `android.view.VibrationEffectInflater`, `NotificationChannel` (`setVibrationEffect`), `VibrationAttributes`, `HapticFeedbackRequest`. All at `https://developer.android.com/reference/...`.
- Guide: "Create custom haptic effects", `https://developer.android.com/develop/ui/views/haptics/custom-haptic-effects`. It covers fallback, composition spacing (≥50 ms gaps, ≥1.4× scale ratios), envelope rules, and the Builder (labelled "Android 16 (26Q4)" there).
- API diffs:
  - `https://developer.android.com/sdk/api_diff/37.2/changes`: `pkg_android.os`, `android.os.VibrationEffect`, `android.os.Vibrator`, `android.os.Build.VERSION_CODES_FULL`, `pkg_android.view`, `android.view.View`.
  - `https://developer.android.com/sdk/api_diff/37/changes`: `pkg_android.os`, `android.os.VibrationAttributes`.

AOSP `frameworks/base` (main, read during this research):

- `services/core/java/com/android/server/vibrator/VibrationSettings.java`: `shouldIgnoreVibration`, background and battery-saver allowlists, ringer mode, wireless charger, `shouldCancelVibrationOnScreenOff`.
- `services/core/java/com/android/server/vibrator/VibratorManagerService.java`: importance ordering, supersede and ignore rules, `vibrateWithPermissionCheck`.
- `core/java/com/android/internal/vibrator/persistence/XmlConstants.java`: XML tag and attribute names.

Talk: Khalil, Kulczak and Tan, "Android Haptics: API and Implementation on Pixel", World Haptics Conference 2025 tutorial (Suwon, 2025-07-08). It covers intensity and sharpness semantics, FOAM, and Pixel calibration.

Local artifacts:

- `~/Library/Android/sdk/platforms/android-36/android.jar` and `android-36.1/android.jar` (`javap`, `javap -v` annotations, `javap -constants`).
- `platforms/android-36.1/data/api-versions.xml`.
- Gradle cache: `androidx.compose.ui:ui-android` 1.10.4 and 1.11.4, `androidx.compose.material3:material3-android` 1.5.0-alpha18, `androidx.core:core` 1.18.0, `androidx.annotation:annotation-jvm` 1.10.0.
- `sdkmanager --list`.
- Scratch emulator `system-images;android-35;default;arm64-v8a`: `dumpsys vibrator_manager`, `cmd vibrator_manager help`, the probe run and the Lab run.

## 10. UNVERIFIED register

- Per-Pixel-model support for envelopes, the frequency profile, primitive durations and presets. No Pixel was attached; read them in the Lab or with `dumpsys`.
- The feel of every recipe. The numbers are design intent from guidance and perceptual rules, not tuned on hardware.
- The 37.2 code paths, at runtime: `TimelineBridge`, `MultisensoryBridge` and the section 8 direct calls. The reflection targets match the reference signatures but never executed.
- The value `VERSION_CODES_FULL.CINNAMON_BUN_2 = 3700002`. It is derived from the encoding; the diff page shows no value.
- AGP 9.1.1 accepting `release(37) { minorApiLevel = 2 }`.
- `MultisensoryManager` permissions and threading, the `Context` service-name constant, and which tokens play sound on a Pixel.
- `VibrationEffect.Event` members.
- Whether 37.2 adds XML tags for timelines, and whether `VibrationEffectInflater` uses exactly the section 2.6 schema.
- The basic-envelope XML nesting in section 2.6. Element and attribute names come from AOSP, but no device accepted it here.
- Notification channels storing and playing **envelope** effects on API 36+. Compositions were verified on API 35.
- How Do Not Disturb suppresses app vibrations (app-op path).
- The AudioAttributes to vibration-usage mapping for `USAGE_MEDIA` on API 26..32.
- That a foreground service makes Baton count as "foreground" for the vibration background check. This was read from AOSP source, not run on a device.

## 11. Open questions (for the user and the lead)

1. **compileSdk 37.2.** Install `platforms;android-37.2` and move compileSdk to `release(37) { minorApiLevel = 2 }`? This needs the user's approval for the download and an AGP compatibility check. It would replace the reflection bridge with the direct calls in section 8.
2. **Which Pixel model?** Running Appendix A plus `dumpsys vibrator_manager` once on the user's phone would confirm the envelope and timeline tiers and allow the recipes to be tuned on real hardware.
3. **`HapticSignature.Message`.** Add it to the contract? The engine already has `Effect.Message` and `playMessage()`. Adding the enum entry plus one `when` branch in `toEffect()` exposes it to every caller.
4. **Reflection for 37.2.** Is the bridge acceptable until the compileSdk bump? The alternative is to drop the Timeline tier until then; Envelope and Primitives cover nearly the same feel.
5. **Channel ids.** Use versioned ids (`approvals.v1`, `completions.v1`, `errors.v1`, `status.v1`) instead of DESIGN.md's unversioned ids? A recipe change is otherwise impossible to ship.
6. **System tokens.** Should `MultisensoryManager` tokens ever be on by default? They may play sound and replace Baton's haptic identity. Currently they are a Lab-only opt-in.
7. **Spark usage.** TOUCH (a session started from the phone) or NOTIFICATION (a session started on a computer)? The current choice is TOUCH.
8. **Texture usage.** MEDIA (current; scaled by the media-vibration intensity) or TOUCH (scaled by touch-feedback intensity and muted when touch feedback is off)?
9. **Background approvals.** Should Approve/Deny from a notification action vibrate? That needs the `ConnectionService` FGS running, otherwise the platform drops the TOUCH vibration. The alternative is to rely on the notification UI alone.

## Appendix A. Debug probe for the user's Pixel

Put this in `android/app/src/debug/java/com/homycdev/baton/haptics/ProbeActivity.kt`, with a debug-only manifest entry, so it never ships:

```xml
<!-- android/app/src/debug/AndroidManifest.xml -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application>
        <activity android:name="com.homycdev.baton.haptics.ProbeActivity" android:exported="true" />
    </application>
</manifest>
```

Run it with `adb shell am start -n <applicationId>/com.homycdev.baton.haptics.ProbeActivity`. Then collect `adb logcat -s HapticsProbe BatonHaptics` and `adb shell dumpsys vibrator_manager`. Sharing those two outputs, with no app data, answers most of section 10.

**`android/app/src/debug/java/com/homycdev/baton/haptics/ProbeActivity.kt`** (77 lines, compiled as-is)

```kotlin
package com.homycdev.baton.haptics

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Debug-only runtime probe (put it in src/debug): logs capabilities, the plan every signature gets
 * on every tier, and how channels store their vibration; then plays the whole matrix 700 ms apart
 * and finishes with the real path (arbitration + texture). Read results with
 * `adb logcat -s HapticsProbe` and `adb shell dumpsys vibrator_manager`.
 */
class ProbeActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val engine = HapticsEngineImpl(this)
        Log.i(TAG, "capabilities=${engine.capabilities}")
        Log.i(TAG, "device=${engine.device}")
        val tiers = listOf<Tier?>(null) + Tier.entries.filter { it != Tier.None }
        for (tier in tiers) {
            for (effect in Effect.entries) {
                Log.i(TAG, "plan tier=${tier ?: "Auto"} effect=$effect -> ${engine.planTier(effect, tier)} trace=${engine.trace(effect, tier).lastOrNull()?.tMs}ms")
            }
        }
        // Channels (API 35 path: setVibrationEffect).
        val nm = getSystemService(NotificationManager::class.java)
        listOf(HapticSignature.Knock, HapticSignature.Chime, HapticSignature.Alarm, HapticSignature.Approve).forEach { sig ->
            val id = "probe.${sig.name.lowercase()}.v1"
            nm.deleteNotificationChannel(id)
            val ch = NotificationChannel(id, "Probe ${sig.label}", NotificationManager.IMPORTANCE_HIGH)
            NotificationVibrations.apply(ch, sig)
            nm.createNotificationChannel(ch)
            val back = nm.getNotificationChannel(id)
            Log.i(TAG, "channel $id shouldVibrate=${back.shouldVibrate()} effect=${if (android.os.Build.VERSION.SDK_INT >= 35) back.vibrationEffect else "n/a"} pattern=${back.vibrationPattern?.toList()}")
            nm.deleteNotificationChannel(id) // leave nothing behind on the phone
        }
        // Play every effect on each tier, 700 ms apart.
        var delay = 500L
        for (tier in tiers) {
            for (effect in Effect.entries) {
                handler.postDelayed({
                    engine.forcedTier = tier
                    engine.playForLab(effect)
                    Log.i(TAG, "played tier=${tier ?: "Auto"} effect=$effect")
                }, delay)
                delay += 700L
            }
        }
        // Real (non-lab) path with arbitration and the texture governor.
        handler.postDelayed({
            engine.forcedTier = null
            engine.play(HapticSignature.Chime)
            engine.play(HapticSignature.Tick) // dropped: lower priority while Chime plays
            engine.play(HapticSignature.Chime) // dropped: debounce
            var n = 0
            val pump = object : Runnable {
                override fun run() {
                    engine.textureDelta(5)
                    if (++n < 200) handler.postDelayed(this, 10) else Log.i(TAG, "texture done")
                }
            }
            handler.postDelayed(pump, 600)
            Log.i(TAG, "arbitration test posted")
        }, delay + 500)
        Log.i(TAG, "total schedule ${delay + 3_000} ms")
    }

    private companion object {
        const val TAG = "HapticsProbe"
    }
}
```
