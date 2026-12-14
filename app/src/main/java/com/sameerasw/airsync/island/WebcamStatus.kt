package com.sameerasw.airsync.island

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sameerasw.airsync.R
import com.sameerasw.airsync.webcam.PhoneCamera
import com.sameerasw.airsync.webcam.WebcamActivity

/** This phone is the Mac's webcam. */
@Composable
fun WebcamStatus(accent: Color, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BadgedIcon(R.drawable.rounded_videocam_24, R.drawable.rounded_laptop_mac_24, accent)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                IslandText(stringResource(R.string.webcam_title), 16, FontWeight.SemiBold)
                IslandText(stringResource(R.string.webcam_text), 13, color = Color.White.copy(alpha = 0.7f))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(stringResource(R.string.webcam_controls), Modifier.weight(1f)) { runCatching { WebcamActivity.open(context) } }
            Pill(stringResource(R.string.webcam_stop), Modifier.weight(1f), accent, inkOn(accent)) { PhoneCamera.stop() }
        }
    }
}
