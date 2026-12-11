# Baton research: Android build stack, Material 3 Expressive, Live Updates

Date: 2026-12-11. Scope: Gradle/AGP/Kotlin toolchain, library versions, Material 3 Expressive APIs,
Android 16/17 Live Updates, foreground service + networking + TLS pinning, fonts. Haptics APIs are
listed briefly (section 11) because they ship in the same SDK platforms.

Evidence levels used in this document:

* **VERIFIED**: compiled, R8-shrunk and linted in a probe project, or read directly from the
  artifacts (maven-metadata.xml, AAR `aar-metadata.properties`, class files via `javap`, `-sources.jar`,
  SDK `data/api-versions.xml`), or quoted from developer.android.com on 2026-12-11.
* **UNVERIFIED**: not checked on a device or not provable from artifacts. No device with Google Play
  services was available (the only local AVD image is AOSP `android-35/default`, without GMS), so all
  runtime behavior (notification promotion, chip, FGS, scanner, downloadable fonts) is UNVERIFIED.

Probe projects (scratch, can disappear on reboot; everything needed is copied into this doc):

* Config A: `/private/tmp/claude-501/s/053240523383/scratchpad/android-probe/`
* Config B: `/private/tmp/claude-501/s/053240523383/scratchpad/android-probe/probe-b/`

---

## 0. Decisions (read this first)

1. **Two verified configurations.** Both pass `./gradlew :app:assembleDebug :app:assembleRelease :app:lintDebug`
   with 0 lint errors (release = R8 full shrink + resource shrinking, no custom keep rules).

   | | Config A (installed SDK) | Config B (latest stable) |
   |---|---|---|
   | compileSdk | **36.1** (`release(36) { minorApiLevel = 1 }`) | **37.2** (`release(37) { minorApiLevel = 2 }`) |
   | SDK platform needed | `platforms;android-36.1` (installed on this machine) | `platforms;android-37.2` (NOT installed here; verified with a scratch SDK) |
   | AGP / Gradle | 9.1.1 / 9.3.1 | 9.5.3 / 9.8.2 |
   | Kotlin (compose + serialization plugins, KGP aligned) | 2.4.21 | 2.5.0 |
   | Compose BOM -> Compose / material3 / adaptive | 2026.06.01 -> 1.11.4 / (BOM 1.4.0, overridden to **1.5.0-alpha18**) / 1.2.0 | 2026.12.00 -> 1.13.1 / **1.5.0** / 1.3.0 |
   | core / lifecycle / okhttp | 1.18.0 / 2.10.0 / 5.4.0 | 1.19.1 / 2.11.1 / 5.5.1 |
   | minSdk / targetSdk | 26 / 36 | 26 / 36 |

2. **Recommendation:** build Baton on **Config A** now (zero changes to the machine; the existing
   `baton/android` skeleton already uses exactly these versions). Keep code inside the
   "source-compatible subset" (section 7.4) so that switching to Config B is only a version-catalog,
   `compileSdk` and wrapper change. The same `MainActivity.kt` (Appendix A) compiled unchanged on both.
   Move to Config B once the user approves installing `platforms;android-37.2` (68,094,624 bytes). B adds:
   material3 1.5.0 stable, `NotificationCompat.MetricStyle` and semantic colors for Android 17 Live
   Updates, variable-axis downloadable fonts (`ui-text-google-fonts` 1.13), current bug fixes.
3. **No `org.jetbrains.kotlin.android` plugin** (AGP 9 built-in Kotlin). Declare
   `org.jetbrains.kotlin.plugin.compose` and `org.jetbrains.kotlin.plugin.serialization` with
   `apply false` in the root build. This aligns the Kotlin Gradle Plugin that AGP depends on
   (VERIFIED `buildEnvironment`: `kotlin-gradle-plugin:2.2.10 -> 2.4.21` in A, `-> 2.5.0` in B).
4. **Theme:** `MaterialExpressiveTheme(colorScheme, motionScheme = MotionScheme.expressive(), typography)`
   with dynamic color on API 31+. VERIFIED in sources (alpha18 and 1.5.0): it differs from
   `MaterialTheme` only by its defaults for null arguments (`expressiveLightColorScheme()`,
   `MotionScheme.expressive()`, `Shapes()`, `Typography()`) and by inheriting the outer theme's values
   when nested; its internal `LocalUsingExpressiveTheme` flag is used for nothing else. The part that
   changes component behavior is `MotionScheme.expressive()` (components read motion specs from
   `MaterialTheme.motionScheme`), so pass it explicitly even when using `MaterialTheme`.
5. **Opt-in:** add `androidx.compose.material3.ExperimentalMaterial3ExpressiveApi` (and
   `ExperimentalMaterial3Api`) module-wide in `kotlin { compilerOptions { optIn.add(...) } }`. The set of
   APIs that need it differs between 1.5.0-alpha18 and 1.5.0 (section 7.1); module-wide opt-in covers both.
6. **Live Updates:** `NotificationCompat.ProgressStyle` + `setRequestPromotedOngoing(true)` +
   `setShortCriticalText(<7 chars)` + `setOngoing(true)` + content title, channel importance not MIN,
   `<uses-permission android:name="android.permission.POST_PROMOTED_NOTIFICATIONS"/>`.
   Available from `androidx.core:core:1.17.0`. Approval prompts are "alerts" and must NOT be Live Updates.
7. **Foreground service type: `connectedDevice`** (+ `FOREGROUND_SERVICE_CONNECTED_DEVICE` and the
   prerequisite `CHANGE_NETWORK_STATE`). No runtime cap (unlike `dataSync`, 6 h per 24 h).
   Fallback: `specialUse` with a Play Console justification.
8. **TLS:** `wss://` to a self-signed ECDSA bridge certificate, pinned by SHA-256 of the DER leaf
   (matches PROTOCOL.md section 1) through a custom `X509TrustManager` that throws on mismatch and a
   `HostnameVerifier` that re-checks the pin (code in 9.9). Cleartext stays disabled.
9. **Fonts:** "Google Sans Flex" and "Google Sans Code" exist on fonts.google.com (OFL) but are not in
   the Android Studio downloadable-font directory (v28), so availability through the Play services font
   provider is UNVERIFIED. Use a fallback chain (section 10). "JetBrains Mono" and "Roboto Flex" are in
   that directory.

---

## 1. Environment facts (this machine, VERIFIED)

* macOS 26 arm64. Default JDK: Zulu 17.0.20 (sdkman); JBR 21 also available. All probe builds used JDK 17.
* Global Gradle 9.4.1. Wrapper distributions cached: gradle-9.3.1 (and gradle-9.8.2 after probe B).
* Android SDK `~/Library/Android/sdk`: platforms `android-36`, `android-36.1`; build-tools 35.0.0,
  36.0.0, 36.1.0, 37.0.0; licenses dir contains only `android-sdk-license`.
* AVD system image `android-35/default` is AOSP (no Google Play services). Testing GMS features
  (code scanner, downloadable fonts) needs a Play image or the physical Pixel.
* Remote SDK repository (`repository2-3.xml`) publishes `platforms;android-37.0` (r02, 67,281,901 B),
  `android-37.1` (r01, 67,500,655 B), `android-37.2` (r02, 68,094,624 B, sha1
  `d52b3062af96f7c4dfdca5a479cd1db33ae83762`, extension level 24), `android-37.2-ext25`, `android-38.0-beta1`.
* Reference template `~/AndroidStudioProjects/daily` (read only): AGP 9 pattern, `compileSdk { version = release(36) { minorApiLevel = 1 } }`, no kotlin-android plugin, Gradle 9.3.1.

---

## 2. Version matrix (maven-metadata as of 2026-12-11, VERIFIED)

`minCompileSdk`/`minor`/`minAGP` are from each AAR's `META-INF/com/android/build/gradle/aar-metadata.properties`.
`mv` is the Kotlin metadata version in the class files (a Kotlin compiler reads metadata up to one minor
version newer than itself).

| Artifact | Latest stable | Latest pre-release | Config A | Config B | Notes (minCompileSdk.minor / minAGP / mv) |
|---|---|---|---|---|---|
| AGP `com.android.application` | 9.5.3 | 9.6.0-alpha09 | 9.1.1 | 9.5.3 | AGP 9.1.1 max recommended compileSdk 37.0, AGP 9.5.3 max 37.2; both min build-tools 36.0.0 |
| Gradle | 9.9.4 | 9.10.0-milestone-1 | 9.3.1 | 9.8.2 | AGP minimum Gradle: see 3.1 |
| Kotlin (`plugin.compose`, `plugin.serialization`) | 2.5.0 | | 2.4.21 | 2.5.0 | newest 2.4.x is 2.4.21 |
| `androidx.compose:compose-bom` | 2026.12.00 | | 2026.06.01 | 2026.12.00 | BOM map below |
| compose ui / foundation / runtime | 1.13.1 | | 1.11.4 | 1.13.1 | 1.11.4: 35 / 8.6.0. 1.12.0-alpha02..1.12.1: 37 / 9.1.0. 1.13.x: **37.1** / 9.1.0. ui 1.13.1 mv 2.2.0 |
| `androidx.compose.material3:material3` | 1.5.0 | 1.6.0-alpha02 | **1.5.0-alpha18** | 1.5.0 | alpha18: 35 / 8.6.0 / mv 2.1.0. 1.5.0: 37 / 9.1.0 / mv 2.2.0. 1.6.0-alpha02: **37.2 / 9.4.0**. alpha19+ depend on Compose 1.12.0-alpha02+ (needs 37) |
| `androidx.compose.material3.adaptive:adaptive` | 1.3.0 | 1.4.0-alpha03 | 1.2.0 | 1.3.0 | 1.2.0 and 1.3.0-alpha08: 35. 1.3.0-beta01+: 37 / 9.1.0 |
| `material3-window-size-class` | 1.5.0 | | (BOM: 1.4.0) | (BOM: 1.5.0) | not used by the probe; adaptive covers it |
| `androidx.navigation3:navigation3-runtime/-ui` | 1.2.2 | 1.3.0-alpha06 | 1.2.2 | 1.2.2 | 36 / 8.9.1; depends on Compose 1.10, activity-compose 1.12.0, lifecycle 2.10.0 |
| `androidx.navigation:navigation-compose` | 2.10.2 | | not used | not used | Navigation 3 chosen instead (aar-metadata not checked) |
| `androidx.lifecycle:*` | 2.11.1 | 2.12.0-alpha07 | 2.10.0 | 2.11.1 | runtime-compose/viewmodel-compose 2.11.0+: 37 / 9.1.0 (2.11.0-beta01 still 35). service/process 2.11.1: 34 |
| `androidx.lifecycle:lifecycle-viewmodel-navigation3` | 2.11.1 | | 2.10.0 | 2.11.1 | |
| `androidx.activity:activity-compose` | 1.13.0 | 1.14.0-alpha03 | 1.13.0 | 1.13.0 | 36 / 8.9.1; depends on core-ktx 1.18.0, lifecycle 2.9.4 |
| `androidx.core:core-ktx` | 1.19.1 | 1.20.0-rc01 | 1.18.0 | 1.19.1 | 1.17.0/1.18.0: 36 / 8.9.1. 1.19.0, 1.19.1, 1.20.0-rc01: 37 / 9.1.0. mv 2.1.0. Live Update compat since **1.17.0** |
| `androidx.core:core-splashscreen` | 1.2.0 | | 1.2.0 | 1.2.0 | 35 / 8.6.0 |
| `androidx.datastore:datastore-preferences` | 1.3.0 | | 1.3.0 | 1.3.0 | 34 / 8.1.1 |
| `androidx.glance:glance-appwidget` (+`glance-material3`) | 1.2.0 | 1.3.0-alpha02 | 1.2.0 | 1.2.0 | 35 / 8.6.0 |
| `androidx.compose.ui:ui-text-google-fonts` | 1.13.1 | | 1.11.4 (BOM) | 1.13.1 (BOM) | 1.13 adds provider-less + variable `Font()` overloads and bundles the GMS cert arrays (section 10) |
| `androidx.compose.material:material-icons-extended` | 1.7.8 | | 1.7.8 | 1.7.8 | 34; frozen since Feb 2025 (BOM still maps 1.7.8) |
| `org.jetbrains.kotlinx:kotlinx-serialization-json` | 1.13.0 | | 1.13.0 | 1.13.0 | built with Kotlin 2.4.10, **mv 2.4.0** => needs Kotlin compiler >= 2.3 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.11.0 | | 1.11.0 | 1.11.0 | mv 2.2 |
| `com.squareup.okhttp3:okhttp` | 5.5.1 | | **5.4.0** | 5.5.1 | KMP; Android resolves `okhttp-android`. 5.4.0: minCompileSdk 36. 5.5.0+: **37**. okio 3.17.0 (A) / 3.18.1 (B) |
| `com.google.android.gms:play-services-code-scanner` | 16.1.0 | | 16.1.0 | 16.1.0 | no aar-metadata; library minSdk 23; last release 2023 |
| `androidx.graphics:graphics-shapes` | (transitive) | | 1.0.1 | 1.0.1 | `RoundedPolygon` used by `MaterialShapes` |

Compose BOM mapping (VERIFIED from the BOM POMs):

| BOM | ui/foundation | material3 | adaptive | ui-text-google-fonts | window-size-class |
|---|---|---|---|---|---|
| 2026.06.01 | 1.11.4 | 1.4.0 | 1.2.0 | 1.11.4 | 1.4.0 |
| 2026.08.00 | 1.12.0 | 1.4.0 | 1.3.0 | 1.12.0 | 1.4.0 |
| 2026.09.00 | 1.12.1 | 1.4.0 | 1.3.0 | 1.12.1 | 1.4.0 |
| 2026.11.01 | 1.13.0 | 1.5.0 | 1.3.0 | 1.13.0 | 1.5.0 |
| 2026.12.00 | 1.13.1 | 1.5.0 | 1.3.0 | 1.13.1 | 1.5.0 |

=> **2026.06.01 is the newest BOM usable with compileSdk 36.x.** BOM 2026.06.01 maps material3 to 1.4.0
(no Expressive components), hence the explicit `material3 = "1.5.0-alpha18"` override in Config A.

Resolved runtime classpath (VERIFIED `:app:dependencies --configuration debugRuntimeClasspath`):

* A: material3 1.5.0-alpha18, compose ui/foundation/runtime/animation 1.11.4, adaptive 1.2.0, core 1.18.0,
  activity 1.13.0, lifecycle 2.10.0, navigation3 1.2.2, navigationevent 1.1.1, savedstate 1.4.0,
  window 1.5.0, graphics-shapes 1.0.1, okhttp(-android) 5.4.0, okio 3.17.0, kotlin-stdlib 2.4.21,
  coroutines 1.11.0, serialization 1.13.0, glance 1.2.0, datastore 1.3.0.
* B: material3 1.5.0, compose 1.13.1, adaptive 1.3.0, core 1.19.1, activity 1.13.0, lifecycle 2.11.1,
  navigation3 1.2.2, navigationevent 1.1.1, savedstate 1.5.0, window 1.5.0, graphics-shapes 1.0.1,
  okhttp-android 5.5.1, okio 3.18.1, kotlin-stdlib 2.5.0, coroutines 1.11.0, serialization 1.13.0.

---

## 3. Toolchain compatibility

### 3.1 AGP -> minimum Gradle (VERIFIED from `com.android.tools:common` `SdkConstants.GRADLE_LATEST_VERSION`; AGP 9.5 also from the release notes)

| AGP | Minimum Gradle |
|---|---|
| 9.1.x | 9.3.1 |
| 9.2.x | 9.4.1 |
| 9.3.x | 9.5.0 |
| 9.4.x, 9.5.x | 9.6.0 (AGP 9.5 notes: Gradle min/default 9.6.0, JDK 17, build-tools 36.0.0, max API 37) |

AGP 9.0-9.5 have a runtime dependency on KGP 2.2.10; AGP 9.6 defaults to KGP 2.4.20 (minimum 2.2.10).

### 3.2 Kotlin Gradle Plugin tested ranges (kotlinlang.org compatibility table)

| KGP | Gradle | AGP |
|---|---|---|
| 2.5.0 | 8.14 - 9.8.1 | 8.8.2 - 9.4.1 |
| 2.4.20 - 2.4.21 | 7.6.3 - 9.7.0 | 8.5.2 - 9.3.1 |
| 2.4.0 - 2.4.10 | 7.6.3 - 9.5.0 | 8.5.2 - 9.1.0 |

Config A (KGP 2.4.21 + AGP 9.1.1 + Gradle 9.3.1) is inside the tested range. Config B uses AGP 9.5.3,
which is newer than KGP 2.5.0's tested AGP maximum (9.4.1): it builds with no warnings (VERIFIED), but
it is outside the official table. Gradle 9.8.2 is a patch release of the tested 9.8 line.

### 3.3 AGP 9 built-in Kotlin rules (VERIFIED in the probes)

* Do not apply `org.jetbrains.kotlin.android`. `buildFeatures.compose = true` +
  `org.jetbrains.kotlin.plugin.compose` is enough.
* KGP version = the version of `plugin.compose`/`plugin.serialization` declared in the root
  `plugins {}` (Gradle aligns `kotlin-gradle-plugin:2.2.10` up to it). Alternative:
  `buildscript { dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:X") } }`.
* `kotlin { compilerOptions { ... } }` still works at module top level; `jvmTarget` defaults to
  `android.compileOptions.targetCompatibility` (17 here).
* kapt is `com.android.legacy-kapt` (not needed: no annotation processors in Baton).
* Opt-out exists (`android.builtInKotlin=false`, which also needs `android.newDsl=false` because
  `kotlin-android` is incompatible with the new DSL); do not use it: the AGP docs say it cannot be
  disabled in AGP 10.0.
* `compileSdk { version = release(N) { minorApiLevel = M } }` is the AGP 9 DSL for minor SDKs.
  `aapt2 dump badging` reports `compileSdkVersion='36'` for 36.1 and `'37'` for 37.2 (minor not shown).

---

## 4. Config A: exact files (VERIFIED build)

### 4.1 `settings.gradle.kts`

```kotlin
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "baton-probe"
include(":app")
```

### 4.2 Root `build.gradle.kts`

```kotlin
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
```

### 4.3 `gradle.properties`

```properties
org.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8
org.gradle.parallel=true
org.gradle.caching=true
org.gradle.configuration-cache=true
kotlin.code.style=official
```

Optional: `android.builder.sdkDownload=false` (VERIFIED to be a recognized AGP 9.5.3 option) stops AGP
from auto-installing missing SDK platforms into `sdk.dir` (see gotcha 6.2).

### 4.4 `gradle/wrapper/gradle-wrapper.properties`

```properties
distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionSha256Sum=b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06
distributionUrl=https\://services.gradle.org/distributions/gradle-9.3.1-bin.zip
networkTimeout=10000
validateDistributionUrl=true
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
```

### 4.5 `gradle/libs.versions.toml` (Config A)

```toml
[versions]
# --- Toolchain (verified 2026-12-11 on compileSdk 36.1 / Gradle 9.3.1 / JDK 17) ---
agp = "9.1.1"
kotlin = "2.4.21"

# --- Compose ---
# BOM 2026.06.01 = Compose 1.11.4 (newest BOM whose artifacts accept compileSdk 36.x;
# 2026.08.00+ pulls Compose 1.12+, which requires compileSdk 37).
composeBom = "2026.06.01"
# Newest material3 with Expressive APIs that accepts compileSdk 36.x
# (1.5.0-alpha19+ depends on Compose 1.12.0-alpha02+, which requires compileSdk 37).
material3 = "1.5.0-alpha18"

# --- AndroidX ---
activityCompose = "1.13.0"
coreKtx = "1.18.0"            # 1.19.0+ requires compileSdk 37
coreSplashscreen = "1.2.0"
lifecycle = "2.10.0"          # 2.11.0+ compose artifacts require compileSdk 37
navigation3 = "1.2.2"
datastore = "1.3.0"
glance = "1.2.0"

# --- KotlinX / networking / GMS ---
kotlinxSerialization = "1.13.0"   # built with Kotlin 2.4.10 (metadata 2.4.0)
kotlinxCoroutines = "1.11.0"
okhttp = "5.4.0"                  # 5.5.0+ requires compileSdk 37
codeScanner = "16.1.0"
junit = "4.13.2"

[libraries]
androidx-core-ktx = { group = "androidx.core", name = "core-ktx", version.ref = "coreKtx" }
androidx-core-splashscreen = { group = "androidx.core", name = "core-splashscreen", version.ref = "coreSplashscreen" }
androidx-activity-compose = { group = "androidx.activity", name = "activity-compose", version.ref = "activityCompose" }

androidx-lifecycle-runtime-compose = { group = "androidx.lifecycle", name = "lifecycle-runtime-compose", version.ref = "lifecycle" }
androidx-lifecycle-viewmodel-compose = { group = "androidx.lifecycle", name = "lifecycle-viewmodel-compose", version.ref = "lifecycle" }
androidx-lifecycle-viewmodel-navigation3 = { group = "androidx.lifecycle", name = "lifecycle-viewmodel-navigation3", version.ref = "lifecycle" }
androidx-lifecycle-service = { group = "androidx.lifecycle", name = "lifecycle-service", version.ref = "lifecycle" }
androidx-lifecycle-process = { group = "androidx.lifecycle", name = "lifecycle-process", version.ref = "lifecycle" }

androidx-navigation3-runtime = { group = "androidx.navigation3", name = "navigation3-runtime", version.ref = "navigation3" }
androidx-navigation3-ui = { group = "androidx.navigation3", name = "navigation3-ui", version.ref = "navigation3" }

androidx-datastore-preferences = { group = "androidx.datastore", name = "datastore-preferences", version.ref = "datastore" }

androidx-compose-bom = { group = "androidx.compose", name = "compose-bom", version.ref = "composeBom" }
androidx-compose-ui = { group = "androidx.compose.ui", name = "ui" }
androidx-compose-ui-graphics = { group = "androidx.compose.ui", name = "ui-graphics" }
androidx-compose-ui-tooling = { group = "androidx.compose.ui", name = "ui-tooling" }
androidx-compose-ui-tooling-preview = { group = "androidx.compose.ui", name = "ui-tooling-preview" }
androidx-compose-ui-text-google-fonts = { group = "androidx.compose.ui", name = "ui-text-google-fonts" }
androidx-compose-material3 = { group = "androidx.compose.material3", name = "material3", version.ref = "material3" }
androidx-compose-material3-adaptive = { group = "androidx.compose.material3.adaptive", name = "adaptive" }
androidx-compose-material-icons-core = { group = "androidx.compose.material", name = "material-icons-core" }

androidx-glance-appwidget = { group = "androidx.glance", name = "glance-appwidget", version.ref = "glance" }
androidx-glance-material3 = { group = "androidx.glance", name = "glance-material3", version.ref = "glance" }

kotlinx-serialization-json = { group = "org.jetbrains.kotlinx", name = "kotlinx-serialization-json", version.ref = "kotlinxSerialization" }
kotlinx-coroutines-android = { group = "org.jetbrains.kotlinx", name = "kotlinx-coroutines-android", version.ref = "kotlinxCoroutines" }
okhttp = { group = "com.squareup.okhttp3", name = "okhttp", version.ref = "okhttp" }
play-services-code-scanner = { group = "com.google.android.gms", name = "play-services-code-scanner", version.ref = "codeScanner" }
junit = { group = "junit", name = "junit", version.ref = "junit" }

[plugins]
android-application = { id = "com.android.application", version.ref = "agp" }
kotlin-compose = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
kotlin-serialization = { id = "org.jetbrains.kotlin.plugin.serialization", version.ref = "kotlin" }
```

(The `baton/android` skeleton additionally declares BOM-managed `foundation`, `animation`,
`material-icons-extended` 1.7.8 and `junit` 4.13.2; all fine. It lacks the navigation3 and glance
entries above.)

### 4.6 `app/build.gradle.kts`

```kotlin
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.baton.probe"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.baton.probe"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Probe only: sign release with the debug key so assembleRelease produces an installable APK.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
}

// Built-in Kotlin: the `kotlin {}` extension is still available (jvmTarget defaults to
// android.compileOptions.targetCompatibility).
kotlin {
    compilerOptions {
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        // Baton: also add "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi" here
        // (the probe opts in per file to make the exact set visible).
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)

    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.process)

    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    implementation(libs.androidx.datastore.preferences)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.ui.text.google.fonts)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material.icons.core)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.play.services.code.scanner)

    testImplementation(libs.junit)
}
```

`app/proguard-rules.pro`: empty (comment only). kotlinx.serialization and OkHttp ship consumer R8 rules;
`assembleRelease` succeeded without extra keep rules (VERIFIED; release APK 1,822,679 B in A,
1,849,751 B in B; debug APK about 17.9 MB).

### 4.7 `app/src/main/AndroidManifest.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- Networking to the user's own computers (LAN / Tailscale). -->
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />

    <!-- Notifications (runtime permission on API 33+) and Live Updates (normal|appops, API 36.1 constant). -->
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.POST_PROMOTED_NOTIFICATIONS" />

    <!-- Foreground service keeping bridge WebSockets alive. connectedDevice needs one prerequisite;
         CHANGE_NETWORK_STATE is a normal (install-time) permission that satisfies it. -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
    <uses-permission android:name="android.permission.CHANGE_NETWORK_STATE" />

    <!-- Haptics. -->
    <uses-permission android:name="android.permission.VIBRATE" />

    <application
        android:name=".BatonProbeApp"
        android:allowBackup="false"
        android:dataExtractionRules="@xml/data_extraction_rules"
        android:icon="@drawable/ic_baton"
        android:label="@string/app_name"
        android:networkSecurityConfig="@xml/network_security_config"
        android:supportsRtl="true"
        android:theme="@style/Theme.BatonProbe"
        tools:targetApi="36">

        <!-- Google Code Scanner: ask Play services to download the scanner module at install time. -->
        <meta-data
            android:name="com.google.mlkit.vision.DEPENDENCIES"
            android:value="barcode_ui" />

        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:theme="@style/Theme.BatonProbe.Starting">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <service
            android:name=".BridgeConnectionService"
            android:exported="false"
            android:foregroundServiceType="connectedDevice" />

        <receiver
            android:name=".SessionsWidgetReceiver"
            android:exported="true">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
            <meta-data
                android:name="android.appwidget.provider"
                android:resource="@xml/sessions_widget_info" />
        </receiver>
    </application>
</manifest>
```

Merged manifest (VERIFIED `aapt2 dump badging` of the release APK) additionally contains
`WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED` (from Glance/WorkManager) and
`<package>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (androidx.core). The service element is emitted as
`foregroundServiceType=0x10` (connectedDevice).

### 4.8 Resources

`res/xml/network_security_config.xml`:

```xml
<?xml version="1.0" encoding="utf-8"?>
<!--
  Baton talks to bridges on the user's own machines (LAN 192.168/10/172.16, Tailscale 100.64/10 or *.ts.net).
  Policy: TLS everywhere (wss://) with the bridge's self-signed certificate pinned by SHA-256 fingerprint in code
  (custom X509TrustManager per bridge). Cleartext stays disabled globally. network-security-config cannot express
  IP ranges/CIDRs; <domain> matches hostnames and literal IPs only, so per-host cleartext exceptions are not useful
  for DHCP-assigned LAN IPs.
-->
<network-security-config>
    <base-config cleartextTrafficPermitted="false">
        <trust-anchors>
            <certificates src="system" />
        </trust-anchors>
    </base-config>
    <domain-config cleartextTrafficPermitted="true">
        <!-- Emulator -> host machine loopback alias, for local bridge development only (bridge --insecure). -->
        <domain includeSubdomains="false">10.0.2.2</domain>
    </domain-config>
</network-security-config>
```

`res/xml/data_extraction_rules.xml` (pairing tokens and pins must never leave the device):

```xml
<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="root" />
        <exclude domain="file" />
        <exclude domain="database" />
        <exclude domain="sharedpref" />
        <exclude domain="external" />
    </cloud-backup>
    <device-transfer>
        <exclude domain="root" />
        <exclude domain="file" />
        <exclude domain="database" />
        <exclude domain="sharedpref" />
        <exclude domain="external" />
    </device-transfer>
</data-extraction-rules>
```

`res/values/themes.xml` (Compose draws everything; core-splashscreen 1.2.0 starting theme):

```xml
<resources>
    <style name="Theme.BatonProbe" parent="android:Theme.Material.Light.NoActionBar" />

    <style name="Theme.BatonProbe.Starting" parent="Theme.SplashScreen">
        <item name="windowSplashScreenBackground">#FF1B1B1F</item>
        <item name="windowSplashScreenAnimatedIcon">@drawable/ic_baton</item>
        <item name="postSplashScreenTheme">@style/Theme.BatonProbe</item>
    </style>
</resources>
```

`res/xml/sessions_widget_info.xml` (Glance):

```xml
<?xml version="1.0" encoding="utf-8"?>
<appwidget-provider xmlns:android="http://schemas.android.com/apk/res/android"
    android:description="@string/widget_description"
    android:initialLayout="@layout/glance_default_loading_layout"
    android:minWidth="180dp"
    android:minHeight="110dp"
    android:resizeMode="horizontal|vertical"
    android:targetCellWidth="3"
    android:targetCellHeight="2"
    android:updatePeriodMillis="0"
    android:widgetCategory="home_screen" />
```

`res/values/font_certs.xml`: Config A only, full text in Appendix C. Delete it in Config B (gotcha 6.6).

---

## 5. Config B: delta from Config A (VERIFIED build with a scratch SDK)

1. `gradle/libs.versions.toml` `[versions]` block (libraries/plugins sections unchanged):

```toml
[versions]
# --- Probe B: latest stable (2026-12-11) on compileSdk 37.2 / Gradle 9.8.2 / JDK 17 ---
agp = "9.5.3"
kotlin = "2.5.0"

# --- Compose ---
composeBom = "2026.12.00"     # Compose 1.13.1, material3 1.5.0, adaptive 1.3.0
material3 = "1.5.0"

# --- AndroidX ---
activityCompose = "1.13.0"
coreKtx = "1.19.1"            # requires compileSdk 37
coreSplashscreen = "1.2.0"
lifecycle = "2.11.1"          # compose artifacts require compileSdk 37
navigation3 = "1.2.2"
datastore = "1.3.0"
glance = "1.2.0"

# --- KotlinX / networking / GMS ---
kotlinxSerialization = "1.13.0"
kotlinxCoroutines = "1.11.0"
okhttp = "5.5.1"                  # okhttp-android 5.5.x requires compileSdk 37
codeScanner = "16.1.0"
junit = "4.13.2"
```

2. `app/build.gradle.kts`: `compileSdk { version = release(37) { minorApiLevel = 2 } }`.
3. Wrapper: `distributionUrl=https\://services.gradle.org/distributions/gradle-9.8.2-bin.zip`,
   `distributionSha256Sum=21bd5da2de49b642904077f38c0efdc7778e92b3ed0889392dca61b97e389607`.
4. SDK: `sdkmanager "platforms;android-37.2"` (or let AGP auto-install it, gotcha 6.2). Requires the
   user's approval because it writes into the shared SDK.
5. Delete `res/values/font_certs.xml` and use the provider-less `Font()` overload (section 10.3).
6. Source changes needed for the probe: none (same MainActivity, LiveUpdates, service, client).

---

## 6. Gotchas (all hit or checked during the probes)

6.1 **compileSdk gates library versions.** Almost every library released after about May 2026 declares
`minCompileSdk=37` (Compose 1.13 even `minCompileMinorSdk=1`). With compileSdk 36.1 the newest usable set
is exactly Config A. `checkDebugAarMetadata` fails the build otherwise.

6.2 **AGP auto-installs missing SDK platforms.** With compileSdk 37.2 and an accepted
`android-sdk-license`, AGP 9.5.3 downloaded and installed `platforms;android-37.2` into `sdk.dir` by itself
("Checking the license for package Android SDK Platform 37.2 ... Installing"). On the user's machine that
would write about 68 MB into `~/Library/Android/sdk`. Set `android.builder.sdkDownload=false` to forbid it.
A platform zip unpacked by hand (no `package.xml`) is not recognized: AGP installed a second copy into
`platforms/android-37.2-2` and logged "Observed package id ... in inconsistent location". Always install
via sdkmanager/AGP.

6.3 **SDK XML v4 warning on AGP 9.1.1:** "This version only understands SDK XML versions up to 3 but an SDK
XML file of version 4 was encountered". Harmless (newer Studio wrote the SDK metadata). AGP 9.5.3 does
not print it.

6.4 **Lint `NewApi` is an error and fails `lintDebug`:** e.g. unguarded
`VibrationEffect.createPredefined` (API 29) with minSdk 26 ("Lint found 1 error ... aborting build").
`lintVitalRelease` inside `assembleRelease` did NOT catch it in the same run (VERIFIED `build-a-2` log), so
run `lintDebug` in CI. Guard every API > 26 call.

6.5 **Lint false positives to suppress deliberately:** `Typos` on the base64 in `font_certs.xml`
(`<resources xmlns:tools=... tools:ignore="Typos">`), `CustomX509TrustManager` on the pinning trust
manager (`@SuppressLint("CustomX509TrustManager")` with a justification comment). Remaining benign
warnings (VERIFIED final lint XML reports): `UnusedAttribute` x2 (`targetCellWidth/Height`, API 31+),
`DataExtractionRules` (also set `android:fullBackupContent` for API < 31 if desired), `OldTargetApi` on B
(target 36 < 37), plus "newer version available" notices (`AndroidGradlePluginVersion`, `GradleDependency`,
`NewerVersionAvailable`) on A, each pointing at the Config B versions.

6.6 **`ui-text-google-fonts` 1.13 bundles the GMS font certificate arrays** as private resources
(`com_google_android_gms_fonts_certs`, `_dev`, `_prod`; byte-identical to the samples' `font_certs.xml`).
Keeping an app copy under the same names produces 5 lint `PrivateResource` warnings ("Overriding
@array/... which is marked as private"). In Config B delete the app copy and use the provider-less
`Font(googleFont, weight, style, variationSettings)`. `ui-text-google-fonts` 1.11.4 (Config A) does not
bundle them, so A needs Appendix C.

6.7 **Kotlin 2.5.0 return-value checker** warns "Unused return value of 'runCatching'" for a bare
`runCatching { ... }` statement. Use `try/catch` or consume the `Result`.

6.8 **material3 API drift alpha18 -> 1.5.0** (only matters if you call these; the probe avoids them):
`TonalToggleButton` renamed `FilledTonalToggleButton`; `ToggleButtonDefaults.toggleButtonColors()` ->
`ToggleButtonDefaults.colors()` (likewise `elevatedToggleButtonColors()` -> `ElevatedToggleButtonDefaults.colors()`);
`ToggleButton` gained `buttonSize: ToggleButtonSize` and `icon` parameters and its `elevation` type is
`ToggleButtonElevation?` instead of `ButtonElevation?`; the deprecated `ButtonGroup(modifier, expandedRatio,
horizontalArrangement, content: @Composable ButtonGroupScope.() -> Unit)` overload is gone; the
`TopAppBarDefaults.enterAlwaysScrollBehavior(lazyListState|scrollState, ...)` overloads were replaced by
one taking `scrollableState: ScrollableState`; `ButtonGroupScope.animateWidth(interactionSource, compressionLimit: Dp)` added.

6.9 **Opt-in set changes between versions** (section 7.1). `ExperimentalMaterial3ExpressiveApi` is a
`@RequiresOptIn` with the default level ERROR, so code written against alpha18 without opt-ins fails to
compile on 1.5.0 where LoadingIndicator/MaterialShapes became experimental (and alpha18-era opt-ins on
ButtonGroup etc. become unnecessary on 1.5.0). Use the module-wide opt-in.

6.10 **MaterialExpressiveTheme in alpha18** is annotated `@Material3ExpressiveApi`, a
`@RestrictTo(LIBRARY_GROUP_PREFIX)` BINARY-retention annotation that is not `@RequiresOptIn`. Lint
reported no `RestrictedApi` issue for using it (VERIFIED `lintDebug` on A). Same for
`expressiveLightColorScheme`, `LinearWavyProgressIndicator`, `CircularWavyProgressIndicator`.

6.11 **No Google Play services on the local emulator image**: code scanner and downloadable fonts will
fail there; test on the Pixel or a `google_apis_playstore` image.

6.12 **`NotificationCompat.MetricStyle` is API 37 only** even though it lives in androidx.core: its
constructor and the `Metric.TimeDifference` factories are `@RequiresApi(37)`, so lint fails with `NewApi`
unless the code path is guarded (section 8.5). `ProgressStyle` has no such restriction.

6.13 **Background FGS start** is blocked since API 31 (`ForegroundServiceStartNotAllowedException`); start
`BridgeConnectionService` from a visible Activity / user action (section 9.4).

---

## 7. Material 3 Expressive (material3 1.5.0-alpha18 = Config A, 1.5.0 = Config B)

All signatures below were extracted from the `-sources.jar` of both versions (unchanged parts shown
once; 1.5.0 text shown) and every component listed in 7.3 compiled on both.

### 7.1 Opt-in table (VERIFIED in sources and class files)

`@ExperimentalMaterial3ExpressiveApi` = needs `@OptIn(ExperimentalMaterial3ExpressiveApi::class)`.

| API | 1.5.0-alpha18 (A) | 1.5.0 (B) |
|---|---|---|
| `LoadingIndicator`, `ContainedLoadingIndicator`, `LoadingIndicatorDefaults` | no opt-in | **Expressive** |
| `MaterialShapes`, `RoundedPolygon.toShape()` | no opt-in | **Expressive** |
| `PullToRefreshDefaults.LoadingIndicator(...)` | no opt-in | Expressive |
| `ButtonGroup`, `ButtonGroupDefaults`, `ButtonGroupScope` | Expressive | no opt-in |
| `ToggleButton`, `ElevatedToggleButton`, `TonalToggleButton`(A) / `FilledTonalToggleButton`(B), `OutlinedToggleButton`, `ToggleButtonDefaults`, `ToggleButtonShapes`, `ButtonShapes` | Expressive | no opt-in |
| `SplitButtonLayout`, `SplitButtonDefaults.*Button` | Expressive | no opt-in |
| `HorizontalFloatingToolbar`, `VerticalFloatingToolbar`, `FloatingToolbarDefaults`, `rememberFloatingToolbarState`, `FloatingToolbarState`, `FloatingToolbarScrollBehavior` | Expressive | no opt-in |
| `FloatingActionButtonMenu`, `FloatingActionButtonMenuItem`, `FloatingActionButtonMenuScope`, `ToggleFloatingActionButton`, `ToggleFloatingActionButtonDefaults` | Expressive | no opt-in |
| `MediumFlexibleTopAppBar`, `LargeFlexibleTopAppBar`, `FlexibleBottomAppBar` | Expressive | no opt-in |
| `MediumFloatingActionButton`, `Small/Medium/LargeExtendedFloatingActionButton`, `Modifier.animateFloatingActionButton` | Expressive | no opt-in |
| `MaterialExpressiveTheme`, `expressiveLightColorScheme`, `Linear/CircularWavyProgressIndicator`, `WavyProgressIndicatorDefaults` | `@Material3ExpressiveApi` (restricted marker, no opt-in, no lint error) | no opt-in |
| `ShortNavigationBar(Item)`, `WideNavigationRail(Item)`, `ModalWideNavigationRail`, `MotionScheme`, `Typography` emphasized styles, `IconButtonShapes`, `ButtonGroupMenuState` | no opt-in | no opt-in |
| `LargeFloatingActionButton`, `ExtendedFloatingActionButton` (non-expressive) | no opt-in | no opt-in |
| `TopAppBarDefaults.exitUntilCollapsedScrollBehavior/enterAlwaysScrollBehavior/pinnedScrollBehavior`, `TopAppBarState`, `rememberTopAppBarState` | no opt-in (verified in sources) | no opt-in |

### 7.2 Exact signatures (1.5.0; alpha18 differences noted)

```kotlin
// MaterialTheme.kt  (same in alpha18)
@Composable
public fun MaterialExpressiveTheme(
    colorScheme: ColorScheme? = null,
    motionScheme: MotionScheme? = null,
    shapes: Shapes? = null,
    typography: Typography? = null,
    content: @Composable () -> Unit,
)
// null => expressiveLightColorScheme(), MotionScheme.expressive(), Shapes(), Typography(); when nested inside
// another MaterialExpressiveTheme, null => inherit the outer values.
@Composable
public fun MaterialTheme(colorScheme: ColorScheme = ..., motionScheme: MotionScheme = ..., shapes: Shapes = ..., typography: Typography = ..., content: @Composable () -> Unit)
public fun expressiveLightColorScheme(): ColorScheme        // there is no expressiveDarkColorScheme; use darkColorScheme()/dynamic*
// MotionScheme.Companion
public fun standard(): MotionScheme
public fun expressive(): MotionScheme

// LoadingIndicator.kt
@Composable fun LoadingIndicator(
    modifier: Modifier = Modifier,
    color: Color = LoadingIndicatorDefaults.indicatorColor,
    polygons: List<RoundedPolygon> = LoadingIndicatorDefaults.IndeterminateIndicatorPolygons,
)
@Composable fun LoadingIndicator(
    progress: () -> Float,
    modifier: Modifier = Modifier,
    color: Color = LoadingIndicatorDefaults.indicatorColor,
    polygons: List<RoundedPolygon> = LoadingIndicatorDefaults.DeterminateIndicatorPolygons,
)
@Composable fun ContainedLoadingIndicator(
    modifier: Modifier = Modifier,
    containerColor: Color = LoadingIndicatorDefaults.containedContainerColor,
    indicatorColor: Color = LoadingIndicatorDefaults.containedIndicatorColor,
    containerShape: Shape = LoadingIndicatorDefaults.containerShape,
    polygons: List<RoundedPolygon> = LoadingIndicatorDefaults.IndeterminateIndicatorPolygons,
)
@Composable fun ContainedLoadingIndicator(progress: () -> Float, modifier: Modifier = Modifier, containerColor: Color = ..., indicatorColor: Color = ..., containerShape: Shape = ..., polygons: List<RoundedPolygon> = LoadingIndicatorDefaults.DeterminateIndicatorPolygons)
// polygons must hold >= 2 items (IllegalArgumentException otherwise)

// MaterialShapes.kt
@Composable public fun RoundedPolygon.toShape(startAngle: Int = 0): Shape
public sealed class MaterialShapes   // companion vals of type RoundedPolygon (35):
// Circle, Square, Slanted, Arch, Fan, Arrow, SemiCircle, Oval, Pill, Triangle, Diamond, ClamShell, Pentagon,
// Gem, Sunny, VerySunny, Cookie4Sided, Cookie6Sided, Cookie7Sided, Cookie9Sided, Cookie12Sided, Ghostish,
// Clover4Leaf, Clover8Leaf, Burst, SoftBurst, Boom, SoftBoom, Flower, Puffy, PuffyDiamond, PixelCircle,
// PixelTriangle, Bun, Heart

// ButtonGroup.kt (alpha18 also has a @Deprecated(WARNING) overload with a @Composable content lambda; removed in 1.5.0)
@Composable
public fun ButtonGroup(
    overflowIndicator: @Composable (ButtonGroupMenuState) -> Unit,
    modifier: Modifier = Modifier,
    @FloatRange(0.0) expandedRatio: Float = ButtonGroupDefaults.ExpandedRatio,
    horizontalArrangement: Arrangement.Horizontal = ButtonGroupDefaults.HorizontalArrangement,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    content: ButtonGroupScope.() -> Unit,          // NOT @Composable: a DSL
)
public sealed interface ButtonGroupScope {
    fun Modifier.weight(@FloatRange(from = 0.0, fromInclusive = false) weight: Float): Modifier
    fun Modifier.animateWidth(interactionSource: InteractionSource): Modifier
    fun Modifier.animateWidth(interactionSource: InteractionSource, compressionLimit: Dp): Modifier   // 1.5.0 only
    fun Modifier.align(alignment: Alignment.Vertical): Modifier
    fun clickableItem(onClick: () -> Unit, label: String, icon: (@Composable () -> Unit)? = null, weight: Float = Float.NaN, enabled: Boolean = true)
    fun toggleableItem(checked: Boolean, label: String, onCheckedChange: (Boolean) -> Unit, icon: (@Composable () -> Unit)? = null, weight: Float = Float.NaN, enabled: Boolean = true)
    fun customItem(buttonGroupContent: @Composable () -> Unit, menuContent: @Composable (ButtonGroupMenuState) -> Unit)
}
// ButtonGroupMenuState: isShowing, show(), dismiss()
// ButtonGroupDefaults:
@Composable fun connectedLeadingButtonShapes(shape: Shape = connectedLeadingButtonShape, pressedShape: Shape = connectedLeadingButtonPressShape, checkedShape: Shape = connectedButtonCheckedShape): ToggleButtonShapes
@Composable fun connectedMiddleButtonShapes(shape: Shape = ShapeDefaults.Small, pressedShape: Shape = connectedMiddleButtonPressShape, checkedShape: Shape = connectedButtonCheckedShape): ToggleButtonShapes
@Composable fun connectedTrailingButtonShapes(shape: Shape = connectedTrailingButtonShape, pressedShape: Shape = connectedTrailingButtonPressShape, checkedShape: Shape = connectedButtonCheckedShape): ToggleButtonShapes
@Composable fun OverflowIndicator(menuState: ButtonGroupMenuState, modifier: Modifier = Modifier, enabled: Boolean = true, shape: Shape = IconButtonDefaults.filledShape, colors: IconButtonColors = IconButtonDefaults.filledIconButtonColors(), interactionSource: MutableInteractionSource? = null)

// ToggleButton.kt  (1.5.0)
@Composable
public fun ToggleButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: ToggleButtonSize = ToggleButtonDefaults.size,
    enabled: Boolean = true,
    icon: @Composable (() -> Unit)? = null,
    shapes: ToggleButtonShapes = ToggleButtonDefaults.shapesFor(buttonSize),
    colors: ToggleButtonColors = ToggleButtonDefaults.colors(),
    elevation: ToggleButtonElevation? = ToggleButtonDefaults.elevation(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ToggleButtonDefaults.contentPaddingFor(buttonSize, hasStartIcon = icon != null),
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
)
// alpha18:
// fun ToggleButton(checked, onCheckedChange, modifier = Modifier, enabled = true,
//     shapes: ToggleButtonShapes = ToggleButtonDefaults.shapesFor(ButtonDefaults.MinHeight),
//     colors: ToggleButtonColors = ToggleButtonDefaults.toggleButtonColors(),
//     elevation: ButtonElevation? = ButtonDefaults.buttonElevation(), border: BorderStroke? = null,
//     contentPadding: PaddingValues = ButtonDefaults.contentPaddingFor(ButtonDefaults.MinHeight),
//     interactionSource: MutableInteractionSource? = null, content: @Composable RowScope.() -> Unit)
// Variants: ElevatedToggleButton, FilledTonalToggleButton (alpha18: TonalToggleButton), OutlinedToggleButton (border = OutlinedToggleButtonDefaults.border(enabled, checked)).
// ToggleButtonSize.ExtraSmall/Small/Medium/Large/ExtraLarge (1.5.0); ToggleButtonDefaults.shapesFor(buttonHeight: Dp) exists in both.

// SplitButton.kt
@Composable
public fun SplitButtonLayout(
    leadingButton: @Composable () -> Unit,
    trailingButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = SplitButtonDefaults.Spacing,
)
// SplitButtonDefaults (members):
@Composable fun LeadingButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shapes: SplitButtonShapes = leadingButtonShapesFor(SmallContainerHeight), colors: ButtonColors = ButtonDefaults.buttonColors(), elevation: ButtonElevation? = ButtonDefaults.buttonElevation(), border: BorderStroke? = null, contentPadding: PaddingValues = leadingButtonContentPaddingFor(SmallContainerHeight), interactionSource: MutableInteractionSource? = null, content: @Composable RowScope.() -> Unit)
@Composable fun TrailingButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shapes: SplitButtonShapes = trailingButtonShapesFor(SmallContainerHeight), colors: ButtonColors = ButtonDefaults.buttonColors(), elevation: ButtonElevation? = ButtonDefaults.buttonElevation(), border: BorderStroke? = null, contentPadding: PaddingValues = trailingButtonContentPaddingFor(SmallContainerHeight), interactionSource: MutableInteractionSource? = null, content: @Composable RowScope.() -> Unit)
@Composable fun TrailingButton(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, shapes: SplitButtonShapes = trailingButtonShapesFor(SmallContainerHeight), colors: ButtonColors = ButtonDefaults.buttonColors(), elevation: ButtonElevation? = ButtonDefaults.buttonElevation(), border: BorderStroke? = null, contentPadding: PaddingValues = trailingButtonContentPaddingFor(SmallContainerHeight), interactionSource: MutableInteractionSource? = null, content: @Composable RowScope.() -> Unit)
// Also TonalLeadingButton/TonalTrailingButton(checked,...), OutlinedLeadingButton/OutlinedTrailingButton(checked,...),
// ElevatedLeadingButton/ElevatedTrailingButton(checked,...). Constants: LeadingIconSize, TrailingIconSize, Spacing.

// FloatingToolbar.kt
@Composable
public fun HorizontalFloatingToolbar(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    colors: FloatingToolbarColors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
    contentPadding: PaddingValues = FloatingToolbarDefaults.ContentPadding,
    scrollBehavior: FloatingToolbarScrollBehavior? = null,
    shape: Shape = FloatingToolbarDefaults.ContainerShape,
    leadingContent: @Composable (RowScope.() -> Unit)? = null,
    trailingContent: @Composable (RowScope.() -> Unit)? = null,
    expandedShadowElevation: Dp = FloatingToolbarDefaults.ContainerExpandedElevation,
    collapsedShadowElevation: Dp = FloatingToolbarDefaults.ContainerCollapsedElevation,
    content: @Composable RowScope.() -> Unit,
)
@Composable
public fun HorizontalFloatingToolbar(
    expanded: Boolean,
    floatingActionButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    colors: FloatingToolbarColors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
    contentPadding: PaddingValues = FloatingToolbarDefaults.ContentPadding,
    scrollBehavior: FloatingToolbarScrollBehavior? = null,
    shape: Shape = FloatingToolbarDefaults.ContainerShape,
    floatingActionButtonPosition: FloatingToolbarHorizontalFabPosition = FloatingToolbarHorizontalFabPosition.End,
    animationSpec: FiniteAnimationSpec<Float> = FloatingToolbarDefaults.animationSpec(),
    expandedShadowElevation: Dp = FloatingToolbarDefaults.ContainerExpandedElevationWithFab,
    collapsedShadowElevation: Dp = FloatingToolbarDefaults.ContainerCollapsedElevationWithFab,
    content: @Composable RowScope.() -> Unit,
)
// VerticalFloatingToolbar: same two shapes with ColumnScope and FloatingToolbarVerticalFabPosition.Bottom.
@Composable public fun rememberFloatingToolbarState(initialOffsetLimit: Float = -Float.MAX_VALUE, initialOffset: Float = 0f, initialContentOffset: Float = 0f): FloatingToolbarState
// FloatingToolbarDefaults: ScreenOffset, ContainerSize, ContentPadding, ContainerShape,
//   standardFloatingToolbarColors(), vibrantFloatingToolbarColors(),
//   StandardFloatingActionButton(onClick, modifier, shape, containerColor, contentColor, interactionSource, content),
//   VibrantFloatingActionButton(onClick, modifier, shape, containerColor, contentColor, interactionSource, content),
@Composable fun exitAlwaysScrollBehavior(exitDirection: FloatingToolbarExitDirection, state: FloatingToolbarState = rememberFloatingToolbarState(), snapAnimationSpec: AnimationSpec<Float> = ..., flingAnimationSpec: DecayAnimationSpec<Float> = rememberSplineBasedDecay()): FloatingToolbarScrollBehavior
fun Modifier.floatingToolbarVerticalNestedScroll(expanded: Boolean, onExpand: () -> Unit, onCollapse: () -> Unit, expandScrollDistanceThreshold: Dp = ScrollDistanceThreshold, collapseScrollDistanceThreshold: Dp = ScrollDistanceThreshold, reverseLayout: Boolean = false): Modifier

// FloatingActionButtonMenu.kt
@Composable
public fun FloatingActionButtonMenu(
    expanded: Boolean,
    button: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    horizontalAlignment: Alignment.Horizontal = Alignment.End,
    content: @Composable FloatingActionButtonMenuScope.() -> Unit,
)
@Composable
public fun FloatingActionButtonMenuScope.FloatingActionButtonMenuItem(
    onClick: () -> Unit,
    text: @Composable () -> Unit,
    icon: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = contentColorFor(containerColor),
)
@Composable
public fun ToggleFloatingActionButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    containerColor: (Float) -> Color = ToggleFloatingActionButtonDefaults.containerColor(),
    contentAlignment: Alignment = Alignment.TopEnd,
    containerSize: (Float) -> Dp = ToggleFloatingActionButtonDefaults.containerSize(),
    containerCornerRadius: (Float) -> Dp = ToggleFloatingActionButtonDefaults.containerCornerRadius(),
    content: @Composable ToggleFloatingActionButtonScope.() -> Unit,   // scope exposes checkedProgress: Float
)
// Member extension (import androidx.compose.material3.ToggleFloatingActionButtonDefaults.animateIcon):
// fun Modifier.animateIcon(checkedProgress: () -> Float, color: (Float) -> Color = iconColor(), size: (Float) -> Dp = iconSize()): Modifier

// FloatingActionButton.kt
@Composable public fun MediumFloatingActionButton(onClick: () -> Unit, modifier: Modifier = Modifier, shape: Shape = FloatingActionButtonDefaults.mediumShape, containerColor: Color = FloatingActionButtonDefaults.containerColor, contentColor: Color = contentColorFor(containerColor), elevation: FloatingActionButtonElevation = FloatingActionButtonDefaults.elevation(), interactionSource: MutableInteractionSource? = null, content: @Composable () -> Unit)
@Composable public fun SmallExtendedFloatingActionButton(onClick: () -> Unit, modifier: Modifier = Modifier, shape: Shape = FloatingActionButtonDefaults.smallExtendedFabShape, containerColor: Color = ..., contentColor: Color = ..., elevation: FloatingActionButtonElevation = ..., interactionSource: MutableInteractionSource? = null, content: @Composable RowScope.() -> Unit)
@Composable public fun SmallExtendedFloatingActionButton(text: @Composable () -> Unit, icon: @Composable () -> Unit, onClick: () -> Unit, modifier: Modifier = Modifier, expanded: Boolean = true, shape: Shape = FloatingActionButtonDefaults.smallExtendedFabShape, containerColor: Color = ..., contentColor: Color = ..., elevation: FloatingActionButtonElevation = ..., interactionSource: MutableInteractionSource? = null)
// MediumExtendedFloatingActionButton / LargeExtendedFloatingActionButton: identical shapes with mediumExtendedFabShape / largeExtendedFabShape.
public fun Modifier.animateFloatingActionButton(visible: Boolean, alignment: Alignment, targetScale: Float = FloatingActionButtonDefaults.ShowHideTargetScale, scaleAnimationSpec: AnimationSpec<Float>? = null, alphaAnimationSpec: AnimationSpec<Float>? = null): Modifier

// AppBar.kt
@Composable
public fun LargeFlexibleTopAppBar(
    title: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: (@Composable () -> Unit)? = null,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    titleHorizontalAlignment: Alignment.Horizontal = Alignment.Start,
    collapsedHeight: Dp = TopAppBarDefaults.LargeAppBarCollapsedHeight,
    expandedHeight: Dp = if (subtitle != null) TopAppBarDefaults.LargeFlexibleAppBarWithSubtitleExpandedHeight
                         else TopAppBarDefaults.LargeFlexibleAppBarWithoutSubtitleExpandedHeight,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    colors: TopAppBarColors = TopAppBarDefaults.topAppBarColors(),
    scrollBehavior: TopAppBarScrollBehavior? = null,
)
// MediumFlexibleTopAppBar: identical parameters with MediumAppBarCollapsedHeight and MediumFlexibleAppBarWith(out)SubtitleExpandedHeight.
@Composable public fun FlexibleBottomAppBar(modifier: Modifier = Modifier, containerColor: Color = BottomAppBarDefaults.containerColor, contentColor: Color = contentColorFor(containerColor), contentPadding: PaddingValues = BottomAppBarDefaults.FlexibleContentPadding, horizontalArrangement: Arrangement.Horizontal = BottomAppBarDefaults.FlexibleHorizontalArrangement, expandedHeight: Dp = BottomAppBarDefaults.FlexibleBottomAppBarHeight, windowInsets: WindowInsets = BottomAppBarDefaults.windowInsets, scrollBehavior: BottomAppBarScrollBehavior? = null, content: @Composable RowScope.() -> Unit)
// TopAppBarDefaults (no opt-in needed in alpha18 or 1.5.0):
@Composable fun exitUntilCollapsedScrollBehavior(state: TopAppBarState = rememberTopAppBarState(), canScroll: () -> Boolean = { true }, snapAnimationSpec: AnimationSpec<Float>? = ..., flingAnimationSpec: DecayAnimationSpec<Float>? = ...): TopAppBarScrollBehavior
@Composable fun enterAlwaysScrollBehavior(state: TopAppBarState = rememberTopAppBarState(), canScroll: () -> Boolean = { true }, snapAnimationSpec: AnimationSpec<Float>? = ..., flingAnimationSpec: DecayAnimationSpec<Float>? = ...): TopAppBarScrollBehavior

// ShortNavigationBar.kt
@Composable
public fun ShortNavigationBar(
    modifier: Modifier = Modifier,
    containerColor: Color = ShortNavigationBarDefaults.containerColor,
    contentColor: Color = ShortNavigationBarDefaults.contentColor,
    windowInsets: WindowInsets = ShortNavigationBarDefaults.windowInsets,
    arrangement: ShortNavigationBarArrangement = ShortNavigationBarDefaults.arrangement,
    content: @Composable () -> Unit,
)
@Composable
public fun ShortNavigationBarItem(
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
    label: @Composable (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    iconPosition: NavigationItemIconPosition = NavigationItemIconPosition.Top,
    colors: NavigationItemColors = ShortNavigationBarItemDefaults.colors(),
    interactionSource: MutableInteractionSource? = null,
)

// WideNavigationRail.kt (same in alpha18)
@Composable
public fun WideNavigationRail(
    modifier: Modifier = Modifier,
    state: WideNavigationRailState = rememberWideNavigationRailState(),
    shape: Shape = WideNavigationRailDefaults.shape,
    colors: WideNavigationRailColors = WideNavigationRailDefaults.colors(),
    header: @Composable (() -> Unit)? = null,
    windowInsets: WindowInsets = WideNavigationRailDefaults.windowInsets,
    arrangement: Arrangement.Vertical = WideNavigationRailDefaults.arrangement,
    contentPadding: PaddingValues = WideNavigationRailDefaults.ContentPadding,
    content: @Composable () -> Unit,
)
@Composable
public fun ModalWideNavigationRail(
    modifier: Modifier = Modifier,
    state: WideNavigationRailState = rememberWideNavigationRailState(),
    hideOnCollapse: Boolean = false,
    collapsedShape: Shape = WideNavigationRailDefaults.modalCollapsedShape,
    expandedShape: Shape = WideNavigationRailDefaults.modalExpandedShape,
    colors: WideNavigationRailColors = WideNavigationRailDefaults.colors(),
    header: @Composable (() -> Unit)? = null,
    expandedHeaderTopPadding: Dp = 0.dp,
    windowInsets: WindowInsets = WideNavigationRailDefaults.windowInsets,
    arrangement: Arrangement.Vertical = WideNavigationRailDefaults.arrangement,
    expandedProperties: ModalWideNavigationRailProperties = WideNavigationRailDefaults.ModalExpandedProperties,
    contentPadding: PaddingValues = WideNavigationRailDefaults.ContentPadding,
    content: @Composable () -> Unit,
)
@Composable
public fun WideNavigationRailItem(
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
    label: @Composable (() -> Unit)?,
    railExpanded: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    iconPosition: NavigationItemIconPosition = WideNavigationRailItemDefaults.iconPositionFor(railExpanded),
    colors: NavigationItemColors = WideNavigationRailItemDefaults.colors(),
    interactionSource: MutableInteractionSource? = null,
    indicatorPadding: PaddingValues = WideNavigationRailItemDefaults.indicatorPadding(railExpanded = railExpanded),
)
@Composable public fun rememberWideNavigationRailState(initialValue: WideNavigationRailValue = WideNavigationRailValue.Collapsed): WideNavigationRailState

// WavyProgressIndicator.kt
@Composable public fun LinearWavyProgressIndicator(progress: () -> Float, modifier: Modifier = Modifier, color: Color = WavyProgressIndicatorDefaults.indicatorColor, trackColor: Color = WavyProgressIndicatorDefaults.trackColor, stroke: Stroke = WavyProgressIndicatorDefaults.linearIndicatorStroke, trackStroke: Stroke = WavyProgressIndicatorDefaults.linearTrackStroke, gapSize: Dp = WavyProgressIndicatorDefaults.LinearIndicatorTrackGapSize, stopSize: Dp = WavyProgressIndicatorDefaults.LinearTrackStopIndicatorSize, amplitude: (progress: Float) -> Float = WavyProgressIndicatorDefaults.indicatorAmplitude, wavelength: Dp = WavyProgressIndicatorDefaults.LinearDeterminateWavelength, waveSpeed: Dp = wavelength)
@Composable public fun LinearWavyProgressIndicator(modifier: Modifier = Modifier, color: Color = ..., trackColor: Color = ..., stroke: Stroke = ..., trackStroke: Stroke = ..., gapSize: Dp = ..., @FloatRange(from = 0.0, to = 1.0) amplitude: Float = 1f, wavelength: Dp = WavyProgressIndicatorDefaults.LinearIndeterminateWavelength, waveSpeed: Dp = wavelength)
@Composable public fun CircularWavyProgressIndicator(progress: () -> Float, modifier: Modifier = Modifier, color: Color = ..., trackColor: Color = ..., stroke: Stroke = WavyProgressIndicatorDefaults.circularIndicatorStroke, trackStroke: Stroke = WavyProgressIndicatorDefaults.circularTrackStroke, gapSize: Dp = WavyProgressIndicatorDefaults.CircularIndicatorTrackGapSize, amplitude: (progress: Float) -> Float = WavyProgressIndicatorDefaults.indicatorAmplitude, wavelength: Dp = WavyProgressIndicatorDefaults.CircularWavelength, waveSpeed: Dp = wavelength)
@Composable public fun CircularWavyProgressIndicator(modifier: Modifier = Modifier, color: Color = WavyProgressIndicatorDefaults.indicatorColor, trackColor: Color = WavyProgressIndicatorDefaults.trackColor, stroke: Stroke = WavyProgressIndicatorDefaults.circularIndicatorStroke, trackStroke: Stroke = WavyProgressIndicatorDefaults.circularTrackStroke, gapSize: Dp = WavyProgressIndicatorDefaults.CircularIndicatorTrackGapSize, @FloatRange(from = 0.0, to = 1.0) amplitude: Float = 1f, wavelength: Dp = WavyProgressIndicatorDefaults.CircularWavelength, waveSpeed: Dp = wavelength)

// Typography: the 15 baseline styles plus 15 "<style>Emphasized" styles (displayLargeEmphasized ... labelSmallEmphasized),
// all constructor parameters of Typography(...) in both versions.
```

### 7.3 Verified usage (compiled on A and B; full file in Appendix A)

```kotlin
@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

// Connected button group with an overflow menu (non-deprecated overload; DSL content)
ButtonGroup(
    overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
    modifier = Modifier.fillMaxWidth(),
) {
    options.forEachIndexed { index, label ->
        customItem(
            buttonGroupContent = {
                ToggleButton(
                    checked = selected == index,
                    onCheckedChange = { selected = index },
                    shapes = when (index) {
                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    },
                ) { Text(label) }
            },
            menuContent = { menuState ->
                DropdownMenuItem(text = { Text(label) }, onClick = { selected = index; menuState.dismiss() })
            },
        )
    }
}

// Expressive shape avatar
Box(Modifier.size(48.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(MaterialTheme.colorScheme.primaryContainer))

// Indicators
LoadingIndicator()
ContainedLoadingIndicator()
LoadingIndicator(progress = { p })
LinearWavyProgressIndicator(progress = { session.progress }, modifier = Modifier.fillMaxWidth())

// Floating toolbar with FAB, placed at the bottom of a Box
HorizontalFloatingToolbar(
    expanded = toolbarExpanded,
    floatingActionButton = {
        FloatingToolbarDefaults.VibrantFloatingActionButton(onClick = { /* ... */ }) {
            Icon(Icons.Filled.Add, contentDescription = "New session")
        }
    },
    modifier = Modifier.align(Alignment.BottomCenter).offset(y = -FloatingToolbarDefaults.ScreenOffset),
    colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
) {
    IconButton(onClick = { }) { Icon(Icons.Filled.PlayArrow, contentDescription = "Resume") }
}

// FAB menu
FloatingActionButtonMenu(
    expanded = fabMenuExpanded,
    button = {
        ToggleFloatingActionButton(checked = fabMenuExpanded, onCheckedChange = { fabMenuExpanded = it }) {
            val icon = if (checkedProgress > 0.5f) Icons.Filled.Close else Icons.Filled.Add
            Icon(icon, contentDescription = null, modifier = Modifier.animateIcon({ checkedProgress }))
        }
    },
) {
    FloatingActionButtonMenuItem(onClick = { }, text = { Text("Start Claude Code") }, icon = { Icon(Icons.Filled.PlayArrow, null) })
}

// Split button
SplitButtonLayout(
    leadingButton = { SplitButtonDefaults.LeadingButton(onClick = onApprove) { Text("Approve") } },
    trailingButton = {
        SplitButtonDefaults.TrailingButton(checked = menuOpen, onCheckedChange = { menuOpen = it }) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "More approval options")
        }
    },
)

// Flexible top app bar + short navigation bar
val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
Scaffold(
    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    topBar = { LargeFlexibleTopAppBar(title = { Text("Baton") }, subtitle = { Text("3 machines") }, scrollBehavior = scrollBehavior) },
    bottomBar = { ShortNavigationBar { ShortNavigationBarItem(selected = true, onClick = {}, icon = { Icon(Icons.Filled.Home, null) }, label = { Text("Sessions") }) } },
) { padding -> /* ... */ }
```

Compose haptics used in the probe (both versions): `LocalHapticFeedback.current.performHapticFeedback(HapticFeedbackType.SegmentTick | Confirm | ToggleOn | ToggleOff)`.

### 7.4 Source-compatible subset (code that compiles unchanged on A and B)

* Module-wide opt-in for `ExperimentalMaterial3Api` and `ExperimentalMaterial3ExpressiveApi`.
* `ButtonGroup` only with `overflowIndicator` + DSL content.
* `ToggleButton`/`ElevatedToggleButton`/`OutlinedToggleButton` with named args `checked`, `onCheckedChange`,
  `modifier`, `enabled`, `shapes`, `content`; avoid `TonalToggleButton`, `toggleButtonColors()`,
  `buttonSize`, `icon`, `elevation`.
* `TopAppBarDefaults.exitUntilCollapsedScrollBehavior()` / `enterAlwaysScrollBehavior()` without the
  scroll-state overloads.
* `WideNavigationRailItem` with `railExpanded`.
* Everything listed in 7.3.

---

## 8. Live Updates (promoted ongoing notifications)

### 8.1 API levels (VERIFIED in android-37.2 `data/api-versions.xml` and `javap`)

| API | Since |
|---|---|
| `Notification.ProgressStyle` (+ `Segment(int length)`: setColor/setId; `Point(int position)`: setColor/setId; `setProgress`, `setProgressSegments`, `addProgressSegment`, `setProgressPoints`, `addProgressPoint`, `setProgressTrackerIcon`, `setProgressStartIcon`, `setProgressEndIcon`, `setProgressIndeterminate`, `setStyledByProgress`, `getProgressMax`) | 36 |
| `Notification.Builder.setShortCriticalText(String)`, `Notification.getShortCriticalText()` | 36 |
| `Notification.FLAG_PROMOTED_ONGOING`, `Notification.hasPromotableCharacteristics()` | 36 |
| `NotificationManager.canPostPromotedNotifications()` | 36 |
| `Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS` (`"android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"`) | 36 |
| `Build.VERSION.SDK_INT_FULL`, `Build.VERSION_CODES_FULL.BAKLAVA` (3600000), `Build.getMajorSdkVersion/getMinorSdkVersion` | 36 |
| `Notification.Builder.setRequestPromotedOngoing(boolean)`, `Notification.isRequestPromotedOngoing()` | **36.1** |
| `Notification.EXTRA_REQUEST_PROMOTED_ONGOING` = `"android.requestPromotedOngoing"` | 36.1 |
| `Manifest.permission.POST_PROMOTED_NOTIFICATIONS` (protection level `normal\|appops`) | 36.1 |
| `Build.VERSION_CODES_FULL.BAKLAVA_1` (3600001), `NotificationChannel.getOriginalImportance()` | 36.1 |
| `Notification.MetricStyle` (`addMetric`, `setMetrics`, `setCriticalMetric(int)`, `METRIC_INDEX_NONE`), `Notification.Metric(MetricValue, CharSequence[, int semanticStyle])`, `Metric.FixedInt/FixedFloat/FixedText/FixedDate/FixedTime/TimeDifference` (`forTimer`, `forStopwatch`, `forPausedTimer`, `forPausedStopwatch`) | **37.0** |
| `ProgressStyle.Segment/Point.setSemanticStyle(int)`, `Notification.SEMANTIC_STYLE_{UNSPECIFIED,INFO,SAFE,CAUTION,DANGER}`, `Notification.createSemanticStyleAnnotation(int)` | 37.0 |
| `Build.VERSION_CODES.CINNAMON_BUN` (37); `VERSION_CODES_FULL.CINNAMON_BUN/_1/_2` (3700000/3700001/3700002) | 37.x |

AndroidX (VERIFIED `javap`):

* `androidx.core:core` **1.17.0+** (minCompileSdk 36, so Config A): `NotificationCompat.ProgressStyle`
  (+`Segment(int)`, `Point(int)`, same setters; icons are `IconCompat`), `NotificationCompat.Builder.setRequestPromotedOngoing(boolean)`,
  `setShortCriticalText(String)`, `NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING`,
  `NotificationCompat.isRequestPromotedOngoing(Notification)`, `hasPromotableCharacteristics(Notification)`,
  `getShortCriticalText(Notification)`, `NotificationManagerCompat.canPostPromotedNotifications()`.
  Below API 36: ProgressStyle falls back to the default style, the short text is stored as an extra,
  `hasPromotableCharacteristics` and `canPostPromotedNotifications` return false; `setRequestPromotedOngoing`
  always writes the extra (so the same code also requests promotion on 36.0 devices; whether 36.0
  devices promote is UNVERIFIED).
* `androidx.core:core` **1.19.x** (minCompileSdk 37, Config B only): `NotificationCompat.MetricStyle`,
  `NotificationCompat.Metric` (+`FixedInt`, `FixedFloat`, `FixedText`, `FixedDate`, `FixedTime`,
  `TimeDifference`), `Segment/Point.setSemanticStyle(int)`, `NotificationCompat.SEMANTIC_STYLE_*`,
  `NotificationCompat.createSemanticStyleAnnotation(int)`.

### 8.2 Requirements (quoted/condensed from developer.android.com/develop/ui/views/notifications/live-update)

A notification qualifies only if all hold:

* Style is Standard, `BigTextStyle`, `CallStyle`, `ProgressStyle` or `MetricStyle` (MetricStyle: API 37).
* Manifest requests the non-runtime permission `android.permission.POST_PROMOTED_NOTIFICATIONS`
  ("required in addition to (not instead of) POST_NOTIFICATIONS", per the permission reference).
* Promotion requested via `EXTRA_REQUEST_PROMOTED_ONGOING` or `setRequestPromotedOngoing(true)`.
* Ongoing (`setOngoing(true)` / `FLAG_ONGOING_EVENT`) and `contentTitle` set.
* NO custom content view (`RemoteViews`), NOT a group summary, NOT `setColorized(true)`.
* Channel importance is not `IMPORTANCE_MIN` (LOW is not excluded by the docs; DESIGN.md's `status`
  channel at LOW therefore qualifies on paper, UNVERIFIED on device).
* OEMs may add criteria.

Checks: `FLAG_PROMOTED_ONGOING` on the posted notification = promoted; `hasPromotableCharacteristics()` =
structural check only; `canPostPromotedNotifications()` = permission + user setting. If false, send the
user to `Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS` + `Settings.EXTRA_APP_PACKAGE`, and handle
`ActivityNotFoundException`.

Usage policy (same page): ongoing, user-initiated, time-sensitive. Appropriate: navigation, calls, rideshare,
delivery. **Inappropriate: ads, promotions, chat messages, alerts, upcoming events, quick access to app
features.** For Baton: promote only agent turns that the user started or explicitly pinned from the phone;
offer an "Unpin" action; never use the Live Update to deliver approval requests (those go to the
high-importance `approvals` channel as normal heads-up notifications). Do not repost an update the user
dismissed; detect dismissal with `setDeleteIntent`. Live Updates are bridged to some Wear OS devices.
Sample: github.com/android/platform-samples/tree/main/samples/user-interface/live-updates.

### 8.3 Status bar chip

* Always shows an icon; optional text from `setShortCriticalText` or a `setWhen` time. Max width 96 dp.
* Text rules: fewer than 7 characters -> whole text; if less than half fits -> icon only; otherwise as much
  as fits. The androidx.core Javadoc of `setShortCriticalText` also says the suggested maximum is 7 characters
  with no guarantee how much is shown. => keep chip text to 6 characters or fewer ("2/7", "2 busy", "12m"). DESIGN.md's
  "2 working"/"1 needs you" are 9-11 characters and will be truncated or dropped.
* `setWhen` at least 2 minutes in the future shows a countdown ("5min"); a past `when` shows nothing;
  `setUsesChronometer(true)` (+ `setChronometerCountDown`) shows a running timer while positive;
  `setShowWhen(false)` hides it.
* Promoted cards are expanded by default and not collapsible.

### 8.4 Verified implementation (Config A and B)

```kotlin
package dev.baton.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.IconCompat

object LiveUpdates {
    const val CHANNEL_SESSIONS = "sessions"
    const val CHANNEL_SERVICE = "bridge_service"
    private const val NOTIFICATION_ID_BASE = 1_000

    fun createChannels(context: Context) {
        val nm = NotificationManagerCompat.from(context)
        nm.createNotificationChannelsCompat(
            listOf(
                // Live Updates must NOT use IMPORTANCE_MIN.
                NotificationChannelCompat.Builder(CHANNEL_SESSIONS, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(context.getString(R.string.channel_sessions))
                    .setVibrationEnabled(false)
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_SERVICE, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(context.getString(R.string.channel_service))
                    .setShowBadge(false)
                    .build(),
            )
        )
    }

    /** AndroidX path (core 1.17+): works on every API level; promotion only happens on API 36+. */
    @SuppressLint("MissingPermission")
    fun postAgentProgress(context: Context, step: Int, totalSteps: Int, sessionId: Int = 1) {
        val contentIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val segmentLength = 100
        val style = NotificationCompat.ProgressStyle()
            .setStyledByProgress(true)
            .setProgressSegments(List(totalSteps) { NotificationCompat.ProgressStyle.Segment(segmentLength) })
            .setProgress(step * segmentLength)
            .addProgressPoint(NotificationCompat.ProgressStyle.Point(totalSteps * segmentLength / 2).setColor(Color.YELLOW))
            .setProgressTrackerIcon(IconCompat.createWithResource(context, R.drawable.ic_stat_baton))

        val notification = NotificationCompat.Builder(context, CHANNEL_SESSIONS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setContentTitle("Claude Code · refactor-auth")          // required for promotion
            .setContentText("Running tests (step $step of $totalSteps)")
            .setOngoing(true)                                         // required for promotion
            .setRequestPromotedOngoing(true)                          // required: sets EXTRA_REQUEST_PROMOTED_ONGOING
            .setShortCriticalText("$step/$totalSteps")                // status-bar chip text (< 7 chars)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setStyle(style)
            .addAction(0, "Interrupt", contentIntent)
            .build()

        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_BASE + sessionId, notification)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val promotable = NotificationCompat.hasPromotableCharacteristics(notification)
            val allowed = NotificationManagerCompat.from(context).canPostPromotedNotifications()
            android.util.Log.d("LiveUpdates", "promotable=$promotable allowedByUser=$allowed")
        }
    }

    /** Framework path, for reference: 36.0 has ProgressStyle/setShortCriticalText; setRequestPromotedOngoing is 36.1. */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    fun postWithPlatformApi(context: Context, step: Int, totalSteps: Int) {
        val style = Notification.ProgressStyle()
            .setStyledByProgress(true)
            .setProgressSegments(List(totalSteps) { Notification.ProgressStyle.Segment(100).setColor(Color.CYAN) })
            .setProgressPoints(listOf(Notification.ProgressStyle.Point(totalSteps * 50).setColor(Color.YELLOW)))
            .setProgress(step * 100)
            .setProgressTrackerIcon(Icon.createWithResource(context, R.drawable.ic_stat_baton))

        val builder = Notification.Builder(context, CHANNEL_SESSIONS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setContentTitle("Codex · fix-flaky-tests")
            .setContentText("Step $step of $totalSteps")
            .setOngoing(true)
            .setShortCriticalText("$step/$totalSteps")
            .setStyle(style)

        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            builder.setRequestPromotedOngoing(true)                  // API 36.1+
        } else {
            builder.extras.putBoolean("android.requestPromotedOngoing", true) // API 36.0: same extra, hidden constant
        }
        val nm = context.getSystemService(NotificationManager::class.java)
        val n = builder.build()
        nm.notify(NOTIFICATION_ID_BASE + 99, n)
        android.util.Log.d(
            "LiveUpdates",
            "platform promotable=${n.hasPromotableCharacteristics()} canPost=${nm.canPostPromotedNotifications()} " +
                "promotedFlag=${(n.flags and Notification.FLAG_PROMOTED_ONGOING) != 0}"
        )
    }

    fun foregroundNotification(context: Context, connectedMachines: Int): Notification =
        NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setContentTitle("Connected to $connectedMachines machines")
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
}
```

Promotion settings deep link (VERIFIED compile; lint-clean with the API 36 guard):

```kotlin
private fun openPromotionSettings(context: android.content.Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
```

### 8.5 Android 17 additions worth using (Config B, API 37; UNVERIFIED on device)

`NotificationCompat.MetricStyle` (core 1.19.x) suits Baton's "turn running" card. Exact AndroidX shapes
(VERIFIED `javap` of `androidx.core:core:1.19.1`):

* `NotificationCompat.MetricStyle()`: `addMetric(Metric)`, `setMetrics(List<Metric>)`, `getMetrics()`,
  `setCriticalMetric(int)`, `getCriticalMetric()`, constant `METRIC_INDEX_NONE`.
* `NotificationCompat.Metric(value: Metric.MetricValue, label: CharSequence)` and
  `Metric(value, label, semanticStyle: Int)`.
* `MetricValue` subclasses: `FixedInt(int[, CharSequence unit])`; `FixedFloat(float[, CharSequence unit[, int minFractionDigits, int maxFractionDigits]])`;
  `FixedText(CharSequence[, CharSequence unit])`; `FixedDate(java.time.LocalDate[, int format])` with
  `FORMAT_AUTOMATIC`/`FORMAT_SHORT_DATE`/`FORMAT_LONG_DATE`; `FixedTime(java.time.LocalTime)`;
  `TimeDifference.forTimer(Instant|long, int format)`, `forStopwatch(Instant|long, int format)`,
  `forPausedTimer(java.time.Duration, int format)`, `forPausedStopwatch(Duration, int format)` with
  `TimeDifference.FORMAT_ADAPTIVE`/`FORMAT_CHRONOMETER`. (The `long` overloads take a time base; which clock
  (wall vs elapsedRealtime) is UNVERIFIED; the class exposes `getZeroTime()` and `getZeroElapsedRealtime()`.)

**API guard required:** in core 1.19.1 the `MetricStyle()` constructor and every `TimeDifference` factory
(`forTimer`, `forStopwatch`, `forPausedTimer`, `forPausedStopwatch`) are `@RequiresApi(37)` (VERIFIED
`javap -v` annotations; lint `NewApi` errors without a guard). `Metric` itself is `@RequiresApi(26)`;
`FixedInt`/`FixedFloat`/`FixedText`/`FixedDate`/`FixedTime` carry no annotation;
`Segment/Point.setSemanticStyle` needs no guard.

Compiled and lint-clean on Config B (`probe-b/app/src/main/java/dev/baton/probe/MetricProbe.kt`):

```kotlin
package dev.baton.probe

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import java.time.Instant

/** Android 17 (API 37) Live Update styles via androidx.core 1.19.x. MetricStyle() and all TimeDifference factories are @RequiresApi(37). */
@RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
fun turnMetrics(turnStartedAt: Instant, filesChanged: Int): NotificationCompat.MetricStyle =
    NotificationCompat.MetricStyle()
        .addMetric(
            NotificationCompat.Metric(
                NotificationCompat.Metric.TimeDifference.forStopwatch(
                    turnStartedAt,
                    NotificationCompat.Metric.TimeDifference.FORMAT_CHRONOMETER,
                ),
                "Elapsed",
            )
        )
        .addMetric(NotificationCompat.Metric(NotificationCompat.Metric.FixedInt(filesChanged, "files"), "Changed"))
        .setCriticalMetric(0)

/** A failed step rendered as a red ("danger") segment on API 37; ignored on older releases. */
fun failedStepSegment(length: Int): NotificationCompat.ProgressStyle.Segment =
    NotificationCompat.ProgressStyle.Segment(length).setSemanticStyle(NotificationCompat.SEMANTIC_STYLE_DANGER)
```

Use it as `builder.setStyle(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) turnMetrics(...) else progressStyle)`.
What `setCriticalMetric` controls on screen (presumably the metric used for the status chip) and how
semantic styles render below API 37 are UNVERIFIED. Semantic styles (`SEMANTIC_STYLE_SAFE`/`CAUTION`/`DANGER`)
color progress segments and points (e.g. a red segment for a failed tool call). Keep ProgressStyle as the
fallback for API 36.

### 8.6 How to test (UNVERIFIED steps, standard adb)

* `adb shell dumpsys notification --noredact | grep -i -E "promot|requestPromoted"` after posting.
* Toggle the per-app setting at Settings -> Notifications -> app -> Live Updates (opened by the intent above).

---

## 9. Foreground service, notifications permission, Doze, networking, TLS

### 9.1 FGS type decision (developer.android.com/develop/background-work/services/fgs/service-types)

| Type | Fit for Baton | Constraints |
|---|---|---|
| **`connectedDevice`** (chosen) | "Interactions with external devices that require a Bluetooth, NFC, IR, USB, or network connection." Baton holds network connections to the user's own computers. | Permission `FOREGROUND_SERVICE_CONNECTED_DEVICE` (normal\|instant). Runtime prerequisite: declare one of `CHANGE_NETWORK_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `NFC`, `TRANSMIT_IR`; or be granted `BLUETOOTH_CONNECT/ADVERTISE/SCAN`/`UWB_RANGING`; or call `UsbManager.requestPermission()`. No time limit. Not in Android 15's BOOT_COMPLETED ban list. |
| `dataSync` | poor (long-lived socket is not a transfer) | 6 h per 24 h for targetSdk 35+; `onTimeout(int,int)` must `stopSelf()` within seconds; no start from BOOT_COMPLETED (Android 15). |
| `remoteMessaging` | partial ("Transfer text messages from one device to another") | semantics mismatch |
| `specialUse` (fallback) | any | `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="..."/>` reviewed in Play Console |
| `shortService` | no | about 3 minutes, no sticky |

Play Console requires a declaration for each FGS type used. Policy acceptance of `connectedDevice` for this
use is UNVERIFIED, and only matters if Baton is published: the `baton/android` skeleton describes it as a
"Personal sideloaded app" and signs release builds with the debug key.

### 9.2 Manifest snippet

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<uses-permission android:name="android.permission.CHANGE_NETWORK_STATE" />  <!-- connectedDevice prerequisite -->
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

<service
    android:name=".BridgeConnectionService"
    android:exported="false"
    android:foregroundServiceType="connectedDevice" />

<!-- Fallback variant:
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<service android:name=".BridgeConnectionService" android:exported="false" android:foregroundServiceType="specialUse">
    <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
        android:value="Keeps encrypted WebSocket connections to the user's own computers so agent approvals arrive in real time"/>
</service>
-->
```

### 9.3 Service (VERIFIED compile, both configs)

```kotlin
package dev.baton.probe

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Foreground service (type connectedDevice) that owns the WebSocket connections to the user's bridges.
 * Start it only from a user action while the app is visible (background FGS starts are restricted since API 31).
 */
class BridgeConnectionService : LifecycleService() {
    private val clients = mutableListOf<BridgeClient>()
    private lateinit var connectivity: ConnectivityManager

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Network (re)appeared: reconnect any dropped bridges immediately instead of waiting for backoff.
        }

        override fun onLost(network: Network) {
            // Mark bridges as offline in UI; OkHttp pings will surface failures too.
        }
    }

    override fun onCreate() {
        super.onCreate()
        connectivity = getSystemService(ConnectivityManager::class.java)
        val notification = LiveUpdates.foregroundNotification(this, connectedMachines = 0)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            networkCallback,
        )
        lifecycleScope.launch {
            clients.forEach { client -> launch { client.events.collect { /* fan out to UI + notifications */ } } }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Only dataSync/mediaProcessing/shortService time out; connectedDevice does not. Defensive stop anyway.
        stopSelf()
    }

    override fun onDestroy() {
        try {
            connectivity.unregisterNetworkCallback(networkCallback)
        } catch (_: IllegalArgumentException) {
            // callback was never registered
        }
        clients.forEach { it.close() }
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 42

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, BridgeConnectionService::class.java))
        }
    }
}
```

`onTimeout(int, int)` is the API 35 overload; it compiles with minSdk 26 because it is only invoked by
the platform. Note `LifecycleService` comes from `androidx.lifecycle:lifecycle-service`.

### 9.4 Start rules

* targetSdk 31+: starting an FGS while the app is in the background throws
  `ForegroundServiceStartNotAllowedException` unless an exemption applies. Start it from
  `MainActivity` (visible) when at least one machine is paired, or from a notification action the user
  taps. Call `startForeground` within a few seconds of `startForegroundService`.
* `BOOT_COMPLETED` start ("connect on boot" setting): Android 15 forbids it only for `dataSync`, `camera`,
  `mediaPlayback`, `phoneCall`, `mediaProjection`, `microphone`; `connectedDevice` is not listed
  (behavior per docs, UNVERIFIED on device). Requires `RECEIVE_BOOT_COMPLETED`.
* Android 14+: users can dismiss the FGS notification and the service keeps running (Android 14 behavior
  change; not re-checked in this session). The FGS notification can live on the LOW `status` channel.

### 9.5 POST_NOTIFICATIONS flow

* Runtime permission on API 33+. Ask in context (first pairing, or when the user enables approvals),
  with `rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission())` (probe code in
  Appendix A). Check `ContextCompat.checkSelfPermission(context, POST_NOTIFICATIONS)` and
  `NotificationManagerCompat.areNotificationsEnabled()` before posting.
* If denied, the FGS still runs; per the notification-permission docs its notice then appears only in
  the system's foreground-services Task Manager, not the shade (not re-checked in this session).
  Approvals and Live Updates need the permission. Live Updates additionally need
  `canPostPromotedNotifications()` (user can switch promotion off per app).
* Battery: do not request `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (restricted by Play policy);
  `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` is allowed if needed.

### 9.6 Doze / App Standby (developer.android.com/topic/performance/power/power-details)

* Device state "Screen off and doze is active": network access "Restricted during doze".
* App state "App process is running a foreground service": Network "No restrictions" (same as visible
  apps). So the `connectedDevice` FGS is what keeps bridge sockets usable while the Pixel sleeps.
* Without an FGS the app falls to its standby bucket: Rare and Restricted buckets have network
  "Disabled".
* Use OkHttp `pingInterval(20 s)` (PROTOCOL.md uses 20 s) to detect dead paths and keep NAT/Tailscale
  mappings warm; reconnect on `ConnectivityManager.NetworkCallback.onAvailable`.
* Test: `adb shell dumpsys deviceidle force-idle`, then `adb shell dumpsys deviceidle unforce` (UNVERIFIED here).

### 9.7 Local Network Protection (Android 17)

* `Manifest.permission.ACCESS_LOCAL_NETWORK` exists since API 37, protection level **dangerous**.
  Reference text: a local network is "an IP network that utilizes a broadcast-capable network interface,
  such as Wi-Fi or Ethernet, but excludes cellular (WWAN) or VPN connections".
* targetSdk 36 (both configs): apps with `INTERNET` keep LAN access; docs say not to declare/request
  `ACCESS_LOCAL_NETWORK` before targeting 37.
* When Baton moves to targetSdk 37: request `ACCESS_LOCAL_NETWORK` at runtime before connecting to LAN IPs
  or `.local` names; blocked TCP connects surface as timeouts. Tailscale paths are VPN, therefore outside
  the definition (UNVERIFIED on device). For mDNS `_baton._tcp`, `NsdManager` with
  `DiscoveryRequest.FLAG_SHOW_PICKER` avoids the permission. The Android 16 opt-in compat flag
  `RESTRICT_LOCAL_NETWORK` is deprecated.

### 9.8 network-security-config notes

* Shown in 4.8: cleartext off globally, `10.0.2.2` allowed for the emulator + `bridge --insecure` only
  (better: put that domain-config in `src/debug/res/xml/` so release has none).
* NSC cannot express CIDR ranges; `<domain>` matches host names and literal IPs.
* A custom `X509TrustManager` (9.9) bypasses NSC trust anchors for that OkHttpClient by design; the
  cleartext policy still applies (OkHttp refuses `ws://` to hosts where cleartext is not permitted).

### 9.9 TLS pinning + WebSocket client (VERIFIED compile against OkHttp 5.4.0 on A and 5.5.1 on B; API list via `javap` of 5.4.0)

PROTOCOL.md section 1: bridge cert is self-signed ECDSA P-256; the phone pins
`sha256(DER certificate)` as lowercase hex without separators, learned from the pairing QR (`fp=`);
hostname verification is not used. `CertificatePinner` alone cannot work (default chain validation fails
first), hence a custom trust manager:

```kotlin
package dev.baton.probe

import android.annotation.SuppressLint
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.ExperimentalSerializationApi
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Placeholder pairing shape for the probe; the real one is PROTOCOL.md 1.1 (baton://pair?...&fp=...&port=...&hosts=...). */
@Serializable
data class PairingInfo(
    val host: String,
    val port: Int,
    @SerialName("cert_sha256") val certSha256: String,
    val token: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface BridgeEvent {
    @Serializable @SerialName("hello")
    data class Hello(val machine: String, val version: String) : BridgeEvent

    @Serializable @SerialName("session_update")
    data class SessionUpdate(val sessionId: String, val state: String, val step: Int? = null, val total: Int? = null) : BridgeEvent
}

val BatonJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    classDiscriminator = "type"
}

/**
 * Trusts exactly one self-signed server certificate, identified by the SHA-256 of its DER encoding
 * (the fingerprint travels in the pairing QR code). Throwing on mismatch is what Play's
 * "unsafe TrustManager" scan looks for; never return silently from checkServerTrusted.
 */
@SuppressLint("CustomX509TrustManager") // reviewed: pins one leaf cert, throws on mismatch
class PinnedCertTrustManager(expectedSha256Hex: String) : X509TrustManager {
    private val expected = expectedSha256Hex.lowercase().replace(":", "")

    fun matches(cert: X509Certificate): Boolean = sha256Hex(cert.encoded) == expected

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("Empty chain")
        if (!matches(leaf)) throw CertificateException("Bridge certificate fingerprint mismatch")
        leaf.checkValidity()
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Client certificates are not accepted")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    companion object {
        fun sha256Hex(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).toByteString().hex()
    }
}

class BridgeClient(private val pairing: PairingInfo) {
    private val _events = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<BridgeEvent> = _events

    private val trustManager = PinnedCertTrustManager(pairing.certSha256)
    private val client: OkHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), SecureRandom()) }.socketFactory,
            trustManager,
        )
        // Hostname/IP may legitimately change (DHCP, Tailscale vs LAN), so identity = the pinned leaf cert.
        // Not an "accept all" verifier: it re-checks the negotiated peer certificate against the pin.
        .hostnameVerifier { _, session ->
            (session.peerCertificates.firstOrNull() as? X509Certificate)?.let(trustManager::matches) == true
        }
        .pingInterval(Duration.ofSeconds(20))   // keeps NAT/Tailscale paths warm and detects dead peers
        .connectTimeout(Duration.ofSeconds(10))
        .readTimeout(Duration.ZERO)             // WebSockets: no read timeout, rely on pings
        .retryOnConnectionFailure(true)
        .build()

    private var socket: WebSocket? = null

    fun connect() {
        val request = Request.Builder()
            .url("wss://${pairing.host}:${pairing.port}/ws")    // PROTOCOL.md: GET wss://<host>:22866/ws
            .header("Authorization", "Bearer ${pairing.token}")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // PROTOCOL.md: the first request must be `hello`, e.g. webSocket.send(encodeFrame(Frame.Req(...))) (codec in 9.10).
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { BatonJson.decodeFromString(BridgeEvent.serializer(), text) }
                    .onSuccess { _events.tryEmit(it) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // Reconnect with backoff, driven by ConnectivityManager callbacks (see BridgeConnectionService).
            }
        })
    }

    fun close() {
        socket?.close(1000, "bye")
        socket = null
    }
}
```

(Differences from the compiled probe file: the probe used the path `/v1/ws` and sent a placeholder
`{"type":"subscribe",...}` frame in `onOpen`; the snippet uses PROTOCOL.md's `/ws` and a comment instead.
Only comments differ otherwise. `PairingInfo` and `BridgeEvent` are placeholders: the real pairing
payload is the `baton://pair?...` URL in PROTOCOL.md 1.1, the real frames are in 9.10.)

OkHttp 5 APIs used (VERIFIED `javap` of `okhttp-android` 5.4.0): `WebSocketListener.onOpen/onMessage(String)/onMessage(ByteString)/onClosing/onClosed/onFailure(WebSocket, Throwable, Response?)`;
`WebSocket.request()/queueSize()/send(String|ByteString)/close(Int, String?)/cancel()`;
`OkHttpClient.Builder.pingInterval(Duration | Long, TimeUnit)`, `sslSocketFactory(SSLSocketFactory, X509TrustManager)`,
`hostnameVerifier`, `certificatePinner`, `connectTimeout`, `readTimeout`, `retryOnConnectionFailure`,
`webSocketCloseTimeout`, `minWebSocketMessageToCompress`.

Use one `OkHttpClient` per bridge (each has its own pin) or derive them with `baseClient.newBuilder()`
to share the dispatcher and connection pool. Play's automated "unsafe TrustManager/HostnameVerifier"
checks flag implementations that never throw / always return true; this code does neither (acceptance
UNVERIFIED).

### 9.10 PROTOCOL.md frame codec (VERIFIED: compiles and 5/5 JVM unit tests pass on Config A and B)

The probe's `BridgeEvent`/`PairingInfo` in 9.9 are placeholders. The real envelope (PROTOCOL.md section 2)
is `{"type":"req","id","method","params"}`, `{"type":"res","id","ok","result"|"error"}`,
`{"type":"evt","event","seq","data"}`, and the client must send the `hello` request first. A
kotlinx.serialization 1.13.0 codec for exactly that shape:

```kotlin
package dev.baton.probe

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** PROTOCOL.md section 2 envelope: {"type":"req"|"res"|"evt", ...}. Payloads stay JsonElement here. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface Frame {
    @Serializable
    @SerialName("req")
    data class Req(val id: String, val method: String, val params: JsonObject = JsonObject(emptyMap())) : Frame

    @Serializable
    @SerialName("res")
    data class Res(val id: String, val ok: Boolean, val result: JsonElement? = null, val error: RpcError? = null) : Frame

    @Serializable
    @SerialName("evt")
    data class Evt(val event: String, val seq: Long, val data: JsonElement? = null) : Frame
}

@Serializable
data class RpcError(val code: String, val message: String? = null)

val FrameJson = Json {
    ignoreUnknownKeys = true   // forward compatibility with newer bridges
    explicitNulls = false      // omit null result/error/data when encoding
    encodeDefaults = true      // always emit "params":{}
}

/** Always encode through the sealed (polymorphic) serializer, otherwise "type" is not written. */
fun encodeFrame(frame: Frame): String = FrameJson.encodeToString(Frame.serializer(), frame)

fun decodeFrame(text: String): Frame = FrameJson.decodeFromString(Frame.serializer(), text)
```

Asserted outputs (`app/src/test/java/dev/baton/probe/FramesTest.kt`, JUnit 4.13.2, `./gradlew :app:testDebugUnitTest`):

| Input | Exact result |
|---|---|
| `encodeFrame(Frame.Req("c17", "session.send", JsonObject(mapOf("text" to JsonPrimitive("hi")))))` | `{"type":"req","id":"c17","method":"session.send","params":{"text":"hi"}}` (discriminator first) |
| `encodeFrame(Frame.Req("c1", "hello"))` | `{"type":"req","id":"c1","method":"hello","params":{}}` |
| `decodeFrame("""{"type":"res","id":"c17","ok":false,"error":{"code":"not_controllable","message":"x"}}""")` | `Frame.Res(ok = false, error.code = "not_controllable", result = null)` |
| `decodeFrame("""{"type":"evt","event":"session.updated","seq":42,"data":{"id":"s1"},"future":true}""")` | `Frame.Evt(seq = 42, data.id = "s1")`, unknown key ignored |
| `FrameJson.encodeToString(Frame.Req.serializer(), Frame.Req("c1", "hello"))` | `{"id":"c1","method":"hello","params":{}}` (**no `type`**: gotcha, always use `Frame.serializer()`) |

Typed payloads: decode `Evt.data` / `Res.result` with
`FrameJson.decodeFromJsonElement(SomeType.serializer(), element)` once the bridge's types (PROTOCOL.md
section 5) are modeled.

---

## 10. Fonts

### 10.1 Availability (VERIFIED from fonts.google.com metadata and the Android Studio font directory)

| Family | On fonts.google.com | Axes | License | In Android Studio downloadable directory (`fonts.gstatic.com/s/a/directory.xml`, version 28, 1606 families) |
|---|---|---|---|---|
| Google Sans Flex | yes, added 2025-11-12 | ROND 0-100, opsz 1-144, slnt -10-0, wdth 25-151, wght 1-1000 (no italics) | OFL | **no** |
| Google Sans Code | yes, added 2025-02-26 | wght 300-800 (+ italics); fonts.google.com metadata also lists MONO 0-1, but the google/fonts files are `GoogleSansCode[wght].ttf` / `GoogleSansCode-Italic[wght].ttf` (wght axis only in METADATA.pb) | OFL | **no** |
| Google Sans | yes, added 2025-12-09 | GRAD -50-200, opsz 17-18, wght 400-700 (+ italics) | OFL | **no** |
| Roboto Flex | yes | 13 axes incl. wght 100-1000, wdth 25-151, opsz 8-144, slnt, GRAD, XTRA, YTAS... | OFL | yes |
| JetBrains Mono | yes | wght 100-800 | OFL | yes |
| Roboto Mono | yes | wght 100-700 | OFL | yes |

Docs (developer.android.com/develop/ui/compose/text/fonts, 2026-12-11): "Google Fonts takes several months
to make new fonts available on Android ... Newly added fonts might fail to load in your app with an
IllegalStateException", and still "Variable fonts are not currently supported via downloadable fonts"
(issue 223262013). **Whether the Play services provider serves Google Sans Flex/Code today is UNVERIFIED**
(no GMS device). Files in google/fonts (from METADATA.pb): `ofl/googlesansflex/GoogleSansFlex[ROND,opsz,slnt,wdth,wght].ttf`
(about 3.9 MB), `ofl/googlesanscode/GoogleSansCode[wght].ttf` + `GoogleSansCode-Italic[wght].ttf`,
`ofl/googlesans/GoogleSans[GRAD,opsz,wght].ttf` + `GoogleSans-Italic[GRAD,opsz,wght].ttf`.

### 10.2 Config A code (ui-text-google-fonts 1.11.4; VERIFIED compile)

Only `Font(googleFont: GoogleFont, fontProvider: GoogleFont.Provider, weight: FontWeight = Normal, style: FontStyle = Normal)`
exists; it needs the cert arrays (Appendix C).

```kotlin
val GoogleFontsProvider = GoogleFont.Provider(
    providerAuthority = "com.google.android.gms.fonts",
    providerPackage = "com.google.android.gms",
    certificates = R.array.com_google_android_gms_fonts_certs,
)
private val GoogleSansFlex = GoogleFont("Google Sans Flex")
private val GoogleSansCode = GoogleFont("Google Sans Code")

// Each weight is its own fallback chain: entries with the same weight/style are tried in order,
// then the platform default.
val BrandFontFamily = FontFamily(
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.Normal),
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.Medium),
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.SemiBold),
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.Bold),
)
val CodeFontFamily = FontFamily(
    Font(googleFont = GoogleSansCode, fontProvider = GoogleFontsProvider, weight = FontWeight.Normal),
    Font(googleFont = GoogleSansCode, fontProvider = GoogleFontsProvider, weight = FontWeight.Medium),
)
```

Recommended production chain per weight (DESIGN.md: Google Sans Flex else default; JetBrains Mono for code).
Compiled and lint-clean on Config A (`app/src/main/java/dev/baton/probe/ui/FontChainProbe.kt`):

```kotlin
package dev.baton.probe.ui

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.googlefonts.Font
import androidx.compose.ui.text.googlefonts.GoogleFont

/** Same weight listed twice = fallback chain: Google Sans Flex first, Roboto Flex (in the Android catalog) second. */
val BrandFallbackFamily = FontFamily(
    Font(GoogleFont("Google Sans Flex"), GoogleFontsProvider, FontWeight.Normal),
    Font(GoogleFont("Roboto Flex"), GoogleFontsProvider, FontWeight.Normal),
    Font(GoogleFont("Google Sans Flex"), GoogleFontsProvider, FontWeight.Medium),
    Font(GoogleFont("Roboto Flex"), GoogleFontsProvider, FontWeight.Medium),
)

val CodeFallbackFamily = FontFamily(
    Font(GoogleFont("JetBrains Mono"), GoogleFontsProvider, FontWeight.Normal),
    Font(GoogleFont("JetBrains Mono"), GoogleFontsProvider, FontWeight.Medium),
)
```

Optional bundled OFL fallback as the last entry per weight (NOT compiled: no TTF was added to the probe):
`Font(R.font.google_sans_flex, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400)))`
(`androidx.compose.ui.text.font.Font`, not the googlefonts one). In Config B drop `GoogleFontsProvider`
and use the provider-less overload from 10.3 for each entry.

`Font(resId: Int, weight: FontWeight = Normal, style: FontStyle = Normal, loadingStrategy: FontLoadingStrategy = Blocking, variationSettings: FontVariation.Settings = Settings(weight, style))`
exists in ui-text 1.11.4 (VERIFIED `javap`); variable settings apply on API 26+ (minSdk 26).
Bundling: rename to `res/font/google_sans_flex.ttf` (lowercase, no brackets), ship the OFL text in the
app's licenses screen; about 3.9 MB unsubsetted (subsetting with fonttools `pyftsubset` is possible,
size UNVERIFIED). The bundled-font chain was not compiled in the probe (no TTF added).

Debugging: `createFontFamilyResolver(LocalContext.current, CoroutineExceptionHandler { _, t -> Log.e(...) })`
provided through `LocalFontFamilyResolver`, and `GoogleFontsProvider.isAvailableOnDevice(context)`
(`@WorkerThread`; throws IllegalStateException if the provider exists but certs do not match).

### 10.3 Config B code (ui-text-google-fonts 1.13.1; VERIFIED compile and lint-clean)

New public API (VERIFIED from `-sources.jar` and `javap`):

```kotlin
// Uses the library's own GMS provider + bundled R.array.com_google_android_gms_fonts_certs.
public fun Font(
    googleFont: GoogleFont,
    weight: FontWeight = FontWeight.Normal,
    style: FontStyle = FontStyle.Normal,
    variationSettings: FontVariation.Settings = FontVariation.Settings(weight, style),
): Font
public fun Font(
    googleFont: GoogleFont,
    fontProvider: GoogleFont.Provider,
    weight: FontWeight = FontWeight.Normal,
    style: FontStyle = FontStyle.Normal,
    variationSettings: FontVariation.Settings = FontVariation.Settings(),
): Font
// The old 4-parameter (googleFont, fontProvider, weight, style) overload is DeprecationLevel.HIDDEN.
```

Variation settings are forwarded to the provider through `androidx.core.provider.FontRequest(..., variationSettings: String)`
(core 1.19). Provider-side support for variable axes is UNVERIFIED (docs still say unsupported).

```kotlin
private val GoogleSansFlex = GoogleFont("Google Sans Flex")
private val GoogleSansCode = GoogleFont("Google Sans Code")

/** Google Sans Flex axes: wght 1..1000, wdth 25..151, opsz 1..144, slnt -10..0, ROND 0..100. */
private fun flex(weight: FontWeight, width: Float = 100f, round: Float = 0f) = Font(
    googleFont = GoogleSansFlex,
    weight = weight,
    variationSettings = FontVariation.Settings(
        FontVariation.weight(weight.weight),
        FontVariation.width(width),
        FontVariation.Setting("ROND", round),
    ),
)

val BrandFontFamily = FontFamily(
    flex(FontWeight.Normal),
    flex(FontWeight.Medium, round = 30f),
    flex(FontWeight.SemiBold, round = 60f),
    flex(FontWeight.Bold, width = 110f, round = 100f),
)

val CodeFontFamily = FontFamily(
    Font(googleFont = GoogleSansCode, weight = FontWeight.Normal),
    Font(googleFont = GoogleSansCode, weight = FontWeight.Medium),
)
```

Pixel-only idea (UNVERIFIED): Pixel system images register Google Sans families in
`/product/etc/fonts_customization.xml`; `FontFamily(Typeface.create("<family-name>", Typeface.NORMAL))`
returns the default typeface if the name is unknown. Check the exact names on the device with
`adb shell cat /product/etc/fonts_customization.xml` before relying on it.

### 10.4 Typography wiring (VERIFIED compile)

`Typography()` copied with `fontFamily = BrandFontFamily` for all 15 baseline and 15 `*Emphasized` styles,
passed to `MaterialExpressiveTheme(typography = ...)` (Appendix B).

---

## 11. Haptics APIs in these SDKs (VERIFIED api-versions; device support UNVERIFIED)

| API | Since |
|---|---|
| `Vibrator.areEnvelopeEffectsSupported()`, `getEnvelopeEffectInfo()` (`android.os.vibrator.VibratorEnvelopeEffectInfo`: `getMaxSize(): Int`, `getMaxDurationMillis(): Long`, `getMinControlPointDurationMillis(): Long`, `getMaxControlPointDurationMillis(): Long`), `getFrequencyProfile()` (`android.os.vibrator.VibratorFrequencyProfile`: `getMinFrequencyHz()`, `getMaxFrequencyHz()`, `getMaxOutputAccelerationGs()`, `getFrequencyRange(float minOutputAccelerationGs): Range<Float>`, `getOutputAccelerationGs(float frequencyHz)`, `getFrequenciesOutputAcceleration(): SparseArray<Float>`) | 36 |
| `VibrationEffect.BasicEnvelopeBuilder` (`setInitialSharpness(float)`, `addControlPoint(intensity: Float, sharpness: Float, durationMillis: Long)`, `build()`) | 36 |
| `VibrationEffect.WaveformEnvelopeBuilder` (`setInitialFrequencyHz(float)`, `addControlPoint(amplitude: Float, frequencyHz: Float, durationMillis: Long)`) | 36 |
| `VibrationEffect.createRepeatingEffect(effect)`, `createRepeatingEffect(preamble, repeating)`; `Composition.addPrimitive(primitiveId, scale, delay, delayType)` + `DELAY_TYPE_PAUSE`/`DELAY_TYPE_RELATIVE_START_OFFSET` | 36 |
| `android.os.vibrator.HapticFeedbackRequest` (+ `Builder(feedbackConstant).setFlags().setUsage()`), `View.performHapticFeedback(HapticFeedbackRequest)`, `VibrationAttributes.USAGE_GESTURE_INPUT` | 36.1 |
| `VibrationEffect.Builder` (`addEnvelope`, `addEvents`, `addPreset`, `setRepeatingEffect`), `VibrationEffect.Envelope.create(Basic/WaveformEnvelopeBuilder)`, `VibrationEffect.Preset.create(id[, scale])` with `PRESET_CLICK/TICK/LOW_TICK`, `VibrationEffect.parseFromXml(InputStream)`, `getEvents()`, `Vibrator.isPresetSupported(int)`, `getPresetDuration(int)` | **37.2** (Config B only) |

Composition primitives: CLICK=1, THUD=2, SPIN=3, QUICK_RISE=4, SLOW_RISE=5, QUICK_FALL=6, TICK=7, LOW_TICK=8.
Compiled probe (Config A and B), file `Haptics.kt`:

```kotlin
package dev.baton.probe

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.RequiresApi

object Haptics {
    private fun vibrator(context: Context): Vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }

    fun approvalTick(context: Context) {
        val v = vibrator(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && v.areEnvelopeEffectsSupported()) {
            v.vibrate(envelope())
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)
        ) {
            v.vibrate(
                VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.6f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1f, 40)
                    .compose()
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } else {
            v.vibrate(VibrationEffect.createOneShot(30L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun envelope(): VibrationEffect =
        VibrationEffect.BasicEnvelopeBuilder()
            .setInitialSharpness(0.3f)
            .addControlPoint(1.0f, 0.8f, 60L)   // intensity, sharpness, durationMillis
            .addControlPoint(0.0f, 1.0f, 80L)
            .build()
}
```

---

## 12. Other components (VERIFIED compile unless noted)

* **Google code scanner** (`play-services-code-scanner` 16.1.0, library minSdk 23): no camera permission
  needed (scanning runs in Play services); manifest meta-data `com.google.mlkit.vision.DEPENDENCIES` =
  `barcode_ui` for install-time module download, otherwise downloaded on first use; `enableAutoZoom()`
  needs 16.1.0+. Errors arrive in `addOnFailureListener` (module not available, no GMS).

```kotlin
val options = GmsBarcodeScannerOptions.Builder()
    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
    .enableAutoZoom()
    .build()
GmsBarcodeScanning.getClient(context, options)
    .startScan()
    .addOnSuccessListener { barcode -> /* barcode.rawValue = "baton://pair?v=1&..." */ }
    .addOnCanceledListener { }
    .addOnFailureListener { e -> /* fall back to manual code entry (XXXX-XXXX) */ }
```

  Also register the `baton://pair` deep link (intent-filter `<data android:scheme="baton" android:host="pair"/>`)
  so the camera app or a link can hand the payload to Baton (not compiled in the probe).

* **Navigation 3** (1.2.2 + `lifecycle-viewmodel-navigation3`):

```kotlin
@Serializable data object MachinesKey : NavKey
@Serializable data class SessionKey(val machineId: String, val sessionId: String) : NavKey

@Composable
fun BatonNavHost() {
    val backStack = rememberNavBackStack(MachinesKey)
    NavDisplay(
        backStack = backStack,
        onBack = { backStack.removeLastOrNull() },
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            entry<MachinesKey> { Text("Machines") }
            entry<SessionKey> { key -> Text("Session ${key.sessionId} on ${key.machineId}") }
        },
    )
}
// imports: androidx.navigation3.runtime.{NavKey, entryProvider, rememberNavBackStack, rememberSaveableStateHolderNavEntryDecorator},
// androidx.navigation3.ui.NavDisplay, androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
```

* **Glance widget** (1.2.0):

```kotlin
package dev.baton.probe

import android.content.Context
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Column
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.text.Text
import androidx.glance.text.TextStyle

class SessionsWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            GlanceTheme {
                Column(modifier = GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).padding(12.dp)) {
                    Text("Baton", style = TextStyle(color = GlanceTheme.colors.onSurface))
                    Text("2 sessions working", style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant))
                }
            }
        }
    }
}
class SessionsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SessionsWidget()
}
```

* **Splash**: `installSplashScreen()` before `super.onCreate()`, activity theme `Theme.BatonProbe.Starting` (4.8).
* **Edge-to-edge**: `enableEdgeToEdge()` (activity 1.13.0). Edge-to-edge is enforced for targetSdk 35+
  and Android 16 removed the opt-out attribute (platform behavior changes; not re-checked in this session),
  so handle insets everywhere (Scaffold does it for its slots).
* **DataStore** 1.3.0 preferences: dependency only (not exercised). Store the per-machine pin + token
  there or, better, encrypt the token with an Android Keystore key (not covered here).
* **Application**: `class BatonProbeApp : Application() { override fun onCreate() { super.onCreate(); LiveUpdates.createChannels(this) } }`.

---

## 13. Verification log

| Step | Config A | Config B |
|---|---|---|
| `./gradlew --version` | Gradle 9.3.1, launcher JVM 17.0.20 | Gradle 9.8.2 (downloaded by wrapper) |
| `buildEnvironment` | AGP 9.1.1, `kotlin-gradle-plugin:2.2.10 -> 2.4.21` | AGP 9.5.3, `kotlin-gradle-plugin:2.2.10 -> 2.5.0` |
| `:app:assembleDebug` | BUILD SUCCESSFUL (first run 55 s); APK 17,866,153 B | BUILD SUCCESSFUL (first run 1 m 3 s incl. platform install); APK 17,952,271 B |
| `:app:assembleRelease` (R8) | OK, 1,822,679 B | OK, 1,849,751 B |
| `:app:lintDebug` | 0 errors (after guarding `createPredefined`); warnings only (6.5) | 0 errors; warnings only |
| `aapt2 dump badging` | compileSdkVersion 36, targetSdk 36 | compileSdkVersion 37, targetSdk 36 |
| Kotlin warnings | none | none after replacing bare `runCatching` |
| `:app:testDebugUnitTest` (Frames codec, 9.10) | 5 tests, 0 failures (BUILD SUCCESSFUL in 27 s) | 5 tests, 0 failures (27 s) |
| Extra compile + lint checks | `FontChainProbe.kt` (10.2): OK | `MetricProbe.kt` (8.5): 2 `NewApi` errors without `@RequiresApi(37)`, OK with it |
| Device/emulator run | not done (no GMS image) | not done |

Commands: `cd <probe> && ./gradlew :app:assembleDebug :app:assembleRelease :app:lintDebug --console=plain`,
`./gradlew :app:dependencies --configuration debugRuntimeClasspath`, `./gradlew buildEnvironment`.
Config B used `sdk.dir` pointing at a scratch SDK (symlinked build-tools/platform-tools from the user's SDK,
platform 37.2 installed into the scratch dir; the user's SDK was not modified).

---

## 14. UNVERIFIED / open items

1. All runtime behavior on a Pixel: promotion (`FLAG_PROMOTED_ONGOING`), chip rendering, LOW-importance
   channel promotion, FGS survival in Doze, code scanner, downloadable fonts.
2. Google Sans Flex / Google Sans Code through the Play services font provider; variable axes via the
   provider (Compose 1.13 API exists, docs say unsupported).
3. Promotion on API 36.0 devices via the raw `android.requestPromotedOngoing` extra.
4. Local Network Protection treatment of Tailscale (VPN) vs LAN when targetSdk becomes 37.
5. Play policy acceptance of `connectedDevice` for this use and of the pinning trust manager (only
   relevant if published on Play).
6. KGP 2.5.0 + AGP 9.5.3 is outside JetBrains' tested matrix (builds cleanly).
7. Which Android version the user's Pixel runs (decides whether MetricStyle/semantic styles matter now).
8. Pixel system font family names for the `Typeface.create` trick.
9. On-screen meaning of `MetricStyle.setCriticalMetric` and which clock the `long` overloads of
   `Metric.TimeDifference.forTimer/forStopwatch` expect (signatures are verified, semantics are not).
10. The bundled-TTF fallback line in 10.2 and the small inline snippets in 12 that are not from probe
    files (deep-link intent-filter) were not compiled; every block labeled as probe code was compiled.

---

## 15. Sources

* maven.google.com / dl.google.com `maven-metadata.xml`, POMs, `.module`, AARs, `-sources.jar` for every
  artifact in section 2 (fetched 2026-12-11); Maven Central for kotlinx, okhttp, Kotlin plugins.
* `com.android.tools:common` (SdkConstants), `com.android.tools.build:builder` 9.1.1/9.5.3
  (`ToolsRevisionUtils`: MIN_BUILD_TOOLS_REV 36.0.0, MAX_RECOMMENDED_COMPILE_SDK_VERSION 37.0 / 37.2),
  `com.android.tools.build:gradle:9.5.3` (`BooleanOption`: `android.builder.sdkDownload`, `android.builtInKotlin`, `android.newDsl`).
* dl.google.com/android/repository/repository2-3.xml (SDK packages), platform-37.2_r02.zip
  (`android.jar`, `data/api-versions.xml`), local android-36.1 platform.
* services.gradle.org/versions/all and `gradle-9.8.2-bin.zip.sha256`.
* kotlinlang.org Gradle/AGP compatibility table; AGP 9.x release notes (developer.android.com/build/releases).
* developer.android.com/develop/ui/views/notifications/live-update
* developer.android.com/reference/android/Manifest.permission (POST_PROMOTED_NOTIFICATIONS normal|appops;
  ACCESS_LOCAL_NETWORK dangerous; FOREGROUND_SERVICE_CONNECTED_DEVICE normal|instant)
* developer.android.com/develop/background-work/services/fgs/service-types
* developer.android.com/topic/performance/power/power-details
* developer.android.com/develop/ui/compose/text/fonts
* developers.google.com/ml-kit/vision/barcode-scanning/code-scanner
* fonts.google.com/metadata/fonts; fonts.gstatic.com/s/a/directory.xml (version 28); github.com/google/fonts (METADATA.pb, OFL)
* Font certificates: github.com/android/compose-samples (JetLagged/Jetchat `values-v23/font_certs.xml`),
  github.com/googlesamples/android-DownloadableFonts, github.com/android/user-interface-samples (identical certs).
* github.com/android/platform-samples/tree/main/samples/user-interface/live-updates

---

## Appendix A: `MainActivity.kt` (compiled unchanged on Config A and Config B)

```kotlin
@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.baton.probe

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonMenu
import androidx.compose.material3.FloatingActionButtonMenuItem
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleFloatingActionButton
import androidx.compose.material3.ToggleFloatingActionButtonDefaults.animateIcon
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.baton.probe.ui.BatonTheme
import dev.baton.probe.ui.CodeFontFamily

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { BatonTheme { ProbeScreen() } }
    }
}

private data class FakeSession(val title: String, val agent: String, val working: Boolean, val progress: Float)

private val fakeSessions = listOf(
    FakeSession("refactor-auth", "Claude Code", working = true, progress = 0.42f),
    FakeSession("fix-flaky-tests", "Codex", working = true, progress = 0.8f),
    FakeSession("docs-pass", "Claude Code", working = false, progress = 1f),
)

@Composable
private fun ProbeScreen() {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var toolbarExpanded by rememberSaveable { mutableStateOf(true) }
    var fabMenuExpanded by rememberSaveable { mutableStateOf(false) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) LiveUpdates.postAgentProgress(context, step = 3, totalSteps = 7)
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Baton") },
                subtitle = { Text("3 machines · 5 sessions") },
                actions = {
                    IconButton(onClick = { startScan(context) }) {
                        Icon(Icons.Filled.Search, contentDescription = "Pair a machine")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        bottomBar = {
            ShortNavigationBar {
                listOf("Sessions" to Icons.Filled.Home, "Alerts" to Icons.Filled.Notifications, "Settings" to Icons.Filled.Settings)
                    .forEachIndexed { index, (label, icon) ->
                        ShortNavigationBarItem(
                            selected = selectedTab == index,
                            onClick = {
                                selectedTab = index
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            },
                            icon = { Icon(icon, contentDescription = null) },
                            label = { Text(label) },
                        )
                    }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item { AgentFilter() }
                items(fakeSessions) { session -> SessionCard(session) }
                item {
                    ApproveSplitButton(
                        onApprove = {
                            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            val granted = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
                                context, Manifest.permission.POST_NOTIFICATIONS
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) LiveUpdates.postAgentProgress(context, step = 3, totalSteps = 7)
                            else notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        },
                        onOpenPromotionSettings = { openPromotionSettings(context) },
                    )
                }
                item { Spacer(Modifier.height(96.dp)) }
            }

            HorizontalFloatingToolbar(
                expanded = toolbarExpanded,
                floatingActionButton = {
                    FloatingToolbarDefaults.VibrantFloatingActionButton(onClick = {
                        toolbarExpanded = !toolbarExpanded
                        BridgeConnectionService.start(context)
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = "New session")
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -FloatingToolbarDefaults.ScreenOffset),
                colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            ) {
                IconButton(onClick = { }) { Icon(Icons.Filled.PlayArrow, contentDescription = "Resume") }
                IconButton(onClick = { }) { Icon(Icons.Filled.Refresh, contentDescription = "Refresh") }
                IconButton(onClick = { }) { Icon(Icons.Filled.Close, contentDescription = "Interrupt") }
            }

            FloatingActionButtonMenu(
                expanded = fabMenuExpanded,
                modifier = Modifier.align(Alignment.BottomEnd),
                button = {
                    ToggleFloatingActionButton(
                        checked = fabMenuExpanded,
                        onCheckedChange = { fabMenuExpanded = it },
                        modifier = Modifier.semantics { contentDescription = "Quick actions" },
                    ) {
                        val icon = if (checkedProgress > 0.5f) Icons.Filled.Close else Icons.Filled.Add
                        Icon(icon, contentDescription = null, modifier = Modifier.animateIcon({ checkedProgress }))
                    }
                },
            ) {
                FloatingActionButtonMenuItem(
                    onClick = { fabMenuExpanded = false },
                    text = { Text("Start Claude Code") },
                    icon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                )
                FloatingActionButtonMenuItem(
                    onClick = { fabMenuExpanded = false },
                    text = { Text("Start Codex") },
                    icon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                )
            }
        }
    }
}

@Composable
private fun AgentFilter() {
    val haptics = LocalHapticFeedback.current
    val options = listOf("All", "Claude", "Codex")
    var selected by rememberSaveable { mutableIntStateOf(0) }
    // Non-deprecated overload: content is a (non-composable) ButtonGroupScope DSL, overflow goes to a menu.
    ButtonGroup(
        overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        options.forEachIndexed { index, label ->
            customItem(
                buttonGroupContent = {
                    ToggleButton(
                        checked = selected == index,
                        onCheckedChange = {
                            selected = index
                            haptics.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                        },
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                    ) {
                        if (selected == index) Icon(Icons.Filled.Check, contentDescription = null)
                        Text(label)
                    }
                },
                menuContent = { menuState ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { selected = index; menuState.dismiss() })
                },
            )
        }
    }
}

@Composable
private fun SessionCard(session: FakeSession) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            // Expressive shape (RoundedPolygon -> Shape) used as an avatar container.
            Box(
                Modifier
                    .size(48.dp)
                    .clip(MaterialShapes.Cookie9Sided.toShape())
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(session.agent.take(1), style = MaterialTheme.typography.titleMediumEmphasized)
            }
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                Text(session.title, style = MaterialTheme.typography.titleMedium)
                Text(session.agent, style = MaterialTheme.typography.bodySmall, fontFamily = CodeFontFamily)
                Spacer(Modifier.height(8.dp))
                LinearWavyProgressIndicator(progress = { session.progress }, modifier = Modifier.fillMaxWidth())
            }
            if (session.working) {
                if (session.agent == "Codex") ContainedLoadingIndicator() else LoadingIndicator()
            } else {
                var p by remember { mutableFloatStateOf(1f) }
                LoadingIndicator(progress = { p })
            }
        }
    }
}

@Composable
private fun ApproveSplitButton(onApprove: () -> Unit, onOpenPromotionSettings: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        SplitButtonLayout(
            leadingButton = {
                SplitButtonDefaults.LeadingButton(onClick = onApprove) {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(SplitButtonDefaults.LeadingIconSize))
                    Spacer(Modifier.size(8.dp))
                    Text("Approve + post Live Update")
                }
            },
            trailingButton = {
                SplitButtonDefaults.TrailingButton(
                    checked = menuOpen,
                    onCheckedChange = { menuOpen = it },
                ) {
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "More approval options")
                }
            },
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(text = { Text("Live Update settings") }, onClick = { menuOpen = false; onOpenPromotionSettings() })
        }
    }
}

private fun startScan(context: android.content.Context) {
    val options = GmsBarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .enableAutoZoom()
        .build()
    GmsBarcodeScanning.getClient(context, options)
        .startScan()
        .addOnSuccessListener { barcode -> Toast.makeText(context, "Pairing payload: ${barcode.rawValue?.take(24)}", Toast.LENGTH_SHORT).show() }
        .addOnCanceledListener { }
        .addOnFailureListener { e -> Toast.makeText(context, "Scanner unavailable: ${e.message}", Toast.LENGTH_SHORT).show() }
}

private fun openPromotionSettings(context: android.content.Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
```

## Appendix B: `ui/Theme.kt` (Config A; Config B replaces the font block with 10.3)

```kotlin
package dev.baton.probe.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.googlefonts.Font
import androidx.compose.ui.text.googlefonts.GoogleFont
import dev.baton.probe.R

val GoogleFontsProvider = GoogleFont.Provider(
    providerAuthority = "com.google.android.gms.fonts",
    providerPackage = "com.google.android.gms",
    certificates = R.array.com_google_android_gms_fonts_certs,
)

private val GoogleSansFlex = GoogleFont("Google Sans Flex")
private val GoogleSansCode = GoogleFont("Google Sans Code")

val BrandFontFamily = FontFamily(
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.Normal),
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.Medium),
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.SemiBold),
    Font(googleFont = GoogleSansFlex, fontProvider = GoogleFontsProvider, weight = FontWeight.Bold),
)

val CodeFontFamily = FontFamily(
    Font(googleFont = GoogleSansCode, fontProvider = GoogleFontsProvider, weight = FontWeight.Normal),
    Font(googleFont = GoogleSansCode, fontProvider = GoogleFontsProvider, weight = FontWeight.Medium),
)

private fun TextStyle.brand() = copy(fontFamily = BrandFontFamily)

private val Base = Typography()

/** M3 type scale (incl. the Expressive "Emphasized" styles) re-skinned with the brand family. */
val BatonTypography = Typography(
    displayLarge = Base.displayLarge.brand(),
    displayMedium = Base.displayMedium.brand(),
    displaySmall = Base.displaySmall.brand(),
    headlineLarge = Base.headlineLarge.brand(),
    headlineMedium = Base.headlineMedium.brand(),
    headlineSmall = Base.headlineSmall.brand(),
    titleLarge = Base.titleLarge.brand(),
    titleMedium = Base.titleMedium.brand(),
    titleSmall = Base.titleSmall.brand(),
    bodyLarge = Base.bodyLarge.brand(),
    bodyMedium = Base.bodyMedium.brand(),
    bodySmall = Base.bodySmall.brand(),
    labelLarge = Base.labelLarge.brand(),
    labelMedium = Base.labelMedium.brand(),
    labelSmall = Base.labelSmall.brand(),
    displayLargeEmphasized = Base.displayLargeEmphasized.brand(),
    displayMediumEmphasized = Base.displayMediumEmphasized.brand(),
    displaySmallEmphasized = Base.displaySmallEmphasized.brand(),
    headlineLargeEmphasized = Base.headlineLargeEmphasized.brand(),
    headlineMediumEmphasized = Base.headlineMediumEmphasized.brand(),
    headlineSmallEmphasized = Base.headlineSmallEmphasized.brand(),
    titleLargeEmphasized = Base.titleLargeEmphasized.brand(),
    titleMediumEmphasized = Base.titleMediumEmphasized.brand(),
    titleSmallEmphasized = Base.titleSmallEmphasized.brand(),
    bodyLargeEmphasized = Base.bodyLargeEmphasized.brand(),
    bodyMediumEmphasized = Base.bodyMediumEmphasized.brand(),
    bodySmallEmphasized = Base.bodySmallEmphasized.brand(),
    labelLargeEmphasized = Base.labelLargeEmphasized.brand(),
    labelMediumEmphasized = Base.labelMediumEmphasized.brand(),
    labelSmallEmphasized = Base.labelSmallEmphasized.brand(),
)

@Composable
fun BatonTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme: ColorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        darkTheme -> darkColorScheme()
        else -> expressiveLightColorScheme()
    }
    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        typography = BatonTypography,
        content = content,
    )
}
```

## Appendix C: `res/values/font_certs.xml` (Config A only)

Identical in compose-samples (JetLagged `values-v23`), googlesamples/android-DownloadableFonts and
android/user-interface-samples (Apache-2.0), and byte-identical to the arrays bundled in
`ui-text-google-fonts` 1.13.x.

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- Copyright 2022 The Android Open Source Project. Licensed under the Apache License, Version 2.0. -->
<resources xmlns:tools="http://schemas.android.com/tools" tools:ignore="Typos">
    <array name="com_google_android_gms_fonts_certs">
        <item>@array/com_google_android_gms_fonts_certs_dev</item>
        <item>@array/com_google_android_gms_fonts_certs_prod</item>
    </array>
    <string-array name="com_google_android_gms_fonts_certs_dev">
        <item>
            MIIEqDCCA5CgAwIBAgIJANWFuGx90071MA0GCSqGSIb3DQEBBAUAMIGUMQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEQMA4GA1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDEiMCAGCSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbTAeFw0wODA0MTUyMzM2NTZaFw0zNTA5MDEyMzM2NTZaMIGUMQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEQMA4GA1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDEiMCAGCSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbTCCASAwDQYJKoZIhvcNAQEBBQADggENADCCAQgCggEBANbOLggKv+IxTdGNs8/TGFy0PTP6DHThvbbR24kT9ixcOd9W+EaBPWW+wPPKQmsHxajtWjmQwWfna8mZuSeJS48LIgAZlKkpFeVyxW0qMBujb8X8ETrWy550NaFtI6t9+u7hZeTfHwqNvacKhp1RbE6dBRGWynwMVX8XW8N1+UjFaq6GCJukT4qmpN2afb8sCjUigq0GuMwYXrFVee74bQgLHWGJwPmvmLHC69EH6kWr22ijx4OKXlSIx2xT1AsSHee70w5iDBiK4aph27yH3TxkXy9V89TDdexAcKk/cVHYNnDBapcavl7y0RiQ4biu8ymM8Ga/nmzhRKya6G0cGw8CAQOjgfwwgfkwHQYDVR0OBBYEFI0cxb6VTEM8YYY6FbBMvAPyT+CyMIHJBgNVHSMEgcEwgb6AFI0cxb6VTEM8YYY6FbBMvAPyT+CyoYGapIGXMIGUMQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEQMA4GA1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDEiMCAGCSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbYIJANWFuGx90071MAwGA1UdEwQFMAMBAf8wDQYJKoZIhvcNAQEEBQADggEBABnTDPEF+3iSP0wNfdIjIz1AlnrPzgAIHVvXxunW7SBrDhEglQZBbKJEk5kT0mtKoOD1JMrSu1xuTKEBahWRbqHsXclaXjoBADb0kkjVEJu/Lh5hgYZnOjvlba8Ld7HCKePCVePoTJBdI4fvugnL8TsgK05aIskyY0hKI9L8KfqfGTl1lzOv2KoWD0KWwtAWPoGChZxmQ+nBli+gwYMzM1vAkP+aayLe0a1EQimlOalO762r0GXO0ks+UeXde2Z4e+8S/pf7pITEI/tP+MxJTALw9QUWEv9lKTk+jkbqxbsh8nfBUapfKqYn0eidpwq2AzVp3juYl7//fKnaPhJD9gs=
        </item>
    </string-array>
    <string-array name="com_google_android_gms_fonts_certs_prod">
        <item>
            MIIEQzCCAyugAwIBAgIJAMLgh0ZkSjCNMA0GCSqGSIb3DQEBBAUAMHQxCzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1Nb3VudGFpbiBWaWV3MRQwEgYDVQQKEwtHb29nbGUgSW5jLjEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDAeFw0wODA4MjEyMzEzMzRaFw0zNjAxMDcyMzEzMzRaMHQxCzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1Nb3VudGFpbiBWaWV3MRQwEgYDVQQKEwtHb29nbGUgSW5jLjEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDCCASAwDQYJKoZIhvcNAQEBBQADggENADCCAQgCggEBAKtWLgDYO6IIrgqWbxJOKdoR8qtW0I9Y4sypEwPpt1TTcvZApxsdyxMJZ2JORland2qSGT2y5b+3JKkedxiLDmpHpDsz2WCbdxgxRczfey5YZnTJ4VZbH0xqWVW/8lGmPav5xVwnIiJS6HXk+BVKZF+JcWjAsb/GEuq/eFdpuzSqeYTcfi6idkyugwfYwXFU1+5fZKUaRKYCwkkFQVfcAs1fXA5V+++FGfvjJ/CxURaSxaBvGdGDhfXE28LWuT9ozCl5xw4Yq5OGazvV24mZVSoOO0yZ31j7kYvtwYK6NeADwbSxDdJEqO4k//0zOHKrUiGYXtqw/A0LFFtqoZKFjnkCAQOjgdkwgdYwHQYDVR0OBBYEFMd9jMIhF1Ylmn/Tgt9r45jk14alMIGmBgNVHSMEgZ4wgZuAFMd9jMIhF1Ylmn/Tgt9r45jk14aloXikdjB0MQswCQYDVQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEUMBIGA1UEChMLR29vZ2xlIEluYy4xEDAOBgNVBAsTB0FuZHJvaWQxEDAOBgNVBAMTB0FuZHJvaWSCCQDC4IdGZEowjTAMBgNVHRMEBTADAQH/MA0GCSqGSIb3DQEBBAUAA4IBAQBt0lLO74UwLDYKqs6Tm8/yzKkEu116FmH4rkaymUIE0P9KaMftGlMexFlaYjzmB2OxZyl6euNXEsQH8gjwyxCUKRJNexBiGcCEyj6z+a1fuHHvkiaai+KL8W1EyNmgjmyy8AW7P+LLlkR+ho5zEHatRbM/YAnqGcFh5iZBqpknHf1SKMXFh4dd239FJ1jWYfbMDMy3NS5CTMQ2XFI1MvcyUTdZPErjQfTbQe3aDQsQcafEQPD+nqActifKZ0Np0IS9L9kR/wbNvyz6ENwPiTrjV2KRkEjH78ZMcUQXg0L3BYHJ3lc69Vs5Ddf9uUGGMYldX3WfMBEmh/9iFBDAaTCK
        </item>
    </string-array>
</resources>
```
