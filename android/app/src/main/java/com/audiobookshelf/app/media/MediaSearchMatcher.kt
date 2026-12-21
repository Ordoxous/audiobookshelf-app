package com.audiobookshelf.app.media

import java.text.Normalizer
import java.util.Locale

/**
 * Fuzzy matching of voice/text search queries ("Hey Google, play the hobbit on Audiobookshelf")
 * against downloaded items. Pure Kotlin so it can be unit tested without Android.
 */
object MediaSearchMatcher {
  /** Minimum score for a candidate to count as a match */
  const val MATCH_THRESHOLD = 0.5

  data class Candidate<T>(
    val value: T,
    val title: String,
    val author: String? = null,
    val series: String? = null,
    /** Last time this item was played (ms), 0 if never */
    val lastPlayed: Long = 0L,
    val inProgress: Boolean = false,
    val finished: Boolean = false,
    /** Number in its series ("2", "2.5"), when known */
    val sequence: String? = null
  )

  /** [sequence]: book number asked for ("dresden files book 2") */
  data class ParsedQuery(val title: String, val author: String?, val sequence: String? = null)

  private val NUMBER_WORDS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
    "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty")
  private val SEQUENCE_SUFFIX = " (?:book|part|volume|vol|number|no) (\\d+(?: \\d+)?|[a-z]+)$".toRegex()

  private fun numberValue(word: String): String? =
    word.replace(' ', '.').toDoubleOrNull()?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() }
      ?: NUMBER_WORDS.indexOf(word).takeIf { it >= 0 }?.toString()

  /** Splits a trailing "book 2" / "part two" off a normalized title */
  fun splitSequence(title: String): Pair<String, String?> {
    val m = SEQUENCE_SUFFIX.find(title) ?: return title to null
    val number = numberValue(m.groupValues[1]) ?: return title to null
    val rest = title.substring(0, m.range.first).trim()
    return if (rest.isEmpty()) title to null else rest to number
  }

  private fun sameSequence(a: String, b: String): Boolean {
    val x = a.toDoubleOrNull(); val y = b.toDoubleOrNull()
    return if (x != null && y != null) x == y else a == b
  }

  data class Match<T>(val candidate: Candidate<T>, val score: Double)

  private val STOP_WORDS = setOf("the", "a", "an", "and", "of", "to", "in")

  // Filler that voice assistants sometimes leave in the query
  private val LEADING_FILLER = listOf("play ", "listen to ", "resume ", "continue ")
  private val TRAILING_FILLER = listOf(" audiobook", " audio book")
  // The app name, when the assistant leaves it in ("... on audio book shelf debug", "... on A-B-S")
  private val APP_NAME_SUFFIX = " (on|from|in|using|with) (audio ?book ?shelf|a ?b ?s)( debug)?$".toRegex()

  fun normalize(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val noAccents = Normalizer.normalize(input, Normalizer.Form.NFD).replace("\\p{M}+".toRegex(), "")
    return noAccents
      .lowercase(Locale.ROOT)
      .replace("['’`]".toRegex(), "")
      .replace("&", " and ")
      .replace("[^\\p{L}\\p{N} ]".toRegex(), " ")
      .replace("\\s+".toRegex(), " ")
      .trim()
  }

  /**
   * Normalizes the query, strips filler words and splits "<title> by <author>".
   * [titleHint]/[authorHint] come from the search extras (MediaStore.EXTRA_MEDIA_TITLE/ARTIST)
   * and take precedence when present.
   */
  fun parseQuery(query: String?, titleHint: String? = null, authorHint: String? = null): ParsedQuery {
    var q = normalize(query).replace(APP_NAME_SUFFIX, "").trim()
    var changed = true
    while (changed) {
      changed = false
      LEADING_FILLER.map { it.trim() }.forEach { filler ->
        if (q.startsWith("$filler ")) { q = q.removePrefix("$filler ").trim(); changed = true }
      }
      TRAILING_FILLER.map { it.trim() }.forEach { filler ->
        if (q.endsWith(" $filler")) { q = q.removeSuffix(" $filler").trim(); changed = true }
      }
    }

    var title = q
    var author: String? = null
    val byIndex = q.lastIndexOf(" by ")
    if (byIndex > 0 && byIndex + 4 < q.length) {
      title = q.substring(0, byIndex).trim()
      author = q.substring(byIndex + 4).trim()
    }

    val normTitleHint = normalize(titleHint)
    val normAuthorHint = normalize(authorHint)
    if (normTitleHint.isNotEmpty()) title = normTitleHint
    if (normAuthorHint.isNotEmpty()) author = normAuthorHint
    val (titleWithoutSequence, sequence) = splitSequence(title)
    return ParsedQuery(titleWithoutSequence, author?.ifEmpty { null }, sequence)
  }

  /** Similarity in 0..1 between a query and a field (title, series, author) */
  fun similarity(query: String, field: String): Double {
    if (query.isEmpty() || field.isEmpty()) return 0.0
    if (query == field) return 1.0

    var best = 0.0
    if (query.length >= 3 && field.contains(query)) {
      best = maxOf(best, 0.85 + 0.1 * query.length / field.length)
    }
    if (field.length >= 3 && query.contains(field)) {
      best = maxOf(best, 0.8)
    }

    // Word overlap with typo tolerance ("philosopher stone" vs "philosophers stone")
    val queryWords = query.split(" ").filter { it.isNotEmpty() }
    val fieldWords = field.split(" ").filter { it.isNotEmpty() }
    val significant = queryWords.filter { it !in STOP_WORDS }.ifEmpty { queryWords }
    if (significant.isNotEmpty() && fieldWords.isNotEmpty()) {
      val matched = significant.count { qw -> fieldWords.any { fw -> wordsMatch(qw, fw) } }
      best = maxOf(best, 0.75 * matched / significant.size)
    }

    // Whole string edit distance for mis-heard queries
    val maxLen = maxOf(query.length, field.length)
    val sim = 1.0 - levenshtein(query, field).toDouble() / maxLen
    if (sim >= 0.6) best = maxOf(best, sim * 0.8)

    return best
  }

  private fun wordsMatch(a: String, b: String): Boolean {
    if (a == b) return true
    val minLen = minOf(a.length, b.length)
    if (minLen < 4) return false
    val allowed = if (minLen >= 8) 2 else 1
    return levenshtein(a, b) <= allowed
  }

  fun <T> score(candidate: Candidate<T>, query: ParsedQuery): Double {
    val title = normalize(candidate.title)
    val author = normalize(candidate.author)
    val series = normalize(candidate.series)

    val titleScore = similarity(query.title, title)
    val seriesScore = similarity(query.title, series) * 0.75

    val base = if (query.author != null) {
      val authorScore = similarity(query.author, author)
      val base = maxOf(titleScore, seriesScore)
      if (authorScore >= 0.6) minOf(1.0, base + 0.1) else base - 0.2
    } else {
      // A query may also be just an author name ("play brandon sanderson")
      val authorOnly = similarity(query.title, author) * 0.7
      maxOf(titleScore, seriesScore, authorOnly)
    }
    if (query.sequence == null) return base

    // "book 2": the right number in the series wins, other numbers drop out
    val candidateSequence = candidate.sequence?.trim()?.ifEmpty { null } ?: splitSequence(title).second
    return when {
      candidateSequence == null -> base * 0.8
      sameSequence(candidateSequence, query.sequence) -> minOf(1.0, base + 0.15)
      else -> base * 0.4
    }
  }

  /**
   * Returns candidates scoring at least [MATCH_THRESHOLD], best first. Ties (same score, e.g. every
   * book by a searched author) prefer in-progress items, then the most recently played, then unfinished.
   */
  fun <T> rank(candidates: List<Candidate<T>>, query: ParsedQuery): List<Match<T>> {
    if (query.title.isEmpty() && query.author.isNullOrEmpty()) return emptyList()
    return candidates
      .map { Match(it, score(it, query)) }
      .filter { it.score >= MATCH_THRESHOLD }
      .sortedWith(
        compareByDescending<Match<T>> { Math.round(it.score * 100) }
          .thenByDescending { it.candidate.inProgress }
          .thenByDescending { it.candidate.lastPlayed }
          .thenBy { it.candidate.finished }
      )
  }

  fun <T> bestMatch(candidates: List<Candidate<T>>, query: ParsedQuery): T? =
    rank(candidates, query).firstOrNull()?.candidate?.value

  fun levenshtein(lhs: CharSequence, rhs: CharSequence): Int {
    if (lhs == rhs) return 0
    if (lhs.isEmpty()) return rhs.length
    if (rhs.isEmpty()) return lhs.length

    var cost = IntArray(lhs.length + 1) { it }
    var newCost = IntArray(lhs.length + 1)
    for (i in 1..rhs.length) {
      newCost[0] = i
      for (j in 1..lhs.length) {
        val match = if (lhs[j - 1] == rhs[i - 1]) 0 else 1
        newCost[j] = minOf(cost[j - 1] + match, cost[j] + 1, newCost[j - 1] + 1)
      }
      val swap = cost
      cost = newCost
      newCost = swap
    }
    return cost[lhs.length]
  }
}
