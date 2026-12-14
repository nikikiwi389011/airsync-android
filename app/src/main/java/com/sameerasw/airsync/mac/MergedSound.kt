package com.sameerasw.airsync.mac

import android.content.Context
import com.sameerasw.airsync.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
    val mirror: Boolean = false,
    /** Plays through the device's own speakers. */
    val speakers: Boolean = false
) {
    private val connection get() = Triple(name, toPhone, mirror)

    enum class State { ASK, PLAYING, READY, SEPARATE }

    fun title(context: Context): String = when {
        mirror -> context.getString(R.string.merged_sound_mirror)
        speakers -> context.getString(if (toPhone) R.string.merged_sound_phone_speakers else R.string.merged_sound_mac_speakers)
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
                mirror -> R.string.merged_sound_playing_mirror
                else -> R.string.merged_sound_playing_phone
            }
        )
    }

    /** Which device the headphones are connected to, or null if it isn't about headphones. */
    fun place(context: Context, macName: String?): String? = when {
        mirror || speakers -> null
        toPhone -> context.getString(R.string.merged_sound_on_phone)
        else -> context.getString(
            R.string.merged_sound_on_device, macName?.takeIf { it.isNotBlank() } ?: context.getString(R.string.merged_sound_your_mac)
        )
    }

    /** Either device can play both sounds, as neither or both have headphones. Those are named here. */
    data class Choice(val phoneOutput: String?, val macOutput: String?, val problem: String?, val connecting: Boolean)

    /** Why nothing can be merged. */
    data class Limits(val enabled: Boolean, val needsAdb: Boolean)

    companion object {
        private val mutableChoice = MutableStateFlow<Choice?>(null)
        val choice: StateFlow<Choice?> = mutableChoice

        private val mutableLimits = MutableStateFlow<Limits?>(null)
        /** Null when disconnected from the Mac. */
        val limits: StateFlow<Limits?> = mutableLimits

        private val mutableCurrent = MutableStateFlow<MergedSound?>(null)
        val current: StateFlow<MergedSound?> = mutableCurrent

        /** True while AirSync on the Mac mirrors this phone. Questions still show then. */
        private val hidden = MutableStateFlow(false)
        val mirrored: StateFlow<Boolean> = hidden
        val shown: Flow<MergedSound?> = combine(current, hidden) { sound, hidden -> sound?.takeIf { !hidden || it.state == State.ASK } }

        private val mutablePopup = MutableStateFlow<MergedSound?>(null)
        /** Set for a moment when merging starts or stops. */
        val popup: StateFlow<MergedSound?> = mutablePopup

        internal suspend fun runPopup() {
            var last: MergedSound? = null
            val merged = current.map { sound -> sound?.takeIf { it.state == State.PLAYING || it.state == State.READY } }
            combine(merged, hidden, ::Pair).distinctUntilChangedBy { (next, hidden) -> next?.connection to hidden }.collectLatest { (next, hidden) ->
                // Says afterwards what's different.
                if (hidden) return@collectLatest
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
            hidden.value = data?.optBoolean("hidden") == true
            fun text(key: String) = data?.optString(key)?.takeIf { it.isNotBlank() }
            mutableLimits.value = data?.let { Limits(it.optBoolean("enabled", true), it.optBoolean("needsADB")) }
            mutableChoice.value = if (data?.optString("state") != "choose") null
            else Choice(text("phoneOutput"), text("macOutput"), text("problem"), data.optBoolean("connecting"))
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
                data.optBoolean("mirror"),
                data.optBoolean("speakers")
            )
            if (next != mutableCurrent.value && next?.state == State.ASK) remember.value = false
            mutableCurrent.value = next
        }

        /** Merges into this device, if there's a [choice]. */
        fun pick(toPhone: Boolean) = MacCompanion.send(
            "audioAnswer",
            JSONObject().put("merge", true).put("remember", false).put("name", "").put("toPhone", toPhone)
                .put("mirror", false).put("choose", true)
        )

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
