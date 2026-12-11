package com.homycdev.baton.ui.screens.newsession

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.repo.BatonException

/*
 * Pure helpers for the new-session sheet (no Android dependencies; unit-tested).
 */

/** One step of a folder path in the breadcrumb bar. */
internal data class Crumb(val label: String, val path: String)

/**
 * Splits an absolute path into breadcrumbs. Unix and Windows paths; a home folder
 * (`/Users/me`, `/home/me`, `C:\Users\me`) collapses into one "~" crumb.
 */
internal fun breadcrumbs(path: String): List<Crumb> {
    if (path.isBlank()) return emptyList()
    val windows = Regex("^[A-Za-z]:([\\\\/]|$)").containsMatchIn(path)
    val sep = if (windows) '\\' else '/'
    val normalized = if (windows) path.replace('/', '\\') else path
    val home = if (windows) {
        Regex("^[A-Za-z]:\\\\Users\\\\[^\\\\]+").find(normalized)?.value
    } else {
        Regex("^(/Users/[^/]+|/home/[^/]+|/root(?=/|$))").find(normalized)?.value
    }
    val crumbs = mutableListOf<Crumb>()
    val rest: String
    if (home != null) {
        crumbs += Crumb("~", home)
        rest = normalized.removePrefix(home)
    } else if (windows) {
        val drive = normalized.substring(0, 2)
        crumbs += Crumb(drive, "$drive\\")
        rest = normalized.drop(2)
    } else {
        crumbs += Crumb("/", "/")
        rest = normalized
    }
    var current = crumbs.last().path.trimEnd(sep)
    for (part in rest.split(sep).filter { it.isNotEmpty() }) {
        current = "$current$sep$part"
        crumbs += Crumb(part, current)
    }
    return crumbs
}

/** "Full auto" modes run everything without asking (Claude `bypassPermissions`, Codex `never`). */
internal fun isFullAuto(modeId: String?, label: String? = null): Boolean =
    modeId == "bypassPermissions" || modeId == "never" ||
        modeId?.contains("full-access") == true || label?.equals("Full auto", ignoreCase = true) == true

/** Projects with a search query applied, most recently used first. */
internal fun filterProjects(projects: List<Project>, query: String): List<Project> {
    val q = query.trim()
    val sorted = projects.sortedByDescending { it.lastUsed }.distinctBy { it.path }
    if (q.isEmpty()) return sorted
    return sorted.filter { p ->
        p.name.contains(q, ignoreCase = true) || p.path.contains(q, ignoreCase = true)
    }
}

/** Two folder paths name the same folder (a trailing separator doesn't matter). */
internal fun samePath(a: String?, b: String?): Boolean {
    if (a == null || b == null) return false
    val x = a.trim().trimEnd('/', '\\').ifEmpty { a.trim() }
    val y = b.trim().trimEnd('/', '\\').ifEmpty { b.trim() }
    return x == y
}

/**
 * The projects the sheet lists: the first [limit] (or all with [showAll]), always including the
 * chosen folder [selected] (it moves to the top when it would be hidden).
 */
internal fun visibleProjects(filtered: List<Project>, selected: String?, showAll: Boolean, limit: Int): List<Project> {
    if (showAll) return filtered
    val top = filtered.take(limit)
    if (top.any { samePath(it.path, selected) }) return top
    val chosen = filtered.firstOrNull { samePath(it.path, selected) } ?: return top
    return listOf(chosen) + top.take((limit - 1).coerceAtLeast(0))
}

/** The folder that contains [path] ("/Users/me/code" for "/Users/me/code/baton"); null at a root. */
internal fun parentPath(path: String): String? {
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty() || Regex("^[A-Za-z]:$").matches(trimmed)) return null
    val cut = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    if (cut < 0) return null
    val parent = trimmed.substring(0, cut)
    return when {
        parent.isEmpty() -> "/"
        Regex("^[A-Za-z]:$").matches(parent) -> "$parent\\"
        else -> parent
    }
}

/** "low" → "Low", "xhigh" → "Extra high" (reasoning effort labels). */
internal fun effortLabel(effort: String): String = when (effort.lowercase()) {
    "xhigh" -> "Extra high"
    "max" -> "Max"
    else -> effort.replaceFirstChar { it.uppercase() }
}

/** The last path segment ("baton" for "/Users/me/code/baton"). */
internal fun folderName(path: String): String =
    path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifEmpty { path }

/** A start failure explained, with a command that fixes it when there is one. */
internal data class StartProblem(val message: String, val command: String? = null)

internal fun describeStartError(error: Throwable, agent: Agent, machineName: String): StartProblem {
    val code = (error as? BatonException)?.code
    val message = error.message?.takeIf { it.isNotBlank() }
    val lower = message?.lowercase().orEmpty()
    val cli = if (agent == Agent.Claude) "claude" else "codex"
    return when {
        code == "agent_unavailable" && listOf("sign", "log in", "logged in", "login", "auth").any { it in lower } ->
            StartProblem("${agent.displayName} isn't signed in on $machineName. Run it once there to sign in.", cli)
        code == "agent_unavailable" ->
            StartProblem(message ?: "${agent.displayName} isn't available on $machineName.", cli)
        code == "not_found" || listOf("does not exist", "no such file", "enoent").any { it in lower } ->
            StartProblem("That folder doesn't exist on $machineName anymore. Pick another one.")
        code == "unauthorized" -> StartProblem("$machineName doesn't accept this phone anymore. Pair it again.")
        code == "timeout" -> StartProblem("$machineName didn't answer in time. Check that it's awake and try again.")
        else -> StartProblem(message ?: "Couldn't start the session on $machineName.")
    }
}

/**
 * What the sheet remembers for the rest of the process: last computer and agent, the last folder
 * per computer, and model / mode / effort per computer and agent ("Full auto" is never remembered).
 */
internal object NewSessionMemory {
    data class Options(val model: String?, val mode: String?, val effort: String?)

    var machineId: String? = null
    var agent: Agent? = null
    val folders = HashMap<String, String>()
    private val options = HashMap<String, Options>()

    fun options(machineId: String, agent: Agent): Options? = options["$machineId/${agent.wire}"]

    fun remember(machineId: String, agent: Agent, cwd: String, model: String?, mode: String?, effort: String?) {
        this.machineId = machineId
        this.agent = agent
        folders[machineId] = cwd
        options["$machineId/${agent.wire}"] = Options(model, mode?.takeUnless { isFullAuto(it) }, effort)
    }
}
