package com.sameerasw.airsync.island

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sameerasw.airsync.R
import com.sameerasw.airsync.mac.MirrorGuard
import com.sameerasw.island.sdk.HostInfo
import com.sameerasw.island.sdk.compose.islandSnapshot

@Composable
fun MirrorExpanded(host: HostInfo?, onTouch: () -> Unit, onHeight: (Int) -> Unit, onSnapshot: (Bitmap) -> Unit) {
    val density = LocalDensity.current
    val clearTop = with(density) { (host?.cameraClearancePx ?: 0).toDp() }
    val outset = with(density) { (host?.outsetPx ?: 0).toDp() }
    val sidePadding = with(density) { (host?.expandedPaddingPx ?: 0).toDp() } + outset + 8.dp
    val corner = with(density) { (host?.cornerPx ?: 0).toDp() }

    MirrorStatus(
        accent = host?.accent?.let { Color(it) } ?: Color.White,
        modifier = Modifier
            .fillMaxWidth()
            .wrapContentHeight(align = Alignment.Top, unbounded = true)
            .onSizeChanged { onHeight(it.height) }
            .islandSnapshot(onSnapshot = onSnapshot)
            .clip(RoundedCornerShape(corner))
            .clickable(interactionSource = null, indication = null, onClick = onTouch)
            .padding(horizontal = sidePadding)
            .padding(top = clearTop + 8.dp, bottom = 16.dp),
    )
}

/** The Mac still mirrors this phone, whose screen was turned back on here. */
@Composable
fun MirrorStatus(accent: Color, modifier: Modifier = Modifier) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(accent.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_cast_24), null, Modifier.size(22.dp), tint = accent)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                IslandText(stringResource(R.string.mirror_island_title), 16, FontWeight.SemiBold)
                IslandText(stringResource(R.string.mirror_island_text), 13, color = Color.White.copy(alpha = 0.7f))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(stringResource(R.string.mirror_island_screen_off), Modifier.weight(1f), onClick = MirrorGuard::turnScreenOff)
            Pill(stringResource(R.string.mirror_guard_end), Modifier.weight(1f), accent, inkOn(accent), MirrorGuard::endMirroring)
        }
    }
}
