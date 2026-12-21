package com.audiobookshelf.app.media

import com.audiobookshelf.app.media.MediaSearchMatcher.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaSearchMatcherTest {
  private val library = listOf(
    Candidate("hobbit", "The Hobbit", "J.R.R. Tolkien"),
    Candidate("fellowship", "The Fellowship of the Ring", "J.R.R. Tolkien", "The Lord of the Rings #1", lastPlayed = 100, inProgress = true),
    Candidate("hp1", "Harry Potter and the Philosopher's Stone", "J.K. Rowling", "Harry Potter #1", finished = true),
    Candidate("hp2", "Harry Potter and the Chamber of Secrets", "J.K. Rowling", "Harry Potter #2", lastPlayed = 50, inProgress = true),
    Candidate("mistborn", "Mistborn: The Final Empire", "Brandon Sanderson", "Mistborn #1", lastPlayed = 10),
    Candidate("wok", "The Way of Kings", "Brandon Sanderson", "The Stormlight Archive #1", lastPlayed = 200, inProgress = true),
    Candidate("leviathan", "Leviathan Wakes", "James S. A. Corey", "The Expanse #1"),
    Candidate("jungle", "The Jungle Book", "Rudyard Kipling"),
    Candidate("dune", "Dune", "Frank Herbert")
  )

  private fun best(query: String) = MediaSearchMatcher.bestMatch(library, MediaSearchMatcher.parseQuery(query))

  private val dresden = listOf(
    Candidate("df1", "Storm Front", "Jim Butcher", "The Dresden Files", sequence = "1"),
    Candidate("df2", "Fool Moon", "Jim Butcher", "The Dresden Files", sequence = "2"),
    Candidate("dcc6", "The Eye of the Bedlam Bride: Dungeon Crawler Carl, Book 6", "Matt Dinniman")
  )

  @Test fun bookNumberIsSplitOff() {
    assertEquals(Pair("dresden files", "2"), MediaSearchMatcher.splitSequence("dresden files book 2"))
    assertEquals(Pair("mistborn", "1"), MediaSearchMatcher.splitSequence("mistborn book one"))
    assertEquals(Pair("the jungle book", null), MediaSearchMatcher.splitSequence("the jungle book"))
  }

  @Test fun bookNumberPicksThatBookInTheSeries() {
    assertEquals("df2", MediaSearchMatcher.bestMatch(dresden, MediaSearchMatcher.parseQuery("play dresden files book 2")))
    assertEquals("df1", MediaSearchMatcher.bestMatch(dresden, MediaSearchMatcher.parseQuery("the dresden files book one")))
  }

  @Test fun bookNumberMissingFromDownloadsDoesNotMatchAnotherNumber() =
    assertNull(MediaSearchMatcher.bestMatch(dresden.take(1), MediaSearchMatcher.parseQuery("dresden files book 2")))

  @Test fun bookNumberReadFromTitleWhenNoSeriesData() =
    assertEquals("dcc6", MediaSearchMatcher.bestMatch(dresden, MediaSearchMatcher.parseQuery("dungeon crawler carl book 6")))

  @Test fun exactTitle() = assertEquals("hobbit", best("The Hobbit"))

  @Test fun partialTitle() = assertEquals("hobbit", best("hobbit"))

  @Test fun shortExactTitle() = assertEquals("dune", best("dune"))

  @Test fun punctuationAndApostrophes() = assertEquals("hp1", best("harry potter and the philosophers stone"))

  @Test fun misheardWord() = assertEquals("hp1", best("harry potter and the philosopher stone"))

  @Test fun subtitleColon() = assertEquals("mistborn", best("mistborn the final empire"))

  @Test fun fillerWordsAreStripped() = assertEquals("leviathan", best("play leviathan wakes audiobook on audiobookshelf"))
  @Test fun spokenAppNameIsStripped() {
    assertEquals("storm front", MediaSearchMatcher.parseQuery("Storm Front on audiobook shelf Debug").title)
    assertEquals("storm front", MediaSearchMatcher.parseQuery("Storm Front on Audiobookshelf").title)
    assertEquals("storm front", MediaSearchMatcher.parseQuery("Storm Front on ABS").title)
    assertEquals("storm front", MediaSearchMatcher.parseQuery("Storm Front on A-B-S Debug").title)
    assertEquals("storm front", MediaSearchMatcher.parseQuery("storm front on a b s").title)
  }

  @Test fun bookInTitleIsKept() = assertEquals("jungle", best("the jungle book"))

  @Test fun authorOnlyPrefersMostRecentInProgress() = assertEquals("wok", best("brandon sanderson"))

  @Test fun titleByAuthor() = assertEquals("hobbit", best("the hobbit by tolkien"))

  @Test fun seriesNamePrefersInProgress() = assertEquals("hp2", best("harry potter"))

  @Test fun seriesOnlyQuery() = assertEquals("leviathan", best("the expanse"))

  @Test fun extrasTitleHintWins() {
    val parsed = MediaSearchMatcher.parseQuery("something else", titleHint = "Dune")
    assertEquals("dune", MediaSearchMatcher.bestMatch(library, parsed))
  }

  @Test fun noMatch() = assertNull(best("zzzz qqqq"))

  @Test fun emptyQuery() = assertNull(best(""))

  @Test fun accentsIgnored() {
    val items = listOf(Candidate("eon", "Éon", "Greg Bear"))
    assertEquals("eon", MediaSearchMatcher.bestMatch(items, MediaSearchMatcher.parseQuery("eon")))
  }

  @Test fun nonLatinTitles() {
    val items = listOf(Candidate("ru", "Мастер и Маргарита", "Михаил Булгаков"), Candidate("hobbit", "The Hobbit"))
    assertEquals("ru", MediaSearchMatcher.bestMatch(items, MediaSearchMatcher.parseQuery("мастер и маргарита")))
  }

  @Test fun levenshtein() {
    assertEquals(0, MediaSearchMatcher.levenshtein("abc", "abc"))
    assertEquals(3, MediaSearchMatcher.levenshtein("kitten", "sitting"))
    assertEquals(4, MediaSearchMatcher.levenshtein("", "dune"))
  }
}
