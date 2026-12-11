package com.homycdev.baton.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** A licence and what Baton uses under it. */
internal data class LicenceGroup(val licence: String, val url: String, val components: List<String>)

/** Everything Baton ships with or downloads, by licence (keep in step with gradle/libs.versions.toml). */
internal val Licences: List<LicenceGroup> = listOf(
    LicenceGroup(
        licence = "Apache License 2.0",
        url = "https://www.apache.org/licenses/LICENSE-2.0",
        components = listOf(
            "AndroidX: Core, Activity, Lifecycle, DataStore, Graphics Shapes",
            "Jetpack Compose: UI, Foundation, Animation, Material 3, Material Icons",
            "Kotlin standard library",
            "kotlinx.coroutines",
            "kotlinx.serialization",
            "OkHttp and Okio",
            "Material Symbols (notification icons)",
        ),
    ),
    LicenceGroup(
        licence = "SIL Open Font License 1.1",
        url = "https://openfontlicense.org",
        components = listOf("Google Sans Flex", "Roboto Flex", "JetBrains Mono"),
    ),
    LicenceGroup(
        licence = "Google APIs Terms of Service",
        url = "https://developers.google.com/terms",
        components = listOf("Google Play services code scanner (QR codes, no camera permission)"),
    ),
)

/** Open-source licences: the components by licence, each licence a tap away in the browser. */
@Composable
internal fun LicencesSheet(onDismiss: () -> Unit) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val uriHandler = LocalUriHandler.current
    val cs = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "Open-source licences",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "Baton is built with this software. Fonts are downloaded from Google Fonts when your phone doesn't have them.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
            Licences.forEach { group ->
                Surface(shape = MaterialTheme.shapes.large, color = cs.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 16.dp, bottom = 8.dp)) {
                        Text(
                            group.licence,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { heading() },
                        )
                        Spacer(Modifier.padding(top = 6.dp))
                        group.components.forEach { component ->
                            Row(Modifier.padding(vertical = 3.dp, horizontal = 0.dp), verticalAlignment = Alignment.Top) {
                                Text("•", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                                Spacer(Modifier.width(10.dp))
                                Text(component, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                            }
                        }
                        TextButton(
                            onClick = {
                                try {
                                    uriHandler.openUri(group.url)
                                } catch (_: RuntimeException) {
                                    // no browser to open it
                                }
                            },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .align(Alignment.End)
                                .heightIn(min = 48.dp),
                        ) {
                            Text("Read the licence")
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}
