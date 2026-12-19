package com.audiobookshelf.app.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSpeedCycleTest {
  @Test fun presetsCycleInOrder() {
    assertEquals(1.0f, PlaybackSpeedCycle.next(0.5f))
    assertEquals(1.2f, PlaybackSpeedCycle.next(1.0f))
    assertEquals(1.5f, PlaybackSpeedCycle.next(1.2f))
    assertEquals(2.0f, PlaybackSpeedCycle.next(1.5f))
    assertEquals(3.0f, PlaybackSpeedCycle.next(2.0f))
    assertEquals(0.5f, PlaybackSpeedCycle.next(3.0f))
  }

  @Test fun inBetweenSpeedsMoveUpInsteadOfResetting() {
    assertEquals(1.0f, PlaybackSpeedCycle.next(0.75f))
    assertEquals(1.5f, PlaybackSpeedCycle.next(1.25f))
    assertEquals(2.0f, PlaybackSpeedCycle.next(1.75f))
    assertEquals(0.5f, PlaybackSpeedCycle.next(3.5f))
  }

  @Test fun iconUsesNearestPreset() {
    assertEquals(1.2f, PlaybackSpeedCycle.nearest(1.25f))
    assertEquals(2.0f, PlaybackSpeedCycle.nearest(1.8f))
    assertEquals(3.0f, PlaybackSpeedCycle.nearest(4.0f))
  }
}
