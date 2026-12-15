package eu.kanade.tachiyomi.ui.browse.similar

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.domain.manga.model.toDomainManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager

/**
 * Finds titles that share a genre with what he is reading, using the genre filters the installed
 * sources themselves publish.
 *
 * Nothing here guesses: a source takes part only when one of its own filters carries a genre it was
 * asked for. A source with no genre filter is left out instead of being sent a genre as a search
 * word, which is what returns unrelated titles.
 */
@Inject
@SingleIn(AppScope::class)
class SimilarTitles(
    private val sourceManager: SourceManager,
    private val mangaRepository: MangaRepository,
    private val networkToLocalManga: NetworkToLocalManga,
    private val sourcePreferences: SourcePreferences,
) {

    /**
     * What a search found and how it went. [sourcesWithGenres] is the honest measure of whether the
     * feature can work at all on his install: zero means no installed source publishes genres.
     */
    data class Outcome(
        val items: List<Manga> = emptyList(),
        val sourcesWithGenres: Int = 0,
        val sourcesAnswered: Int = 0,
        val sourcesFailed: Int = 0,
    )

    private class Cached(val at: Long, val raw: List<Manga>, val withGenres: Int, val answered: Int, val failed: Int)

    private val cache = HashMap<String, Cached>()
    private val cacheLock = Mutex()

    /**
     * Titles carrying any of [genres], from the installed sources that publish those genres, with
     * anything already in his library or named in [exclude] left out.
     */
    suspend fun byGenres(
        genres: List<String>,
        exclude: Set<String> = emptySet(),
        maxSources: Int = 6,
        perSource: Int = 8,
    ): Outcome {
        val wanted = genres.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (wanted.isEmpty()) return Outcome()

        val key = wanted.sorted().joinToString("|")
        val cached = cacheLock.withLock {
            cache[key]?.takeIf { System.currentTimeMillis() - it.at < CACHE_MS }
        }
        val found = cached ?: search(wanted, maxSources, perSource).also { result ->
            cacheLock.withLock { cache[key] = result }
        }

        val owned = ownedKeys()
        val items = found.raw
            .filter { "${it.source}|${it.url}" !in owned }
            .filter { "${it.source}|${it.url}" !in exclude }
            .distinctBy { it.title.trim().lowercase() }
        return Outcome(items, found.withGenres, found.answered, found.failed)
    }

    /** The genres a whole library is made of, most used first, so a section can be built from them. */
    suspend fun libraryGenres(limit: Int = 4): List<String> {
        val counts = HashMap<String, Int>()
        val display = HashMap<String, String>()
        mangaRepository.getLibraryManga().forEach { entry ->
            entry.manga.genre.orEmpty().forEach { genre ->
                val name = genre.trim()
                if (name.isEmpty()) return@forEach
                val key = name.lowercase()
                counts[key] = (counts[key] ?: 0) + 1
                display.putIfAbsent(key, name)
            }
        }
        return counts.entries
            .sortedByDescending { it.value }
            .take(limit)
            .mapNotNull { display[it.key] }
    }

    private suspend fun search(genres: List<String>, maxSources: Int, perSource: Int): Cached {
        val enabledLanguages = sourcePreferences.enabledLanguages.get()
        val disabled = sourcePreferences.disabledSources.get()
        val sources = sourceManager.getAll()
            .filterIsInstance<CatalogueSource>()
            .filter { (it.lang in enabledLanguages || it.lang == "all") && "${it.id}" !in disabled }
            .sortedBy { it.name.lowercase() }

        // Which sources can answer a genre question is decided locally, before anything is fetched.
        val planned = sources.mapNotNull { source ->
            val filters = applyGenres(source, genres)
            if (filters == null) null else source to filters
        }.take(maxSources)

        if (planned.isEmpty()) {
            return Cached(System.currentTimeMillis(), emptyList(), 0, 0, 0)
        }

        var failed = 0
        var answered = 0
        val perSourceResults = withContext(Dispatchers.IO.limitedParallelism(4)) {
            planned.map { (source, filters) ->
                async {
                    try {
                        val page = withTimeout(PER_SOURCE_TIMEOUT_MS) { source.getSearchManga(1, "", filters) }
                        answered++
                        page.mangas.take(perSource).map { it.toDomainManga(source.id) }
                    } catch (e: Exception) {
                        failed++
                        emptyList()
                    }
                }
            }.awaitAll()
        }

        val flat = perSourceResults.flatten()
        val inserted = if (flat.isEmpty()) emptyList() else networkToLocalManga(flat)
        return Cached(System.currentTimeMillis(), inserted, planned.size, answered, failed)
    }

    /** The library's own entries, so a suggestion is never something he already has. */
    private suspend fun ownedKeys(): Set<String> = mangaRepository.getLibraryManga()
        .map { "${it.manga.source}|${it.manga.url}" }
        .toSet()

    /**
     * The source's own filter list with the genres switched on, or null when none of its filters
     * carries any of them.
     */
    private fun applyGenres(source: CatalogueSource, genres: List<String>): FilterList? {
        val filters = runCatching { source.getFilterList() }.getOrNull() ?: return null
        val wanted = genres.map { it.lowercase() }
        var hits = 0

        fun matches(text: String?): Boolean {
            val value = text?.trim()?.lowercase() ?: return false
            if (value.isEmpty()) return false
            return wanted.any { genre -> value == genre || (genre.length >= 3 && value.contains(genre)) }
        }

        fun walk(list: List<Filter<*>>) {
            for (filter in list) {
                when (filter) {
                    is Filter.Select<*> -> {
                        // Zero is the source's own "everything" entry on every source that has one.
                        val index = filter.values.indexOfFirst { matches(it?.toString()) }
                        if (index > 0) {
                            filter.state = index
                            hits++
                        }
                    }
                    is Filter.CheckBox -> if (matches(filter.name)) {
                        filter.state = true
                        hits++
                    }
                    is Filter.TriState -> if (matches(filter.name)) {
                        filter.state = Filter.TriState.STATE_INCLUDE
                        hits++
                    }
                    is Filter.Group<*> -> walk(filter.state.filterIsInstance<Filter<*>>())
                    else -> Unit
                }
            }
        }

        walk(filters)
        return if (hits == 0) null else filters
    }

    private companion object {
        const val CACHE_MS = 10 * 60 * 1000L
        const val PER_SOURCE_TIMEOUT_MS = 20_000L
    }
}
