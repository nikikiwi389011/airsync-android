package com.sameerasw.airsync.island

import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sameerasw.airsync.R
import com.sameerasw.airsync.mac.MergedSound
import com.sameerasw.island.sdk.HostInfo
import com.sameerasw.island.sdk.compose.islandSnapshot

/** The question whether to merge both devices' sound, or what's merged now, like the Mac shows them. */
@Composable
fun MergedSoundExpanded(
    sound: MergedSound?,
    remember: Boolean,
    macName: String,
    /** The Mac's, while it plays the phone's sound. */
    volume: Int?,
    /** False once the headphones are gone. */
    canChoose: Boolean,
    host: HostInfo?,
    onTouch: () -> Unit,
    onRemember: (Boolean) -> Unit,
    onChoose: (Boolean) -> Unit,
    onHeight: (Int) -> Unit,
    onSnapshot: (Bitmap) -> Unit,
) {
    // Keeps the last one while the Island closes.
    val last = remember { arrayOfNulls<MergedSound>(1) }
    if (sound != null) last[0] = sound
    val shown = last[0] ?: return

    val density = LocalDensity.current
    val clearTop = with(density) { (host?.cameraClearancePx ?: 0).toDp() }
    val outset = with(density) { (host?.outsetPx ?: 0).toDp() }
    val sidePadding = with(density) { (host?.expandedPaddingPx ?: 0).toDp() } + outset + 8.dp
    val corner = with(density) { (host?.cornerPx ?: 0).toDp() }
    val accent = host?.accent?.let { Color(it) } ?: Color.White
    val asking = shown.state == MergedSound.State.ASK

    Column(
        Modifier
            .fillMaxWidth()
            .wrapContentHeight(align = Alignment.Top, unbounded = true)
            .onSizeChanged { onHeight(it.height) }
            .islandSnapshot(onSnapshot = onSnapshot)
            .clip(RoundedCornerShape(corner))
            .clickable(interactionSource = null, indication = null, onClick = onTouch)
            .padding(horizontal = sidePadding)
            .padding(top = clearTop + 8.dp, bottom = 16.dp),
    ) {
        MergedSoundStatus(shown, macName, volume, canChoose, accent, onChoose)
        if (asking) {
            if (shown.name != null) {
                Row(
                    Modifier
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .toggleable(remember, role = Role.Checkbox, onValueChange = onRemember)
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = remember,
                        onCheckedChange = null,
                        colors = CheckboxDefaults.colors(
                            checkedColor = accent,
                            uncheckedColor = Color.White.copy(alpha = 0.7f),
                            checkmarkColor = inkOn(accent),
                        ),
                    )
                    Spacer(Modifier.width(10.dp))
                    IslandText(stringResource(R.string.merged_sound_remember), 14)
                }
            } else {
                IslandText(
                    stringResource(R.string.merged_sound_cant_remember), 12,
                    color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(vertical = 10.dp),
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(stringResource(R.string.merged_sound_dont), Modifier.weight(1f), onClick = { onChoose(false) })
                Pill(stringResource(R.string.merged_sound_merge), Modifier.weight(1f), accent, inkOn(accent)) { onChoose(true) }
            }
        }
    }
}

/** What's merged, with a button to change that unless it's a question, and the Mac's volume. */
@Composable
fun MergedSoundStatus(
    sound: MergedSound,
    macName: String,
    volume: Int?,
    canChoose: Boolean,
    accent: Color,
    onChoose: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val asking = sound.state == MergedSound.State.ASK
    Column(modifier) {
        // Not if the headphones are gone.
        val place = if (!asking && canChoose) sound.place(context, macName) else null
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (sound.mirror) BadgedIcon(R.drawable.ic_cast_24, R.drawable.rounded_laptop_mac_24, accent)
            else BadgedIcon(
                if (sound.speakers) R.drawable.rounded_volume_up_24 else R.drawable.rounded_headphones_24,
                if (sound.toPhone) R.drawable.ic_smartphone_24 else R.drawable.rounded_laptop_mac_24,
                accent, showsBadge = place != null || sound.speakers,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                IslandText(if (asking) stringResource(R.string.merged_sound_ask) else sound.title(context), 16, FontWeight.SemiBold)
                if (place != null) IslandText(place, 13)
                IslandText(sound.text(context), 13, color = Color.White.copy(alpha = 0.7f))
            }
            if (!asking && canChoose) {
                Spacer(Modifier.width(12.dp))
                val merged = sound.state != MergedSound.State.SEPARATE
                Pill(stringResource(
                    when {
                        !merged -> R.string.merged_sound_merge
                        sound.mirror -> R.string.merged_sound_stop
                        else -> R.string.merged_sound_unmerge
                    }
                ), onClick = { onChoose(!merged) })
            }
        }
        if (!asking && volume != null) {
            Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    painterResource(if (volume == 0) R.drawable.rounded_volume_off_24 else R.drawable.rounded_volume_up_24),
                    null, Modifier.size(18.dp), tint = Color.White.copy(alpha = 0.7f),
                )
                val filled by animateFloatAsState(volume / 100f, label = "volume")
                Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.2f))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(filled).clip(CircleShape).background(accent))
                }
                IslandText("$volume%", 13, color = Color.White.copy(alpha = 0.7f))
            }
        }
    }
}

/** Asks which device should play both devices' sound. */
@Composable
internal fun MergedSoundChooser(
    choice: MergedSound.Choice,
    macName: String,
    accent: Color,
    onPick: (toPhone: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BadgedIcon(R.drawable.rounded_headphones_24, R.drawable.ic_smartphone_24, accent, showsBadge = false)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                IslandText(stringResource(R.string.merged_sound_ask), 16, FontWeight.SemiBold)
                IslandText(
                    if (choice.connecting) stringResource(R.string.merged_sound_choose_connecting)
                    else choice.problem ?: stringResource(R.string.merged_sound_choose_text),
                    13, color = Color.White.copy(alpha = 0.7f),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val speakers = stringResource(R.string.merged_sound_choose_speakers)
            DeviceOption(
                R.drawable.ic_smartphone_24, stringResource(R.string.merged_sound_choose_phone), choice.phoneOutput ?: speakers,
                accent, !choice.connecting, Modifier.weight(1f),
            ) { onPick(true) }
            DeviceOption(
                R.drawable.rounded_laptop_mac_24, macName.ifBlank { stringResource(R.string.merged_sound_choose_mac) }, choice.macOutput ?: speakers,
                accent, !choice.connecting, Modifier.weight(1f),
            ) { onPick(false) }
        }
    }
}

@Composable
private fun DeviceOption(
    @DrawableRes icon: Int, name: String, output: String, accent: Color, enabled: Boolean, modifier: Modifier, onClick: () -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color.White.copy(alpha = 0.12f))
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(vertical = 14.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(icon), null, Modifier.size(24.dp), tint = accent)
        Spacer(Modifier.height(6.dp))
        Text(name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = IslandFontFamily, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(output, color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp, fontFamily = IslandFontFamily, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** What's going on, with the device it's about in the corner. */
@Composable
internal fun BadgedIcon(@DrawableRes icon: Int, @DrawableRes badge: Int, accent: Color, showsBadge: Boolean = true) {
    Box {
        Box(Modifier.size(44.dp).clip(CircleShape).background(accent.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(22.dp), tint = accent)
        }
        if (showsBadge) {
            Box(
                Modifier.align(Alignment.BottomEnd).offset(x = 4.dp, y = 2.dp).size(20.dp).clip(CircleShape).background(accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(badge), null, Modifier.size(12.dp), tint = inkOn(accent))
            }
        }
    }
}

internal fun inkOn(color: Color) = if (color.luminance() > 0.5f) Color.Black else Color.White

@Composable
internal fun Pill(
    label: String,
    modifier: Modifier = Modifier,
    background: Color = Color.White.copy(alpha = 0.12f),
    ink: Color = Color.White,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(CircleShape)
            .background(background)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        IslandText(label, 14, FontWeight.SemiBold, ink)
    }
}

@Composable
internal fun IslandText(
    text: String,
    size: Int,
    weight: FontWeight = FontWeight.Medium,
    color: Color = Color.White,
    modifier: Modifier = Modifier,
) = Text(text = text, modifier = modifier, color = color, fontSize = size.sp, fontWeight = weight, fontFamily = IslandFontFamily)
