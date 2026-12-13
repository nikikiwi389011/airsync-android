package com.sameerasw.airsync.island

import android.content.Context
import android.graphics.Bitmap
import android.text.format.Formatter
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sameerasw.airsync.R
import com.sameerasw.airsync.quickshare.FileShare
import com.sameerasw.airsync.quickshare.FileShare.Stage
import com.sameerasw.island.sdk.HostInfo
import com.sameerasw.island.sdk.compose.islandSnapshot

/** Files that another device wants to send, that are on their way, or that arrived. */
@Composable
fun FileShareExpanded(
    share: FileShare,
    host: HostInfo?,
    onTouch: () -> Unit,
    onAnswer: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
    onHeight: (Int) -> Unit,
    onSnapshot: (Bitmap) -> Unit,
) {
    val density = LocalDensity.current
    val clearTop = with(density) { (host?.cameraClearancePx ?: 0).toDp() }
    val outset = with(density) { (host?.outsetPx ?: 0).toDp() }
    val sidePadding = with(density) { (host?.expandedPaddingPx ?: 0).toDp() } + outset + 8.dp
    val corner = with(density) { (host?.cornerPx ?: 0).toDp() }

    FileShareStatus(
        share = share,
        accent = host?.accent?.let { Color(it) } ?: Color.White,
        onAnswer = onAnswer,
        onCancel = onCancel,
        onOpen = onOpen,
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

@Composable
fun FileShareStatus(
    share: FileShare,
    accent: Color,
    onAnswer: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val faded = Color.White.copy(alpha = 0.7f)
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BadgedIcon(
                if (share.sending) R.drawable.ic_upload_24 else R.drawable.ic_download_24, R.drawable.rounded_laptop_mac_24, accent,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                IslandText(share.title(context), 16, FontWeight.SemiBold)
                IslandText(share.problem ?: share.what(context), 13, color = faded)
                if (share.pin != null && (share.stage == Stage.ASKING || share.stage == Stage.WAITING)) {
                    IslandText(stringResource(R.string.file_share_pin, share.pin), 13, color = faded)
                }
            }
            if (share.stage == Stage.WAITING || share.stage == Stage.MOVING) {
                Spacer(Modifier.width(12.dp))
                Pill(stringResource(R.string.file_share_cancel), onClick = onCancel)
            } else if (share.stage == Stage.DONE && share.uris.isNotEmpty()) {
                Spacer(Modifier.width(12.dp))
                Pill(stringResource(R.string.file_share_open), Modifier, accent, inkOn(accent), onOpen)
            }
        }
        if (share.stage == Stage.MOVING) {
            Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val filled by animateFloatAsState(share.percent / 100f, label = "progress")
                Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.2f))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(filled).clip(CircleShape).background(accent))
                }
                IslandText("${share.percent}%", 13, color = faded)
            }
        }
        if (share.stage == Stage.ASKING) {
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(stringResource(R.string.file_share_decline), Modifier.weight(1f), onClick = { onAnswer(false) })
                Pill(stringResource(R.string.file_share_accept), Modifier.weight(1f), accent, inkOn(accent)) { onAnswer(true) }
            }
        }
    }
}

internal fun FileShare.title(context: Context): String = context.getString(
    when (stage) {
        Stage.ASKING -> R.string.file_share_asking
        Stage.WAITING -> R.string.file_share_waiting
        Stage.MOVING -> if (sending) R.string.file_share_sending else R.string.file_share_receiving
        Stage.DONE -> if (sending) R.string.file_share_sent else R.string.file_share_received
        Stage.FAILED -> if (sending) R.string.file_share_not_sent else R.string.file_share_not_received
    },
    device,
)

/** The files, and how big they are. */
internal fun FileShare.what(context: Context): String {
    val names = files.singleOrNull() ?: context.resources.getQuantityString(R.plurals.file_share_files, files.size, files.size)
    return if (size > 0) "$names · ${Formatter.formatShortFileSize(context, size)}" else names
}
