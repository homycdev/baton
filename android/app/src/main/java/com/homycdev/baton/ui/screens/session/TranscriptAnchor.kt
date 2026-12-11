package com.homycdev.baton.ui.screens.session

import android.os.SystemClock
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Keeps a transcript row's top edge where it is while the row grows or shrinks (audit M7).
 *
 * The transcript is a reversed list anchored on its newest row, so a row that expands would grow
 * upward and push its own header off the screen. Before a row changes size, [holdTop] pins the
 * row just above it (the older neighbour, or the list footer) at its current place for the length
 * of the size animation: the row then grows downward, like in an ordinary list.
 */
@Stable
internal class TranscriptAnchor(
    private val listState: LazyListState,
    private val scope: CoroutineScope,
) {
    /** Keys in list order (index 0 = newest row, last = the footer). Kept current by the list. */
    var keys: List<Any> = emptyList()

    /** Called when a hold starts (the list stops following new activity while the user reads). */
    var onHold: () -> Unit = {}

    /** Called when a hold has finished (the row stopped resizing). */
    var onHoldEnd: () -> Unit = {}

    private var job: Job? = null

    /**
     * Pin the top of the row with [key]. When [collapsing], a top that is above the screen is pulled
     * to the top edge, so the collapsed row stays in view.
     */
    fun holdTop(key: Any, collapsing: Boolean = false) {
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        val anchorKey = keys.getOrNull(item.index + 1) ?: return
        var top = item.offset + item.size
        if (collapsing) top = min(top, info.viewportEndOffset)
        val anchorOffset = top + info.mainAxisItemSpacing
        onHold()
        job?.cancel()
        // First request now, before the frame that lays out the new size; then every frame until the
        // row has stopped changing size (expand/collapse animations run for a few hundred ms).
        request(anchorKey, anchorOffset)
        job = scope.launch {
            val started = SystemClock.uptimeMillis()
            var lastSize = -1
            var stableFrames = 0
            while (SystemClock.uptimeMillis() - started < MAX_HOLD_MS) {
                withFrameNanos { }
                if (listState.isScrollInProgress) break
                if (!request(anchorKey, anchorOffset)) break
                val size = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.size ?: break
                if (size == lastSize) {
                    if (++stableFrames >= STABLE_FRAMES) break
                } else {
                    stableFrames = 0
                    lastSize = size
                }
            }
            withFrameNanos { }
            onHoldEnd()
        }
    }

    /** Ends a hold early (the user scrolled or jumped to the latest activity). */
    fun release() {
        job?.cancel()
        job = null
    }

    private fun request(anchorKey: Any, anchorOffset: Int): Boolean {
        val index = keys.indexOf(anchorKey)
        if (index < 0) return false
        listState.requestScrollToItem(index, -anchorOffset)
        return true
    }

    private companion object {
        const val MAX_HOLD_MS = 1_200L
        const val STABLE_FRAMES = 4
    }
}

/** Lets anything inside a transcript row (cards, code blocks, diffs) keep the row's header in place before it resizes. */
internal fun interface RowResize {
    fun beforeResize(collapsing: Boolean)
}

/** The current transcript row's [RowResize]; null outside the transcript (Home, sheets). */
internal val LocalRowResize = compositionLocalOf<RowResize?> { null }
