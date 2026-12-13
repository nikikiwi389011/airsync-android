package com.sameerasw.airsync.island

import android.graphics.Bitmap
import android.graphics.Region
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sameerasw.airsync.R
import com.sameerasw.island.sdk.HostInfo
import com.sameerasw.island.sdk.compose.islandSnapshot

/** Where dragged files can be dropped to send them to the Mac. */
@Composable
fun FileDropExpanded(macName: String, over: Boolean, host: HostInfo?, onHeight: (Int) -> Unit, onSnapshot: (Bitmap) -> Unit) {
    val density = LocalDensity.current
    val clearTop = with(density) { (host?.cameraClearancePx ?: 0).toDp() }
    val outset = with(density) { (host?.outsetPx ?: 0).toDp() }
    val sidePadding = with(density) { (host?.expandedPaddingPx ?: 0).toDp() } + outset + 8.dp
    val corner = with(density) { (host?.cornerPx ?: 0).toDp() }
    val accent = host?.accent?.let { Color(it) } ?: Color.White
    val view = LocalView.current
    DisposableEffect(view) {
        // The files are dropped on FileDrop's window, which can be below this one.
        if (Build.VERSION.SDK_INT >= 33) view.rootSurfaceControl?.setTouchableRegion(Region())
        onDispose { }
    }
    val circle by animateColorAsState(if (over) accent else accent.copy(alpha = 0.25f), label = "circle")

    Row(
        Modifier
            .fillMaxWidth()
            .wrapContentHeight(align = Alignment.Top, unbounded = true)
            .onSizeChanged { onHeight(it.height) }
            .islandSnapshot(onSnapshot = onSnapshot)
            .clip(RoundedCornerShape(corner))
            .padding(horizontal = sidePadding)
            .padding(top = clearTop + 12.dp, bottom = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(circle), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_laptop_24), null, Modifier.size(22.dp), tint = if (over) inkOn(accent) else accent)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            IslandText(
                stringResource(R.string.file_drop_title, macName.ifBlank { stringResource(R.string.island_default_device_name) }),
                16, FontWeight.SemiBold,
            )
            IslandText(stringResource(R.string.file_drop_text), 13, color = Color.White.copy(alpha = 0.7f))
        }
    }
}
