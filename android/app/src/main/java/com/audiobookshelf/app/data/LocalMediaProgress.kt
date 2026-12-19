package com.audiobookshelf.app.data

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import kotlin.math.roundToInt

@JsonIgnoreProperties(ignoreUnknown = true)
class LocalMediaProgress(
  var id:String,
  var localLibraryItemId:String,
  var localEpisodeId:String?,
  var duration:Double,
  progress:Double, // 0 to 1
  currentTime:Double,
  isFinished:Boolean,
  var ebookLocation:String?, // cfi tag
  var ebookProgress:Double?, // 0 to 1
  var lastUpdate:Long,
  var startedAt:Long,
  var finishedAt:Long?,
  // For local lib items from server to support server sync
  var serverConnectionConfigId:String?,
  var serverAddress:String?,
  var serverUserId:String?,
  var libraryItemId:String?,
  var episodeId:String?,
  // Where the last update (position and finished flag) came from: true = this device's playback,
  // false = the server or a manual "mark as finished", null = unknown (saved by older versions)
  var updatedByDevice:Boolean? = null
) : MediaProgressWrapper(isFinished, currentTime, progress) {
  /**
   * Marked finished by this device (or an older version) with real listening left: older versions
   * marked downloads finished at 99%, which on a long book is several minutes (#2159). Treated as in
   * progress, and playback resumes from currentTime. Finished flags from the server or a manual
   * "mark as finished" are respected.
   */
  @get:JsonIgnore
  val hasListeningLeft get() = updatedByDevice != false && currentTime > 0 && duration > 0 &&
    duration - currentTime > FINISHED_REMAINING_SECONDS && progress < 0.9999

  /** Finished and at (or reset to) the end: playing it again starts from the beginning */
  @get:JsonIgnore
  val isFinishedForPlayback get() = isFinished && !hasListeningLeft

  companion object {
    // A download counts as finished once less than this is left
    const val FINISHED_REMAINING_SECONDS = 10.0
  }

  @get:JsonIgnore
  val progressPercent get() = if (progress.isNaN()) 0 else (progress * 100).roundToInt()
  @get:JsonIgnore
  override val mediaItemId get() = if (libraryItemId != null) {
        if (episodeId.isNullOrEmpty()) libraryItemId ?: "" else "$libraryItemId-$episodeId"
    } else {
        if (localEpisodeId.isNullOrEmpty()) localLibraryItemId else "$localLibraryItemId-$localEpisodeId"
    }

  @JsonIgnore
  fun isMatch(mediaProgress:MediaProgress):Boolean {
    if (episodeId != null) return libraryItemId == mediaProgress.libraryItemId && episodeId == mediaProgress.episodeId
    return libraryItemId == mediaProgress.libraryItemId
  }

  @JsonIgnore
  fun updateIsFinished(finished:Boolean) {
    updatedByDevice = false
    if (isFinished != finished) { // If finished changed then set progress
      progress = if (finished) 1.0 else 0.0
    }

    if (finished) {
      currentTime = 0.0
    }

    isFinished = finished
    lastUpdate = System.currentTimeMillis()
    finishedAt = if (isFinished) lastUpdate else null
  }

  @JsonIgnore
  fun updateFromPlaybackSession(playbackSession:PlaybackSession) {
    updatedByDevice = true
    currentTime = playbackSession.currentTime
    progress = playbackSession.progress
    lastUpdate = playbackSession.updatedAt
    val totalDuration = playbackSession.getTotalDuration()
    isFinished = if (totalDuration > 0) {
      totalDuration - playbackSession.currentTime <= FINISHED_REMAINING_SECONDS
    } else {
      playbackSession.progress >= 0.99
    }
    finishedAt = if (isFinished) lastUpdate else null
  }

  @JsonIgnore
  fun updateEbookProgress(ebookLocation:String, ebookProgress:Double) {
    lastUpdate = System.currentTimeMillis()
    this.ebookProgress = ebookProgress
    this.ebookLocation = ebookLocation
  }

  @JsonIgnore
  fun updateFromServerMediaProgress(serverMediaProgress:MediaProgress) {
    updatedByDevice = false
    isFinished = serverMediaProgress.isFinished
    progress = serverMediaProgress.progress
    currentTime = serverMediaProgress.currentTime
    ebookProgress = serverMediaProgress.ebookProgress
    ebookLocation = serverMediaProgress.ebookLocation
    duration = serverMediaProgress.duration
    lastUpdate = serverMediaProgress.lastUpdate
    finishedAt = serverMediaProgress.finishedAt
    startedAt = serverMediaProgress.startedAt
  }
}
