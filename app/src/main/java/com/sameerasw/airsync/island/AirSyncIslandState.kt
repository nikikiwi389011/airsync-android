package com.sameerasw.airsync.island

import com.sameerasw.airsync.mac.FileDrop
import com.sameerasw.airsync.mac.MergedSound

data class AirSyncIslandState(
    val connected: Boolean = false,
    val hasDevice: Boolean = false,
    val name: String = "",
    val model: String? = null,
    val deviceType: String? = null,
    val batteryLevel: Int = -1,
    val isCharging: Boolean = false,
    val showBattery: Boolean = true,
    val showWhenDisconnected: Boolean = true,
    val sound: MergedSound? = null,
    /** Merging just started or stopped. */
    val soundChanged: Boolean = false,
    /** What's merged is open by itself, rather than with the Mac. */
    val soundOpen: Boolean = false,
    /** The Mac's volume, for a moment after the phone changed it. */
    val macVolume: Int? = null,
    /** The Mac mirrors this phone, whose screen was turned back on here. */
    val mirroring: Boolean = false,
    /** Files are being dragged, which could be dropped here. */
    val drop: FileDrop.State? = null,
    val dropOpen: Boolean = false,
)
