package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.legacyKey
import com.nuvio.tv.domain.model.stableKey
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/**
 * GenPage-lite (2026-12-08): the home composer. Approved defaults:
 * Because row OFF, light daily rotation (tie-break only), light
 * time-of-day tilt kept, label NITFLIX. A clean build log is not proof a
 * screen renders — the visual items (hero pick, CW position, row order,
 * no duplicate titles, no live rows, label NITFLIX) are verified on the
 * box, not here.
 */
class NotflixGenPageLiteTest {

    private val today = LocalDate.of(2026, 12, 8) // a Tuesday
    private val nowMs = System.currentTimeMillis()

    private fun item(
        id: String,
        type: ContentType = ContentType.MOVIE,
        name: String = "Title $id",
        genres: List<String> = emptyList(),
        language: String? = null,
        releaseInfo: String? = null,
        background: String? = null
    ) = MetaPreview(
        id = id, type = type, name = name, poster = null,
        posterShape = PosterShape.POSTER, background = background, logo = null,
        description = null, releaseInfo = releaseInfo, imdbRating = null,
        genres = genres, language = language, released = null
    )

    private fun catalog(
        addon: String = "a",
        name: String,
        type: ContentType = ContentType.MOVIE,
        items: List<MetaPreview> = emptyList()
    ) = CatalogRow(addon, "Fixture $addon", "https://$addon.invalid", "top", name, type, items = items)

    private fun rowFor(data: CatalogRow, phase: NotflixRowPhase = NotflixRowPhase.READY) =
        NotflixCatalogRow(data.stableKey(), data.legacyKey(), data.catalogName, phase, data)

    private fun descriptor(row: NotflixCatalogRow) =
        HomeViewModel.PlaceholderDescriptor(
            row.loadKey, row.catalog!!.addonId, row.catalog!!.addonName,
            row.catalog!!.addonBaseUrl, row.catalog!!.catalogId,
            row.catalog!!.catalogName, row.catalog!!.apiType, row.title
        )

    private fun project(
        rows: List<NotflixCatalogRow>, fullRows: List<CatalogRow>,
        descriptors: List<HomeViewModel.PlaceholderDescriptor>,
        collections: List<Collection> = emptyList(),
        genreTitles: Map<String, String>? = null,
        composerContext: NotflixHomeComposerContext? = null
    ) = projectNotflixCatalogs(
        NotflixCatalogSnapshot(1, 1L, true, rows),
        rows.map { it.loadKey } + collections.map { "collection_${it.id}" },
        fullRows, collections, emptySet(), emptyMap(), descriptors,
        showTypeSuffix = true, movieLabel = "فيلم", seriesLabel = "مسلسل",
        genreTitles = genreTitles, composerContext = composerContext
    )

    private fun progress(
        id: String, type: String = "movie", fraction: Double = 0.5,
        durationMs: Long = 100_000L, lastWatched: Long = nowMs,
        videoId: String = "$id:1:1", season: Int? = null, episode: Int? = null
    ) = WatchProgress(
        contentId = id, contentType = type, name = "Title $id", poster = null, backdrop = null,
        logo = null, videoId = videoId, season = season, episode = episode, episodeTitle = null,
        position = (durationMs * fraction).toLong(), duration = durationMs, lastWatched = lastWatched
    )

    private fun context(
        progress: List<WatchProgress> = emptyList(),
        fullyWatchedSeriesIds: Set<String> = emptySet(),
        genreByTitleKey: Map<String, Set<String>> = emptyMap(),
        time: LocalTime = LocalTime.of(14, 0)
    ) = buildNotflixHomeContext(
        profileId = 1, progress = progress, fullyWatchedSeriesIds = fullyWatchedSeriesIds,
        genreByTitleKey = genreByTitleKey, today = today, nowTime = time, nowMs = nowMs
    )

    // ---- S5.1: cold start — no signal, canonical order ----

    @Test fun coldStartStarterOrderIsCanonical() {
        val trending = catalog(addon = "a", name = "Trending", items = listOf(item("t1")))
        val popular = catalog(addon = "b", name = "Popular", items = listOf(item("p1")))
        val new = catalog(addon = "c", name = "New", items = listOf(item("n1")))
        val drama = catalog(addon = "d", name = "دراما", items = listOf(item("d1")))
        val comedy = catalog(addon = "e", name = "كوميديا", items = listOf(item("c1")))
        val all = listOf(drama, trending, comedy, new, popular) // scrambled input
        val rows = all.map(::rowFor)
        val result = project(rows, all, rows.map(::descriptor), composerContext = context())
        assertEquals(
            listOf(
                "الأكثر رواجاً الآن - فيلم",
                "رائج الآن - فيلم",
                "جديد - فيلم",
                "كوميديا - فيلم",
                "دراما - فيلم"
            ),
            result.rows.map { it.title }
        )
    }

    // ---- S2.2: genre affinity moves a watched genre above an unwatched one ----

    @Test fun composerLiftsWatchedGenreAboveUnwatchedGenre() {
        val drama = catalog(addon = "d", name = "دراما", items = listOf(item("d1", genres = listOf("Drama"))))
        val comedy = catalog(addon = "e", name = "كوميديا", items = listOf(item("c1", genres = listOf("Comedy"))))
        val trending = catalog(addon = "a", name = "Trending", items = listOf(item("t1")))
        val all = listOf(comedy, drama, trending)
        val rows = all.map(::rowFor)
        // Two completed dramas: 2 x (play 1 + completed 3) = 8 affinity.
        val watched = listOf(
            progress("d1", fraction = 1.0), progress("d2", fraction = 1.0)
        )
        val genreIndex = mapOf("movie:d1" to setOf("drama"), "movie:d2" to setOf("drama"))
        val result = project(rows, all, rows.map(::descriptor),
            composerContext = context(progress = watched, genreByTitleKey = genreIndex))
        val titles = result.rows.map { it.title }
        // Drama (50.2 + 8) sits above comedy (51.9) but still below the themes.
        assertTrue(titles.indexOf("دراما - فيلم") < titles.indexOf("كوميديا - فيلم"))
        assertTrue(titles.indexOf("الأكثر رواجاً الآن - فيلم") < titles.indexOf("دراما - فيلم"))
    }

    @Test fun composerLiftsStrongGenreAboveLowestTheme() {
        val drama = catalog(addon = "d", name = "دراما", items = listOf(item("d1", genres = listOf("Drama"))))
        val new = catalog(addon = "c", name = "New", items = listOf(item("n1")))
        val topRated = catalog(addon = "b", name = "Top Rated", items = listOf(item("r1")))
        val all = listOf(new, drama, topRated)
        val rows = all.map(::rowFor)
        // Thirteen completed dramas: 13 x 4 = 52 affinity; drama 50.2 + 52
        // = 102.2, above "new" (102) but below "top rated" (103).
        val watched = (1..13).map { progress("d$it", fraction = 1.0) }
        val genreIndex = (1..13).associate { "movie:d$it" to setOf("drama") }
        val result = project(rows, all, rows.map(::descriptor),
            composerContext = context(progress = watched, genreByTitleKey = genreIndex))
        val titles = result.rows.map { it.title }
        assertTrue(titles.indexOf("دراما - فيلم") < titles.indexOf("جديد - فيلم"))
        assertTrue(titles.indexOf("الأعلى تقييماً - فيلم") < titles.indexOf("دراما - فيلم"))
    }

    // ---- S2.4: daily rotation — deterministic per day ----

    @Test fun dailyRotationIsDeterministicPerDay() {
        val key = "some-row-key"
        assertEquals(
            notflixTieBreak(key, 1, LocalDate.of(2026, 12, 8)),
            notflixTieBreak(key, 1, LocalDate.of(2026, 12, 8))
        )
        assertNotEquals(
            notflixTieBreak(key, 1, LocalDate.of(2026, 12, 8)),
            notflixTieBreak(key, 1, LocalDate.of(2026, 12, 9))
        )
        // Same context twice composes to the same order.
        val drama = catalog(addon = "d", name = "دراما", items = listOf(item("d1")))
        val comedy = catalog(addon = "e", name = "كوميديا", items = listOf(item("c1")))
        val all = listOf(drama, comedy)
        val rows = all.map(::rowFor)
        val first = project(rows, all, rows.map(::descriptor), composerContext = context())
        val second = project(rows, all, rows.map(::descriptor), composerContext = context())
        assertEquals(first.rows.map { it.key }, second.rows.map { it.key })
    }

    // ---- S2.2: time-of-day tilt (light) ----

    @Test fun eveningTiltFavoursSeriesRowsAndMorningDoesNot() {
        val dramaMovie = catalog(addon = "d", name = "دراما", items = listOf(item("d1")))
        val thrillingSeries = catalog(
            addon = "e", name = "أعمال مشوقة", type = ContentType.SERIES,
            items = listOf(item("s1", ContentType.SERIES))
        )
        val all = listOf(dramaMovie, thrillingSeries)
        val rows = all.map(::rowFor)
        // Evening: thrilling-series 50.1 + 0.3 = 50.4 above drama-movie 50.2 + 0.1 = 50.3.
        val evening = project(rows, all, rows.map(::descriptor),
            composerContext = context(time = LocalTime.of(20, 0)))
        assertEquals(
            listOf("أعمال مشوقة - مسلسل", "دراما - فيلم"),
            evening.rows.map { it.title }
        )
        // Morning: no tilt, drama-movie 50.2 above thrilling-series 50.1.
        val morning = project(rows, all, rows.map(::descriptor),
            composerContext = context(time = LocalTime.of(9, 0)))
        assertEquals(
            listOf("دراما - فيلم", "أعمال مشوقة - مسلسل"),
            morning.rows.map { it.title }
        )
    }

    // ---- S2.3: pinned collections keep the first position ----

    @Test fun composerKeepsCollectionsFirst() {
        val trending = catalog(addon = "a", name = "Trending", items = listOf(item("t1")))
        val rows = listOf(rowFor(trending))
        val collection = Collection(id = "c1", title = "My Collection",
            folders = listOf(com.nuvio.tv.domain.model.CollectionFolder(id = "f1", title = "Folder")))
        val watched = listOf(progress("t1", fraction = 1.0))
        val result = project(rows, listOf(trending), rows.map(::descriptor),
            collections = listOf(collection),
            composerContext = context(progress = watched,
                genreByTitleKey = mapOf("movie:t1" to setOf("drama"))))
        assertEquals(listOf("My Collection", "الأكثر رواجاً الآن - فيلم"),
            result.rows.map { it.title })
    }

    // ---- S7.2: title scores ----

    @Test fun titleScoresPlayCompletedAbandonBinge() {
        val twoDaysAgo = nowMs - 2L * 24L * 60L * 60L * 1000L
        val entries = listOf(
            progress("half", fraction = 0.5), // played only: 1
            progress("done", fraction = 1.0), // played + completed: 4
            // Quick abandon: 4.8 min of 120 min, 2 days ago, never resumed: 1 - 1 = 0.
            progress("quit", fraction = 0.04, durationMs = 120L * 60L * 1000L, lastWatched = twoDaysAgo),
            // Binge: two episodes completed the same day: 1 + 3 + 3 = 7.
            progress("s1", type = "series", fraction = 1.0, videoId = "s1:1:1", season = 1, episode = 1),
            progress("s1", type = "series", fraction = 1.0, videoId = "s1:1:2", season = 1, episode = 2)
        )
        val scores = notflixTitleScores(entries, emptySet(), nowMs)
        assertEquals(1.0, scores.getValue("movie:half").score, 0.001)
        assertEquals(4.0, scores.getValue("movie:done").score, 0.001)
        assertEquals(0.0, scores.getValue("movie:quit").score, 0.001)
        assertTrue(scores.getValue("movie:quit").abandoned)
        assertEquals(7.0, scores.getValue("series:s1").score, 0.001)
    }

    @Test fun genreAffinityHalvesAfterThirtyDays() {
        val fortyDaysAgo = nowMs - 40L * 24L * 60L * 60L * 1000L
        val entries = listOf(
            progress("d1", fraction = 1.0),
            progress("d2", fraction = 1.0, lastWatched = fortyDaysAgo)
        )
        val scores = notflixTitleScores(entries, emptySet(), nowMs)
        val index = mapOf("movie:d1" to setOf("drama"), "movie:d2" to setOf("drama"))
        val affinity = notflixGenreAffinity(scores, index, nowMs)
        // 4.0 full weight + 4.0 half weight = 6.0.
        assertEquals(6.0, affinity.getValue("drama"), 0.001)
    }

    // ---- S3: hero top pick ----

    @Test fun heroPickPrefersAffinityAndSkipsAbandoned() {
        val twoDaysAgo = nowMs - 2L * 24L * 60L * 60L * 1000L
        val comedyHero = item("ch1", genres = listOf("Comedy"), background = "https://x.invalid/bg.jpg")
        val dramaHero = item("dh1", genres = listOf("Drama"), background = "https://x.invalid/bg.jpg")
        val abandonedHero = item("d9", genres = listOf("Drama"), background = "https://x.invalid/bg.jpg")
        val watched = listOf(
            progress("c1", fraction = 1.0), progress("c2", fraction = 1.0),
            progress("d9", fraction = 0.04, durationMs = 120L * 60L * 1000L, lastWatched = twoDaysAgo)
        )
        val genreIndex = mapOf(
            "movie:c1" to setOf("comedy"), "movie:c2" to setOf("comedy"),
            "movie:ch1" to setOf("comedy"), "movie:dh1" to setOf("drama"),
            "movie:d9" to setOf("drama")
        )
        val ctx = context(progress = watched, genreByTitleKey = genreIndex)
        val picked = pickNotflixHeroFirst(
            listOf(dramaHero, abandonedHero, comedyHero), ctx, emptySet(), emptySet()
        )
        assertEquals("ch1", picked.first().id)
        assertFalse(picked.first().id == "d9")
        // Without the comedy, the drama wins over the abandoned title.
        val withoutComedy = pickNotflixHeroFirst(listOf(abandonedHero, dramaHero), ctx, emptySet(), emptySet())
        assertEquals("dh1", withoutComedy.first().id)
    }

    // ---- S4/R1: no channel rows ever ----

    @Test fun channelRowNeverSurvivesProjection() {
        val live = catalog(addon = "j", name = "Live TV",
            type = ContentType.CHANNEL, items = listOf(item("l1", ContentType.CHANNEL)))
        val rows = listOf(rowFor(live))
        val result = project(rows, listOf(live), rows.map(::descriptor),
            composerContext = context())
        assertTrue(result.rows.isEmpty())
    }

    // ---- S2.5/R2/R6: page dedupe + Arabic-first in notflixRows ----

    private fun displayState(
        rows: List<NotflixCatalogRow>,
        cw: List<ContinueWatchingItem> = emptyList(),
        heroItems: List<MetaPreview> = emptyList()
    ) = HomeUiState(
        notflixCatalog = NotflixCatalogSnapshot(configured = true, rows = rows, heroItems = heroItems),
        continueWatchingItems = cw
    )

    private fun cwItem(id: String) = ContinueWatchingItem.InProgress(
        progress = progress(id, fraction = 0.5)
    )

    @Test fun pageDedupeTitleAppearsOnceAndHeroLeavesFirstRow() {
        val heroItem = item("h1", background = "https://x.invalid/bg.jpg")
        val drama = rowFor(catalog(name = "دراما", items = listOf(
            item("h1", background = "https://x.invalid/bg.jpg"),
            item("x1"),
            item("d2")
        )))
        val comedy = rowFor(catalog(addon = "e", name = "كوميديا", items = listOf(item("x1"), item("c2"))))
        val rows = notflixRows(
            state = displayState(listOf(drama, comedy), cw = listOf(cwItem("x1")), heroItems = listOf(heroItem)),
            keepPendingCw = false, cwTitle = "متابعة المشاهدة",
            episodePattern = "S%1\$s:E%2\$s", seeAll = "عرض الكل"
        )
        val canonicals = rows.flatMap { row -> row.tiles.map { it.canonical } }
        // "movie:x1" only in Continue Watching; "movie:h1" nowhere (removed
        // from the first catalog row); the rest survive once each.
        assertEquals(1, canonicals.count { it == "movie:x1" })
        assertEquals(0, canonicals.count { it == "movie:h1" })
        assertEquals(1, canonicals.count { it == "movie:d2" })
        assertEquals(1, canonicals.count { it == "movie:c2" })
    }

    @Test fun arabicTitlesSortFirstWithinCatalogRow() {
        val drama = rowFor(catalog(name = "دراما", items = listOf(
            item("en1", name = "English Film", language = "en"),
            item("ar1", name = "فيلم عربي", language = "ar")
        )))
        val rows = notflixRows(
            state = displayState(listOf(drama)),
            keepPendingCw = false, cwTitle = "متابعة المشاهدة",
            episodePattern = "S%1\$s:E%2\$s", seeAll = "عرض الكل"
        )
        val dramaRow = rows.single { it.title.startsWith("دراما") }
        // The see-all tile is appended after the sorted tiles.
        assertEquals(listOf("فيلم عربي", "English Film"), dramaRow.tiles.take(2).map { it.title })
    }
}
