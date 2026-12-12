package com.sameerasw.airsync.mac

import android.content.Context
import com.sameerasw.airsync.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import org.json.JSONObject

/** What the Mac says about merging both devices' sound into the headphones connected to one of them. */
data class MergedSound(
    val state: State,
    /** The headphones, or null if there's no telling which ones they are. */
    val name: String?,
    /** True when the headphones are on the phone, false when they're on the Mac. */
    val toPhone: Boolean,
    val problem: String?,
    /** Not merged: the Mac plays the phone's sound because it mirrors the screen. */
    val mirror: Boolean = false
) {
    private val connection get() = Triple(name, toPhone, mirror)

    enum class State { ASK, PLAYING, READY, SEPARATE }

    fun title(context: Context): String = when {
        mirror -> context.getString(R.string.merged_sound_mirror)
        else -> name ?: context.getString(R.string.merged_sound_wired)
    }

    fun text(context: Context): String = when (state) {
        State.ASK -> context.getString(
            if (toPhone) R.string.merged_sound_ask_phone else R.string.merged_sound_ask_mac, title(context)
        )
        else -> problem ?: context.getString(
            when {
                state == State.SEPARATE -> R.string.merged_sound_separate
                toPhone -> R.string.merged_sound_playing_mac
                state == State.READY -> R.string.merged_sound_ready
                else -> R.string.merged_sound_playing_phone
            }
        )
    }

    companion object {
        private val mutableCurrent = MutableStateFlow<MergedSound?>(null)
        val current: StateFlow<MergedSound?> = mutableCurrent

        private val mutablePopup = MutableStateFlow<MergedSound?>(null)
        /** Set for a moment when merging starts or stops. */
        val popup: StateFlow<MergedSound?> = mutablePopup

        internal suspend fun runPopup() {
            var last: MergedSound? = null
            val merged = current.map { sound -> sound?.takeIf { it.state == State.PLAYING || it.state == State.READY } }
            merged.distinctUntilChangedBy { it?.connection }.collectLatest { next ->
                // Long enough that a quick restart doesn't count.
                delay(700)
                if (next?.connection == last?.connection) return@collectLatest
                // Its headphones can be gone.
                val shown = next ?: last?.copy(state = State.SEPARATE, problem = current.value?.problem)
                last = next
                if (current.value?.state == State.ASK) return@collectLatest
                mutablePopup.value = shown
                try {
                    delay(POPUP_MS)
                } finally {
                    mutablePopup.value = null
                }
            }
        }

        const val POPUP_MS = 4000L

        /** Whether "Remember for this device" is ticked, for as long as a question is shown. */
        val remember = MutableStateFlow(false)

        /** True while Essentials' Island shows what AirSync sends it, so a notification isn't needed. */
        val islandConnected = MutableStateFlow(false)

        /** Null when disconnected from the Mac. */
        internal fun update(data: JSONObject?) {
            val state = when (data?.optString("state")) {
                "ask" -> State.ASK
                "playing" -> State.PLAYING
                "ready" -> State.READY
                "separate" -> State.SEPARATE
                else -> null
            }
            val next = if (data == null || state == null) null else MergedSound(
                state,
                data.optString("name").takeIf { it.isNotBlank() },
                data.optBoolean("toPhone"),
                data.optString("problem").takeIf { it.isNotBlank() },
                data.optBoolean("mirror")
            )
            if (next != mutableCurrent.value && next?.state == State.ASK) remember.value = false
            mutableCurrent.value = next
        }

        fun choose(merge: Boolean) {
            val shown = mutableCurrent.value ?: return
            // Says what was asked, as the headphones can change while the answer is on its way.
            MacCompanion.send(
                "audioAnswer",
                JSONObject().put("merge", merge).put("remember", shown.name != null && remember.value)
                    .put("name", shown.name ?: "").put("toPhone", shown.toPhone)
                    .put("mirror", shown.mirror)
            )
        }
    }
}
