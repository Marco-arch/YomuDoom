package eu.kanade.tachiyomi.util

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class OnlineCoverFetcherTest {

    @Nested
    inner class ScoreTitleMatch {

        @Test
        fun `exact match ignoring case and punctuation scores 100`() {
            OnlineCoverFetcher.scoreTitleMatch("One Piece", "ONE PIECE!") shouldBe 100
        }

        @Test
        fun `candidate that extends the query scores 85`() {
            OnlineCoverFetcher.scoreTitleMatch("Naruto", "Naruto Shippuden") shouldBe 85
        }

        @Test
        fun `query that extends the candidate scores 85`() {
            OnlineCoverFetcher.scoreTitleMatch("Berserk Deluxe", "Berserk") shouldBe 85
        }

        @Test
        fun `side story candidate is demoted to 65`() {
            OnlineCoverFetcher.scoreTitleMatch("Kaguya-sama", "Kaguya-sama Side Story") shouldBe 65
        }

        @Test
        fun `spin-off candidate is demoted to 65`() {
            OnlineCoverFetcher.scoreTitleMatch("Jujutsu", "Jujutsu Spinoff") shouldBe 65
        }

        @Test
        fun `relax query extending the candidate is demoted to 60`() {
            OnlineCoverFetcher.scoreTitleMatch("Yuru Camp Relax", "Yuru Camp") shouldBe 60
        }

        @Test
        fun `candidate containing a long query scores 55`() {
            OnlineCoverFetcher.scoreTitleMatch("Academia", "My Hero Academia") shouldBe 55
        }

        @Test
        fun `query containing a long candidate scores 50`() {
            OnlineCoverFetcher.scoreTitleMatch("My Hero Academia", "Academia") shouldBe 50
        }

        @Test
        fun `short substrings do not count as a match`() {
            OnlineCoverFetcher.scoreTitleMatch("Hero", "My Hero") shouldBe 0
            OnlineCoverFetcher.scoreTitleMatch("My Hero", "Hero") shouldBe 0
        }

        @Test
        fun `unrelated titles score 0`() {
            OnlineCoverFetcher.scoreTitleMatch("One Piece", "Bleach") shouldBe 0
        }

        @Test
        fun `blank or non latin titles score 0`() {
            OnlineCoverFetcher.scoreTitleMatch("", "One Piece") shouldBe 0
            OnlineCoverFetcher.scoreTitleMatch("One Piece", "   ") shouldBe 0
            OnlineCoverFetcher.scoreTitleMatch("One Piece", "ワンピース") shouldBe 0
        }
    }

    @Nested
    inner class ScoreCoverMatch {

        @Test
        fun `uses the description when there are no alternative titles`() {
            val cover = cover(description = "Naruto Shippuden")

            OnlineCoverFetcher.scoreCoverMatch("Naruto", cover) shouldBe 85
        }

        @Test
        fun `uses the best alternative title when it beats the description`() {
            val cover = cover(description = "ワンピース", altTitles = listOf("Wan Pisu", "One Piece"))

            OnlineCoverFetcher.scoreCoverMatch("One Piece", cover) shouldBe 100
        }

        @Test
        fun `keeps the description score when alternative titles are worse`() {
            val cover = cover(description = "One Piece", altTitles = listOf("Bleach"))

            OnlineCoverFetcher.scoreCoverMatch("One Piece", cover) shouldBe 100
        }
    }

    @Nested
    inner class RankCovers {

        @Test
        fun `orders by score and breaks ties by source preference`() {
            val kitsuExact = cover(url = "kitsu", description = "One Piece", source = "Kitsu")
            val mangaDexPartial = cover(url = "mangadex", description = "One Piece Party", source = "MangaDex")
            val aniListExact = cover(url = "anilist", description = "One Piece", source = "AniList")
            val unknownExact = cover(url = "unknown", description = "One Piece", source = "Other")

            val ranked = OnlineCoverFetcher.rankCovers(
                "One Piece",
                listOf(unknownExact, kitsuExact, mangaDexPartial, aniListExact),
            )

            ranked.map { it.url } shouldContainExactly listOf("anilist", "kitsu", "unknown", "mangadex")
        }

        @Test
        fun `drops covers below the minimum match score`() {
            val weak = cover(url = "weak", description = "Academia", source = "AniList")
            val unrelated = cover(url = "unrelated", description = "Bleach", source = "AniList")

            val ranked = OnlineCoverFetcher.rankCovers("My Hero Academia", listOf(weak, unrelated))

            ranked.map { it.url } shouldContainExactly listOf("weak")
        }

        @Test
        fun `keeps a cover found only through its alternative titles`() {
            val cover = cover(url = "alt", description = "進撃の巨人", altTitles = listOf("Attack on Titan"))

            OnlineCoverFetcher.rankCovers("Attack on Titan", listOf(cover)).map { it.url } shouldContainExactly
                listOf("alt")
        }

        @Test
        fun `returns nothing for an empty list`() {
            OnlineCoverFetcher.rankCovers("One Piece", emptyList()).shouldBeEmpty()
        }
    }

    @Nested
    inner class GenerateTitleQueries {

        @Test
        fun `simple title produces a single query`() {
            OnlineCoverFetcher.generateTitleQueries("One Piece") shouldContainExactly listOf("One Piece")
        }

        @Test
        fun `bracketed tags are removed and the raw title is kept as fallback`() {
            OnlineCoverFetcher.generateTitleQueries("[Scan] Solo Leveling (Official)") shouldContainExactly
                listOf("Solo Leveling", "[Scan] Solo Leveling (Official)")
        }

        @Test
        fun `leading article is dropped`() {
            OnlineCoverFetcher.generateTitleQueries("The Promised Neverland") shouldContainExactly
                listOf("The Promised Neverland", "Promised Neverland")
        }

        @Test
        fun `portuguese article and stop words are dropped`() {
            OnlineCoverFetcher.generateTitleQueries("O Senhor dos Anéis") shouldContainExactly
                listOf("O Senhor dos Anéis", "Senhor dos Anéis", "Senhor Anéis")
        }

        @Test
        fun `text before a separator is used as a query`() {
            OnlineCoverFetcher.generateTitleQueries("Fate/Zero") shouldContainExactly listOf("Fate/Zero", "Fate")
            OnlineCoverFetcher.generateTitleQueries("Kimetsu no Yaiba: Demon Slayer") shouldContain
                "Kimetsu no Yaiba"
            OnlineCoverFetcher.generateTitleQueries("Tower of God - Season 2") shouldContain "Tower of God"
        }

        @Test
        fun `queries shorter than three characters are discarded`() {
            OnlineCoverFetcher.generateTitleQueries("AB").shouldBeEmpty()
            OnlineCoverFetcher.generateTitleQueries("").shouldBeEmpty()
        }
    }

    @Nested
    inner class IsImage {

        @Test
        fun `recognizes common image signatures`() {
            OnlineCoverFetcher.isImage(bytes(0xFF, 0xD8, 0xFF, 0xE0)) shouldBe true // JPEG
            OnlineCoverFetcher.isImage(bytes(0x89, 0x50, 0x4E, 0x47)) shouldBe true // PNG
            OnlineCoverFetcher.isImage("GIF89a".toByteArray()) shouldBe true
            OnlineCoverFetcher.isImage("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()) shouldBe true
            OnlineCoverFetcher.isImage("BM\u0000\u0000".toByteArray()) shouldBe true
        }

        @Test
        fun `rejects non image content`() {
            OnlineCoverFetcher.isImage("<!DOCTYPE html>".toByteArray()) shouldBe false
            OnlineCoverFetcher.isImage("{\"error\":1}".toByteArray()) shouldBe false
            OnlineCoverFetcher.isImage("RIFF\u0000\u0000\u0000\u0000WAVE".toByteArray()) shouldBe false
        }

        @Test
        fun `rejects data too short to hold a signature`() {
            OnlineCoverFetcher.isImage(ByteArray(0)) shouldBe false
            OnlineCoverFetcher.isImage(bytes(0xFF, 0xD8, 0xFF)) shouldBe false
        }
    }

    @Nested
    inner class IsPlaceholder {

        @Test
        fun `small images are never treated as placeholders`() {
            OnlineCoverFetcher.isPlaceholder(ByteArray(1_000)) shouldBe false
            OnlineCoverFetcher.isPlaceholder(ByteArray(150_000)) shouldBe false
        }

        @Test
        fun `bytes with the placeholder size but another hash are not placeholders`() {
            OnlineCoverFetcher.isPlaceholder(ByteArray(59_480) { it.toByte() }) shouldBe false
        }

        @Test
        fun `missing file is not a placeholder`(@TempDir dir: File) {
            OnlineCoverFetcher.isPlaceholder(File(dir, "missing.jpg")) shouldBe false
        }

        @Test
        fun `small file is not a placeholder`(@TempDir dir: File) {
            val file = File(dir, "cover.jpg").apply { writeBytes(ByteArray(1_000)) }

            OnlineCoverFetcher.isPlaceholder(file) shouldBe false
        }
    }

    @Nested
    inner class FetchCoverStream {

        @Test
        fun `does not guess a cover when the source has no url`() = runTest {
            OnlineCoverFetcher.fetchCoverStream("One Piece", existingUrl = null).shouldBeNull()
            OnlineCoverFetcher.fetchCoverStream("One Piece", existingUrl = "  ").shouldBeNull()
        }

        @Test
        fun `ignores urls that are not http`() = runTest {
            OnlineCoverFetcher.fetchCoverStream("One Piece", existingUrl = "content://covers/1").shouldBeNull()
            OnlineCoverFetcher.fetchCoverStream("One Piece", existingUrl = "/sdcard/cover.jpg").shouldBeNull()
        }
    }

    private fun cover(
        url: String = "https://example.com/cover.jpg",
        description: String,
        source: String = "AniList",
        altTitles: List<String> = emptyList(),
    ) = AvailableCover(url = url, description = description, source = source, altTitles = altTitles)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
