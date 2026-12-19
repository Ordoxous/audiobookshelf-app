package com.audiobookshelf.app.media

import com.audiobookshelf.app.data.LocalMediaProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoProgressTextTest {
  private fun progress(currentTime: Double, duration: Double, isFinished: Boolean, updatedByDevice: Boolean? = null) = LocalMediaProgress(
    "id", "li", null, duration, if (duration > 0) currentTime / duration else 0.0, currentTime, isFinished,
    null, null, 0L, 0L, null, null, null, null, null, null, updatedByDevice
  )

  @Test fun finishedOnServerOrManuallyIsRespected() {
    val p = progress(1800.0, 71141.5, isFinished = true, updatedByDevice = false)
    assertFalse(p.hasListeningLeft)
    assertTrue(p.isFinishedForPlayback)
  }

  @Test fun hoursAndMinutesRoundUp() {
    assertEquals(Pair(3, 12), AutoProgressText.hoursMinutes(3 * 3600.0 + 11 * 60 + 5))
    assertEquals(Pair(0, 1), AutoProgressText.hoursMinutes(4.0))
    assertEquals(Pair(1, 0), AutoProgressText.hoursMinutes(3600.0))
  }

  @Test fun downloadFinishedAt99PercentStillHasListeningLeft() {
    // #2159: 70584.7 of 71141.5 s marked finished by the old 99% rule
    val p = progress(70584.7, 71141.5, isFinished = true)
    assertTrue(p.hasListeningLeft)
    assertFalse(p.isFinishedForPlayback)
    assertEquals(556.8, AutoProgressText.secondsLeft(p)!!, 0.01)
  }

  @Test fun reallyFinishedDownloadIsFinished() {
    assertTrue(progress(71140.0, 71141.5, isFinished = true).isFinishedForPlayback)
    assertTrue(progress(0.0, 71141.5, isFinished = true).isFinishedForPlayback)
    assertNull(AutoProgressText.secondsLeft(progress(71140.0, 71141.5, isFinished = true)))
  }

  @Test fun notStartedHasNoTimeLeft() = assertNull(AutoProgressText.secondsLeft(progress(0.0, 3600.0, false)))
}
