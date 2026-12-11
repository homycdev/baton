package com.homycdev.baton.data.repo

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * A flow over a reference-counted resource: [acquire] runs on [context] when collection starts and [release] (also on
 * [context]) when it ends, whatever ends it. That includes a collector cancelled right after [acquire] ran but before
 * it resumed: `withContext` then drops the result (prompt cancellation), and a release that needs the result would
 * never run, leaking the reference for good. So the reference is noted inside the block, where it is always visible.
 */
internal fun <H : Any, T> sharedReference(
    context: CoroutineContext,
    acquire: () -> H,
    release: (H) -> Unit,
    content: (H) -> Flow<T>,
): Flow<T> = flow {
    var held: H? = null
    try {
        val holder = withContext(context) { acquire().also { held = it } }
        emitAll(content(holder))
    } finally {
        held?.let { holder -> withContext(NonCancellable + context) { release(holder) } }
    }
}
