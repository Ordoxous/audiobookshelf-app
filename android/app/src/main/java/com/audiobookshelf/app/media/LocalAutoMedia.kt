package com.audiobookshelf.app.media

import android.os.Bundle
import android.provider.MediaStore
import com.audiobookshelf.app.data.BookMetadata
import com.audiobookshelf.app.data.LocalLibraryItem
import com.audiobookshelf.app.data.LocalMediaProgress
import com.audiobookshelf.app.data.Podcast
import com.audiobookshelf.app.data.PodcastEpisode
import com.audiobookshelf.app.device.DeviceManager

/**
 * Downloaded (local) media helpers for Android Auto: continue listening, sorted downloads,
 * resuming the last item and voice search. None of this needs a server connection.
 */
object LocalAutoMedia {
  /** Series of a downloaded book with sequence (falls back to the expanded "Name #1" string) */
  fun seriesOf(item: LocalLibraryItem): List<DownloadGrouping.SeriesEntry> {
    val meta = item.media.metadata as? BookMetadata ?: return emptyList()
    meta.series?.takeIf { it.isNotEmpty() }?.let { list ->
      return list.map { DownloadGrouping.SeriesEntry(it.name, it.sequence) }
    }
    return DownloadGrouping.parseSeriesName(meta.seriesName)
  }

  fun authorsOf(item: LocalLibraryItem): List<String> {
    val meta = item.media.metadata as? BookMetadata ?: return emptyList()
    meta.authors?.map { it.name }?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }?.let { return it }
    return meta.authorName?.split(", ")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
  }

  fun isInProgress(item: LocalLibraryItem): Boolean =
    DeviceManager.dbManager.getLocalMediaProgress(item.id)?.let { !it.isFinishedForPlayback && it.currentTime > 0.0 } == true

  /** A downloaded book, or a downloaded podcast episode */
  data class Target(val item: LocalLibraryItem, val episode: PodcastEpisode?) {
    val progressId get() = if (episode == null) item.id else "${item.id}-${episode.id}"
  }

  data class InProgress(val target: Target, val progress: LocalMediaProgress)

  private fun progressById(): Map<String, LocalMediaProgress> =
    DeviceManager.dbManager.getAllLocalMediaProgress().associateBy { it.id }

  private fun isPlayable(item: LocalLibraryItem): Boolean =
    !item.isInvalid && item.media.getAudioTracks().isNotEmpty()

  /** Downloaded books and episodes that are started but not finished, most recently played first */
  fun getItemsInProgress(): List<InProgress> {
    val items = DeviceManager.dbManager.getLocalLibraryItems().associateBy { it.id }
    return DeviceManager.dbManager.getAllLocalMediaProgress().mapNotNull { progress ->
      if (progress.isFinishedForPlayback || progress.currentTime <= 0.0) return@mapNotNull null
      val item = items[progress.localLibraryItemId] ?: return@mapNotNull null
      if (!isPlayable(item)) return@mapNotNull null

      val episode = if (progress.localEpisodeId.isNullOrEmpty()) {
        if (item.isPodcast) return@mapNotNull null
        null
      } else {
        (item.media as? Podcast)?.episodes?.find { it.id == progress.localEpisodeId }
          ?.takeIf { it.audioTrack != null }
          ?: return@mapNotNull null
      }
      InProgress(Target(item, episode), progress)
    }.sortedByDescending { it.progress.lastUpdate }
  }

  /**
   * Downloaded books ordered for browsing in the car: in progress (most recently played first),
   * then not started (by title), then finished (most recently finished first).
   */
  fun sortBooks(books: List<LocalLibraryItem>): List<LocalLibraryItem> {
    val progress = progressById()
    fun group(item: LocalLibraryItem): Int {
      val p = progress[item.id] ?: return 1
      return when {
        p.isFinishedForPlayback -> 2
        p.currentTime > 0.0 -> 0
        else -> 1
      }
    }
    return books.sortedWith(
      compareBy<LocalLibraryItem> { group(it) }
        .thenByDescending { if (group(it) == 1) 0L else progress[it.id]?.lastUpdate ?: 0L }
        .thenBy { MediaSearchMatcher.normalize(it.title) }
    )
  }

  /** Downloaded podcasts, the one with the most recently played episode first, then by title */
  fun sortPodcasts(podcasts: List<LocalLibraryItem>): List<LocalLibraryItem> {
    val lastPlayedByItem = DeviceManager.dbManager.getAllLocalMediaProgress()
      .groupBy { it.localLibraryItemId }
      .mapValues { (_, list) -> list.maxOf { it.lastUpdate } }
    return podcasts.sortedWith(
      compareByDescending<LocalLibraryItem> { lastPlayedByItem[it.id] ?: 0L }
        .thenBy { MediaSearchMatcher.normalize(it.title) }
    )
  }

  private fun isFinished(target: Target): Boolean =
    DeviceManager.dbManager.getLocalMediaProgress(target.progressId)?.isFinishedForPlayback == true

  /**
   * The downloaded copy of the last played item, if there is one and it isn't finished.
   * Works for sessions that were streamed too, as long as the item was downloaded since.
   */
  fun getLastSessionTarget(): Target? {
    val last = DeviceManager.deviceData.lastPlaybackSession ?: return null
    val db = DeviceManager.dbManager
    val item = last.localLibraryItem?.id?.let { db.getLocalLibraryItem(it) }
      ?: last.libraryItemId?.takeIf { it.isNotEmpty() }?.let { db.getLocalLibraryItemByLId(it) }
      ?: return null
    if (!isPlayable(item)) return null

    var episode: PodcastEpisode? = null
    if (last.isPodcastEpisode) {
      val episodes = (item.media as? Podcast)?.episodes ?: return null
      episode = episodes.find { !last.localEpisodeId.isNullOrEmpty() && it.id == last.localEpisodeId }
        ?: episodes.find { !last.episodeId.isNullOrEmpty() && it.serverEpisodeId == last.episodeId }
        ?: return null
    }
    val target = Target(item, episode)
    return if (isFinished(target)) null else target
  }

  /** What to play when asked to resume with nothing loaded: last item, else most recent in progress */
  fun getResumeTarget(): Target? = getLastSessionTarget() ?: getItemsInProgress().firstOrNull()?.target

  private fun buildCandidates(): List<MediaSearchMatcher.Candidate<Target>> {
    val progress = progressById()
    val candidates = mutableListOf<MediaSearchMatcher.Candidate<Target>>()

    DeviceManager.dbManager.getLocalLibraryItems().filter { isPlayable(it) }.forEach { item ->
      if (item.isPodcast) {
        // Match the podcast title, playing its most recent in-progress episode or newest unfinished one
        val episodes = (item.media as Podcast).episodes?.filter { it.audioTrack != null }.orEmpty()
        val episodeProgress = { ep: PodcastEpisode -> progress["${item.id}-${ep.id}"] }
        val episode = episodes
          .filter { episodeProgress(it)?.let { p -> !p.isFinishedForPlayback && p.currentTime > 0 } == true }
          .maxByOrNull { episodeProgress(it)?.lastUpdate ?: 0L }
          ?: episodes.filter { episodeProgress(it)?.isFinishedForPlayback != true }.maxByOrNull { it.publishedAt ?: 0L }
          ?: return@forEach
        val p = episodeProgress(episode)
        candidates += MediaSearchMatcher.Candidate(
          Target(item, episode), item.title, item.authorName, null,
          p?.lastUpdate ?: 0L, p?.let { !it.isFinishedForPlayback && it.currentTime > 0 } == true, false
        )
      } else {
        val p = progress[item.id]
        val series = seriesOf(item).firstOrNull()
        candidates += MediaSearchMatcher.Candidate(
          Target(item, null), item.title, item.authorName, series?.name,
          p?.lastUpdate ?: 0L, p?.let { !it.isFinishedForPlayback && it.currentTime > 0 } == true, p?.isFinishedForPlayback == true,
          series?.sequence
        )
      }
    }
    return candidates
  }

  fun parse(query: String?, extras: Bundle?) = MediaSearchMatcher.parseQuery(
    query,
    extras?.getString(MediaStore.EXTRA_MEDIA_TITLE) ?: extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM),
    extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST)
  )

  /** Downloaded items matching a parsed voice query, best first, with scores */
  fun rank(parsed: MediaSearchMatcher.ParsedQuery): List<MediaSearchMatcher.Match<Target>> =
    MediaSearchMatcher.rank(buildCandidates(), parsed)

  /** The downloaded copy of a server library item, if any */
  fun targetForServerItem(libraryItemId: String): Target? =
    DeviceManager.dbManager.getLocalLibraryItemByLId(libraryItemId)?.takeIf { isPlayable(it) }?.let { Target(it, null) }

  /** Downloaded items matching a typed search, best first */
  fun search(query: String?, limit: Int = 20): List<Target> =
    MediaSearchMatcher.rank(buildCandidates(), parse(query, null)).take(limit).map { it.candidate.value }
}
