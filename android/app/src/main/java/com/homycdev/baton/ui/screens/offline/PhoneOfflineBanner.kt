package com.homycdev.baton.ui.screens.offline

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.delay

/**
 * Hosts the app with the "this phone is offline" banner on top (docs/research/ux-landscape.md §4.13). Wrap the root
 * once: the banner then shows above every screen while the phone has no network, so no screen blames a computer for
 * it. It sits under the status bar and takes over that part of the window insets, so the screen below moves down
 * only by the banner's own line.
 */
@Composable
fun PhoneOfflineHost(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val online = rememberPhoneOnline()
    val density = LocalDensity.current
    var bannerHeight by remember { mutableIntStateOf(0) }
    val statusBarTop = WindowInsets.statusBars.getTop(density)
    val covered = with(density) { minOf(bannerHeight, statusBarTop).toDp() }
    Column(modifier.fillMaxSize()) {
        PhoneOfflineBanner(
            online = online,
            modifier = Modifier.onSizeChanged { bannerHeight = it.height },
        )
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .consumeWindowInsets(PaddingValues(top = covered)),
        ) {
            content()
        }
    }
}

/**
 * The banner itself: "You're offline" while the phone has no network, then "Back online" for a moment. Drawn under
 * the status bar in a container colour with the same lightness as the screen, so the status bar icons stay legible.
 */
@Composable
internal fun PhoneOfflineBanner(online: Boolean, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val reduced = rememberReducedMotion()
    // Survives rotation, so turning the phone doesn't replay "Back online".
    var wasOffline by rememberSaveable { mutableStateOf(false) }
    var showBack by remember { mutableStateOf(false) }
    LaunchedEffect(online) {
        if (!online) {
            wasOffline = true
            showBack = false
        } else if (wasOffline) {
            showBack = true
            delay(BackOnlineMs)
            showBack = false
            wasOffline = false
        }
    }
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = !online || showBack,
        modifier = modifier,
        enter = if (reduced) EnterTransition.None else expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
        exit = if (reduced) ExitTransition.None else shrinkVertically(motion.defaultSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
        label = "phone offline banner",
    ) {
        Surface(color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer, modifier = Modifier.fillMaxWidth()) {
            AnimatedContent(
                targetState = online,
                transitionSpec = {
                    if (reduced) EnterTransition.None togetherWith ExitTransition.None
                    else fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                },
                label = "offline banner text",
            ) { isOnline ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(
                            WindowInsets.statusBars.union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                        )
                        .heightIn(min = 40.dp)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (isOnline) Icons.Rounded.CloudDone else Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = if (isOnline) baton.idle else cs.onSecondaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                                append(if (isOnline) "Back online" else "This phone is offline")
                            }
                            append(" · ")
                            append(if (isOnline) "reconnecting to your computers" else "Baton reconnects when it's back")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

private const val BackOnlineMs = 1_800L
