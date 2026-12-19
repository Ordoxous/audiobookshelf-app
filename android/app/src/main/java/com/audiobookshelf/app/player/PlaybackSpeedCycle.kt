package com.audiobookshelf.app.player

import kotlin.math.abs

/**
 * Speed presets cycled by the Android Auto speed button (each preset has its own icon).
 * Speeds set in the phone app can be anything, so both functions handle in-between values.
 */
object PlaybackSpeedCycle {
  val PRESETS = listOf(0.5f, 1.0f, 1.2f, 1.5f, 2.0f, 3.0f)

  /** The next preset above [current], wrapping to the slowest after the fastest. */
  fun next(current: Float): Float = PRESETS.firstOrNull { it > current + 0.01f } ?: PRESETS.first()

  /** The preset closest to [current], used to pick the icon. */
  fun nearest(current: Float): Float = PRESETS.minByOrNull { abs(it - current) } ?: 1.0f
}
