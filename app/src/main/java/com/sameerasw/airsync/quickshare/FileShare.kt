package com.sameerasw.airsync.quickshare

import android.net.Uri
import android.os.SystemClock
import com.sameerasw.airsync.mac.MergedSound
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Files on their way to or from another device, as the Island shows them. Several sent together are one. */
data class FileShare(
    val id: String,
    val sending: Boolean,
    val device: String,
    val files: List<String>,
    val size: Long,
    val stage: Stage,
    val percent: Int = 0,
    val pin: String? = null,
    /** What was received. */
    val uris: List<Uri> = emptyList(),
    val problem: String? = null,
) {
    enum class Stage { ASKING, WAITING, MOVING, DONE, FAILED }

    val isOver get() = stage == Stage.DONE || stage == Stage.FAILED

    companion object {
        /** How long the Island says how it went. */
        private const val OVER_MS = 8_000L
        private const val PROGRESS_MS = 250L

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val mutableCurrent = MutableStateFlow<FileShare?>(null)
        val current: StateFlow<FileShare?> = mutableCurrent

        private val moved = HashMap<String, Long>()
        private var cancel: () -> Unit = {}
        private var answer: (Boolean) -> Unit = {}
        private var remover: Job? = null
        /** The last one that was cancelled in the Island. It can take a moment to stop. */
        @Volatile
        private var cancelled: String? = null
        private var progressedAt = 0L

        /** True if the Island shows it, so that notifications aren't needed. */
        fun isShown(id: String) = MergedSound.islandConnected.value && (mutableCurrent.value?.id == id || cancelled == id)

        fun isCancelled(id: String) = cancelled == id

        @Synchronized
        fun start(share: FileShare, onAnswer: (Boolean) -> Unit = {}, onCancel: () -> Unit) {
            remover?.cancel()
            moved.clear()
            answer = onAnswer
            cancel = onCancel
            mutableCurrent.value = share
        }

        @Synchronized
        fun update(id: String, change: (FileShare) -> FileShare) {
            val share = mutableCurrent.value?.takeIf { it.id == id && !it.isOver } ?: return
            mutableCurrent.value = change(share)
        }

        /** [bytes] of one of the files. */
        @Synchronized
        fun progress(id: String, file: String, bytes: Long) = update(id) { share ->
            moved[file] = bytes
            // Files arrive in many small pieces.
            val now = SystemClock.elapsedRealtime()
            if (share.stage == Stage.MOVING && now - progressedAt < PROGRESS_MS) return@update share
            progressedAt = now
            val percent = if (share.size > 0) (moved.values.sum() * 100 / share.size).toInt().coerceIn(0, 100) else 0
            share.copy(stage = Stage.MOVING, percent = percent)
        }

        /** Nothing happens if it's already over. */
        @Synchronized
        fun finish(id: String, stage: Stage, problem: String? = null) {
            val share = mutableCurrent.value?.takeIf { it.id == id && !it.isOver } ?: return
            mutableCurrent.value = share.copy(stage = stage, problem = problem)
            remover?.cancel()
            remover = scope.launch {
                delay(OVER_MS)
                remove(id)
            }
        }

        @Synchronized
        fun remove(id: String) {
            if (mutableCurrent.value?.id == id) mutableCurrent.value = null
        }

        fun answer(accept: Boolean) {
            val share = mutableCurrent.value?.takeIf { it.stage == Stage.ASKING } ?: return
            if (accept) update(share.id) { it.copy(stage = Stage.MOVING) } else remove(share.id)
            answer.invoke(accept)
        }

        fun cancel() {
            val share = mutableCurrent.value?.takeIf { !it.isOver } ?: return
            cancelled = share.id
            remove(share.id)
            cancel.invoke()
        }
    }
}
