package com.audiobookshelf.app.media

import android.content.Context
import com.audiobookshelf.app.R
import com.audiobookshelf.app.data.LocalMediaProgress
import com.audiobookshelf.app.data.MediaProgress
import com.audiobookshelf.app.data.MediaProgressWrapper
import kotlin.math.ceil

/** Progress details for Android Auto browse lists */
object AutoProgressText {
  /** Playback speed the time left is shown at (set by the player service when building lists) */
  @Volatile var playbackRate: Float = 1f

  /** Finished, accounting for downloads wrongly marked finished with listening left (#2159) */
  fun isFinished(progress: MediaProgressWrapper): Boolean =
    if (progress is LocalMediaProgress) progress.isFinishedForPlayback else progress.isFinished

  /** Seconds left for an item in progress, null when not started, finished or unknown */
  fun secondsLeft(progress: MediaProgressWrapper?): Double? {
    if (progress == null || progress.currentTime <= 0.0 || isFinished(progress)) return null
    val duration = when (progress) {
      is LocalMediaProgress -> progress.duration
      is MediaProgress -> progress.duration
      else -> return null
    }
    if (duration <= 0.0) return null
    return (duration - progress.currentTime).coerceAtLeast(0.0)
  }

  /** Whole hours and minutes left, minutes rounded up so nearly-done items don't show 0 */
  fun hoursMinutes(secondsLeft: Double): Pair<Int, Int> {
    val totalMinutes = ceil(secondsLeft / 60.0).toInt().coerceAtLeast(1)
    return Pair(totalMinutes / 60, totalMinutes % 60)
  }

  fun formatLeft(ctx: Context, secondsLeft: Double): String {
    val (h, m) = hoursMinutes(secondsLeft)
    return if (h > 0) ctx.getString(R.string.auto_time_left_hours, h, m)
    else ctx.getString(R.string.auto_time_left_minutes, m)
  }

  /** "Author • 3h 12m left" (at the current playback speed) for items in progress, otherwise the author */
  fun subtitle(ctx: Context, author: String?, progress: MediaProgressWrapper?): String? {
    val left = (secondsLeft(progress) ?: return author) / playbackRate.coerceIn(0.25f, 10f)
    val leftText = formatLeft(ctx, left)
    return if (author.isNullOrBlank()) leftText else "$author • $leftText"
  }
}
