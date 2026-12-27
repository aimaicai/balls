package com.hyperionsoftware.balls.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

// Plays one of the bundled MP3s (see MusicTrack/res/raw) on a loop - replaced the old
// from-scratch AudioTrack synthesis, which built a whole loop's worth of raw PCM in memory
// every time. MediaPlayer decodes the compressed file itself, so all this needs to do is
// load, loop and release it.
class BackgroundMusicPlayer(private val context: Context) {
    private var mediaPlayer: MediaPlayer? = null
    private var currentTrack: MusicTrack? = null

    // On top of the player's own volume setting: 1 while playing, lower once knocked out. Kept
    // across tracks, so the final round's music starts just as quiet for someone only watching.
    private var duck = 1f
    private var speed = 1f
    private val handler = Handler(Looper.getMainLooper())
    private var transition: Runnable? = null
    private var fadingOut = false

    // No-ops if this exact track is already playing, so callers can call start() freely
    // (e.g. on every onResume) without interrupting playback already in progress.
    fun start(track: MusicTrack = MusicTrack.CIELI_DI_ZUCCHERO) {
        if (currentTrack == track && mediaPlayer != null) return
        stop()
        currentTrack = track
        // Null if the resource fails to load/decode - left as a silent no-op rather than
        // crashing the match over background music.
        mediaPlayer = MediaPlayer.create(context, track.rawResId)?.apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            val volume = currentVolumeFraction()
            setVolume(volume, volume)
            isLooping = true
            start()
        }
    }

    // The player is out: the music winds down along with the slow motion, like a record losing
    // speed, then picks up again but stays in the background while they watch.
    fun windDown() {
        val from = duck
        animate(WIND_DOWN_MILLIS + HOLD_MILLIS + RECOVER_MILLIS) { elapsed ->
            if (elapsed < WIND_DOWN_MILLIS + HOLD_MILLIS) {
                val t = smooth(elapsed / WIND_DOWN_MILLIS.toFloat())
                applySpeed(1f + (SLOWED_SPEED - 1f) * t)
                applyDuck(from + (SLOWED_VOLUME - from) * t)
            } else {
                val t = smooth((elapsed - WIND_DOWN_MILLIS - HOLD_MILLIS) / RECOVER_MILLIS.toFloat())
                applySpeed(SLOWED_SPEED + (1f - SLOWED_SPEED) * t)
                applyDuck(SLOWED_VOLUME + (WATCHING_VOLUME - SLOWED_VOLUME) * t)
            }
        }
    }

    // Down to silence, then stops by itself.
    fun fadeOut() {
        val from = duck
        applySpeed(1f)
        fadingOut = true
        animate(FADE_OUT_MILLIS) { elapsed ->
            applyDuck(from * (1f - elapsed / FADE_OUT_MILLIS.toFloat()))
            if (elapsed >= FADE_OUT_MILLIS) stop()
        }
    }

    // Like stop(), but lets a fade-out already under way finish - leaving the match screen
    // right after a loss would otherwise cut it short.
    fun stopUnlessFading() {
        if (!fadingOut) stop()
    }

    // Back to normal, for a fresh match.
    fun resetEffects() {
        cancelTransition()
        applySpeed(1f)
        applyDuck(1f)
    }

    private fun animate(durationMillis: Long, step: (Long) -> Unit) {
        transition?.let { handler.removeCallbacks(it) }
        val start = SystemClock.uptimeMillis()
        val runnable = object : Runnable {
            override fun run() {
                val elapsed = (SystemClock.uptimeMillis() - start).coerceAtMost(durationMillis)
                if (elapsed < durationMillis) handler.postDelayed(this, STEP_MILLIS) else transition = null
                step(elapsed)
            }
        }
        transition = runnable
        runnable.run()
    }

    private fun cancelTransition() {
        transition?.let { handler.removeCallbacks(it) }
        transition = null
        fadingOut = false
    }

    private fun applyDuck(value: Float) {
        duck = value.coerceIn(0f, 1f)
        applyVolumeSetting()
    }

    private fun applySpeed(value: Float) {
        if (value == speed) return
        speed = value
        // Some devices reject speed changes - the music just keeps its pace there.
        runCatching {
            mediaPlayer?.let { it.playbackParams = it.playbackParams.setSpeed(value).setPitch(value) }
        }
    }

    private fun smooth(t: Float): Float = t.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

    fun stop() {
        // A wind-down carries on without a track, so music resumed later is at the right level.
        if (fadingOut) cancelTransition()
        mediaPlayer?.apply {
            stop()
            release()
        }
        mediaPlayer = null
        currentTrack = null
    }

    // Re-reads MusicSettings' current volume and applies it to whatever's already playing -
    // called on every slider move in Options/the pause menu so dragging it gives immediate
    // feedback, without needing to restart the track.
    fun applyVolumeSetting() {
        val volume = currentVolumeFraction()
        mediaPlayer?.setVolume(volume, volume)
    }

    private fun currentVolumeFraction(): Float = MusicSettings.getVolume(context) / 100f * duck

    private companion object {
        // Together about as long as the death sequence's slow motion (see GameRenderer).
        const val WIND_DOWN_MILLIS = 350L
        const val HOLD_MILLIS = 550L
        const val RECOVER_MILLIS = 1100L
        const val FADE_OUT_MILLIS = 500L
        const val STEP_MILLIS = 40L
        const val SLOWED_SPEED = 0.6f
        const val SLOWED_VOLUME = 0.25f
        const val WATCHING_VOLUME = 0.35f
    }
}
