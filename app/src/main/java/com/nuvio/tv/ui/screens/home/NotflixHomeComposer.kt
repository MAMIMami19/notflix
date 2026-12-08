package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.WatchProgress
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.abs
import kotlin.math.min

/**
 * GenPage-lite — the on-device home composer (GenPage, Netflix, arXiv:2606.31031).
 *
 * The paper replaces a multi-stage recommender with ONE transformer that treats
 * the user + request context as a prompt and generates the whole multi-row
 * homepage as the response. A 2 GB RAM TV box cannot run that model, so this
 * is the honest on-device translation: a pure function that takes the rows
 * the existing pipeline already projected and orders them from the context
 * that already exists on the device (profile, watch history, My List, time
 * of day, language) — with the paper's mechanisms mapped one by one:
 *
 * - Context tokens (paper §2.1)  -> [NotflixHomeComposerContext]: profile,
 *   watch history + progress, watched sets, time bucket, weekday/weekend.
 * - Generate the page (§1)       -> [composeNotflixHome]: rows in, ordered
 *   rows out. Pure: rows in, ordered rows out. No network, no preferences
 *   I/O inside — all inputs are captured into the context first (same
 *   pattern as [notflixSnapshot]).
 * - WBC-lite (§5.2)              -> [notflixTitleScores]: play +1, completed
 *   +3, quick abandon −1, binge +3; per-genre affinity is the sum of title
 *   scores in that genre, last 30 days full weight, older half weight.
 * - Constrained decoding (§6.3)  -> the S4 rules: no live-TV rows (enforced
 *   upstream in [projectNotflixCatalogs]), no title twice on the page,
 *   genre-row contents match the genre, movies/series never mix in a row,
 *   Continue Watching pinned under the hero, Arabic-first, age/hidden/
 *   unreleased respected exactly as today, kids home excluded.
 * - Cold start (§6.1)            -> no history means no affinity, so the
 *   order falls back to the canonical 3.3 order (themes, then genres);
 *   new titles score from their catalog/TMDB metadata, no watch data needed.
 * - Freshness (§6.2)             -> deterministic daily seed
 *   (profileId + date): same day = same order, new day = tie-breaks re-roll.
 * - Hybrid decoding (§6.4)       -> the composer scores PENDING rows from
 *   their descriptors without forcing a load; eager/lazy loading is unchanged.
 *
 * All weights live in [NotflixComposerWeights], in one place, so tuning is a
 * one-edit job. Nothing here is a claim about the screen: visual items are
 * verified on the box, never from a build log.
 */

/** GenPage-lite weights — every scoring constant in one place (S2.2). */
internal object NotflixComposerWeights {
    /** Theme rows outrank genre rows at rest; the index keeps the agreed order. */
    const val THEME_BASE = 100.0
    const val THEME_INDEX_STEP = 1.0
    const val GENRE_BASE = 50.0
    const val GENRE_INDEX_STEP = 0.1
    const val UNKNOWN_BASE = 10.0
    /** A genre the user watches hard can rise above the themes; a theme row
     *  only borrows some of its items' affinity, so themes stay calmer. */
    const val AFFINITY_GENRE_CAP = 60.0
    const val AFFINITY_THEME_CAP = 30.0
    /** Freshness: a row whose items are mostly from the last year. */
    const val FRESHNESS_RECENT = 5.0
    const val FRESHNESS_NEWISH = 2.0
    /** Arabic affinity: fraction of Arabic items in the row, times this. */
    const val ARABIC_ROW_BONUS = 5.0
    /** Time-of-day tilt (S2.2, light): evening is long-form time, morning is
     *  light-genre time. Small on purpose — it breaks ties, it never
     *  overrules affinity. */
    const val EVENING_SERIES_TILT = 0.3
    const val EVENING_MOVIE_TILT = 0.1
    const val WEEKEND_EVENING_SERIES_TILT = 0.2
    const val MORNING_LIGHT_TILT = 0.3
    val LIGHT_GENRES = setOf("comedy", "animation", "kids_family", "youth_stories", "holidays", "improv")
    /** WBC-lite title scores (S7.2). */
    const val PLAY_SCORE = 1.0
    const val COMPLETED_SCORE = 3.0
    const val ABANDON_SCORE = -1.0
    const val BINGE_SCORE = 3.0
    /** Quick abandon: ended under 10 min AND under 10% watched, never resumed
     *  (no newer save for over a day). */
    const val ABANDON_MAX_FRACTION = 0.10f
    const val ABANDON_MAX_POSITION_MS = 10L * 60L * 1000L
    const val ABANDON_MIN_AGE_MS = 24L * 60L * 60L * 1000L
    /** Recency: last 30 days full weight, older half weight. */
    const val RECENCY_FULL_DAYS = 30L
    const val RECENCY_OLD_WEIGHT = 0.5
    /** Compose budget (S8.1): a typical home must compose in under 50 ms. */
    const val COMPOSE_BUDGET_MS = 50L
}

internal enum class NotflixTimeBucket { MORNING, AFTERNOON, EVENING, LATE_NIGHT }

internal fun notflixTimeBucket(now: LocalTime): NotflixTimeBucket = when (now.hour) {
    in 5..11 -> NotflixTimeBucket.MORNING
    in 12..17 -> NotflixTimeBucket.AFTERNOON
    in 18..23 -> NotflixTimeBucket.EVENING
    else -> NotflixTimeBucket.LATE_NIGHT
}

/**
 * One normalized title key, shared by the composer, the hero pick and the
 * page dedupe: "tv" and "anime" progress entries are the same series as a
 * "series" catalog item, and ids compare case-insensitively.
 */
internal fun notflixTitleKey(type: String, id: String): String {
    val normalizedType = when (type.trim().lowercase()) {
        "tv", "anime" -> "series"
        else -> type.trim().lowercase()
    }
    return "$normalizedType:${id.trim().lowercase()}"
}

/** Arabic work, by the same rule the genre matcher uses (matchArabic). */
internal fun notflixIsArabic(item: MetaPreview): Boolean =
    notflixGenreByTag("arabic")?.matchesItem(item) == true

private val notflixYearRegex = Regex("""\b(19|20)\d{2}\b""")

internal fun notflixGenPageReleaseYear(item: MetaPreview): Int? {
    val raw = item.released ?: item.releaseInfo ?: return null
    return notflixYearRegex.find(raw)?.value?.toIntOrNull()
}

/**
 * Genre tags for one item, from its TMDB genre names only (matchTerms).
 * The full [NotflixGenre.matchesItem] matcher is deliberately NOT used
 * here: it runs description regexes per item, which is too slow to run
 * over the whole catalog pool at compose time. Genre names are enough for
 * affinity — an item whose genres say "Drama" grows the drama affinity.
 */
private val notflixGenreTermToTags: Map<String, List<String>> by lazy {
    (NOTFLIX_GENRES + NOTFLIX_SEARCH_ONLY_GENRES)
        .flatMap { genre -> genre.matchTerms.map { it.lowercase() to genre.tag } }
        .groupBy({ it.first }, { it.second })
}

internal fun notflixGenreTagsForItem(item: MetaPreview): Set<String> =
    item.genres.flatMapTo(mutableSetOf()) { genre ->
        notflixGenreTermToTags[genre.trim().lowercase()].orEmpty()
    }

/**
 * Genre tags per title key, from catalog items (and CW items, which carry
 * their enriched genres). Built once per compose in the pipeline and
 * carried in the context, so scoring never scans the catalogs again.
 */
internal fun buildNotflixGenreIndex(
    catalogItems: List<MetaPreview>,
    cwGenres: List<Pair<String, List<String>>> = emptyList()
): Map<String, Set<String>> {
    val index = mutableMapOf<String, MutableSet<String>>()
    for (item in catalogItems) {
        val tags = notflixGenreTagsForItem(item)
        if (tags.isNotEmpty()) {
            index.getOrPut(notflixTitleKey(item.apiType, item.id)) { mutableSetOf() }.addAll(tags)
        }
    }
    for ((key, genres) in cwGenres) {
        val tags = genres.flatMapTo(mutableSetOf()) { genre ->
            notflixGenreTermToTags[genre.trim().lowercase()].orEmpty()
        }
        if (tags.isNotEmpty()) {
            index.getOrPut(key) { mutableSetOf() }.addAll(tags)
        }
    }
    return index
}

/** WBC-lite title score (S7.2), derived from the durable progress record. */
internal data class NotflixTitleScore(
    val key: String,
    val score: Double,
    val lastWatchedMs: Long,
    val completed: Boolean,
    val abandoned: Boolean
)

/**
 * Scores every title in the profile's watch history. Progress is the
 * durable record — it includes everything watched before this build
 * existed, which the GenPage event log (S7.1, an audit trail going
 * forward) cannot. One entry per title key; series group their episodes.
 */
internal fun notflixTitleScores(
    progress: List<WatchProgress>,
    fullyWatchedSeriesIds: Set<String>,
    nowMs: Long
): Map<String, NotflixTitleScore> {
    val byTitle = progress.groupBy { notflixTitleKey(it.contentType, it.contentId) }
    return byTitle.mapValues { (key, entries) ->
        val latest = entries.maxByOrNull { it.lastWatched }!!
        var score = NotflixComposerWeights.PLAY_SCORE
        var completed = entries.any { it.isCompleted() }
        if (entries.first().contentId in fullyWatchedSeriesIds) completed = true
        if (completed) score += NotflixComposerWeights.COMPLETED_SCORE
        // Quick abandon: a real start (position > 0) that stopped early and
        // was never resumed — an old, tiny, unresumed entry.
        val abandoned = !completed && latest.position > 0L &&
            latest.progressPercentage < NotflixComposerWeights.ABANDON_MAX_FRACTION &&
            latest.position < NotflixComposerWeights.ABANDON_MAX_POSITION_MS &&
            nowMs - latest.lastWatched > NotflixComposerWeights.ABANDON_MIN_AGE_MS
        if (abandoned) score += NotflixComposerWeights.ABANDON_SCORE
        // Binge: 2+ distinct episodes completed on the same calendar day.
        val completedByDay = entries.filter { it.isCompleted() }
            .groupBy { it.lastWatched / 86_400_000L }
        val binged = completedByDay.any { (_, dayEntries) ->
            dayEntries.map { it.videoId }.distinct().size >= 2
        }
        if (binged) score += NotflixComposerWeights.BINGE_SCORE
        NotflixTitleScore(key, score, latest.lastWatched, completed, abandoned)
    }
}

/** Per-genre affinity (S7.2): the sum of title scores in the genre. */
internal fun notflixGenreAffinity(
    scores: Map<String, NotflixTitleScore>,
    genreByTitleKey: Map<String, Set<String>>,
    nowMs: Long
): Map<String, Double> {
    val affinity = mutableMapOf<String, Double>()
    val recencyCutoffMs = NotflixComposerWeights.RECENCY_FULL_DAYS * 24L * 60L * 60L * 1000L
    for ((key, titleScore) in scores) {
        val recency = if (nowMs - titleScore.lastWatchedMs <= recencyCutoffMs) 1.0
        else NotflixComposerWeights.RECENCY_OLD_WEIGHT
        for (tag in genreByTitleKey[key].orEmpty()) {
            affinity[tag] = (affinity[tag] ?: 0.0) + titleScore.score * recency
        }
    }
    return affinity
}

/** Everything the composer needs, captured before composing (S1). */
internal data class NotflixHomeComposerContext(
    val profileId: Int,
    val today: LocalDate,
    val timeBucket: NotflixTimeBucket,
    val isWeekend: Boolean,
    val genreAffinity: Map<String, Double>,
    val abandonedKeys: Set<String>,
    val titleScores: Map<String, NotflixTitleScore>,
    /** Title key -> genre tags, for theme-row and hero scoring. */
    val itemGenres: Map<String, Set<String>> = emptyMap()
)

internal fun buildNotflixHomeContext(
    profileId: Int,
    progress: List<WatchProgress>,
    fullyWatchedSeriesIds: Set<String>,
    genreByTitleKey: Map<String, Set<String>>,
    today: LocalDate = LocalDate.now(),
    nowTime: LocalTime = LocalTime.now(),
    nowMs: Long = System.currentTimeMillis()
): NotflixHomeComposerContext {
    val scores = notflixTitleScores(progress, fullyWatchedSeriesIds, nowMs)
    return NotflixHomeComposerContext(
        profileId = profileId,
        today = today,
        timeBucket = notflixTimeBucket(nowTime),
        isWeekend = today.dayOfWeek.value >= 6,
        genreAffinity = notflixGenreAffinity(scores, genreByTitleKey, nowMs),
        abandonedKeys = scores.values.filter { it.abandoned }.map { it.key }.toSet(),
        titleScores = scores,
        itemGenres = genreByTitleKey
    )
}

private val notflixThemeOrder = NOTFLIX_HOME_THEME_ORDER.withIndex().associate { it.value to it.index }
private val notflixGenreOrder = NOTFLIX_GENRES.withIndex().associate { it.value.tag to it.index }

/** Deterministic daily tie-break (S2.4): same day, same value; a new day re-rolls it. */
internal fun notflixTieBreak(rowKey: String, profileId: Int, today: LocalDate): Int {
    val seed = profileId.toLong() * 1_000_003L + today.toEpochDay()
    return abs((rowKey.hashCode().toLong() * 31L + seed) % 1000L).toInt()
}

private data class NotflixScoredRow(val row: NotflixCatalogRow, val score: Double, val tieBreak: Int)

/**
 * GenPage-lite compose (S2): order the already-projected, already-whitelisted
 * rows by score. Pinned collections/folders keep their first position
 * (Restyle 3.3 rule preserved); everything else is scored and sorted.
 * With no signal (cold start, S5.1) every score is its base, so the order
 * is exactly the canonical 3.3 order: themes, then genres in tiles order.
 * Ties are broken by a deterministic daily hash (S2.4): same day, same
 * order; a new day re-rolls the ties.
 */
internal fun composeNotflixHome(
    rows: List<NotflixCatalogRow>,
    context: NotflixHomeComposerContext,
    catalogNameOf: (NotflixCatalogRow) -> String?,
    typeOf: (NotflixCatalogRow) -> String?,
    genreTitles: Map<String, String>? = null
): List<NotflixCatalogRow> {
    fun tieBreak(row: NotflixCatalogRow): Int = notflixTieBreak(row.key, context.profileId, context.today)
    val (passThrough, rest) = rows.partition { it.collection != null || it.folderTarget != null }
    val scored = rest.map { row ->
        val catalogName = catalogNameOf(row)
        val theme = catalogName?.let(::notflixThemeKeyForCatalogName)
        val genreTag = if (theme == null) notflixGenreTagForCatalogName(catalogName, genreTitles) else null
        val type = notflixRowTypeKey(row, typeOf(row))
        val items = row.catalog?.items.orEmpty()
        var score = when {
            theme != null -> NotflixComposerWeights.THEME_BASE +
                (NOTFLIX_HOME_THEME_ORDER.size - (notflixThemeOrder[theme] ?: 0)) *
                NotflixComposerWeights.THEME_INDEX_STEP
            genreTag != null -> NotflixComposerWeights.GENRE_BASE +
                (NOTFLIX_GENRES.size - (notflixGenreOrder[genreTag] ?: 0)) *
                NotflixComposerWeights.GENRE_INDEX_STEP
            else -> NotflixComposerWeights.UNKNOWN_BASE
        }
        // Genre affinity: a genre row takes its own genre's affinity; a theme
        // row borrows the best affinity among its items' genres (capped lower).
        val affinity = when {
            genreTag != null -> minOf(
                context.genreAffinity[genreTag] ?: 0.0,
                NotflixComposerWeights.AFFINITY_GENRE_CAP
            )
            theme != null -> {
                val itemAffinities = items.flatMap { item ->
                    val tags = context.itemGenres[notflixTitleKey(item.apiType, item.id)]
                        ?: notflixGenreTagsForItem(item)
                    tags.map { context.genreAffinity[it] ?: 0.0 }
                }
                minOf(
                    itemAffinities.maxOrNull() ?: 0.0,
                    NotflixComposerWeights.AFFINITY_THEME_CAP
                )
            }
            else -> 0.0
        }
        score += affinity
        // Freshness: recent items in the row.
        if (items.isNotEmpty()) {
            val currentYear = context.today.year
            val recent = items.count { item ->
                (notflixGenPageReleaseYear(item) ?: 0) >= currentYear - 1
            }
            val recentFraction = recent.toDouble() / items.size
            score += when {
                recentFraction >= 0.5 -> NotflixComposerWeights.FRESHNESS_RECENT
                recentFraction >= 0.2 -> NotflixComposerWeights.FRESHNESS_NEWISH
                else -> 0.0
            }
            // Arabic affinity: fraction of Arabic items in the row.
            val arabic = items.count { notflixIsArabic(it) }
            score += arabic.toDouble() / items.size * NotflixComposerWeights.ARABIC_ROW_BONUS
        }
        // Time-of-day tilt (light): evening is long-form time, morning is
        // light-genre time. It breaks ties; it never overrules affinity.
        when (context.timeBucket) {
            NotflixTimeBucket.EVENING -> {
                score += if (type == "series") {
                    NotflixComposerWeights.EVENING_SERIES_TILT +
                        if (context.isWeekend) NotflixComposerWeights.WEEKEND_EVENING_SERIES_TILT else 0.0
                } else if (type == "movie") NotflixComposerWeights.EVENING_MOVIE_TILT else 0.0
            }
            NotflixTimeBucket.MORNING -> {
                if (genreTag != null && genreTag in NotflixComposerWeights.LIGHT_GENRES) {
                    score += NotflixComposerWeights.MORNING_LIGHT_TILT
                }
            }
            else -> Unit
        }
        NotflixScoredRow(row, score, tieBreak(row))
    }
    val ordered = scored.sortedWith(
        compareByDescending<NotflixScoredRow> { it.score }.thenBy { it.tieBreak }
    ).map { it.row }
    return passThrough + ordered
}

/**
 * Hero top pick (S3): the FIRST hero item is picked by context — highest
 * genre-affinity match, unwatched, Arabic-available, with hero artwork.
 * Abandoned titles never become the hero (S3.2). If nothing qualifies,
 * the order is unchanged (fallback = current stable order).
 */
internal fun pickNotflixHeroFirst(
    items: List<MetaPreview>,
    context: NotflixHomeComposerContext,
    watchedMovieIds: Set<String>,
    fullyWatchedSeriesIds: Set<String>
): List<MetaPreview> {
    if (items.size <= 1) return items
    var best: MetaPreview? = null
    var bestScore = Double.NEGATIVE_INFINITY
    for (item in items) {
        if (!item.hasHeroArtwork()) continue
        val key = notflixTitleKey(item.apiType, item.id)
        if (key in context.abandonedKeys) continue
        if (context.titleScores[key]?.completed == true) continue
        val isSeries = item.apiType.equals("series", ignoreCase = true) ||
            item.apiType.equals("tv", ignoreCase = true)
        if (if (isSeries) item.id in fullyWatchedSeriesIds else item.id in watchedMovieIds) continue
        val tags = context.itemGenres[key] ?: notflixGenreTagsForItem(item)
        var score = tags.sumOf { context.genreAffinity[it] ?: 0.0 }
        if (notflixIsArabic(item)) score += 2.0
        if (score > bestScore) {
            bestScore = score
            best = item
        }
    }
    if (best == null) return items
    return listOf(best) + items.filterNot { it === best }
}
