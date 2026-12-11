package com.homycdev.baton.data.repo

import com.homycdev.baton.data.net.ERROR_OFFLINE
import com.homycdev.baton.data.protocol.ErrorCodes

/*
 * Reading bridge errors (PROTOCOL §2). Pure.
 */

/** The bridge doesn't know the method: it is older than this app (bridges answer `bad_request` "Unknown method …"). */
internal fun BatonException.isUnknownMethod(): Boolean =
    code == ErrorCodes.BAD_REQUEST && message.orEmpty().trimStart().startsWith("Unknown method", ignoreCase = true)

/** The request didn't reach the computer or got no answer in time: worth sending again on the next connection. */
internal fun BatonException.isUnreachable(): Boolean = code == ERROR_OFFLINE || code == ErrorCodes.TIMEOUT

/** `session.start` with `isolate: "worktree"` outside a git repository (PROTOCOL §6). */
internal fun BatonException.isNotGitRepository(): Boolean =
    code == ErrorCodes.BAD_REQUEST && message.orEmpty().contains("not a git repository", ignoreCase = true)

/**
 * [error] as the user should read it when a new method fails: an "Unknown method" answer becomes "update the
 * bridge" ([feature] completes "Update Baton bridge on <computer> to …", e.g. "change the effort").
 */
internal fun explainForOldBridge(error: BatonException, machineName: String, feature: String): BatonException =
    if (error.isUnknownMethod()) {
        BatonException(ErrorCodes.UNSUPPORTED, "Update Baton bridge on $machineName to $feature from your phone.")
    } else {
        error
    }
