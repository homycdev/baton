package com.homycdev.baton.ui.screens.pair

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Password
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.graphics.shapes.Morph
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.DEFAULT_PORT
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.screens.machines.BridgeSetup
import com.homycdev.baton.ui.screens.machines.CommandChip
import com.homycdev.baton.ui.screens.machines.MorphingShape
import com.homycdev.baton.ui.screens.machines.SetupSteps
import com.homycdev.baton.ui.screens.machines.drawMorph
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.screens.machines.routeLabel
import com.homycdev.baton.ui.screens.offline.PhoneConnectivity
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

private enum class PairStep { Intro, Manual, Review, Progress, Success, Failed }

private data class PairView(val phase: PairPhase, val manual: Boolean) {
    val step: PairStep
        get() = when (phase) {
            PairPhase.Idle, is PairPhase.Confirm -> if (manual) PairStep.Manual else PairStep.Intro
            is PairPhase.ReviewLink -> PairStep.Review
            is PairPhase.Probing, is PairPhase.Pairing -> PairStep.Progress
            is PairPhase.Success -> PairStep.Success
            is PairPhase.Failed -> PairStep.Failed
        }
}

/**
 * Pair a computer: scan the bridge's QR code (Google code scanner, no camera permission), or enter
 * address + code and confirm the certificate fingerprint. Opened with [initialLink] (a link from
 * another app, a web page or the system camera) it first shows what the link would pair with, and
 * pairs only after the user checked it. Demo mode stays on until a pairing succeeds.
 *
 * After a success, [onStartSession] (when given) offers "Start a session on <computer>".
 */
@Composable
fun PairScreen(
    /** A `baton://pair?...` link from a deep link / QR scan, if the screen was opened with one. */
    initialLink: String?,
    onDone: () -> Unit,
    onBack: () -> Unit,
    onStartSession: ((machineId: String) -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val instanceId = rememberSaveable { UUID.randomUUID().toString() }
    val flows: PairFlows = viewModel(key = "baton.pair.flows") { PairFlows() }
    val appContext = context.applicationContext
    val flow = remember(instanceId) {
        flows.get(instanceId, container.repository, container.settings) { PhoneConnectivity.isOnlineNow(appContext) }
    }
    DisposableEffect(flows, instanceId) {
        onDispose { if (activity?.isChangingConfigurations != true) flows.release(instanceId) }
    }
    val phase by flow.phase.collectAsStateWithLifecycle()
    val settings by container.settings.settings.collectAsStateWithLifecycle()

    var manual by rememberSaveable { mutableStateOf(false) }
    var hostText by rememberSaveable { mutableStateOf("") }
    var portText by rememberSaveable { mutableStateOf(DEFAULT_PORT.toString()) }
    var code by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    var scanning by remember { mutableStateOf(false) }

    fun finish() {
        if (flow.finished) return
        flow.finished = true
        onDone()
    }

    LaunchedEffect(flow) {
        if (initialLink != null && !flow.initialLinkHandled) {
            flow.initialLinkHandled = true
            val link = PairingLink.parse(initialLink)
            // Anything can open a baton:// link: show what it would pair with before sending the code.
            if (link != null) flow.review(link, external = true) else flow.fail(invalidLinkProblem(), manual = false)
        }
    }
    LaunchedEffect(phase) {
        if (flow.announced === phase) return@LaunchedEffect
        flow.announced = phase
        when (phase) {
            is PairPhase.Success -> haptics.play(HapticSignature.Approve)
            is PairPhase.Failed -> haptics.play(HapticSignature.Alarm)
            else -> Unit
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { scanning = false }

    fun showScannerProblem(error: Exception) {
        val errorCode = (error as? MlKitException)?.errorCode
        if (errorCode == MlKitException.CODE_SCANNER_CANCELLED || errorCode == MlKitException.CODE_SCANNER_TASK_IN_PROGRESS) return
        val text = when (errorCode) {
            MlKitException.CODE_SCANNER_UNAVAILABLE, MlKitException.UNAVAILABLE ->
                "The QR scanner isn't ready yet. Google Play services may still be downloading it. Try again in a minute, or enter the code."
            MlKitException.CODE_SCANNER_GOOGLE_PLAY_SERVICES_VERSION_TOO_OLD ->
                "Update Google Play services to scan QR codes, or enter the code instead."
            else -> "Couldn't open the QR scanner. Enter the code instead."
        }
        haptics.play(HapticSignature.Alarm)
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar(text, actionLabel = "Enter code", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) {
                flow.reset()
                manual = true
            }
        }
    }

    fun startScan() {
        if (scanning) return
        haptics.play(HapticSignature.Press)
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        try {
            val scanner = GmsBarcodeScanning.getClient(activity ?: context, options)
            scanning = true
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    scanning = false
                    val link = barcode.rawValue?.let(PairingLink::parse)
                    if (link != null) {
                        haptics.play(HapticSignature.Tick)
                        flow.pairLink(link)
                    } else {
                        flow.fail(invalidLinkProblem(), manual = false)
                    }
                }
                .addOnCanceledListener { scanning = false }
                .addOnFailureListener { e ->
                    scanning = false
                    showScannerProblem(e)
                }
        } catch (e: Exception) {
            scanning = false
            showScannerProblem(e)
        }
    }

    fun goBack() {
        when (phase) {
            is PairPhase.Success -> finish()
            is PairPhase.Probing, is PairPhase.Pairing, is PairPhase.Failed, is PairPhase.Confirm, is PairPhase.ReviewLink -> flow.reset()
            PairPhase.Idle -> if (manual) manual = false else onBack()
        }
    }
    BackHandler(enabled = manual || phase != PairPhase.Idle) { goBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Pair a computer") },
                navigationIcon = {
                    IconButton(onClick = ::goBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        AnimatedContent(
            targetState = PairView(phase, manual),
            contentKey = { it.step },
            transitionSpec = {
                val forward = targetState.step.ordinal >= initialState.step.ordinal
                (fadeIn(tween(220, delayMillis = 60)) + slideInHorizontally { if (forward) it / 6 else -it / 6 }) togetherWith
                    (fadeOut(tween(120)) + slideOutHorizontally { if (forward) -it / 8 else it / 8 })
            },
            label = "pair step",
            modifier = Modifier.padding(padding),
        ) { view ->
            when (view.step) {
                PairStep.Intro -> IntroStep(
                    demoMode = settings.demoMode,
                    scanning = scanning,
                    onScan = ::startScan,
                    onEnterCode = {
                        haptics.play(HapticSignature.Tick)
                        manual = true
                    },
                )
                PairStep.Manual -> ManualStep(
                    hostText = hostText,
                    onHostChange = { hostText = it },
                    portText = portText,
                    onPortChange = { value -> portText = value.filter(Char::isDigit).take(5) },
                    code = code,
                    onCodeChange = { value ->
                        val formatted = formatPairCodeInput(value.text)
                        code = if (formatted == value.text) value else TextFieldValue(formatted, TextRange(formatted.length))
                    },
                    onContinue = { host, port, pairCode ->
                        haptics.play(HapticSignature.Press)
                        flow.probe(host, port, pairCode)
                    },
                    onPairLink = { link ->
                        haptics.play(HapticSignature.Press)
                        // A pasted link came from somewhere else: check it like a link from another app.
                        flow.review(link, external = false)
                    },
                    onScan = ::startScan,
                )
                PairStep.Review -> (view.phase as? PairPhase.ReviewLink)?.let { review ->
                    ReviewStep(
                        review = review,
                        demoMode = settings.demoMode,
                        onPair = {
                            haptics.play(HapticSignature.Press)
                            flow.confirmLink()
                        },
                        onCancel = {
                            haptics.play(HapticSignature.Tick)
                            flow.reset()
                        },
                    )
                }
                PairStep.Progress -> ProgressStep(view.phase, onCancel = { flow.reset() })
                PairStep.Success -> (view.phase as? PairPhase.Success)?.let { success ->
                    SuccessStep(
                        name = success.machine.name,
                        onDone = ::finish,
                        onStartSession = onStartSession?.let { start ->
                            {
                                if (!flow.finished) {
                                    flow.finished = true
                                    haptics.play(HapticSignature.Press)
                                    start(success.machine.id)
                                }
                            }
                        },
                        onPairAnother = {
                            haptics.play(HapticSignature.Tick)
                            manual = false
                            code = TextFieldValue("")
                            flow.reset()
                        },
                    )
                }
                PairStep.Failed -> (view.phase as? PairPhase.Failed)?.let { failed ->
                    FailedStep(
                        failed = failed,
                        onRetry = { flow.retry() },
                        onScan = {
                            flow.reset()
                            manual = false
                            startScan()
                        },
                        onEditDetails = {
                            flow.reset()
                            if (failed.problem.kind in setOf(PairProblemKind.Expired, PairProblemKind.WrongCode, PairProblemKind.RateLimited)) {
                                code = TextFieldValue("")
                            }
                            manual = true
                        },
                    )
                }
            }
        }
    }

    (phase as? PairPhase.Confirm)?.let { confirm ->
        FingerprintDialog(
            confirm = confirm,
            onConfirm = {
                haptics.play(HapticSignature.Press)
                flow.confirmFingerprint()
            },
            onCancel = { flow.reset() },
        )
    }
}

// --------------------------------------------------------------------------------- steps

@Composable
private fun StepLayout(
    actions: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            content = content,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            content = actions,
        )
    }
}

@Composable
private fun PrimaryAction(text: String, onClick: () -> Unit, icon: @Composable () -> Unit, enabled: Boolean = true) {
    val height = ButtonDefaults.MediumContainerHeight
    Button(
        onClick = onClick,
        enabled = enabled,
        shapes = ButtonDefaults.shapes(),
        contentPadding = ButtonDefaults.contentPaddingFor(height),
        modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp).heightIn(min = height),
    ) {
        icon()
        Spacer(Modifier.width(10.dp))
        Text(text, style = ButtonDefaults.textStyleFor(height))
    }
}

@Composable
private fun IntroStep(demoMode: Boolean, scanning: Boolean, onScan: () -> Unit, onEnterCode: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shapes = remember { listOf(MaterialShapes.Cookie4Sided, MaterialShapes.Clover4Leaf, MaterialShapes.Square) }
    StepLayout(
        actions = {
            PrimaryAction(
                text = "Scan QR code",
                onClick = onScan,
                enabled = !scanning,
                icon = {
                    if (scanning) LoadingIndicator(Modifier.size(24.dp), color = cs.onPrimary)
                    else Icon(Icons.Rounded.QrCodeScanner, contentDescription = null)
                },
            )
            TextButton(onClick = onEnterCode, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Rounded.Keyboard, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Enter code instead")
            }
        },
    ) {
        MorphingShape(
            shapes = shapes,
            color = cs.primaryContainer,
            modifier = Modifier.size(132.dp).align(Alignment.CenterHorizontally),
        ) {
            Icon(Icons.Rounded.QrCode2, contentDescription = null, tint = cs.onPrimaryContainer, modifier = Modifier.size(52.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text("Scan the code on your computer", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Baton connects straight to a small bridge on your computer, over your Wi-Fi or Tailscale. " +
                "Nothing goes through the cloud. Set the bridge up once, then scan the QR code it shows.",
            style = MaterialTheme.typography.bodyLarge,
            color = cs.onSurfaceVariant,
        )
        if (demoMode) {
            Spacer(Modifier.height(16.dp))
            Surface(shape = MaterialTheme.shapes.medium, color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Info, contentDescription = null)
                    Spacer(Modifier.width(12.dp))
                    Text("Demo mode is on. Pairing a real computer turns it off.", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Spacer(Modifier.height(28.dp))
        SetupSteps()
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ManualStep(
    hostText: String,
    onHostChange: (String) -> Unit,
    portText: String,
    onPortChange: (String) -> Unit,
    code: TextFieldValue,
    onCodeChange: (TextFieldValue) -> Unit,
    onContinue: (host: String, port: Int, code: String) -> Unit,
    onPairLink: (PairingLink) -> Unit,
    onScan: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val pastedLink = remember(hostText) {
        hostText.trim().takeIf { it.startsWith("baton://", ignoreCase = true) }?.let(PairingLink::parse)
    }
    val hostInput = remember(hostText) { parseHostInput(hostText) }
    val port = hostInput?.port ?: parsePort(portText)
    val pairCode = normalizePairCode(code.text)
    val ready = pastedLink != null || (hostInput != null && port != null && pairCode != null)
    val submit: () -> Unit = {
        when {
            pastedLink != null -> onPairLink(pastedLink)
            hostInput != null && port != null && pairCode != null -> onContinue(hostInput.host, port, pairCode)
        }
    }
    val route = routeLabel(hostInput?.host)

    StepLayout(
        actions = {
            PrimaryAction(
                text = if (pastedLink != null) "Check this link" else "Continue",
                onClick = submit,
                enabled = ready,
                icon = { Icon(if (pastedLink != null) Icons.Rounded.Link else Icons.Rounded.Fingerprint, contentDescription = null) },
            )
            TextButton(onClick = onScan, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Scan QR code instead")
            }
        },
    ) {
        Text("Enter the code", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Use one of the addresses and the 8-character code the bridge shows under its QR code. " +
                "Next, you'll check the computer's fingerprint.",
            style = MaterialTheme.typography.bodyLarge,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Row(verticalAlignment = Alignment.Top) {
            OutlinedTextField(
                value = hostText,
                onValueChange = onHostChange,
                label = { Text("Computer address") },
                placeholder = { Text("192.168.1.20") },
                leadingIcon = { Icon(Icons.Rounded.Dns, contentDescription = null) },
                singleLine = true,
                isError = hostText.isNotBlank() && hostInput == null && pastedLink == null,
                supportingText = {
                    Text(
                        when {
                            pastedLink != null -> "Pairing link for ${pastedLink.name}"
                            hostText.isNotBlank() && hostInput == null -> "Enter an IP address or a host name"
                            route == "Tailscale" -> "Over Tailscale"
                            route == "LAN" -> "On your local network"
                            else -> "IP address, name.local or a Tailscale name"
                        },
                    )
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.weight(0.68f),
            )
            Spacer(Modifier.width(8.dp))
            OutlinedTextField(
                value = hostInput?.port?.toString() ?: portText,
                onValueChange = onPortChange,
                label = { Text("Port") },
                singleLine = true,
                enabled = hostInput?.port == null && pastedLink == null,
                isError = hostInput?.port == null && portText.isNotEmpty() && parsePort(portText) == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                modifier = Modifier.weight(0.32f),
            )
        }
        if (pastedLink == null) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = code,
                onValueChange = onCodeChange,
                label = { Text("Pairing code") },
                placeholder = { Text("XXXX-XXXX", style = BatonCode.body.copy(fontSize = 20.sp)) },
                leadingIcon = { Icon(Icons.Rounded.Password, contentDescription = null) },
                textStyle = BatonCode.body.copy(fontSize = 20.sp, letterSpacing = 2.sp),
                singleLine = true,
                supportingText = { Text("Works once, for 10 minutes") },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { if (ready) submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(16.dp))
        Surface(shape = MaterialTheme.shapes.medium, color = cs.surfaceContainer) {
            Row(Modifier.padding(16.dp)) {
                Icon(Icons.Rounded.Info, contentDescription = null, tint = cs.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text(
                    "Away from home? Install Tailscale on the phone and the computer, then use the computer's " +
                        "100.x address or its MagicDNS name.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ProgressStep(phase: PairPhase, onCancel: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val (title, subtitle) = when (phase) {
        is PairPhase.Probing -> "Contacting ${phase.host}…" to "Reading the computer's certificate"
        is PairPhase.Pairing -> (phase.name?.let { "Pairing with $it…" } ?: "Pairing…") to
            (phase.host?.let { "via $it" } ?: "Exchanging the one-time code")
        else -> "Pairing…" to null
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LoadingIndicator(Modifier.size(112.dp))
        Spacer(Modifier.height(24.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (subtitle != null) {
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(24.dp))
        TextButton(onClick = onCancel, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Cancel")
        }
    }
}

@Composable
private fun SuccessStep(
    name: String,
    onDone: () -> Unit,
    onStartSession: (() -> Unit)?,
    onPairAnother: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    StepLayout(
        actions = {
            if (onStartSession != null) {
                PrimaryAction(
                    text = "Start a session on $name",
                    onClick = onStartSession,
                    icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onPairAnother, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Pair another")
                    }
                    TextButton(onClick = onDone, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Done")
                    }
                }
            } else {
                PrimaryAction("Done", onDone, icon = { Icon(Icons.Rounded.Check, contentDescription = null) })
                TextButton(onClick = onPairAnother, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Pair another computer")
                }
            }
        },
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            SuccessBurst(Modifier.size(200.dp))
            Spacer(Modifier.height(24.dp))
            Text(
                "Paired with $name",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Its sessions now show up on the Sessions tab. Start a new one there any time, or right here.",
                style = MaterialTheme.typography.bodyLarge,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 420.dp),
            )
        }
    }
}

/**
 * What a pairing link from outside Baton would pair with: the computer's name, its address and its certificate
 * fingerprint, to compare with the computer before anything is sent.
 */
@Composable
private fun ReviewStep(review: PairPhase.ReviewLink, demoMode: Boolean, onPair: () -> Unit, onCancel: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val link = review.link
    val known = review.known
    // The link names a computer already paired with another certificate: Baton refuses to swap it, so don't offer to.
    val conflict = known != null && !known.sameCertificate
    val addresses = remember(link.hosts) { linkAddresses(link.hosts) }
    StepLayout(
        actions = {
            PrimaryAction(
                text = if (known != null && !conflict) "Pair ${link.name} again" else "Pair with ${link.name}",
                onClick = onPair,
                enabled = !conflict,
                icon = { Icon(Icons.Rounded.Link, contentDescription = null) },
            )
            TextButton(onClick = onCancel, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        },
    ) {
        Box(
            Modifier
                .size(96.dp)
                .align(Alignment.CenterHorizontally)
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            Surface(shape = MaterialShapes.Cookie9Sided.toShape(), color = cs.tertiaryContainer, modifier = Modifier.fillMaxSize()) {}
            Icon(Icons.Rounded.GppMaybe, contentDescription = null, tint = cs.onTertiaryContainer, modifier = Modifier.size(40.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text(
            "Pair with ${link.name}?",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(8.dp))
        Text(linkSourceNote(review.external), style = MaterialTheme.typography.bodyLarge, color = cs.onSurfaceVariant)
        if (known != null) {
            Spacer(Modifier.height(16.dp))
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = if (conflict) cs.errorContainer else cs.secondaryContainer,
                contentColor = if (conflict) cs.onErrorContainer else cs.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    Icon(if (conflict) Icons.Rounded.GppMaybe else Icons.Rounded.Info, contentDescription = null)
                    Spacer(Modifier.width(12.dp))
                    Text(knownComputerNote(known), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Surface(shape = MaterialTheme.shapes.large, color = cs.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                ReviewRow(Icons.Rounded.Computer, "Computer") {
                    Text(link.name, style = MaterialTheme.typography.bodyLarge)
                }
                ReviewRow(Icons.Rounded.Dns, if (addresses.size > 1) "Addresses" else "Address") {
                    addresses.forEachIndexed { i, address ->
                        Text(
                            address,
                            style = if (i == 0) BatonCode.body else BatonCode.small,
                            color = if (i == 0) cs.onSurface else cs.onSurfaceVariant,
                        )
                    }
                    Text("Port ${link.port}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                ReviewRow(Icons.Rounded.Fingerprint, "Fingerprint") {
                    FingerprintBlocks(link.fingerprint, Modifier.padding(top = 4.dp))
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Your computer prints its fingerprint under the pairing QR code (run ${BridgeSetup.NEW_CODE} to show it " +
                "again). Pair only if every block matches.",
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
        )
        if (demoMode) {
            Spacer(Modifier.height(16.dp))
            Surface(shape = MaterialTheme.shapes.medium, color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Info, contentDescription = null)
                    Spacer(Modifier.width(12.dp))
                    Text("Demo mode turns off once this computer is paired.", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ReviewRow(icon: ImageVector, label: String, content: @Composable ColumnScope.() -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = null, tint = cs.primary, modifier = Modifier.padding(top = 2.dp).size(20.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
            content()
        }
    }
}

/** A SHA-256 fingerprint in 4-hex blocks, two halves like the two lines the terminal prints. */
@Composable
private fun FingerprintBlocks(fingerprint: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val blocks = remember(fingerprint) { fingerprintBlocks(fingerprint) }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = LocalBatonColors.current.codeBg,
        modifier = modifier
            .fillMaxWidth()
            .clearAndSetSemantics { contentDescription = "Fingerprint: " + fingerprintSpoken(fingerprint) },
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            blocks.chunked(8).forEachIndexed { index, half ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    maxItemsInEachRow = 4,
                ) {
                    half.forEach { block ->
                        Text(block, style = BatonCode.body.copy(fontSize = 15.sp, letterSpacing = 1.sp), color = cs.onSurface)
                    }
                }
            }
        }
    }
}

/** The pairing celebration: a Sunny bursts open and settles into a circle, then a check pops in. */
@Composable
private fun SuccessBurst(modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val reduced = rememberReducedMotion()
    val core = remember { Morph(MaterialShapes.Sunny, MaterialShapes.Circle) }
    val halo = remember { Morph(MaterialShapes.SoftBurst, MaterialShapes.Cookie12Sided) }
    val coreProgress = remember { Animatable(0f) }
    val haloProgress = remember { Animatable(0f) }
    var showCheck by remember { mutableStateOf(false) }
    val slowSpatial = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
    LaunchedEffect(reduced) {
        if (reduced) {
            coreProgress.snapTo(1f)
            haloProgress.snapTo(1f)
            showCheck = true
            return@LaunchedEffect
        }
        launch { haloProgress.animateTo(1f, tween(1100, easing = FastOutSlowInEasing)) }
        launch {
            delay(260)
            showCheck = true
        }
        coreProgress.animateTo(1f, slowSpatial)
    }
    val corePath = remember { Path() }
    val haloPath = remember { Path() }
    val matrix = remember { Matrix() }
    Box(
        modifier
            .clearAndSetSemantics { }
            .drawBehind {
                val h = haloProgress.value
                drawMorph(
                    halo, h, baton.running.copy(alpha = 0.35f * (1f - h)), haloPath, matrix,
                    rotation = h * 50f, scale = 0.6f + 0.45f * h,
                )
                val p = coreProgress.value
                drawMorph(
                    core, p.coerceIn(0f, 1.15f), cs.primary, corePath, matrix,
                    rotation = (1f - p) * -150f, scale = 0.3f + 0.42f * p,
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedVisibility(
            visible = showCheck,
            enter = scaleIn(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = cs.onPrimary, modifier = Modifier.size(64.dp))
        }
    }
}

@Composable
private fun FailedStep(
    failed: PairPhase.Failed,
    onRetry: () -> Unit,
    onScan: () -> Unit,
    onEditDetails: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val problem = failed.problem
    val network = problem.kind in setOf(
        PairProblemKind.Unreachable, PairProblemKind.UnknownHost, PairProblemKind.Timeout, PairProblemKind.PhoneOffline,
    )
    StepLayout(
        actions = {
            when {
                network -> {
                    PrimaryAction("Try again", onRetry, icon = { Icon(Icons.Rounded.Refresh, contentDescription = null) })
                    if (failed.manual) {
                        TextButton(onClick = onEditDetails, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Edit the address")
                        }
                    } else {
                        TextButton(onClick = onEditDetails, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Enter the address instead")
                        }
                    }
                }
                failed.manual -> {
                    PrimaryAction("Try another code", onEditDetails, icon = { Icon(Icons.Rounded.Keyboard, contentDescription = null) })
                    TextButton(onClick = onScan, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Scan QR code instead")
                    }
                }
                else -> {
                    PrimaryAction("Scan again", onScan, icon = { Icon(Icons.Rounded.QrCodeScanner, contentDescription = null) })
                    TextButton(onClick = onEditDetails, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Enter code instead")
                    }
                }
            }
        },
    ) {
        Box(
            Modifier
                .size(96.dp)
                .align(Alignment.CenterHorizontally)
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            Surface(shape = MaterialShapes.SoftBoom.toShape(), color = cs.errorContainer, modifier = Modifier.fillMaxSize()) {}
            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = cs.onErrorContainer, modifier = Modifier.size(40.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text(
            problem.title,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Spacer(Modifier.height(8.dp))
        Text(problem.body, style = MaterialTheme.typography.bodyLarge, color = cs.onSurfaceVariant)
        problem.command?.let { command ->
            Spacer(Modifier.height(16.dp))
            Text("On the computer:", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            CommandChip(command)
        }
        if (problem.tips.isNotEmpty()) {
            Spacer(Modifier.height(20.dp))
            Text("Things to check", style = MaterialTheme.typography.titleSmall, color = cs.primary)
            Spacer(Modifier.height(8.dp))
            problem.tips.forEach { tip ->
                Row(Modifier.padding(vertical = 4.dp)) {
                    Text("•", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Text(tip, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun FingerprintDialog(confirm: PairPhase.Confirm, onConfirm: () -> Unit, onCancel: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onCancel,
        icon = { Icon(Icons.Rounded.Fingerprint, contentDescription = null) },
        title = { Text("Is this your computer?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Compare this fingerprint with the one the bridge shows on the computer. Pair only if they match.")
                FingerprintBlocks(confirm.fingerprint)
                Text("${confirm.host}:${confirm.port}", style = BatonCode.small, color = cs.onSurfaceVariant)
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, shapes = ButtonDefaults.shapes()) { Text("They match") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}
