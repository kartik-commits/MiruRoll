package dev.kartiks.animiru.miruroll

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeRelation
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SAnimeSeasonUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.model.VideoDrm
import eu.kanade.tachiyomi.animesource.model.VideoDrmScheme
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime

class MiruRoll : ConfigurableAnimeSource, AnimeHttpSource() {

    override val name = "MiruRoll"
    override val baseUrl = "https://beta-api.crunchyroll.com"
    override val lang = "all"
    override val id: Long = 7463514907068706782L
    override val versionId = 1

    override fun getHomeUrl(): String = "https://www.crunchyroll.com"

    override fun getAnimeUrl(anime: SAnime): String {
        val url = anime.url.trim()
        val id = url.substringAfterLast('/').substringBefore('?').trim()
        return when {
            id.isBlank() -> getHomeUrl()
            url.startsWith("/series/") || url.startsWith("/movie_listing/") ->
                "https://www.crunchyroll.com/series/$id"
            url.startsWith("https://") -> url
            else -> getHomeUrl()
        }
    }

    override fun getEpisodeUrl(episode: SEpisode): String {
        val episodeId = runCatching { json.decodeFromString<MiruEpisodeData>(episode.url) }
            .getOrNull()
            ?.episodeId
            ?.takeIf { it.isNotBlank() }
        return if (episodeId != null) {
            "https://www.crunchyroll.com/watch/$episodeId"
        } else {
            getHomeUrl()
        }
    }

    override val supportsLatest = true
    override val supportsRelatedAnime = true

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        coerceInputValues = true
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000)
    }

    private val auth by lazy {
        MiruRollAuth(preferences, json)
    }

    override val client by lazy {
        super.client.newBuilder()
            .addInterceptor(auth)
            .build()
    }

    private val skipEventsClient by lazy {
        super.client
    }

    // ============================== Popular / Discover ==============================

    override fun popularAnimeRequest(page: Int): Request {
        val start = (page - 1) * PAGE_SIZE
        return GET("$baseUrl/content/v2/discover/browse?start=$start&n=$PAGE_SIZE&sort_by=popularity&locale=en-US")
    }

    private fun applyBrowseItemDetails(target: SAnime, info: BrowseItem) {
        val isMovie = info.type == "movie_listing"
        target.title = info.title
        val descriptors = (
            info.contentDescriptors.ifEmpty {
                if (isMovie) info.movieListingMetadata?.contentDescriptors.orEmpty() else info.seriesMetadata?.contentDescriptors.orEmpty()
            }
            ).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        target.description = buildString {
            append(info.description.trimEnd())
            if (descriptors.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Content Advisories: ")
                append(descriptors.joinToString(", "))
            }
        }
        target.thumbnail_url = info.images?.posterTall?.firstOrNull()?.lastOrNull()?.source
        info.contentProvider?.trim()?.takeIf { it.isNotEmpty() }?.let { target.author = it }
        val categories = if (isMovie) info.movieListingMetadata?.categories else info.seriesMetadata?.categories
        formatGenres(categories.orEmpty())?.let { target.genre = it }
        val isSimulcast = info.seriesMetadata?.isSimulcast ?: info.isSimulcast ?: false
        target.status = when {
            isMovie -> SAnime.COMPLETED
            isSimulcast -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        val releaseYear = info.seriesLaunchYear ?: info.seriesMetadata?.seriesLaunchYear
        val maturityRating = (
            info.maturityRatings.ifEmpty {
                if (isMovie) info.movieListingMetadata?.maturityRatings.orEmpty() else info.seriesMetadata?.maturity_ratings.orEmpty()
            }
            ).firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if ((releaseYear != null && releaseYear > 0) || maturityRating != null) {
            target.memo = buildJsonObject {
                target.memo.forEach { (k, v) -> put(k, v) }
                if (releaseYear != null && releaseYear > 0) {
                    put("release_year", JsonPrimitive(releaseYear))
                }
                if (maturityRating != null) {
                    put("maturity_rating", JsonPrimitive(maturityRating))
                }
            }
        }
    }

    private fun BrowseItem.toSAnime(): SAnime = SAnime.create().apply {
        val isMovie = type == "movie_listing"
        url = if (isMovie) "/movie_listing/$id" else "/series/$id"
        fetch_type = if (isMovie) FetchType.Episodes else FetchType.Seasons
        applyBrowseItemDetails(this, this@toSAnime)
        initialized = !author.isNullOrBlank()
    }

    private fun parseBrowsePage(body: String, start: Int): AnimesPage {
        val parsed = json.decodeFromString<BrowseResponse>(body)
        val animeList = parsed.data.map { it.toSAnime() }
        return AnimesPage(animeList, start + PAGE_SIZE < parsed.total)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val start = response.request.url.queryParameter("start")?.toIntOrNull() ?: 0
        return parseBrowsePage(response.body.string(), start)
    }

    // =============================== Latest Updates ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        val start = (page - 1) * PAGE_SIZE
        return GET("$baseUrl/content/v2/discover/browse?start=$start&n=$PAGE_SIZE&sort_by=newly_added&locale=en-US")
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ===============================

    private fun requireAccountId(feature: String): String =
        auth.getAccountId()
            ?: throw IllegalStateException("Sign in to Crunchyroll in MiruRoll settings to $feature")

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val start = (page - 1) * PAGE_SIZE
        return if (query.isNotBlank()) {
            val encodedQuery = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
            GET("$baseUrl/content/v2/discover/search?q=$encodedQuery&start=$start&n=$PAGE_SIZE&locale=en-US")
        } else {
            val params = MiruRollFilters.getFilterParams(filters)
            when {
                params.watchlistOnly -> {
                    val accountId = requireAccountId("view your Watchlist")
                    GET("$baseUrl/content/v2/discover/$accountId/watchlist?start=$start&n=$PAGE_SIZE&locale=en-US")
                }
                params.continueWatchingOnly -> {
                    val accountId = requireAccountId("view Continue Watching")
                    GET("$baseUrl/content/v2/discover/$accountId/history?n=$PAGE_SIZE&locale=en-US")
                }
                params.recommendationsOnly -> {
                    val accountId = requireAccountId("view Recommendations")
                    GET("$baseUrl/content/v2/discover/$accountId/recommendations?locale=en-US")
                }
                else -> {
                    GET("$baseUrl/content/v2/discover/browse?start=$start&n=$PAGE_SIZE&sort_by=${params.sort}${params.media}${params.category}&locale=en-US")
                }
            }
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val body = response.body.string()
        val path = response.request.url.encodedPath
        return when {
            path.endsWith("/watchlist") || path.endsWith("/history") -> {
                val parsed = json.decodeFromString<WatchlistResponse>(body)
                val episodeSeriesIds = parsed.data
                    .mapNotNull { it.panel }
                    .filter { it.type == "episode" && it.images?.posterTall.isNullOrEmpty() }
                    .mapNotNull { it.episodeMetadata?.seriesId?.takeIf(String::isNotBlank) }
                    .distinct()
                val seriesPosters = fetchSeriesPosters(episodeSeriesIds)
                val animeList = parsed.data.mapNotNull { entry ->
                    val panel = entry.panel ?: return@mapNotNull null
                    panel.toWatchlistSAnime(seriesPosters)
                }.distinctBy { it.url }
                val start = response.request.url.queryParameter("start")?.toIntOrNull() ?: 0
                val hasNextPage = path.endsWith("/watchlist") && start + PAGE_SIZE < parsed.total
                AnimesPage(animeList, hasNextPage)
            }
            path.endsWith("/recommendations") -> {
                val parsed = json.decodeFromString<BrowseResponse>(body)
                val animeList = parsed.data
                    .filter { it.id.isNotBlank() && (it.type == "series" || it.type == "movie_listing") }
                    .distinctBy { it.id }
                    .map { it.toSAnime() }
                AnimesPage(animeList, false)
            }
            path.contains("search") -> {
                val parsed = json.decodeFromString<SearchResponse>(body)
                val topSection = parsed.data.firstOrNull { it.type == "top_results" }
                val seriesSection = parsed.data.firstOrNull { it.type == "series" }
                val movieSection = parsed.data.firstOrNull { it.type == "movie_listing" }
                val prioritizedItems = buildList {
                    topSection?.items?.filter { it.type == "series" || it.type == "movie_listing" }?.let(::addAll)
                    seriesSection?.items?.let(::addAll)
                    movieSection?.items?.let(::addAll)
                }
                val items = prioritizedItems.ifEmpty {
                    parsed.data.flatMap { it.items }.filter { it.type == "series" || it.type == "movie_listing" }
                }
                val animeList = items.distinctBy { it.id }.map { it.toSAnime() }
                val start = response.request.url.queryParameter("start")?.toIntOrNull() ?: 0
                val maxSectionCount = maxOf(seriesSection?.count ?: 0, movieSection?.count ?: 0)
                AnimesPage(animeList, start + PAGE_SIZE < maxSectionCount)
            }
            else -> {
                val start = response.request.url.queryParameter("start")?.toIntOrNull() ?: 0
                parseBrowsePage(body, start)
            }
        }
    }

    private fun fetchSeriesPosters(seriesIds: List<String>): Map<String, String> {
        if (seriesIds.isEmpty()) return emptyMap()
        return runCatching {
            val idsParam = seriesIds.joinToString(",")
            client.newCall(GET("$baseUrl/content/v2/cms/objects/$idsParam?fields=id,images&locale=en-US"))
                .execute()
                .use { resp ->
                    if (!resp.isSuccessful) return@use emptyMap()
                    val parsed = json.decodeFromString<BrowseResponse>(resp.body.string())
                    parsed.data.mapNotNull { item ->
                        val poster = item.images?.posterTall?.firstOrNull()?.lastOrNull()?.source
                            ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        item.id to poster
                    }.toMap()
                }
        }.getOrDefault(emptyMap())
    }

    private fun WatchlistPanel.toWatchlistSAnime(seriesPosters: Map<String, String>): SAnime? {
        if (type == "episode") {
            val seriesId = episodeMetadata?.seriesId?.takeIf { it.isNotBlank() } ?: return null
            val seriesTitle = episodeMetadata.seriesTitle.takeIf { it.isNotBlank() } ?: title
            return SAnime.create().apply {
                url = "/series/$seriesId"
                title = seriesTitle
                thumbnail_url = seriesPosters[seriesId]
                    ?: images?.posterTall?.firstOrNull()?.lastOrNull()?.source
                    ?: images?.thumbnail?.firstOrNull()?.lastOrNull()?.source
                fetch_type = FetchType.Seasons
                initialized = false
            }
        }
        if (id.isBlank()) return null
        return BrowseItem(
            id = id,
            type = type,
            title = title,
            description = description,
            images = images,
            maturityRatings = maturityRatings,
            seriesMetadata = seriesMetadata,
            movieListingMetadata = movieListingMetadata,
        ).toSAnime()
    }

    override fun getFilterList(): AnimeFilterList = MiruRollFilters.FILTER_LIST

    // =========================== Native Season Updates ============================

    override suspend fun getAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate = coroutineScope {
        val seriesId = if (anime.url.startsWith("/series/")) anime.url.removePrefix("/series/") else null
        val detailsDeferred = if (fetchDetails && seriesId != null) {
            async(Dispatchers.IO) {
                runCatching {
                    client.newCall(GET("$baseUrl/content/v2/cms/series/$seriesId?locale=en-US")).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        json.decodeFromString<BrowseResponse>(resp.body.string()).data.firstOrNull()
                    }
                }.getOrNull()
            }
        } else {
            null
        }
        val ratingDeferred = if (fetchDetails && seriesId != null && auth.isUserLoggedIn()) {
            async(Dispatchers.IO) {
                runCatching { fetchContentRatingModel("series", seriesId) }.getOrNull()
            }
        } else {
            null
        }

        val seasonsDeferred = if (fetchSeasons && seriesId != null) {
            async(Dispatchers.IO) {
                val body = client.newCall(GET("$baseUrl/content/v2/cms/series/$seriesId/seasons?locale=en-US"))
                    .execute()
                    .use { resp ->
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("Failed to fetch seasons (HTTP ${resp.code})")
                        }
                        resp.body.string()
                    }
                val parsedSeasons = json.decodeFromString<SeasonsResponse>(body)
                parsedSeasons.data.sortedBy { it.sequenceNumber }.map { season ->
                    SAnime.create().apply {
                        url = "/season/${season.id}"
                        title = season.title.ifBlank { "Season ${season.seasonNumber.toInt()}" }
                        description = season.description
                        fetch_type = FetchType.Episodes
                        season_number = season.seasonNumber
                        initialized = true
                    }
                }
            }
        } else {
            null
        }

        val detailInfo = detailsDeferred?.await()
        val ratingInfo = ratingDeferred?.await()
        val updatedParent = anime.apply {
            if (detailInfo != null) {
                applyBrowseItemDetails(this, detailInfo)
                initialized = true
            }
            if (ratingInfo != null) {
                applyContentRatingToMemo(this, ratingInfo)
            }
        }
        val childSeasons = seasonsDeferred?.await() ?: seasons

        SAnimeSeasonUpdate(updatedParent, childSeasons)
    }

    private fun fetchPlayheadsForCandidates(allCandidateIds: List<String>): Map<String, CrPlayhead> {
        if (allCandidateIds.isEmpty()) return emptyMap()
        val shouldSyncHistory = preferences.getBoolean("cr_pref_sync_history", true) && auth.isUserLoggedIn()
        return if (shouldSyncHistory) auth.getPlayheads(allCandidateIds) else emptyMap()
    }

    private fun buildPlayableEpisode(
        id: String,
        audioLocale: String,
        streamsLink: String?,
        versions: List<EpisodeVersion>,
        episodeNumber: Float,
        episodeName: String,
        uploadDate: String?,
        playheads: Map<String, CrPlayhead>,
        contentType: String = "episode",
    ): SEpisode {
        val origVersion = versions.firstOrNull { it.original } ?: versions.firstOrNull()
        val epData = MiruEpisodeData(
            episodeId = id,
            audioLocale = origVersion?.audio_locale ?: audioLocale,
            versionGuid = origVersion?.guid,
            mediaGuid = origVersion?.mediaGuid,
            streamsLink = streamsLink,
            availableVersions = versions,
            contentType = contentType,
        )
        val epCandidates = (listOf(id) + versions.map { it.guid }).distinct()
        val matchingPlayheads = epCandidates.mapNotNull { playheads[it] }
        val crPlayhead = matchingPlayheads.firstOrNull { it.fullyWatched }
            ?: matchingPlayheads.maxByOrNull { it.playhead }
        return SEpisode.create().apply {
            url = json.encodeToString(epData)
            name = episodeName
            episode_number = episodeNumber
            date_upload = parseIsoDateMillis(uploadDate)
            scanlator = formatAudioSummary(versions, audioLocale)
            if (crPlayhead != null) {
                memo = buildJsonObject {
                    put("cr_playhead", JsonPrimitive(crPlayhead.playhead))
                    put("cr_fully_watched", JsonPrimitive(crPlayhead.fullyWatched))
                }
            }
        }
    }

    override suspend fun getAnimeEpisodeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeEpisodeUpdate = coroutineScope {
        val listingId = if (anime.url.startsWith("/movie_listing/")) anime.url.removePrefix("/movie_listing/") else null
        val detailsDeferred = if (fetchDetails && listingId != null) {
            async(Dispatchers.IO) {
                runCatching {
                    client.newCall(GET("$baseUrl/content/v2/cms/movie_listings/$listingId?locale=en-US"))
                        .execute()
                        .use { resp ->
                            if (!resp.isSuccessful) return@use null
                            json.decodeFromString<BrowseResponse>(resp.body.string()).data.firstOrNull()
                        }
                }.getOrNull()
            }
        } else {
            null
        }
        val ratingDeferred = if (fetchDetails && listingId != null && auth.isUserLoggedIn()) {
            async(Dispatchers.IO) {
                runCatching { fetchContentRatingModel("movie_listing", listingId) }.getOrNull()
            }
        } else {
            null
        }

        val episodesDeferred = if (fetchEpisodes && anime.url.startsWith("/season/")) {
            async(Dispatchers.IO) {
                val seasonId = anime.url.removePrefix("/season/")
                val body = client.newCall(GET("$baseUrl/content/v2/cms/seasons/$seasonId/episodes?locale=en-US"))
                    .execute()
                    .use { resp ->
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("Failed to fetch episodes (HTTP ${resp.code})")
                        }
                        resp.body.string()
                    }
                val parsedEpisodes = json.decodeFromString<EpisodesResponse>(body)

                val allCandidateIds = parsedEpisodes.data.flatMap { ep ->
                    listOf(ep.id) + (ep.versions?.map { it.guid } ?: emptyList())
                }.distinct()
                val playheads = fetchPlayheadsForCandidates(allCandidateIds)

                parsedEpisodes.data.sortedBy { it.sequenceNumber }.map { ep ->
                    val versions = ep.versions ?: emptyList()
                    buildPlayableEpisode(
                        id = ep.id,
                        audioLocale = ep.audioLocale,
                        streamsLink = ep.streams_link,
                        versions = versions,
                        episodeNumber = ep.episodeNumber,
                        episodeName = formatEpisodeTitle(ep.episodeNumber, ep.episode, ep.title),
                        uploadDate = ep.uploadDate,
                        playheads = playheads,
                    )
                }
            }
        } else if (fetchEpisodes && listingId != null) {
            async(Dispatchers.IO) {
                val body = client.newCall(GET("$baseUrl/content/v2/cms/movie_listings/$listingId/movies?locale=en-US"))
                    .execute()
                    .use { resp ->
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("Failed to fetch movies (HTTP ${resp.code})")
                        }
                        resp.body.string()
                    }
                val parsedMovies = json.decodeFromString<MoviesResponse>(body)

                val allCandidateIds = parsedMovies.data.flatMap { movie ->
                    listOf(movie.id) + (movie.versions?.map { it.guid } ?: emptyList())
                }.distinct()
                val playheads = fetchPlayheadsForCandidates(allCandidateIds)

                parsedMovies.data.mapIndexed { index, movie ->
                    val versions = movie.versions ?: emptyList()
                    val movieNumber = (index + 1).toFloat()
                    val displayName = if (parsedMovies.data.size > 1) {
                        "Movie ${index + 1} - ${movie.title}"
                    } else {
                        movie.title.ifBlank { "Movie" }
                    }
                    buildPlayableEpisode(
                        id = movie.id,
                        audioLocale = movie.audioLocale,
                        streamsLink = movie.streams_link,
                        versions = versions,
                        episodeNumber = movieNumber,
                        episodeName = displayName,
                        uploadDate = movie.availableDate,
                        playheads = playheads,
                        contentType = "movie",
                    )
                }
            }
        } else {
            null
        }

        val detailInfo = detailsDeferred?.await()
        val ratingInfo = ratingDeferred?.await()
        val updated = anime.apply {
            if (detailInfo != null) {
                applyBrowseItemDetails(this, detailInfo)
                status = SAnime.COMPLETED
                initialized = true
            } else if (fetchDetails && listingId == null) {
                initialized = true
            }
            if (ratingInfo != null) {
                applyContentRatingToMemo(this, ratingInfo)
            }
        }
        val childEpisodes = episodesDeferred?.await() ?: episodes

        SAnimeEpisodeUpdate(updated, childEpisodes)
    }

    override suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation> {
        val guid = anime.url
            .substringAfterLast('/')
            .substringBefore('?')
            .trim()
        if (guid.isBlank()) return emptyList()
        val accountId = auth.getAccountId() ?: return emptyList()

        return withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(
                    GET("$baseUrl/content/v2/discover/$accountId/similar_to/$guid?n=$PAGE_SIZE&locale=en-US"),
                ).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val parsed = json.decodeFromString<BrowseResponse>(resp.body.string())
                    val related = parsed.data
                        .filter { it.id.isNotBlank() && it.id != guid && (it.type == "series" || it.type == "movie_listing") }
                        .distinctBy { it.id }
                        .map { it.toSAnime() }
                    if (related.isEmpty()) emptyList() else listOf(AnimeRelation("More Like This", related))
                }
            }.getOrDefault(emptyList())
        }
    }

    // ============================ Playback & Widevine DRM =============================

    private data class CachedPlayback(
        val targetId: String,
        val response: PlaybackV4Response,
        val cachedAtMs: Long,
    )

    private val resolutionCache = ConcurrentHashMap<String, List<Int>>()
    private val requestMutex = Mutex()
    private var lastRequestTime = 0L
    private val cachedAuthEpoch = AtomicLong(-1L)
    private val failedTargets = ConcurrentHashMap<String, Long>()
    private val playbackCache = ConcurrentHashMap<String, CachedPlayback>()
    private val playbackSessionManager by lazy {
        MiruRollPlaybackSessionManager(
            client = client,
            json = json,
            scope = scope,
            onTokenInvalidated = ::evictCachedToken,
        )
    }

    private fun invalidateCachesIfAuthChanged() {
        val currentEpoch = auth.getAuthEpoch()
        val prevEpoch = cachedAuthEpoch.getAndSet(currentEpoch)
        if (prevEpoch != -1L && prevEpoch != currentEpoch) {
            clearPlaybackCaches()
        }
    }

    private fun evictCachedToken(videoToken: String) {
        playbackCache.entries.removeIf { it.value.response.token == videoToken }
    }

    /** Called by Animiru when Media3 playback pauses or enters background suspension. */
    fun onPlaybackPaused() {
        playbackSessionManager.onPlaybackPaused()
    }

    /** Called by Animiru when Media3 playback resumes with the current playhead position. */
    fun onPlaybackResumed(positionSeconds: Long) {
        playbackSessionManager.onPlaybackResumed(positionSeconds)
    }

    /** Called by Animiru when playback stops or exits so the Crunchyroll token lease is released. */
    fun onPlaybackStopped() {
        playbackSessionManager.onPlaybackStopped()
    }

    private fun resolveTargetVersion(epData: MiruEpisodeData): EpisodeVersion? {
        val isSpecificDub = !epData.versionGuid.isNullOrBlank()
        if (isSpecificDub) {
            return epData.availableVersions.firstOrNull { it.guid == epData.versionGuid }
        }
        val preferredAudio = auth.getActiveProfilePreferredAudioLanguage()
        val preferredMatch = if (!preferredAudio.isNullOrBlank()) {
            epData.availableVersions.firstOrNull {
                it.audio_locale.equals(preferredAudio, ignoreCase = true)
            }
        } else {
            null
        }
        return preferredMatch
            ?: epData.availableVersions.firstOrNull { it.original }
            ?: epData.availableVersions.firstOrNull()
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val epData = runCatching {
            json.decodeFromString<MiruEpisodeData>(episode.url)
        }.getOrNull()

        val parsedHeights = if (epData != null) {
            val cacheKey = epData.versionGuid ?: epData.episodeId
            resolutionCache[cacheKey] ?: runCatching {
                val (_, playback) = getPlayback(epData)
                val dashUrl = extractStreamUrl(playback)
                if (!dashUrl.isNullOrBlank()) {
                    val heights = fetchDashResolutions(dashUrl)
                    if (heights.isNotEmpty()) {
                        resolutionCache[cacheKey] = heights
                        heights
                    } else null
                } else null
            }.getOrNull()
        } else null

        val heights = parsedHeights?.takeIf { it.isNotEmpty() } ?: DEFAULT_QUALITIES
        val preferredQuality = preferences.getString(PREF_DEFAULT_QUALITY, "auto")
        val matchedHeight = resolvePreferredResolution(heights, preferredQuality)

        val videoList = mutableListOf(
            Video(
                videoUrl = episode.url,
                videoTitle = "Auto (Adaptive)",
                resolution = null,
                preferred = matchedHeight == null,
                initialized = false,
            ),
        )

        heights.forEach { h ->
            videoList.add(
                Video(
                    videoUrl = episode.url,
                    videoTitle = "${h}p",
                    resolution = h,
                    preferred = h == matchedHeight,
                    initialized = false,
                ),
            )
        }

        return listOf(
            Hoster(
                hosterName = Hoster.NO_HOSTER_LIST,
                videoList = videoList,
            ),
        )
    }

    private suspend fun fetchDashResolutions(dashUrl: String): List<Int> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(dashUrl)
            .headers(
                Headers.headersOf(
                    "User-Agent", MiruRollAuth.WEB_USER_AGENT,
                    "Authorization", "Bearer ${auth.getAccessToken()}",
                ),
            )
            .get()
            .build()

        val response = client.newCall(request).execute()
        response.use { r ->
            if (!r.isSuccessful) return@use emptyList()
            parseManifestResolutions(r.body.string())
        }
    }

    private fun extractStreamUrl(playback: PlaybackV4Response): String? =
        playback.url.ifBlank {
            playback.hardSubs?.get("en-US")?.url
                ?: playback.hardSubs?.get("none")?.url
                ?: playback.hardSubs?.values?.firstOrNull()?.url
        }?.ifBlank { null }

    private suspend fun getPlayback(epData: MiruEpisodeData): Pair<String, PlaybackV4Response> {
        invalidateCachesIfAuthChanged()
        val isSpecificDub = !epData.versionGuid.isNullOrBlank()
        val targetVersion = resolveTargetVersion(epData)

        val candidateIds = if (isSpecificDub) {
            listOfNotNull(
                epData.versionGuid,
                targetVersion?.guid,
                targetVersion?.mediaGuid?.removeSuffix("V"),
                targetVersion?.mediaGuid,
            ).distinct()
        } else {
            listOfNotNull(
                targetVersion?.guid,
                targetVersion?.mediaGuid?.removeSuffix("V"),
                epData.episodeId,
                epData.mediaGuid?.removeSuffix("V"),
            ).distinct()
        }

        val now = System.currentTimeMillis()
        var resolvedTargetId = candidateIds.firstOrNull().orEmpty()
        var parsed: PlaybackV4Response? = candidateIds.firstNotNullOfOrNull { id ->
            val entry = playbackCache[id] ?: return@firstNotNullOfOrNull null
            if (now - entry.cachedAtMs < PLAYBACK_CACHE_TTL_MS) {
                resolvedTargetId = entry.targetId
                entry.response
            } else {
                playbackCache.remove(id, entry)
                null
            }
        }

        var lastHttpFailure = 0
        if (parsed == null) {
            val activeCandidates = candidateIds.filter { targetId ->
                (failedTargets[targetId] ?: 0L) <= now
            }
            if (activeCandidates.isEmpty() && candidateIds.isNotEmpty()) {
                val profileName = auth.getActiveProfileName()
                throw IllegalStateException("Playback unavailable for profile '$profileName' (content may be restricted by maturity rating or region)")
            }

            var fatalThrottled = false
            for (targetId in activeCandidates) {
                val playUrl = "https://www.crunchyroll.com/playback/v4/$targetId/web/firefox/play"
                val request = Request.Builder()
                    .url(playUrl)
                    .headers(
                        Headers.headersOf(
                            "User-Agent", MiruRollAuth.WEB_USER_AGENT,
                            "Authorization", "Bearer ${auth.getAccessToken()}",
                        ),
                    )
                    .get()
                    .build()

                runCatching {
                    val resp = requestMutex.withLock {
                        val currentTime = System.currentTimeMillis()
                        val diff = currentTime - lastRequestTime
                        if (diff < 350L) {
                            delay(350L - diff)
                        }
                        lastRequestTime = System.currentTimeMillis()
                        client.newCall(request).execute()
                    }

                    resp.use { r ->
                        if (r.isSuccessful) {
                            val body = r.body.string()
                            if (body.isNotBlank()) {
                                val decoded = json.decodeFromString<PlaybackV4Response>(body)
                                parsed = decoded
                                resolvedTargetId = targetId
                                val cachedAt = System.currentTimeMillis()
                                val entry = CachedPlayback(targetId, decoded, cachedAt)
                                if (playbackCache.size >= 32) {
                                    playbackCache.entries.removeIf { cachedAt - it.value.cachedAtMs >= PLAYBACK_CACHE_TTL_MS }
                                }
                                playbackCache[targetId] = entry
                                if (isSpecificDub && !epData.versionGuid.isNullOrBlank()) {
                                    playbackCache[epData.versionGuid] = entry
                                }
                                failedTargets.remove(targetId)
                            }
                        } else {
                            lastHttpFailure = r.code
                            Log.w(TAG, "Play endpoint failed: $playUrl -> HTTP ${r.code}")
                            if (r.code == 420 || r.code == 429 || r.code == 403) {
                                failedTargets[targetId] = System.currentTimeMillis() + 60_000L
                                fatalThrottled = true
                                return@use
                            } else if (r.code == 404) {
                                failedTargets[targetId] = System.currentTimeMillis() + 300_000L
                            }
                        }
                    }
                }

                if (parsed != null || fatalThrottled) break
            }
        }

        val nonNullParsed = parsed ?: when {
            lastHttpFailure == 403 && targetVersion?.isPremiumOnly == true && !auth.isUserLoggedIn() ->
                throw IllegalStateException("Premium episode requires logging into Crunchyroll in extension settings or WebView")
            lastHttpFailure == 403 ->
                throw IllegalStateException("Audio dub is unavailable or region-locked (HTTP 403)")
            else ->
                throw IllegalStateException("Audio dub is unavailable or region-locked")
        }
        if (!isSpecificDub && epData.episodeId.isNotBlank()) {
            val cachedAt = System.currentTimeMillis()
            playbackCache[epData.episodeId] = CachedPlayback(resolvedTargetId, nonNullParsed, cachedAt)
        }

        return Pair(resolvedTargetId, nonNullParsed)
    }

    override suspend fun resolveVideo(video: Video): Video {
        val epData = runCatching {
            json.decodeFromString<MiruEpisodeData>(video.videoUrl)
        }.getOrNull() ?: return video

        val (resolvedTargetId, nonNullParsed) = getPlayback(epData)

        val targetVersion = resolveTargetVersion(epData)

        val dashUrl = extractStreamUrl(nonNullParsed)
            ?: throw IllegalStateException("No DASH playback URL found in response")

        val licenseUrl = nonNullParsed.drm?.drmUrl?.ifBlank { null }
            ?: nonNullParsed.drms?.firstOrNull { it.name.equals("widevine", ignoreCase = true) }?.drmUrl?.ifBlank { null }
            ?: "https://www.crunchyroll.com/license/v1/license/widevine?specconform=true"

        val subtitleTracks = nonNullParsed.subtitles?.filter {
            it.key != "none" && !it.value.url.isNullOrBlank()
        }?.map { (langKey, sub) ->
            val lang = sub.language.ifBlank { langKey }
            Track(sub.url, lang)
        } ?: emptyList()

        val versionsList = (nonNullParsed.versions?.ifEmpty { null } ?: epData.availableVersions)
            .filter { it.guid.isNotBlank() }
            .distinctBy { it.guid }
        val audioTracks = if (versionsList.isNotEmpty()) {
            versionsList.map { ver ->
                val langDisplay = getLanguageDisplayName(ver.audio_locale) + (if (ver.original) " (Original)" else " Dub")
                Track(ver.guid, langDisplay)
            }
        } else {
            listOf(Track(resolvedTargetId, getLanguageDisplayName(epData.audioLocale)))
        }

        val activeAudioDub = if (versionsList.isNotEmpty()) {
            val matched = versionsList.firstOrNull { it.guid == resolvedTargetId }
                ?: versionsList.firstOrNull { it.mediaGuid == resolvedTargetId || it.mediaGuid.removeSuffix("V") == resolvedTargetId }
                ?: targetVersion
                ?: versionsList.firstOrNull { it.original }
                ?: versionsList.first()
            getLanguageDisplayName(matched.audio_locale) + (if (matched.original) " (Original)" else " Dub")
        } else {
            getLanguageDisplayName(epData.audioLocale)
        }

        val drmHeadersBuilder = Headers.Builder()
            .add("Authorization", "Bearer ${auth.getAccessToken()}")
            .add("User-Agent", MiruRollAuth.WEB_USER_AGENT)
            .add("X-Cr-Content-Id", resolvedTargetId)

        if (!nonNullParsed.token.isNullOrBlank()) {
            drmHeadersBuilder.add("X-Cr-Video-Token", nonNullParsed.token)
            Log.d(TAG, "Resolved playback session for contentId=$resolvedTargetId")
            playbackSessionManager.startSession(
                contentId = resolvedTargetId,
                videoToken = nonNullParsed.token,
                initialSession = nonNullParsed.session,
            )
        }

        val drm = VideoDrm(
            scheme = VideoDrmScheme.WIDEVINE,
            licenseUrl = licenseUrl,
            licenseHeaders = drmHeadersBuilder.build(),
        )

        val mediaHeaders = Headers.Builder()
            .add("User-Agent", MiruRollAuth.WEB_USER_AGENT)
            .add("Authorization", "Bearer ${auth.getAccessToken()}")
            .build()

        val cleanTitle = video.videoTitle.replace(Regex("""\[.*?\]"""), "").trim().ifBlank { "Auto (Adaptive)" }
        val titleWithDub = "$cleanTitle [$activeAudioDub]"
        val originalGuid = versionsList.firstOrNull { it.original }?.guid
        val timestamps = withContext(Dispatchers.IO) {
            fetchSkipTimestamps(resolvedTargetId, epData.episodeId, epData.versionGuid, originalGuid)
        }

        return video.copy(
            videoUrl = dashUrl,
            videoTitle = titleWithDub,
            resolution = video.resolution,
            initialized = true,
            drm = drm,
            headers = mediaHeaders,
            subtitleTracks = subtitleTracks,
            audioTracks = audioTracks,
            timestamps = timestamps,
        )
    }

    private fun fetchSkipTimestamps(
        resolvedTargetId: String,
        fallbackEpisodeId: String,
        versionGuid: String? = null,
        originalGuid: String? = null,
    ): List<TimeStamp> {
        val candidateIds = listOfNotNull(resolvedTargetId, fallbackEpisodeId, versionGuid, originalGuid)
            .filter { it.isNotBlank() }
            .distinct()
        for (contentId in candidateIds) {
            val stamps = runCatching {
                skipEventsClient.newCall(
                    GET("https://static.crunchyroll.com/skip-events/production/$contentId.json"),
                ).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val parsed = json.decodeFromString<SkipEventsResponse>(resp.body.string())
                    mapSkipEvents(parsed)
                }
            }.getOrDefault(emptyList())
            if (stamps.isNotEmpty()) return stamps
        }
        return emptyList()
    }

    private fun mapSkipEvents(events: SkipEventsResponse): List<TimeStamp> {
        val entries = listOfNotNull(
            events.recap?.toTimeStamp("Recap", ChapterType.Recap),
            events.intro?.toTimeStamp("Opening", ChapterType.Opening),
            events.credits?.toTimeStamp("Ending", ChapterType.Ending),
            events.preview?.toTimeStamp("Preview", ChapterType.Other),
        )
        return entries.sortedBy { it.start }
    }

    private fun SkipEventItem.toTimeStamp(defaultName: String, chapterType: ChapterType): TimeStamp? {
        if (start < 0.0 || end <= start) return null
        return TimeStamp(
            start = start,
            end = end,
            name = defaultName,
            type = chapterType,
        )
    }

    private fun getLanguageDisplayName(locale: String): String {
        return when (locale.lowercase()) {
            "en-us", "en" -> "English"
            "es-419", "es-la" -> "Spanish (Latin America)"
            "es-es", "es" -> "Spanish (Spain)"
            "pt-br", "pt" -> "Portuguese (Brazil)"
            "fr-fr", "fr" -> "French"
            "de-de", "de" -> "German"
            "it-it", "it" -> "Italian"
            "ar-sa", "ar-me", "ar" -> "Arabic"
            "ru-ru", "ru" -> "Russian"
            "hi-in", "hi" -> "Hindi"
            "ta-in", "ta" -> "Tamil"
            "te-in", "te" -> "Telugu"
            "id-id", "id" -> "Indonesian"
            "ms-my", "ms" -> "Malay"
            "th-th", "th" -> "Thai"
            "vi-vn", "vi" -> "Vietnamese"
            "zh-cn", "zh-hk", "zh-tw", "zh" -> "Chinese"
            "ko-kr", "ko" -> "Korean"
            "pl-pl", "pl" -> "Polish"
            "ja-jp", "ja" -> "Japanese"
            else -> locale
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> = hoster.videoList.orEmpty()

    // ============================ Playhead & Watch History Sync =============================

    private val lastPlayheadSyncTime = ConcurrentHashMap<String, Long>()
    private val lastPlayheadSyncPos = ConcurrentHashMap<String, Long>()
    private val lastMarkedWatched = ConcurrentHashMap<String, Long>()

    private fun fetchBestPlayhead(episodeUrl: String): CrPlayhead? {
        if (!preferences.getBoolean("cr_pref_sync_history", true)) return null
        if (!auth.isUserLoggedIn()) return null
        val epData = runCatching {
            json.decodeFromString<MiruEpisodeData>(episodeUrl)
        }.getOrNull() ?: return null
        val candidateIds = getCandidateEpisodeIds(epData)
        val playheads = auth.getPlayheads(candidateIds)
        return playheads.values.firstOrNull { it.fullyWatched }
            ?: playheads.values.maxByOrNull { it.playhead }
    }

    /** Single-call fast path used by Animiru SourcePlayheadSync: `[playheadSeconds, isFullyWatchedFlag]`. */
    fun getPlayheadState(episodeUrl: String): LongArray {
        val best = fetchBestPlayhead(episodeUrl) ?: return longArrayOf(0L, 0L)
        return longArrayOf(
            best.playhead.coerceAtLeast(0L),
            if (best.fullyWatched) 1L else 0L,
        )
    }

    fun getPlayhead(episodeUrl: String): Long =
        fetchBestPlayhead(episodeUrl)?.playhead ?: 0L

    fun isEpisodeFullyWatched(episodeUrl: String): Boolean =
        fetchBestPlayhead(episodeUrl)?.fullyWatched == true

    // ============================ Content & Episode Ratings =============================

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun parseContentTarget(contentUrl: String): Pair<String, String>? {
        val clean = contentUrl.substringBefore('?').trim()
        return when {
            clean.startsWith("/series/") -> "series" to clean.removePrefix("/series/")
            clean.startsWith("/movie_listing/") -> "movie_listing" to clean.removePrefix("/movie_listing/")
            else -> null
        }?.takeIf { it.second.isNotBlank() }
    }

    private fun parseEpisodeTarget(episodeUrl: String): Pair<String, String>? {
        val epData = runCatching {
            json.decodeFromString<MiruEpisodeData>(episodeUrl)
        }.getOrNull() ?: return null
        val contentId = resolvePlayheadSyncId(
            epData = epData,
            activeContentId = playbackSessionManager.currentSessionSnapshot()?.contentId,
        ).takeIf { it.isNotBlank() } ?: return null
        val contentType = epData.contentType.takeIf { it == "movie" || it == "episode" } ?: "episode"
        return contentType to contentId
    }

    /** Reflected hook used by Animiru SourceRatingsSync. */
    fun canRateContent(contentUrl: String): Boolean =
        auth.isUserLoggedIn() && parseContentTarget(contentUrl) != null

    private fun parseStarValue(rating: String?): Int = when (rating) {
        "1s" -> 1
        "2s" -> 2
        "3s" -> 3
        "4s" -> 4
        "5s" -> 5
        else -> 0
    }

    private fun CrContentRatingResponse.toMiruRating(): MiruContentRating =
        MiruContentRating(
            average = average,
            total = total.coerceAtLeast(0L),
            userRating = parseStarValue(rating),
        )

    private fun applyContentRatingToMemo(target: SAnime, rating: MiruContentRating) {
        target.memo = buildJsonObject {
            target.memo.forEach { (k, v) -> put(k, v) }
            put("rating_average", JsonPrimitive(rating.average))
            put("rating_total", JsonPrimitive(rating.total))
            put("user_rating", JsonPrimitive(rating.userRating))
        }
    }

    private fun fetchContentRatingModel(contentType: String, contentId: String): MiruContentRating? {
        val accountId = auth.getAccountId() ?: return null
        val url = "$baseUrl/content-reviews/v3/user/$accountId/rating/$contentType/$contentId"
        return client.newCall(GET(url)).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            json.decodeFromString<CrContentRatingResponse>(resp.body.string()).toMiruRating()
        }
    }

    /** Reflected hook used by Animiru SourceRatingsSync. */
    fun fetchContentRating(contentUrl: String): String? {
        if (!auth.isUserLoggedIn()) return null
        val (contentType, contentId) = parseContentTarget(contentUrl) ?: return null
        val model = runCatching { fetchContentRatingModel(contentType, contentId) }.getOrNull() ?: return null
        return json.encodeToString(model)
    }

    /** Reflected hook used by Animiru SourceRatingsSync. */
    fun setContentRating(contentUrl: String, stars: Int): String? {
        if (!auth.isUserLoggedIn()) return null
        if (stars !in 1..5) return null
        val accountId = auth.getAccountId() ?: return null
        val (contentType, contentId) = parseContentTarget(contentUrl) ?: return null
        val body = """{"rating":"${stars}s"}""".toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url("$baseUrl/content-reviews/v3/user/$accountId/rating/$contentType/$contentId")
            .put(body)
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val updated = json.decodeFromString<CrContentRatingResponse>(resp.body.string()).toMiruRating()
                json.encodeToString(updated)
            }
        }.getOrNull()
    }

    /** Reflected hook used by Animiru SourceRatingsSync. */
    fun fetchEpisodeRating(episodeUrl: String): String? {
        if (!auth.isUserLoggedIn()) return null
        val accountId = auth.getAccountId() ?: return null
        val (_, episodeId) = parseEpisodeTarget(episodeUrl) ?: return null
        val url = "$baseUrl/content-reviews/v3/user/$accountId/rating/episode/$episodeId"
        return runCatching {
            client.newCall(GET(url)).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val parsed = json.decodeFromString<CrEpisodeRatingResponse>(resp.body.string())
                val userRating = when (parsed.rating?.lowercase()) {
                    "up" -> "up"
                    "down" -> "down"
                    else -> "none"
                }
                json.encodeToString(
                    MiruEpisodeRating(
                        up = parsed.up.rawCount(),
                        down = parsed.down.rawCount(),
                        total = parsed.total.coerceAtLeast(0L),
                        userRating = userRating,
                    ),
                )
            }
        }.getOrNull()
    }

    /** Reflected hook used by Animiru SourceRatingsSync. */
    fun setEpisodeRating(episodeUrl: String, rating: String): Boolean {
        if (!auth.isUserLoggedIn()) return false
        val accountId = auth.getAccountId() ?: return false
        val (contentType, episodeId) = parseEpisodeTarget(episodeUrl) ?: return false
        val normalized = rating.lowercase()
        val url = "$baseUrl/content-reviews/v3/user/$accountId/rating/$contentType/$episodeId"
        val req = when (normalized) {
            "up", "down" -> Request.Builder()
                .url(url)
                .put("""{"rating":"$normalized"}""".toRequestBody(jsonMediaType))
                .build()
            "none", "" -> Request.Builder()
                .url(url)
                .delete()
                .build()
            else -> return false
        }
        return runCatching {
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful || (normalized == "none" && resp.code == 404)
            }
        }.getOrDefault(false)
    }

    fun savePlayhead(episodeUrl: String, positionSeconds: Long, totalSeconds: Long, onComplete: Boolean) {
        playbackSessionManager.noteProgress(positionSeconds, onComplete)
        if (!preferences.getBoolean("cr_pref_sync_history", true)) return
        if (!auth.isUserLoggedIn()) return
        val epData = runCatching {
            json.decodeFromString<MiruEpisodeData>(episodeUrl)
        }.getOrNull() ?: return

        val candidateIds = getCandidateEpisodeIds(epData)
        val epId = resolvePlayheadSyncId(
            epData = epData,
            activeContentId = playbackSessionManager.currentSessionSnapshot()?.contentId,
            candidateIds = candidateIds,
        )
        val now = System.currentTimeMillis()

        if (onComplete) {
            val lastWatchedTime = lastMarkedWatched[epId] ?: 0L
            if (now - lastWatchedTime < 30_000L) {
                return
            }
            lastMarkedWatched[epId] = now
            candidateIds.forEach { lastMarkedWatched[it] = now }
        } else {
            val lastTime = lastPlayheadSyncTime[epId] ?: 0L
            val lastPos = lastPlayheadSyncPos[epId] ?: -1L
            val timeElapsed = now - lastTime
            val posDiff = Math.abs(positionSeconds - lastPos)
            if (timeElapsed < 10_000L && posDiff < 5) {
                return
            }
            lastPlayheadSyncTime[epId] = now
            lastPlayheadSyncPos[epId] = positionSeconds
        }

        scope.launch {
            try {
                if (onComplete) {
                    for (chunk in candidateIds.chunked(50)) {
                        val idsParam = chunk.joinToString(",")
                        Log.d(TAG, "Marking episode candidates $idsParam as watched on Crunchyroll")
                        auth.markAsWatched(idsParam).getOrThrow()
                    }
                } else if (positionSeconds > 0) {
                    Log.d(TAG, "Saving playhead ${positionSeconds}s for episode $epId on Crunchyroll")
                    auth.savePlayhead(epId, positionSeconds).getOrThrow()
                }
            } catch (e: Exception) {
                if (onComplete) {
                    lastMarkedWatched.remove(epId, now)
                    candidateIds.forEach { lastMarkedWatched.remove(it, now) }
                } else {
                    lastPlayheadSyncTime.remove(epId, now)
                    lastPlayheadSyncPos.remove(epId, positionSeconds)
                }
                Log.w(TAG, "Failed to sync playhead for $epId", e)
            }
        }
    }

    fun deletePlayhead(episodeUrl: String) {
        if (!preferences.getBoolean("cr_pref_sync_history", true)) return
        if (!auth.isUserLoggedIn()) return
        val epData = runCatching {
            json.decodeFromString<MiruEpisodeData>(episodeUrl)
        }.getOrNull() ?: return

        val candidateIds = getCandidateEpisodeIds(epData)
        candidateIds.forEach { id ->
            lastMarkedWatched.remove(id)
            lastPlayheadSyncTime.remove(id)
            lastPlayheadSyncPos.remove(id)
        }

        scope.launch {
            try {
                for (chunk in candidateIds.chunked(50)) {
                    val idsParam = chunk.joinToString(",")
                    Log.d(TAG, "Deleting watch history for episodes $idsParam on Crunchyroll")
                    auth.deleteWatchHistory(idsParam).getOrThrow()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete watch history for ${epData.episodeId}", e)
            }
        }
    }

    fun setEpisodesSeen(episodeUrls: List<String>, seen: Boolean) {
        if (!preferences.getBoolean("cr_pref_sync_history", true)) return
        if (!auth.isUserLoggedIn()) return
        val allCandidateIds = episodeUrls.flatMap { url ->
            val epData = runCatching { json.decodeFromString<MiruEpisodeData>(url) }.getOrNull()
            if (epData != null) getCandidateEpisodeIds(epData) else emptyList()
        }.distinct()
        if (allCandidateIds.isEmpty()) return

        allCandidateIds.forEach { id ->
            lastMarkedWatched.remove(id)
            lastPlayheadSyncTime.remove(id)
            lastPlayheadSyncPos.remove(id)
        }

        scope.launch {
            try {
                for (chunk in allCandidateIds.chunked(50)) {
                    val idsParam = chunk.joinToString(",")
                    if (seen) {
                        Log.d(TAG, "Batch marking episodes $idsParam as watched on Crunchyroll")
                        auth.markAsWatched(idsParam).getOrThrow()
                    } else {
                        Log.d(TAG, "Batch deleting watch history for episodes $idsParam on Crunchyroll")
                        auth.deleteWatchHistory(idsParam).getOrThrow()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to batch sync seen status ($seen)", e)
            }
        }
    }

    // ============================== Settings ==============================

    private fun clearPlaybackCaches() {
        playbackSessionManager.onPlaybackStopped()
        playbackCache.clear()
        resolutionCache.clear()
        failedTargets.clear()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context

        fun getAccountSummary(): String {
            return if (auth.isUserLoggedIn()) {
                val activeProfile = auth.getActiveProfileName()
                val webViewRt = auth.getRefreshTokenFromWebView()
                val email = preferences.getString(MiruRollAuth.PREF_EMAIL, null)
                val method = when {
                    !webViewRt.isNullOrBlank() -> "WebView Session"
                    !email.isNullOrBlank() -> email
                    else -> "Refresh Token"
                }
                "Logged in ($method) • Profile: $activeProfile"
            } else {
                "Guest Mode. Tap the 🌐 Globe icon on top right to Log In via WebView!"
            }
        }

        val accountPref = Preference().apply {
            key = "pref_account_status"
            title = "Account Status"
            summary = getAccountSummary()
        }
        screen.addPreference(accountPref)

        SwitchPreferenceCompat(context).apply {
            key = "cr_pref_sync_history"
            title = "Sync Watch History"
            summary = "Synchronize playhead positions and watched episodes with Crunchyroll"
            setDefaultValue(true)
        }.also(screen::addPreference)

        ListPreference(context).apply {
            key = PREF_DEFAULT_QUALITY
            title = "Default Video Quality"
            entries = QUALITY_LABELS
            entryValues = QUALITY_VALUES
            setDefaultValue("auto")
            val currentVal = preferences.getString(PREF_DEFAULT_QUALITY, "auto") ?: "auto"
            value = currentVal
            summary = formatQualityLabel(currentVal)
            setOnPreferenceChangeListener { _, newValue ->
                val selected = (newValue as? String) ?: "auto"
                summary = formatQualityLabel(selected)
                true
            }
        }.also(screen::addPreference)

        if (auth.isUserLoggedIn()) {
            val cachedProfiles = auth.getCachedProfiles()
            val activeId = auth.getActiveProfileId()
            val activeName = auth.getActiveProfileName()

            fun formatProfileLabel(p: CrProfile): String {
                val lock = if (p.isPinProtected) " 🔒" else ""
                val primary = if (p.isPrimary) " (Primary)" else ""
                return "${p.profileName}$primary$lock"
            }

            fun applyProfilesToPreference(profilePref: ListPreference, profiles: List<CrProfile>) {
                profilePref.entries = profiles.map { formatProfileLabel(it) }.toTypedArray()
                profilePref.entryValues = profiles.map { it.profileId }.toTypedArray()
                val active = profiles.find { it.isSelected } ?: profiles.firstOrNull()
                if (active != null) {
                    profilePref.value = active.profileId
                    profilePref.summary = "Current: ${active.profileName}"
                }
                accountPref.summary = getAccountSummary()
            }

            val profilePref = ListPreference(context).apply {
                key = MiruRollAuth.PREF_ACTIVE_PROFILE
                title = "Active Profile"
                summary = "Current: $activeName"

                if (cachedProfiles.isNotEmpty()) {
                    entries = cachedProfiles.map { formatProfileLabel(it) }.toTypedArray()
                    entryValues = cachedProfiles.map { it.profileId }.toTypedArray()
                    value = activeId ?: cachedProfiles.firstOrNull()?.profileId
                } else {
                    entries = arrayOf(activeName)
                    entryValues = arrayOf(activeId ?: "")
                    value = activeId
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val newProfileId = newValue as String
                    val pin = preferences.getString(MiruRollAuth.PREF_PROFILE_PIN, null)?.trim()
                    scope.launch {
                        val result = auth.switchProfile(newProfileId, pin)
                        withContext(Dispatchers.Main) {
                            result.onSuccess { switched ->
                                summary = "Current: ${switched.profileName}"
                                value = switched.profileId
                                accountPref.summary = getAccountSummary()
                                clearPlaybackCaches()
                                Toast.makeText(context, "Switched profile to ${switched.profileName}", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, "Failed to switch profile: ${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    true
                }
            }
            screen.addPreference(profilePref)

            EditTextPreference(context).apply {
                key = MiruRollAuth.PREF_PROFILE_PIN
                title = "Profile PIN (Optional)"
                summary = if (preferences.getString(MiruRollAuth.PREF_PROFILE_PIN, null).isNullOrBlank()) {
                    "Not set (only needed for PIN-protected profiles)"
                } else {
                    "••••"
                }
                dialogTitle = "Enter Profile PIN"
                setOnPreferenceChangeListener { _, newValue ->
                    val newPin = (newValue as? String)?.trim()
                    preferences.edit().putString(MiruRollAuth.PREF_PROFILE_PIN, newPin).apply()
                    summary = if (newPin.isNullOrBlank()) {
                        "Not set (only needed for PIN-protected profiles)"
                    } else {
                        "••••"
                    }
                    true
                }
            }.also(screen::addPreference)

            Preference().apply {
                key = "pref_refresh_profiles"
                title = "Refresh Profiles"
                summary = "Reload profile list from Crunchyroll"
                setOnPreferenceClickListener {
                    summary = "Refreshing profiles..."
                    scope.launch {
                        runCatching {
                            auth.fetchProfiles()
                        }.onSuccess { profiles ->
                            withContext(Dispatchers.Main) {
                                applyProfilesToPreference(profilePref, profiles)
                                summary = "Reload profile list from Crunchyroll"
                                Toast.makeText(context, "Profiles refreshed (${profiles.size} found)", Toast.LENGTH_SHORT).show()
                            }
                        }.onFailure { err ->
                            withContext(Dispatchers.Main) {
                                summary = "Failed to refresh profiles"
                                Toast.makeText(context, "Error: ${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    true
                }
            }.also(screen::addPreference)

            // Auto-refresh profiles in the background when settings screen opens
            scope.launch {
                runCatching { auth.fetchProfiles() }.onSuccess { profiles ->
                    withContext(Dispatchers.Main) {
                        applyProfilesToPreference(profilePref, profiles)
                    }
                }
            }
        }

        EditTextPreference(context).apply {
            key = MiruRollAuth.PREF_EMAIL
            title = "MiruRoll Account Email"
            summary = preferences.getString(MiruRollAuth.PREF_EMAIL, null)?.ifBlank { null }
                ?: "Leave empty for guest access"
            dialogTitle = "Enter MiruRoll Email"
            setOnPreferenceChangeListener { _, _ ->
                auth.clearSession()
                clearPlaybackCaches()
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(context).apply {
            key = MiruRollAuth.PREF_PASSWORD
            title = "MiruRoll Password"
            summary = if (preferences.getString(MiruRollAuth.PREF_PASSWORD, null).isNullOrBlank()) {
                "Password for subscriber access"
            } else {
                "••••••••"
            }
            dialogTitle = "Enter Password"
            setOnPreferenceChangeListener { _, _ ->
                auth.clearSession()
                clearPlaybackCaches()
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(context).apply {
            key = MiruRollAuth.PREF_CUSTOM_REFRESH_TOKEN
            title = "Custom Refresh Token (Optional)"
            summary = "For Google/Apple SSO or 2FA: paste your Crunchyroll refresh_token"
            dialogTitle = "Enter Refresh Token"
            setOnPreferenceChangeListener { _, _ ->
                auth.clearSession()
                clearPlaybackCaches()
                true
            }
        }.also(screen::addPreference)
    }

    internal companion object {
        private const val TAG = "MiruRoll"
        private const val PAGE_SIZE = 24
        private const val PLAYBACK_CACHE_TTL_MS = 5 * 60_000L
        private const val PREF_DEFAULT_QUALITY = "cr_pref_default_quality"
        private val DEFAULT_QUALITIES = listOf(1080, 720, 480, 360, 240)
        private val QUALITY_LABELS = arrayOf("Auto (Adaptive)", "1080p", "720p", "480p", "360p", "240p")
        private val QUALITY_VALUES = arrayOf("auto", "1080", "720", "480", "360", "240")

        private fun formatQualityLabel(value: String): String {
            val idx = QUALITY_VALUES.indexOf(value)
            return if (idx >= 0) QUALITY_LABELS[idx] else "Auto (Adaptive)"
        }

        internal fun resolvePreferredResolution(heights: List<Int>, preferred: String?): Int? {
            val target = preferred?.toIntOrNull() ?: return null
            if (heights.isEmpty()) return null
            return heights.firstOrNull { it == target }
                ?: heights.firstOrNull { it <= target }
                ?: heights.firstOrNull()
        }
        private val MPD_HEIGHT_REGEX = Regex("""\bheight=["'](\d+)["']""")
        private val HLS_RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)

        internal fun parseManifestResolutions(manifest: String): List<Int> {
            val matches = MPD_HEIGHT_REGEX.findAll(manifest).toList().ifEmpty {
                HLS_RESOLUTION_REGEX.findAll(manifest).toList()
            }
            return matches
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .filter { it in 144..4320 }
                .distinct()
                .sortedDescending()
                .toList()
        }

        internal fun parseIsoDateMillis(isoDate: String?): Long {
            val raw = isoDate?.trim()?.ifBlank { null } ?: return 0L
            return runCatching {
                OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            }.getOrElse {
                runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
            }
        }

        internal fun formatEpisodeTitle(episodeNumber: Float, episodeLabel: String, title: String): String {
            val prefix = when {
                episodeNumber > 0f -> {
                    if (episodeNumber % 1f == 0f) "E${episodeNumber.toInt()}" else "E$episodeNumber"
                }
                episodeLabel.isNotBlank() && episodeLabel != "0" -> "E$episodeLabel"
                else -> null
            }
            return when {
                prefix == null -> title
                title.isBlank() -> prefix
                else -> "$prefix - $title"
            }
        }

        internal fun formatGenres(categories: List<String>): String? {
            if (categories.isEmpty()) return null
            return categories.mapNotNull { raw ->
                val clean = raw.trim().lowercase()
                if (clean.isBlank()) {
                    null
                } else if (clean == "sci-fi" || clean == "sci_fi") {
                    "Sci-Fi"
                } else {
                    clean.split('_', '-').filter { it.isNotBlank() }.joinToString(" ") { word ->
                        word.replaceFirstChar { ch -> ch.uppercaseChar() }
                    }
                }
            }.distinct().joinToString(", ").ifBlank { null }
        }

        internal fun formatAudioSummary(versions: List<EpisodeVersion>, fallbackLocale: String): String {
            val distinctLocales = versions.mapNotNull { it.audio_locale.ifBlank { null } }.distinct()
            if (distinctLocales.isEmpty()) return "Audio: $fallbackLocale"
            val primary = versions.firstOrNull { it.original }?.audio_locale?.ifBlank { null } ?: distinctLocales.first()
            val dubCount = (distinctLocales.size - 1).coerceAtLeast(0)
            return if (dubCount > 0) {
                "Audio: $primary (+$dubCount dub${if (dubCount == 1) "" else "s"})"
            } else {
                "Audio: $primary"
            }
        }

        internal fun getCandidateEpisodeIds(epData: MiruEpisodeData): List<String> {
            val candidates = mutableListOf<String>()
            if (epData.episodeId.isNotBlank()) candidates.add(epData.episodeId)
            epData.versionGuid?.let { if (it.isNotBlank()) candidates.add(it) }
            epData.mediaGuid?.removeSuffix("V")?.let { if (it.isNotBlank()) candidates.add(it) }
            epData.availableVersions.forEach { v ->
                if (v.guid.isNotBlank()) candidates.add(v.guid)
                v.mediaGuid.removeSuffix("V").let { if (it.isNotBlank()) candidates.add(it) }
            }
            return candidates.distinct()
        }

        internal fun resolvePlayheadSyncId(
            epData: MiruEpisodeData,
            activeContentId: String? = null,
            candidateIds: List<String> = getCandidateEpisodeIds(epData),
        ): String {
            val active = activeContentId?.takeIf { it.isNotBlank() && it in candidateIds }
            return active
                ?: epData.versionGuid?.takeIf { it.isNotBlank() }
                ?: epData.episodeId
        }
    }
}
