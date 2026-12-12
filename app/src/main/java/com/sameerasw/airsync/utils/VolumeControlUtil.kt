package com.sameerasw.airsync.utils

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.sameerasw.airsync.mac.MacVolumeRelay

object VolumeControlUtil {
    private const val TAG = "VolumeControlUtil"

    /**
     * Set system volume to a specific percentage (0-100)
     */
    fun setVolume(context: Context, volumePercentage: Int): Boolean {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

            // Clamp volume percentage between 0 and 100
            val clampedPercentage = volumePercentage.coerceIn(0, 100)

            // Calculate the actual volume level
            val targetVolume = MacVolumeRelay.levelToSet((clampedPercentage * maxVolume / 100f).toInt(), maxVolume)

            // Set the volume
            audioManager.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                targetVolume,
                AudioManager.FLAG_SHOW_UI
            )

            Log.d(TAG, "Volume set to $clampedPercentage% (level: $targetVolume/$maxVolume)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting volume: ${e.message}")
            false
        }
    }

    /**
     * Get current volume as percentage (0-100)
     */
    fun getCurrentVolumePercentage(context: Context): Int {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

            if (maxVolume > 0) {
                (currentVolume * 100 / maxVolume)
            } else {
                0
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting current volume: ${e.message}")
            0
        }
    }

    /**
     * Increase volume by specified percentage
     */
    fun increaseVolume(context: Context, incrementPercentage: Int = 10): Boolean {
        val currentPercentage = getCurrentVolumePercentage(context)
        val newPercentage = (currentPercentage + incrementPercentage).coerceAtMost(100)
        return setVolume(context, newPercentage)
    }

    /**
     * Decrease volume by specified percentage
     */
    fun decreaseVolume(context: Context, decrementPercentage: Int = 10): Boolean {
        val currentPercentage = getCurrentVolumePercentage(context)
        val newPercentage = (currentPercentage - decrementPercentage).coerceAtLeast(0)
        return setVolume(context, newPercentage)
    }

    /**
     * Change the volume like the phone's own buttons do: one step up or down, or mute. Unmuting goes back to
     * the volume from before. [direction] is one of AudioManager's ADJUST_ values.
     */
    fun adjust(context: Context, direction: Int): Boolean {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error adjusting volume: ${e.message}")
            false
        }
    }

    fun isMuted(context: Context): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
    }

    /**
     * Mute/unmute media
     */
    fun toggleMute(context: Context): Boolean = adjust(context, AudioManager.ADJUST_TOGGLE_MUTE)
}
