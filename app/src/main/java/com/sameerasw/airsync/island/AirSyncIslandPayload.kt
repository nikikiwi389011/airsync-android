package com.sameerasw.airsync.island

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.sameerasw.airsync.R
import com.sameerasw.airsync.mac.MergedSound
import com.sameerasw.airsync.utils.MacModelMapper
import com.sameerasw.island.sdk.IslandAction
import com.sameerasw.island.sdk.IslandActionType
import com.sameerasw.island.sdk.IslandCellPayload
import com.sameerasw.island.sdk.IslandExpandedPayload
import com.sameerasw.island.sdk.IslandInteractionsPayload
import com.sameerasw.island.sdk.IslandItemPayload
import com.sameerasw.island.sdk.IslandLinePayload
import com.sameerasw.island.sdk.IslandOptionPayload
import com.sameerasw.island.sdk.IslandPayload
import com.sameerasw.island.sdk.IslandPlacement
import com.sameerasw.island.sdk.IslandTone

class AirSyncIslandContent(val payload: IslandPayload, val assets: Map<String, Bitmap>)

object AirSyncIslandPayload {
    const val ITEM_KEY = "mac"
    const val ASK_KEY = "merge_sound"
    const val SOUND_KEY = "merged_sound"
    const val MIRROR_KEY = "mirroring"
    const val DROP_KEY = "drop_file"
    const val OPTION_BATTERY = "battery"
    const val OPTION_DISCONNECTED = "disconnected"

    private const val PRIORITY = 58
    private const val SOUND_PRIORITY = 57
    private const val MIRROR_PRIORITY = 56
    private const val DROP_PRIORITY = 55
    private const val DROP_PRIORITY_OVERRIDE = 10
    private const val ASK_PRIORITY = 11
    private const val ICON_ID = "device"
    private const val SOUND_ICON_ID = "headphones"
    private const val MIRROR_ICON_ID = "mirror"
    private const val DROP_ICON_ID = "drop"
    private const val VOLUME_ICON_ID = "volume"
    private const val ICON_SIZE_PX = 96
    private const val HEIGHT_DP = 300

    fun build(context: Context, state: AirSyncIslandState): AirSyncIslandContent {
        val options = listOf(
            IslandOptionPayload(OPTION_BATTERY, context.getString(R.string.island_setting_battery_title), state.showBattery),
            IslandOptionPayload(OPTION_DISCONNECTED, context.getString(R.string.island_setting_disconnected_title), state.showWhenDisconnected),
        )
        val assets = HashMap<String, Bitmap>()
        // Otherwise it's only shown with the Mac, so it doesn't take up space.
        val showsSound = state.sound?.state == MergedSound.State.ASK || state.soundChanged || state.soundOpen || state.macVolume != null
        val sound = state.sound?.takeIf { showsSound }?.let { soundItem(context, it, state.macVolume, assets) }
        val drop = if (state.drop != null || state.dropOpen) dropItem(context, state, assets) else null
        val mirror = if (state.mirroring) mirrorItem(context, assets) else null
        if (!state.connected && !(state.hasDevice && state.showWhenDisconnected)) {
            return AirSyncIslandContent(IslandPayload(items = listOfNotNull(drop, mirror, sound), options = options), assets)
        }

        val iconRes = MacModelMapper.getTileIconRes(state.name, state.model, state.deviceType)
        bitmap(context, iconRes)?.let { assets[ICON_ID] = it }

        val hasBattery = state.batteryLevel in 0..100
        val cells = buildList {
            add(IslandCellPayload(key = "$ITEM_KEY.icon", iconId = ICON_ID.takeIf { it in assets }, tone = IslandTone.ACCENT))
            if (state.connected && state.showBattery && hasBattery) {
                add(IslandCellPayload(key = "$ITEM_KEY.battery", text = "${state.batteryLevel}%", tone = IslandTone.NONE))
            }
        }
        val lineEnd = when {
            !state.connected -> context.getString(R.string.disconnected)
            !hasBattery -> context.getString(R.string.island_connected)
            state.isCharging -> context.getString(R.string.island_battery_charging, state.batteryLevel)
            else -> "${state.batteryLevel}%"
        }
        val item = IslandItemPayload(
            key = ITEM_KEY,
            priority = PRIORITY,
            placement = IslandPlacement.DYNAMIC,
            compact = cells,
            compactVisible = state.connected,
            expanded = IslandExpandedPayload(heightDp = HEIGHT_DP),
            line = IslandLinePayload(
                start = state.name.ifBlank { context.getString(R.string.island_default_device_name) },
                end = lineEnd,
                iconId = ICON_ID.takeIf { it in assets },
                tone = IslandTone.ACCENT,
            ),
            interactions = IslandInteractionsPayload(
                onLongPress = IslandAction(IslandActionType.OPEN_APP),
            ),
        )
        return AirSyncIslandContent(IslandPayload(items = listOfNotNull(drop, mirror, sound, item), options = options), assets)
    }

    private fun dropItem(context: Context, state: AirSyncIslandState, assets: MutableMap<String, Bitmap>): IslandItemPayload {
        bitmap(context, R.drawable.ic_laptop_24)?.let { assets[DROP_ICON_ID] = it }
        return IslandItemPayload(
            key = DROP_KEY,
            priority = DROP_PRIORITY,
            priorityOverride = DROP_PRIORITY_OVERRIDE,
            compact = listOf(
                IslandCellPayload(key = "$DROP_KEY.icon", iconId = DROP_ICON_ID, tone = IslandTone.ACCENT),
                IslandCellPayload(key = "$DROP_KEY.text", text = context.getString(R.string.file_drop_compact), tone = IslandTone.NONE),
            ),
            // Still there while it closes.
            compactVisible = state.drop != null,
            hidesOthers = true,
            expanded = IslandExpandedPayload(heightDp = 120),
            line = IslandLinePayload(
                start = context.getString(R.string.file_drop_compact), end = state.name, iconId = DROP_ICON_ID, tone = IslandTone.ACCENT,
            ),
        )
    }

    private fun mirrorItem(context: Context, assets: MutableMap<String, Bitmap>): IslandItemPayload {
        bitmap(context, R.drawable.ic_cast_24)?.let { assets[MIRROR_ICON_ID] = it }
        return IslandItemPayload(
            key = MIRROR_KEY,
            priority = MIRROR_PRIORITY,
            compact = listOf(IslandCellPayload(key = "$MIRROR_KEY.icon", iconId = MIRROR_ICON_ID, tone = IslandTone.ACCENT)),
            expanded = IslandExpandedPayload(heightDp = 160),
            line = IslandLinePayload(
                start = context.getString(R.string.mirror_island_title),
                end = context.getString(R.string.mirror_island_text),
                iconId = MIRROR_ICON_ID,
                tone = IslandTone.ACCENT,
            ),
        )
    }

    private fun soundItem(context: Context, sound: MergedSound, volume: Int?, assets: MutableMap<String, Bitmap>): IslandItemPayload {
        bitmap(context, R.drawable.rounded_headphones_24)?.let { assets[SOUND_ICON_ID] = it }
        val asking = sound.state == MergedSound.State.ASK
        val level = volume.takeIf { !asking }
        if (level != null) {
            bitmap(context, if (level == 0) R.drawable.rounded_volume_off_24 else R.drawable.rounded_volume_up_24)?.let { assets[VOLUME_ICON_ID] = it }
        }
        val key = soundKey(sound)
        return IslandItemPayload(
            key = key,
            priority = SOUND_PRIORITY,
            priorityOverride = if (asking || level != null) ASK_PRIORITY else null,
            compact = buildList {
                add(IslandCellPayload(key = "$key.icon", iconId = if (level != null) VOLUME_ICON_ID else SOUND_ICON_ID, tone = IslandTone.ACCENT))
                if (level != null) {
                    add(IslandCellPayload(key = "$key.level", text = "$level%", level = level, tone = IslandTone.NONE))
                }
                if (asking) {
                    add(IslandCellPayload(key = "$key.text", text = context.getString(R.string.merged_sound_compact), tone = IslandTone.NONE))
                }
            },
            // Opens by itself for a moment when it changes.
            compactVisible = asking || level != null,
            expanded = IslandExpandedPayload(heightDp = if (asking) 220 else 140),
            line = IslandLinePayload(
                start = if (asking) context.getString(R.string.merged_sound_ask) else sound.title(context),
                end = if (asking) sound.title(context) else sound.text(context),
                iconId = SOUND_ICON_ID,
                tone = IslandTone.ACCENT,
            ),
        )
    }

    fun soundKey(sound: MergedSound) = if (sound.state == MergedSound.State.ASK) ASK_KEY else SOUND_KEY

    private fun bitmap(context: Context, @DrawableRes res: Int): Bitmap? =
        ContextCompat.getDrawable(context, res)?.toBitmap(ICON_SIZE_PX, ICON_SIZE_PX)
}
