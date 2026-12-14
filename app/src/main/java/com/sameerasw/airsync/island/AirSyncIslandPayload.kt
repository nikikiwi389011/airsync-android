package com.sameerasw.airsync.island

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import com.sameerasw.airsync.R
import com.sameerasw.airsync.mac.MergedSound
import com.sameerasw.airsync.quickshare.FileShare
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
    /** The only one: whatever AirSync does shows in it, rather than next to it. */
    const val ITEM_KEY = "mac"
    const val OPTION_BATTERY = "battery"
    const val OPTION_DISCONNECTED = "disconnected"

    private const val PRIORITY = 58
    private const val DROP_PRIORITY = 10
    private const val SOUND_PRIORITY = 11
    private const val SHARE_PRIORITY = 12
    private const val ICON_ID = "icon"
    private const val ICON_SIZE_PX = 96
    private const val HEIGHT_DP = 300

    fun build(context: Context, state: AirSyncIslandState): AirSyncIslandContent {
        val options = listOf(
            IslandOptionPayload(OPTION_BATTERY, context.getString(R.string.island_setting_battery_title), state.showBattery),
            IslandOptionPayload(OPTION_DISCONNECTED, context.getString(R.string.island_setting_disconnected_title), state.showWhenDisconnected),
        )
        val paired = state.connected || (state.hasDevice && state.showWhenDisconnected)
        val look = look(context, state)
        if (look == null && !paired && !state.open) return AirSyncIslandContent(IslandPayload(items = emptyList(), options = options), emptyMap())

        val icon = look?.icon ?: macIcon(context, state)
        val assets = if (icon == null) emptyMap() else mapOf(ICON_ID to icon)
        val hasBattery = state.batteryLevel in 0..100
        val text = if (look != null) look.text else "${state.batteryLevel}%".takeIf { state.connected && state.showBattery && hasBattery }
        val lineEnd = look?.lineEnd ?: when {
            !state.connected -> context.getString(R.string.disconnected)
            !hasBattery -> context.getString(R.string.island_connected)
            state.isCharging -> context.getString(R.string.island_battery_charging, state.batteryLevel)
            else -> "${state.batteryLevel}%"
        }
        val item = IslandItemPayload(
            key = ITEM_KEY,
            priority = PRIORITY,
            priorityOverride = look?.priority,
            placement = IslandPlacement.DYNAMIC,
            compact = buildList {
                add(IslandCellPayload(key = "$ITEM_KEY.icon", iconId = ICON_ID.takeIf { it in assets }, tone = IslandTone.ACCENT))
                if (text != null) add(IslandCellPayload(key = "$ITEM_KEY.text", text = text, level = look?.level, tone = IslandTone.NONE))
            },
            compactVisible = state.connected || look != null,
            hidesOthers = state.drop != null,
            expanded = IslandExpandedPayload(heightDp = HEIGHT_DP),
            line = IslandLinePayload(
                start = look?.lineStart ?: state.name.ifBlank { context.getString(R.string.island_default_device_name) },
                end = lineEnd,
                iconId = ICON_ID.takeIf { it in assets },
                tone = IslandTone.ACCENT,
            ),
            interactions = IslandInteractionsPayload(
                onLongPress = IslandAction(IslandActionType.OPEN_APP),
            ),
        )
        return AirSyncIslandContent(IslandPayload(items = listOf(item), options = options), assets)
    }

    private class Look(
        val icon: Bitmap?,
        val text: String?,
        val priority: Int,
        val lineStart: String,
        val lineEnd: String,
        val level: Int? = null,
    )

    /** What AirSync does that needs more than another icon. The most urgent one, as there's only one item. */
    private fun look(context: Context, state: AirSyncIslandState): Look? {
        val sound = state.sound
        val share = state.share
        return when {
            state.drop != null -> Look(
                bitmap(context, R.drawable.ic_laptop_24), context.getString(R.string.file_drop_compact), DROP_PRIORITY,
                context.getString(R.string.file_drop_compact), state.name,
            )
            sound?.state == MergedSound.State.ASK -> Look(
                bitmap(context, R.drawable.rounded_headphones_24), context.getString(R.string.merged_sound_compact), SOUND_PRIORITY,
                context.getString(R.string.merged_sound_ask), sound.title(context),
            )
            sound != null && state.macVolume != null -> Look(
                bitmap(context, if (state.macVolume == 0) R.drawable.rounded_volume_off_24 else R.drawable.rounded_volume_up_24),
                "${state.macVolume}%", SOUND_PRIORITY, sound.title(context), sound.text(context), state.macVolume,
            )
            share != null -> shareLook(context, share)
            else -> null
        }
    }

    private fun shareLook(context: Context, share: FileShare): Look {
        val moving = share.stage == FileShare.Stage.MOVING
        val text = when (share.stage) {
            FileShare.Stage.ASKING -> context.getString(R.string.file_share_compact_asking)
            FileShare.Stage.WAITING -> null
            FileShare.Stage.MOVING -> "${share.percent}%"
            FileShare.Stage.DONE -> context.getString(R.string.file_share_compact_done)
            FileShare.Stage.FAILED -> context.getString(R.string.file_share_compact_failed)
        }
        return Look(
            badged(context, if (share.sending) R.drawable.ic_upload_24 else R.drawable.ic_download_24, R.drawable.rounded_laptop_mac_24),
            text, SHARE_PRIORITY, share.title(context), if (moving) "${share.percent}%" else share.what(context), share.percent.takeIf { moving },
        )
    }

    /** The Mac, or what it does with this phone now. */
    private fun macIcon(context: Context, state: AirSyncIslandState): Bitmap? {
        val sound = state.sound?.takeIf { it.state == MergedSound.State.PLAYING || it.state == MergedSound.State.READY }
        return when {
            state.webcam -> badged(context, R.drawable.rounded_videocam_24, R.drawable.rounded_laptop_mac_24)
            !state.connected -> null
            state.mirroring || sound?.mirror == true -> badged(context, R.drawable.ic_cast_24, R.drawable.rounded_laptop_mac_24)
            sound != null -> badged(
                context, if (sound.speakers) R.drawable.rounded_volume_up_24 else R.drawable.rounded_headphones_24, if (sound.toPhone) R.drawable.ic_smartphone_24 else R.drawable.rounded_laptop_mac_24
            )
            else -> null
        } ?: bitmap(context, MacModelMapper.getTileIconRes(state.name, state.model, state.deviceType))
    }

    /** An icon with a smaller one in its corner, like [BadgedIcon] but in a single color, as the Island tints it. */
    private fun badged(context: Context, @DrawableRes icon: Int, @DrawableRes badge: Int): Bitmap? {
        val main = ContextCompat.getDrawable(context, icon) ?: return null
        val corner = ContextCompat.getDrawable(context, badge) ?: return null
        val size = ICON_SIZE_PX
        val result = createBitmap(size, size)
        val canvas = Canvas(result)
        main.setBounds(0, 0, size * 84 / 100, size * 84 / 100)
        main.draw(canvas)
        val start = size * 46 / 100
        // Keeps them apart.
        val gap = size * 6f / 100
        canvas.drawRoundRect(
            start - gap, start - gap, size + gap, size + gap, size / 5f, size / 5f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { blendMode = BlendMode.CLEAR },
        )
        corner.setBounds(start, start, size, size)
        corner.draw(canvas)
        return result
    }

    private fun bitmap(context: Context, @DrawableRes res: Int): Bitmap? =
        ContextCompat.getDrawable(context, res)?.toBitmap(ICON_SIZE_PX, ICON_SIZE_PX)
}
