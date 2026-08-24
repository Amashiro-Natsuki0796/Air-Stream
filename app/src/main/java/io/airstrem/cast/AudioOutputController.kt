package io.airstrem.cast

import android.content.Context
import android.media.AudioManager

/** Mutes only the phone media stream during casting and restores its exact level. */
class AudioOutputController(context: Context) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var previousVolume: Int? = null

    fun mute() {
        if (previousVolume != null) return
        previousVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
    }

    fun restore() {
        val volume = previousVolume ?: return
        previousVolume = null
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
    }
}