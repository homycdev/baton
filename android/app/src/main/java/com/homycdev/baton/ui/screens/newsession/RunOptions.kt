package com.homycdev.baton.ui.screens.newsession

import com.homycdev.baton.data.protocol.AgentInfo
import kotlinx.serialization.Serializable

/*
 * The per-run choices of the new-session sheet (model, permissions, effort, Ultracode). Pure Kotlin, unit-tested.
 */

/** What the user picked for a run; null = the agent's own default. */
@Serializable
internal data class RunOptions(
    val model: String? = null,
    val mode: String? = null,
    val effort: String? = null,
    val ultracode: Boolean = false,
)

/**
 * Keeps only what the agent on that computer offers: an unknown model, mode or effort falls back to the agent's
 * default (null), and Ultracode only stays on where it is supported. Without [info] nothing can be checked, so
 * everything falls back to the defaults.
 */
internal fun RunOptions.validFor(info: AgentInfo?): RunOptions = RunOptions(
    model = model?.takeIf { id -> info?.models.orEmpty().any { it.id == id } },
    mode = mode?.takeIf { id -> info?.modes.orEmpty().any { it.id == id } },
    effort = effort?.takeIf { it in info?.efforts.orEmpty() },
    ultracode = ultracode && info?.ultracode == true,
)

/** What the sheet may remember across restarts: everything but a "Full auto" mode. */
internal fun RunOptions.forMemory(): RunOptions = copy(mode = mode?.takeUnless { isFullAuto(it) })

/**
 * The effort a run will use: the chosen one when the agent offers it, else the agent's default effort, else null
 * (the agent decides and the sheet shows "Default").
 */
internal fun effectiveEffort(chosen: String?, info: AgentInfo?): String? {
    val efforts = info?.efforts.orEmpty()
    if (efforts.isEmpty()) return null
    return chosen?.takeIf { it in efforts } ?: info?.defaultEffort?.takeIf { it in efforts }
}

/** One short line under an effort level in its menu. */
internal fun effortDescription(effort: String): String? = when (effort.lowercase()) {
    "minimal" -> "Answers right away, with almost no thinking"
    "low" -> "Quick answers, light thinking"
    "medium" -> "A balance of speed and depth"
    "high" -> "Thinks things through on harder work"
    "xhigh" -> "More thinking for tricky problems"
    "max" -> "The deepest thinking: slowest, and uses the most of your plan"
    else -> null
}

/** The one-line explanation next to the Ultracode switch. */
internal const val UltracodeExplanation =
    "Claude plans the work and runs a team of agents in parallel. Uses more of your plan."

/** Shown when Claude would start in a folder it doesn't trust (docs/PROTOCOL.md, `Project.trusted`). */
internal const val UntrustedFolderWarning =
    "Claude won't load this folder's settings and hooks: you haven't trusted it in Claude Code. " +
        "Open it once with claude in a terminal to trust it."

/** A path as one shell word: plain when safe, otherwise quoted (single quotes; double quotes on Windows). */
internal fun shellQuote(path: String): String {
    val windows = Regex("^[A-Za-z]:").containsMatchIn(path) || '\\' in path
    val safe = path.isNotEmpty() && path.all { it.isLetterOrDigit() || it in "/._-+@%:,=" }
    return when {
        safe && !windows -> path
        windows -> "\"" + path.replace("\"", "") + "\""
        else -> "'" + path.replace("'", "'\\''") + "'"
    }
}

/** The command that opens [path] in Claude Code once, which is how a folder gets trusted. */
internal fun trustCommand(path: String): String = "cd ${shellQuote(path)} && claude"

/** One entry of an option menu; [id] null = the agent's own default. */
internal data class MenuChoice(val id: String?, val label: String, val description: String? = null, val isDefault: Boolean = false)

/** The models an agent offers, its default marked. */
internal fun modelChoices(info: AgentInfo?): List<MenuChoice> {
    val models = info?.models.orEmpty()
    if (models.isEmpty()) return emptyList()
    val list = models.map { MenuChoice(it.id, it.label.ifBlank { it.id }, it.description, it.isDefault == true) }
    return if (list.any { it.isDefault }) list else listOf(MenuChoice(null, "Default model", "The agent's own setting", true)) + list
}

internal fun modeChoices(info: AgentInfo?): List<MenuChoice> {
    val modes = info?.modes.orEmpty()
    if (modes.isEmpty()) return emptyList()
    val list = modes.map { MenuChoice(it.id, it.label.ifBlank { it.id }, it.description, it.isDefault == true) }
    return if (list.any { it.isDefault }) list else listOf(MenuChoice(null, "Default", "The agent's own setting", true)) + list
}

/** Effort levels with [AgentInfo.defaultEffort] marked; a "Default" entry only when the agent names no default. */
internal fun effortChoices(info: AgentInfo?): List<MenuChoice> {
    val efforts = info?.efforts.orEmpty()
    if (efforts.isEmpty()) return emptyList()
    val default = info?.defaultEffort?.takeIf { it in efforts }
    val list = efforts.map { MenuChoice(it, effortLabel(it), effortDescription(it), it == default) }
    return if (default != null) list else listOf(MenuChoice(null, "Default", "The agent decides", true)) + list
}

/** The choice shown for [selectedId]: that one, else the default entry. */
internal fun currentChoice(choices: List<MenuChoice>, selectedId: String?): MenuChoice? =
    choices.firstOrNull { it.id != null && it.id == selectedId } ?: choices.firstOrNull { it.isDefault } ?: choices.firstOrNull()
