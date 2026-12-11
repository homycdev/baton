package com.homycdev.baton

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.BatonAppRoot
import com.homycdev.baton.ui.nav.IntentRoutes
import com.homycdev.baton.ui.nav.Route
import com.homycdev.baton.ui.theme.BatonTheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

class MainActivity : ComponentActivity() {

    /** Routes from intents (deep links, notification taps); each is consumed exactly once. */
    private val pendingRoutes = Channel<Route>(capacity = Channel.BUFFERED)

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        val container = (application as BatonApp).container
        splash.setKeepOnScreenCondition { !container.settings.ready.value }
        enableEdgeToEdge()

        setContent {
            val settings by container.settings.settings.collectAsStateWithLifecycle()
            BatonTheme(settings) {
                CompositionLocalProvider(
                    LocalAppContainer provides container,
                    LocalHaptics provides container.haptics,
                ) {
                    BatonAppRoot(pendingRoutes = pendingRoutes.receiveAsFlow())
                }
            }
        }

        // Only route the launch intent on a fresh start (not after rotation/process restore).
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        IntentRoutes.parse(intent)?.let { pendingRoutes.trySend(it) }
    }
}
