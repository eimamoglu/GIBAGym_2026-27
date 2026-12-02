package at.gibagym.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/** One bounded, ordered writer for a workout. The receiver alone performs the queued writes. */
internal class WorkoutWrites(
    scope: CoroutineScope,
    capacity: Int,
    onFailure: (Exception) -> Unit,
) {
    private class Write(val action: () -> Unit, val done: CompletableDeferred<Unit> = CompletableDeferred())

    private val queue = Channel<Write>(capacity)
    private val error = AtomicReference<Exception?>(null)
    private var last: CompletableDeferred<Unit>? = null
    val failure: Exception? get() = error.get()

    private val worker = scope.launch(Dispatchers.IO) {
        try {
            for (write in queue) {
                try {
                    if (failure == null) write.action()
                } catch (e: Exception) {
                    fail(e)
                } finally {
                    write.done.complete(Unit)
                }
            }
        } finally {
            failure?.let(onFailure)
        }
    }

    fun submit(action: () -> Unit) {
        failure?.let { throw it }
        val write = Write(action)
        if (!queue.trySend(write).isSuccess) {
            val overflow = IllegalStateException("Training storage could not keep up with the recording")
            fail(overflow)
            throw failure ?: overflow
        }
        last = write.done
    }

    fun fail(exception: Exception) {
        if (error.compareAndSet(null, exception)) queue.close()
    }

    suspend fun awaitPending() {
        last?.await()
        if (failure != null) worker.join()
    }

    suspend fun close() {
        queue.close()
        worker.join()
    }
}
