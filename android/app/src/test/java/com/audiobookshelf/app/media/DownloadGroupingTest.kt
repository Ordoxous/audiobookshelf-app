package com.audiobookshelf.app.media

import com.audiobookshelf.app.media.DownloadGrouping.SeriesEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadGroupingTest {
  private data class Book(val title: String, val authors: List<String>, val series: List<SeriesEntry>)

  private val books = listOf(
    Book("Changes", listOf("Jim Butcher"), listOf(SeriesEntry("The Dresden Files", "12"))),
    Book("Storm Front", listOf("Jim Butcher"), listOf(SeriesEntry("The Dresden Files", "1"))),
    Book("Fool Moon", listOf("Jim Butcher"), listOf(SeriesEntry("The Dresden Files", "2"))),
    Book("Dungeon Crawler Carl", listOf("Matt Dinniman"), listOf(SeriesEntry("Dungeon Crawler Carl", "1"))),
    Book("Standalone", listOf("Matt Dinniman", "Co Author"), emptyList())
  )

  @Test fun seriesSortedByNameIgnoringTheAndBooksBySequence() {
    val groups = DownloadGrouping.bySeries(books, { it.series }, { it.title })
    assertEquals(listOf("The Dresden Files", "Dungeon Crawler Carl"), groups.map { it.first })
    assertEquals(listOf("Storm Front", "Fool Moon", "Changes"), groups[0].second.map { it.title })
  }

  @Test fun booksAppearUnderEachAuthor() {
    val groups = DownloadGrouping.byAuthor(books, { it.authors }, { it.title })
    assertEquals(listOf("Co Author", "Jim Butcher", "Matt Dinniman"), groups.map { it.first })
    assertEquals(listOf("Dungeon Crawler Carl", "Standalone"), groups[2].second.map { it.title })
  }

  @Test fun parsesExpandedSeriesName() {
    assertEquals(listOf(SeriesEntry("The Dresden Files", "1")), DownloadGrouping.parseSeriesName("The Dresden Files #1"))
    assertEquals(listOf(SeriesEntry("Discworld", null)), DownloadGrouping.parseSeriesName("Discworld"))
  }
}
