package com.audiobookshelf.app.media

/** Groups downloaded books by series or author for the Android Auto Downloads menu (pure Kotlin) */
object DownloadGrouping {
  data class SeriesEntry(val name: String, val sequence: String?)

  /** Fallback when only the expanded "Name #1" string is stored */
  fun parseSeriesName(seriesName: String?): List<SeriesEntry> {
    if (seriesName.isNullOrBlank()) return emptyList()
    val hash = seriesName.lastIndexOf(" #")
    return if (hash > 0) listOf(SeriesEntry(seriesName.substring(0, hash).trim(), seriesName.substring(hash + 2).trim()))
    else listOf(SeriesEntry(seriesName.trim(), null))
  }

  /** Numeric sequence ("1", "2.5"); books without one go last */
  fun sequenceKey(sequence: String?): Double = sequence?.trim()?.toDoubleOrNull() ?: Double.MAX_VALUE

  private fun nameKey(name: String) = MediaSearchMatcher.normalize(name).removePrefix("the ")

  /** Series (A–Z) with their books in sequence order */
  fun <T> bySeries(items: List<T>, seriesOf: (T) -> List<SeriesEntry>, titleOf: (T) -> String): List<Pair<String, List<T>>> {
    val groups = linkedMapOf<String, MutableList<Pair<T, String?>>>()
    items.forEach { item ->
      seriesOf(item).filter { it.name.isNotBlank() }.forEach { s ->
        groups.getOrPut(s.name) { mutableListOf() } += item to s.sequence
      }
    }
    return groups.entries
      .sortedBy { nameKey(it.key) }
      .map { (name, books) ->
        name to books.sortedWith(compareBy<Pair<T, String?>> { sequenceKey(it.second) }.thenBy { nameKey(titleOf(it.first)) }).map { it.first }
      }
  }

  /** Authors (A–Z) with their books by title */
  fun <T> byAuthor(items: List<T>, authorsOf: (T) -> List<String>, titleOf: (T) -> String): List<Pair<String, List<T>>> {
    val groups = linkedMapOf<String, MutableList<T>>()
    items.forEach { item ->
      authorsOf(item).filter { it.isNotBlank() }.distinct().forEach { groups.getOrPut(it) { mutableListOf() } += item }
    }
    return groups.entries
      .sortedBy { nameKey(it.key) }
      .map { (name, books) -> name to books.sortedBy { nameKey(titleOf(it)) } }
  }
}
