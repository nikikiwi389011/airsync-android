package com.sameerasw.airsync.island

import com.sameerasw.airsync.mac.FileDrop
import com.sameerasw.airsync.mac.MergedSound
import com.sameerasw.airsync.quickshare.FileShare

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
    /** The Mac's volume, for a moment after the phone changed it. */
    val macVolume: Int? = null,
    /** The Mac mirrors this phone. */
    val mirroring: Boolean = false,
    /** This phone is the Mac's webcam. */
    val webcam: Boolean = false,
    /** Files are being dragged, which could be dropped here. */
    val drop: FileDrop.State? = null,
    /** Files on their way to or from another device. */
    val share: FileShare? = null,
    /** The Island is open with AirSync in it. */
    val open: Boolean = false,
)
