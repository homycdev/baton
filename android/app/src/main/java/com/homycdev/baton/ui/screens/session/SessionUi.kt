package com.homycdev.baton.ui.screens.session

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.ModelOption
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.repo.BatonException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/* Small helpers shared by the Session screen's pieces. */

internal fun friendlyError(e: Throwable): String {
    val code = (e as? BatonException)?.code
    return when (code) {
        ErrorCodes.NOT_CONTROLLABLE -> "This session can't be controlled from Baton right now."
        ErrorCodes.AGENT_UNAVAILABLE -> "The agent isn't available on that computer."
        ErrorCodes.TIMEOUT -> "The computer didn't answer in time. Try again."
        ErrorCodes.UNSUPPORTED -> "The bridge on that computer doesn't support this yet."
        ErrorCodes.NOT_FOUND -> "That session no longer exists on the computer."
        ErrorCodes.CONFLICT -> "Something changed on the computer. Try again."
        ErrorCodes.UNAUTHORIZED -> "This phone is no longer paired with that computer."
        else -> e.message?.takeIf { it.isNotBlank() } ?: "Something went wrong."
    }
}

internal fun toolIcon(kind: ToolKind): ImageVector = when (kind) {
    ToolKind.Shell -> Icons.Rounded.Terminal
    ToolKind.Edit -> Icons.Rounded.Edit
    ToolKind.Write -> Icons.AutoMirrored.Rounded.NoteAdd
    ToolKind.Read -> Icons.Rounded.Description
    ToolKind.Search -> Icons.Rounded.Search
    ToolKind.Web -> Icons.Rounded.Public
    ToolKind.Task -> Icons.Rounded.AccountTree
    ToolKind.Todo -> Icons.Rounded.Checklist
    ToolKind.Mcp -> Icons.Rounded.Extension
    ToolKind.Plan -> Icons.Rounded.Map
    ToolKind.Workflow -> Icons.Rounded.AccountTree
    ToolKind.Other -> Icons.Rounded.Build
}

internal fun toolKindLabel(kind: ToolKind): String = when (kind) {
    ToolKind.Shell -> "Command"
    ToolKind.Edit -> "Edit"
    ToolKind.Write -> "Write"
    ToolKind.Read -> "Read"
    ToolKind.Search -> "Search"
    ToolKind.Web -> "Web"
    ToolKind.Task -> "Subagent"
    ToolKind.Todo -> "Plan"
    ToolKind.Mcp -> "Tool"
    ToolKind.Plan -> "Plan"
    ToolKind.Workflow -> "Agents"
    ToolKind.Other -> "Tool"
}

/** Syntax-highlighting language for a file path, by extension or well-known name. */
internal fun languageForPath(path: String?): String? {
    if (path.isNullOrBlank()) return null
    val name = path.substringAfterLast('/').substringAfterLast('\\')
    when (name.lowercase()) {
        "dockerfile", "containerfile" -> return "dockerfile"
        "makefile", "gnumakefile" -> return "makefile"
        "gemfile", "rakefile" -> return "ruby"
    }
    val ext = name.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    return when (ext) {
        "kt", "kts" -> "kotlin"
        "gradle" -> "groovy"
        "java" -> "java"
        "scala", "dart" -> ext
        "ts", "tsx", "mts", "cts" -> "typescript"
        "js", "jsx", "mjs", "cjs" -> "javascript"
        "py", "pyi" -> "python"
        "rb" -> "ruby"
        "go" -> "go"
        "rs" -> "rust"
        "swift" -> "swift"
        "c", "h" -> "c"
        "cc", "cpp", "cxx", "hpp", "hh", "m", "mm" -> "cpp"
        "cs" -> "csharp"
        "sh", "bash", "zsh", "fish" -> "bash"
        "ps1" -> "powershell"
        "json", "jsonc" -> "json"
        "yaml", "yml" -> "yaml"
        "toml", "ini", "cfg", "properties" -> "toml"
        "sql" -> "sql"
        "html", "htm", "xml", "svg", "plist", "vue" -> "xml"
        "css", "scss", "sass", "less" -> "css"
        "lua" -> "lua"
        "php" -> "php"
        "proto", "graphql", "gql" -> "proto"
        "tf", "hcl", "nix" -> "hcl"
        "diff", "patch" -> "diff"
        else -> null
    }
}

private val prettyJson = Json { prettyPrint = true }

/** Pretty-printed JSON when [text] is a JSON object/array (tool inputs usually are), else null. */
internal fun prettyJsonOrNull(text: String): String? {
    val trimmed = text.trim()
    if (trimmed.length > 40_000 || trimmed.isEmpty()) return null
    if (!(trimmed.startsWith("{") && trimmed.endsWith("}")) && !(trimmed.startsWith("[") && trimmed.endsWith("]"))) return null
    return try {
        val element: JsonElement = Json.parseToJsonElement(trimmed)
        if (element !is JsonObject && element !is JsonArray) null else prettyJson.encodeToString(JsonElement.serializer(), element)
    } catch (e: IllegalArgumentException) {
        null
    }
}

internal fun originLabel(origin: Origin): String = when (origin) {
    Origin.Baton -> "Baton"
    Origin.Cli -> "Terminal"
    Origin.Desktop -> "Desktop app"
    Origin.Ide -> "IDE"
    Origin.Exec -> "Headless run"
    Origin.Unknown -> "Computer"
}

internal fun sessionTitle(session: Session): String =
    session.title.trim().ifEmpty { session.projectName.trim() }.ifEmpty { "${session.agent.displayName} session" }

/** "MacBook Pro › baton · Opus 5.5" ([model] = the model's label when known, audit m7). */
internal fun sessionSubtitle(machineName: String, session: Session, model: String? = session.model): String {
    val project = session.projectName.ifBlank { session.cwd.substringAfterLast('/') }
    val left = listOf(machineName, project).filter { it.isNotBlank() }.joinToString(" › ")
    return listOfNotNull(left.takeIf { it.isNotBlank() }, model?.takeIf { it.isNotBlank() }).joinToString(" · ")
}

/** A permission mode the composer offers. */
internal data class ModeChoice(
    val id: String,
    val label: String,
    val description: String?,
    val fullAuto: Boolean,
)

private fun isFullAutoMode(id: String, label: String): Boolean =
    id == "bypassPermissions" || id == "never" || id == "danger-full-access" || label.equals("Full auto", ignoreCase = true)

/** Modes advertised by the bridge, or PROTOCOL.md defaults when it lists none. */
internal fun modeChoices(agent: Agent, info: AgentInfo?): List<ModeChoice> {
    val advertised = info?.modes.orEmpty()
    if (advertised.isNotEmpty()) {
        return advertised.map {
            val label = it.label.ifBlank { defaultModeLabel(agent, it.id) ?: it.id }
            ModeChoice(it.id, label, it.description, isFullAutoMode(it.id, label))
        }
    }
    return if (agent == Agent.Claude) {
        listOf(
            ModeChoice("default", "Ask", "Asks before edits and commands", false),
            ModeChoice("acceptEdits", "Auto-edit", "Edits files without asking; asks before commands", false),
            ModeChoice("plan", "Plan", "Plans first, changes nothing until you approve", false),
            ModeChoice("bypassPermissions", "Full auto", "Never asks. Runs commands and edits on its own", true),
        )
    } else {
        listOf(
            ModeChoice("untrusted", "Ask", "Asks before anything that isn't read-only", false),
            ModeChoice("on-request", "Auto", "Works in the sandbox; asks when it needs more", false),
            ModeChoice("never", "Full auto", "Never asks for approval", true),
        )
    }
}

internal fun defaultModeLabel(agent: Agent, id: String): String? = when (agent) {
    Agent.Claude -> when (id) {
        "default" -> "Ask"
        "acceptEdits" -> "Auto-edit"
        "plan" -> "Plan"
        "auto" -> "Auto"
        "dontAsk" -> "Don't ask"
        "bypassPermissions" -> "Full auto"
        else -> null
    }
    Agent.Codex -> when (id) {
        "untrusted" -> "Ask"
        "on-request", "on-failure" -> "Auto"
        "never" -> "Full auto"
        else -> null
    }
}

internal fun modeLabel(agent: Agent, modeId: String?, choices: List<ModeChoice>): String {
    if (modeId.isNullOrBlank()) return choices.firstOrNull()?.label ?: "Mode"
    return choices.firstOrNull { it.id == modeId }?.label ?: defaultModeLabel(agent, modeId) ?: modeId
}

/**
 * "Today · 14:07", "Yesterday · 9:12 AM", "Tue, Mar 4 · 18:30". [timeFormat] follows the phone's
 * 12/24-hour setting (audit m5; see [LocalTimeFormat]).
 */
internal fun transcriptTimeLabel(
    ts: Long,
    now: Long = System.currentTimeMillis(),
    timeFormat: java.text.DateFormat = SimpleDateFormat("HH:mm", Locale.getDefault()),
): String {
    val time = timeFormat.format(Date(ts))
    val day = Calendar.getInstance().apply { timeInMillis = ts }
    val today = Calendar.getInstance().apply { timeInMillis = now }
    val sameYear = day.get(Calendar.YEAR) == today.get(Calendar.YEAR)
    val dayDiff = if (sameYear) today.get(Calendar.DAY_OF_YEAR) - day.get(Calendar.DAY_OF_YEAR) else Int.MAX_VALUE
    val dayLabel = when (dayDiff) {
        0 -> "Today"
        1 -> "Yesterday"
        else -> SimpleDateFormat(if (sameYear) "EEE, MMM d" else "MMM d, yyyy", Locale.getDefault()).format(Date(ts))
    }
    return "$dayLabel · $time"
}

/** Wall clock that ticks every second while [enabled] and the screen is at least STARTED. */
@Composable
internal fun rememberNow(enabled: Boolean): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(System.currentTimeMillis(), enabled, lifecycle) {
        value = System.currentTimeMillis()
        if (enabled) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    value = System.currentTimeMillis()
                    delay(1_000L - value % 1_000L)
                }
            }
        }
    }
    return now
}

/** The phone's time format (12 or 24 hour), provided once by the Session screen. */
internal val LocalTimeFormat = staticCompositionLocalOf<java.text.DateFormat> { SimpleDateFormat("HH:mm", Locale.getDefault()) }

@Composable
internal fun rememberTimeFormat(): java.text.DateFormat {
    val context = LocalContext.current
    return remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
}

/** The system "Remove animations" setting is on: no looping motion on the Session screen (audit m16). */
internal val LocalReducedMotion = staticCompositionLocalOf { false }

@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) { reducedMotion(context) }
}

private fun reducedMotion(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/**
 * Where requests to the computer run: they finish even when the user leaves the screen right after
 * tapping (results that update the UI go back through the screen's own scope).
 */
internal val sessionRequestScope: CoroutineScope
    get() = ProcessLifecycleOwner.get().lifecycleScope

/** The model's label from the agent's list ("Opus 5.5"), else its id. */
internal fun modelLabel(models: List<ModelOption>, id: String?): String? {
    if (id.isNullOrBlank()) return models.firstOrNull { it.isDefault == true }?.let { it.label.ifBlank { it.id } }
    return models.firstOrNull { it.id == id }?.label?.takeIf { it.isNotBlank() } ?: id
}
