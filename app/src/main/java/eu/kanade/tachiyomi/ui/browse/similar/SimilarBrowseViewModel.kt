package eu.kanade.tachiyomi.ui.browse.similar

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import tachiyomi.domain.manga.model.Manga

/**
 * The Browse section built from what he actually reads: the genres his library is made of, and the
 * titles the installed sources return for them.
 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class SimilarBrowseViewModel(
    private val similarTitles: SimilarTitles,
) : ViewModel() {

    @Immutable
    data class State(
        val genres: List<String> = emptyList(),
        val items: List<Manga> = emptyList(),
        val loading: Boolean = false,
        val note: String? = null,
        val started: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    /** Reads the library's genres once and asks the sources for titles that carry them. */
    fun load(force: Boolean = false) {
        if (_state.value.started && !force) return
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, started = true, note = null)
            val genres = try {
                similarTitles.libraryGenres()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            if (genres.isEmpty()) {
                _state.value = State(
                    started = true,
                    note = "مكتبتك لسه مفيهاش تصنيفات، ضيف مانجا للمكتبة الأول",
                )
                return@launch
            }
            val outcome = try {
                similarTitles.byGenres(genres)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            _state.value = when {
                outcome == null -> State(genres, loading = false, started = true, note = "مش قادر أدوّر دلوقتي")
                outcome.sourcesWithGenres == 0 -> State(
                    genres,
                    started = true,
                    note = "مفيش مصدر عندك بيعلن تصنيفات، فمفيش حاجة أدوّر بيها",
                )
                outcome.items.isEmpty() -> State(genres, started = true, note = "ملقيتش حاجة جديدة دلوقتي")
                else -> State(genres, items = outcome.items, started = true)
            }
        }
    }
}
