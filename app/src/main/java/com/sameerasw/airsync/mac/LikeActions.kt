package com.sameerasw.airsync.mac

import android.media.session.MediaController
import android.media.session.PlaybackState

/**
 * Reads whether a song is liked from the player's own like button, and presses it. Players such as Spotify
 * leave the rating out of the song's metadata, but their button says it: a song that can be unliked is liked.
 */
object LikeActions {
    private val NOT_LIKE = listOf("dislike", "playlist", "queue", "thumbs down", "thumb down")
    private val UNLIKE = listOf("unlike", "unheart", "unfavorite", "unfavourite", "remove from", "remove like")
    private val LIKE = listOf(
        "like", "heart", "favorite", "favourite", "add to collection", "add to library", "thumbs up", "thumb up"
    )

    /** Null when the player has no like button. */
    fun isLiked(controller: MediaController): Boolean? = find(controller).firstOrNull()?.second

    /** Null when the player has no like button. Does nothing if the song is already that way. */
    fun setLiked(controller: MediaController, liked: Boolean): Boolean? {
        val buttons = find(controller)
        if (buttons.isEmpty()) return null
        val (action, _) = buttons.firstOrNull { it.second == !liked } ?: return true
        controller.transportControls.sendCustomAction(action, action.extras)
        return true
    }

    /** The player's like buttons, each with whether it means the song is liked now. */
    private fun find(controller: MediaController): List<Pair<PlaybackState.CustomAction, Boolean>> =
        controller.playbackState?.customActions.orEmpty().mapNotNull { action ->
            val name = "${action.action} ${action.name}".lowercase().replace('_', ' ')
            when {
                NOT_LIKE.any(name::contains) -> null
                UNLIKE.any(name::contains) -> action to true
                LIKE.any(name::contains) -> action to false
                else -> null
            }
        }
}
