package eu.kanade.tachiyomi.ui.reader

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.presentation.reader.translation.ChapterPassState
import eu.kanade.presentation.reader.translation.NameTransliteration
import eu.kanade.presentation.reader.translation.PageTranslator
import eu.kanade.presentation.reader.translation.TranslatedBlock
import eu.kanade.presentation.reader.translation.TranslationEngine
import eu.kanade.presentation.reader.translation.TranslationLook
import eu.kanade.presentation.reader.translation.TranslationSettings
import eu.kanade.presentation.reader.translation.TranslationStore
import eu.kanade.presentation.reader.translation.TranslationTextStore
import eu.kanade.presentation.reader.translation.TranslationTrace
import eu.kanade.presentation.reader.translation.WordCorrections
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.util.chapter.filterDownloaded
import eu.kanade.tachiyomi.util.chapter.removeDuplicates
import eu.kanade.tachiyomi.util.editCover
import eu.kanade.tachiyomi.util.lang.byteSize
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.system.activeNetworkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.data.cache.ChapterCache
import tachiyomi.core.common.preference.toggle
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.isLocal
import java.io.ByteArrayInputStream
import java.util.LinkedHashMap
import kotlin.math.max
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Presenter used by the activity to perform background operations.
 */
@AssistedInject
class ReaderViewModel(
    @Assisted private val savedState: SavedStateHandle,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val context: Context,
    private val sourceManager: SourceManager,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val imageSaver: ImageSaver,
    val readerPreferences: ReaderPreferences,
    private val basePreferences: BasePreferences,
    private val downloadPreferences: DownloadPreferences,
    private val trackPreferences: TrackPreferences,
    private val trackChapter: TrackChapter,
    private val getManga: GetManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getNextChapters: GetNextChapters,
    private val upsertHistory: UpsertHistory,
    private val updateChapter: UpdateChapter,
    private val setMangaViewerFlags: SetMangaViewerFlags,
    private val getIncognitoState: GetIncognitoState,
    private val libraryPreferences: LibraryPreferences,
    private val coverManager: LocalCoverManager,
    private val updateManga: UpdateManga,
    private val coverCache: CoverCache,
    private val chapterCache: ChapterCache,
    private val downloadCache: DownloadCache,
) : ViewModel() {

    @AssistedFactory
    @ViewModelAssistedFactoryKey(ReaderViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): ReaderViewModel {
            return create(extras.createSavedStateHandle())
        }

        fun create(@Assisted savedState: SavedStateHandle): ReaderViewModel
    }

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    /**
     * Ids of the manga and chapter the reader was launched with, taken from the activity intent.
     */
    val mangaId = savedState.get<Long>("manga") ?: -1L
    private val initialChapterId = savedState.get<Long>("chapter") ?: -1L

    val hasValidArgs = mangaId != -1L && initialChapterId != -1L

    private val eventChannel = Channel<Event>()
    val eventFlow = eventChannel.receiveAsFlow()

    /**
     * The manga loaded in the reader. It can be null when instantiated for a short time.
     */
    val manga: Manga?
        get() = state.value.manga

    /**
     * The source of the manga loaded in the reader. Null until it has been resolved.
     */
    val source: Source?
        get() = state.value.source

    /**
     * The chapter id of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterId = savedState.get<Long>("chapter_id") ?: -1L
        set(value) {
            savedState["chapter_id"] = value
            field = value
        }

    /**
     * The visible page index of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterPageIndex = savedState.get<Int>("page_index") ?: -1
        set(value) {
            savedState["page_index"] = value
            field = value
        }

    /**
     * The chapter loader for the loaded manga. It'll be null until [manga] is set.
     */
    private var loader: ChapterLoader? = null

    /** The chapter of the page last selected, the only one that loads ahead. */
    @Volatile
    private var activeChapter: ReaderChapter? = null

    /**
     * The time the chapter was started reading
     */
    private var chapterReadStartTime: Instant? = null

    // Serializes the progress writes, which outlive the reader, so they are applied in order
    private val progressWrites = Mutex()

    // Set on Main, flushed from the chapter load too
    @Volatile
    private var pendingProgressChapter: ReaderChapter? = null
    private var pendingProgressSave: Job? = null

    private var chapterToDownload: Download? = null

    private var unfilteredChapterList: List<Chapter>? = null

    private suspend fun getUnfilteredChapterList(): List<Chapter> {
        return unfilteredChapterList
            ?: getChaptersByMangaId.await(manga!!.id, applyScanlatorFilter = false)
                .also { unfilteredChapterList = it }
    }

    /**
     * Chapter list for the active manga. Loaded by [init].
     */
    private lateinit var chapterList: List<ReaderChapter>

    private suspend fun loadChapterList(): List<ReaderChapter> {
        val manga = manga!!
        val chapters = getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true)
            .let { filtered ->
                if (filtered.any { it.id == chapterId }) {
                    filtered
                } else {
                    filtered + getUnfilteredChapterList().filter { it.id == chapterId }
                }
            }

        val selectedChapter = chapters.find { it.id == chapterId }
            ?: error("Requested chapter of id $chapterId not found in chapter list")

        val chaptersForReader = when {
            (readerPreferences.skipRead.get() || readerPreferences.skipFiltered.get()) -> {
                val filteredChapters = chapters.filterNot {
                    when {
                        readerPreferences.skipRead.get() && it.read -> true
                        readerPreferences.skipFiltered.get() -> {
                            (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_READ && !it.read) ||
                                (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_UNREAD && it.read) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_DOWNLOADED &&
                                        !downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_NOT_DOWNLOADED &&
                                        downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_BOOKMARKED && !it.bookmark) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_NOT_BOOKMARKED && it.bookmark)
                        }
                        else -> false
                    }
                }

                if (filteredChapters.any { it.id == chapterId }) {
                    filteredChapters
                } else {
                    filteredChapters + listOf(selectedChapter)
                }
            }
            else -> chapters
        }

        return chaptersForReader
            .sortedWith(getChapterSort(manga, sortDescending = false))
            .run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(selectedChapter)
                } else {
                    this
                }
            }
            .run {
                if (basePreferences.downloadedOnly.get()) {
                    filterDownloaded(manga, downloadCache)
                } else {
                    this
                }
            }
            .map(::ReaderChapter)
    }

    private var incognitoMode: Boolean = false
    private val downloadAheadAmount = downloadPreferences.autoDownloadWhileReading.get()

    // Declared before init on purpose: a collector started in init runs synchronously on
    // Dispatchers.Main.immediate while the ViewModel is still being constructed, so every field it
    // touches has to be initialised above it. Declared below init, this was null and opening a
    // chapter crashed.

    /** Follows the page he moves to: translate that page too, while translation is on. */
    var autoTranslate: Boolean = true

    /** The translate sheet: lettering, the reading dial and the page-turn toggle. */
    var look: TranslationLook = TranslationLook()

    private var autoTranslationKey: String? = null
    private var autoTranslationEngine: TranslationEngine = TranslationEngine.ONLINE

    /**
     * Whether he has picked an engine in the sheet. The chapter pass spends his quota, so it never
     * runs on the online engine until he has chosen one there.
     */
    var translationEngineChosen: Boolean = false

    /** The one-time hint that no engine has been picked yet, so it is not repeated every chapter. */
    private var chapterPassHintShown = false

    /** Bumped by every pass, so a cancelled pass cannot write over the one that replaced it. */
    private var chapterPassId = 0

    /** The redraw after a change of lettering, replaced on every change while a slider moves. */
    private var restyleJob: Job? = null
    private var autoTranslationJob: Job? = null
    private var autoTranslationPage: ReaderPage? = null

    /** Automatic attempts per page: a page that fails is tried once more, never in a loop. */
    private val autoAttempts = HashMap<ReaderPage, Int>()

    private val _gateHeld = MutableStateFlow<ReaderPage?>(null)

    /**
     * The page a translation pass is running for. The page holder holds only that page back, and
     * lets go the moment the pass ends, so a page with nothing to translate is never left blurred.
     */
    val gateHeld = _gateHeld.asStateFlow()

    // Whether he has translation switched on for this reading session. The page-change collector
    // below clears the button label on every page, which must not switch translation off: that is
    // exactly why the following pages never translated by themselves.

    /** Whether translation is on for this reading session; the page gate reads it. */
    var translationOn = false

    private val _translationShown = MutableStateFlow(false)

    /** Whether the page on screen is showing the translated image rather than the original. */
    val translationShown = _translationShown.asStateFlow()

    private val _chapterPass = MutableStateFlow<ChapterPassState?>(null)

    /** The background pass over the open chapter: pages done out of total, or null when idle. */
    val chapterPass = _chapterPass.asStateFlow()

    private var chapterPassJob: Job? = null
    private var pageTranslationJob: Job? = null

    init {
        // To save state
        state.map { it.viewerChapters?.currChapter }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach { currentChapter ->
                if (chapterPageIndex >= 0) {
                    // Restore from SavedState
                    currentChapter.requestedPage = chapterPageIndex
                } else if (!currentChapter.chapter.read) {
                    currentChapter.requestedPage = currentChapter.chapter.lastPageRead
                }
                chapterId = currentChapter.chapter.id
                maybeStartChapterPass(currentChapter)
            }
            .launchIn(viewModelScope)

        // The button says what the next tap does, so it follows the page that is on screen.
        state.map { it.currentPage }
            .distinctUntilChanged()
            .onEach { _translationShown.value = false }
            .launchIn(viewModelScope)

        if (hasValidArgs) {
            viewModelScope.launch { init() }
        }
    }

    override fun onCleared() {
        val currentChapters = state.value.viewerChapters
        if (currentChapters != null) {
            currentChapters.unref()
            chapterToDownload?.let {
                // viewModelScope is already cancelled here
                appScope.launch { downloadManager.addDownloadsToStartOfQueue(listOf(it)) }
            }
        }
    }

    /**
     * Called when the user pressed the back button and is going to leave the reader. Used to
     * trigger deletion of the downloaded chapters.
     */
    fun onActivityFinish() {
        deletePendingChapters()
    }

    /**
     * Initializes this presenter with the [mangaId] and [initialChapterId] the reader was launched
     * with. This method will fetch the manga from the database and initialize the initial chapter.
     * Failures are reported through [State.initError].
     */
    private suspend fun init() {
        withContext(Dispatchers.IO) {
            try {
                val manga = getManga.await(mangaId) ?: error("Requested manga of id $mangaId not found")
                val source = sourceManager.getOrStub(manga.source)
                incognitoMode = getIncognitoState.await(manga.source)
                mutableState.update { it.copy(manga = manga, source = source) }
                if (chapterId == -1L) chapterId = initialChapterId

                loader = ChapterLoader(
                    context,
                    downloadManager,
                    downloadProvider,
                    chapterCache,
                    appScope,
                    ::canLoadAhead,
                    { it === activeChapter },
                    manga,
                    source,
                )

                chapterList = loadChapterList()
                loadChapter(loader!!, chapterList.first { chapterId == it.chapter.id })
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                mutableState.update { it.copy(initError = e) }
            }
        }
    }

    /**
     * Loads the given [chapter] with this [loader] and updates the currently active chapters.
     * Callers must handle errors.
     */
    @IgnorableReturnValue
    private suspend fun loadChapter(
        loader: ChapterLoader,
        chapter: ReaderChapter,
    ): ViewerChapters {
        loader.loadChapter(chapter)

        val chapterPos = chapterList.indexOf(chapter)
        val newChapters = ViewerChapters(
            chapter,
            chapterList.getOrNull(chapterPos - 1),
            chapterList.getOrNull(chapterPos + 1),
        )
        preloadNextChapterAfter(newChapters)

        withContext(Dispatchers.Main) {
            val toDownload = cancelQueuedDownloads(newChapters.currChapter)
            mutableState.update {
                // Add new references first to avoid unnecessary recycling
                newChapters.ref()
                it.viewerChapters?.unref()

                chapterToDownload = toDownload
                it.copy(
                    viewerChapters = newChapters,
                    bookmarked = newChapters.currChapter.chapter.bookmark,
                )
            }
        }
        return newChapters
    }

    /**
     * Called when the user changed to the given [chapter] when changing pages from the viewer.
     * It's used only to set this chapter as active.
     */
    private fun loadNewChapter(chapter: ReaderChapter) {
        val loader = loader ?: return

        viewModelScope.launch(Dispatchers.IO) {
            logcat { "Loading ${chapter.chapter.url}" }

            updateHistory()
            restartReadTimer()

            try {
                loadChapter(loader, chapter)
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /**
     * Called when the user is going to load the prev/next chapter through the toolbar buttons.
     */
    private suspend fun loadAdjacent(chapter: ReaderChapter) {
        val loader = loader ?: return

        logcat { "Loading adjacent ${chapter.chapter.url}" }

        mutableState.update { it.copy(isLoadingAdjacentChapter = true) }
        try {
            withContext(Dispatchers.IO) {
                loadChapter(loader, chapter)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            logcat(LogPriority.ERROR, e)
        } finally {
            mutableState.update { it.copy(isLoadingAdjacentChapter = false) }
        }
    }

    private var nextChapterPreloadJob: Job? = null

    /**
     * Preloads the next chapter of [chapters] once the current one has loaded, so it doesn't take bandwidth from the
     * pages being read. Skipped when loading ahead isn't allowed on this network.
     */
    private fun preloadNextChapterAfter(chapters: ViewerChapters) {
        val nextChapter = chapters.nextChapter ?: return
        nextChapterPreloadJob?.cancel()
        nextChapterPreloadJob = viewModelScope.launch(Dispatchers.IO) {
            if (!canLoadAhead()) return@launch
            val current = chapters.currChapter
            // Only online pages load in the background; other loaders load a page once it's shown
            if (current.pageLoader is HttpPageLoader) {
                current.pages.orEmpty().forEach { page ->
                    page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                }
            }
            preload(nextChapter)
        }
    }

    /**
     * Whether online chapters may load past the pages near the one being read.
     */
    private fun canLoadAhead(): Boolean =
        !readerPreferences.loadAheadOnlyOverWifi.get() || context.activeNetworkState().isWifi

    /**
     * Called when the viewers decide it's a good time to preload a [chapter] and improve the UX so
     * that the user doesn't have to wait too long to continue reading.
     */
    suspend fun preload(chapter: ReaderChapter) {
        if (chapter.state is ReaderChapter.State.Loaded || chapter.state == ReaderChapter.State.Loading) {
            return
        }

        if (chapter.pageLoader?.isLocal == false) {
            val manga = manga ?: return
            val dbChapter = chapter.chapter
            val source = state.value.source ?: return
            val isDownloaded = downloadManager.isChapterDownloadedOnDisk(
                dbChapter.name,
                dbChapter.scanlator,
                dbChapter.url,
                manga.title,
                source,
            )
            if (isDownloaded) {
                chapter.state = ReaderChapter.State.Wait
            }
        }

        if (chapter.state != ReaderChapter.State.Wait && chapter.state !is ReaderChapter.State.Error) {
            return
        }

        val loader = loader ?: return
        try {
            logcat { "Preloading ${chapter.chapter.url}" }
            loader.loadChapter(chapter)
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            return
        }
        eventChannel.trySend(Event.ReloadViewerChapters)
    }

    /**
     * Called every time a page changes on the reader. Used to mark the flag of chapters being
     * read, update tracking services, enqueue downloaded chapter deletion, and updating the active chapter if this
     * [page]'s chapter is different from the currently active.
     */
    fun onPageSelected(page: ReaderPage) {
        // InsertPage doesn't change page progress
        if (page is InsertPage) {
            return
        }

        val selectedChapter = page.chapter
        val pages = selectedChapter.pages ?: return
        activeChapter = selectedChapter
        selectedChapter.pageLoader?.onPageSelected(page)

        // Save last page read and mark as read if needed
        updateChapterProgress(selectedChapter, page)

        // Translation follows him page by page until he turns it off.
        TranslationTrace.pageChange()
        TranslationTrace.add(
            "صفحة ${page.index + 1} · ${page.status} · تلقائي=$autoTranslate · شغالة=$translationOn",
        )
        translatePageOnChange()

        if (selectedChapter != getCurrentChapter()) {
            logcat { "Setting ${selectedChapter.chapter.url} as active" }
            loadNewChapter(selectedChapter)
        }

        val inDownloadRange = page.number.toDouble() / pages.size > 0.25
        if (inDownloadRange) {
            downloadNextChapters()
        }

        eventChannel.trySend(Event.PageChanged)
    }

    private fun downloadNextChapters() {
        if (downloadAheadAmount == 0) return
        val manga = manga ?: return

        // Only download ahead if current + next chapter is already downloaded too to avoid jank
        if (getCurrentChapter()?.pageLoader !is DownloadPageLoader) return
        val nextChapter = state.value.viewerChapters?.nextChapter?.chapter ?: return

        viewModelScope.launch(Dispatchers.IO) {
            val isNextChapterDownloaded = downloadManager.isChapterDownloaded(
                nextChapter.name,
                nextChapter.scanlator,
                nextChapter.url,
                manga.title,
                manga.source,
            )
            if (!isNextChapterDownloaded) return@launch

            val chaptersToDownload = getNextChapters.await(manga.id, nextChapter.id).run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(nextChapter)
                } else {
                    this
                }
            }.take(downloadAheadAmount)

            downloadManager.downloadChapters(
                manga,
                chaptersToDownload,
            )
        }
    }

    /**
     * Removes [currentChapter] from download queue
     * if setting is enabled and [currentChapter] is queued for download
     */
    private suspend fun cancelQueuedDownloads(currentChapter: ReaderChapter): Download? {
        return downloadManager.getQueuedDownloadOrNull(currentChapter.chapter.id)?.also {
            downloadManager.cancelQueuedDownloads(listOf(it))
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last chapter actually exists.
     * If both conditions are satisfied enqueues chapter for delete
     * @param currentChapter current chapter, which is going to be marked as read.
     */
    private suspend fun deleteChapterIfNeeded(currentChapter: ReaderChapter) {
        val removeAfterReadSlots = downloadPreferences.removeAfterReadSlots.get()
        if (removeAfterReadSlots == -1) return

        // Determine which chapter should be deleted and enqueue
        val currentChapterPosition = chapterList.indexOf(currentChapter)
        val chapterToDelete = chapterList.getOrNull(currentChapterPosition - removeAfterReadSlots)

        // If chapter is completely read, no need to download it
        chapterToDownload = null

        if (chapterToDelete == null || !chapterToDelete.chapter.read) return

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        val duplicateChapters = if (markDuplicateAsRead) {
            getUnfilteredChapterList()
                .filter {
                    it.id != chapterToDelete.chapter.id &&
                        it.isRecognizedNumber &&
                        it.chapterNumber == chapterToDelete.chapter.chapterNumber
                }
                // The list is loaded once, before these were marked read along with chapterToDelete
                .map { it.copy(read = true) }
        } else {
            emptyList()
        }
        enqueueDeleteChapters(listOf(chapterToDelete.chapter) + duplicateChapters)
    }

    /**
     * Saves the chapter progress (last read page and whether it's read)
     * if incognito mode isn't on.
     *
     * Completing a chapter is saved right away. Other page changes are saved once the reader settles on a page, or
     * when [saveChapterProgress] is called, so flipping through pages doesn't write to the database on every page.
     */
    private fun updateChapterProgress(readerChapter: ReaderChapter, page: Page) {
        val pageIndex = page.index

        mutableState.update {
            it.copy(currentPage = pageIndex + 1)
        }
        readerChapter.requestedPage = pageIndex
        chapterPageIndex = pageIndex

        if (incognitoMode || page.status is Page.State.Error) return

        val read = readerChapter.chapter.read || readerChapter.pages?.lastIndex == pageIndex
        // A page change in another chapter would replace that chapter's pending save
        if (pendingProgressChapter != readerChapter) saveChapterProgress()
        readerChapter.update { it.copy(lastPageRead = pageIndex, read = read) }
        pendingProgressSave?.cancel()

        if (readerChapter.pages?.lastIndex == pageIndex) {
            pendingProgressChapter = null
            writeChapterProgress(readerChapter, onComplete = true)
        } else {
            pendingProgressChapter = readerChapter
            pendingProgressSave = viewModelScope.launch {
                delay(PROGRESS_SAVE_DELAY)
                saveChapterProgress()
            }
        }
    }

    /**
     * Writes the progress of the chapter whose page change hasn't been saved yet.
     */
    private fun saveChapterProgress() {
        val readerChapter = pendingProgressChapter ?: return
        pendingProgressChapter = null
        writeChapterProgress(readerChapter, onComplete = false)
    }

    /**
     * Writes the progress of [readerChapter] on the app scope, so it's saved even when the reader is closing.
     */
    private fun writeChapterProgress(readerChapter: ReaderChapter, onComplete: Boolean) {
        // Immediate and through the mutex, which is fair, so the writes land in the order they were made
        appScope.launch(Dispatchers.Main.immediate) {
            progressWrites.withLock {
                if (onComplete) updateChapterProgressOnComplete(readerChapter)

                val chapter = readerChapter.chapter
                updateChapter.await(
                    ChapterUpdate(chapter.id) {
                        read = chapter.read
                        lastPageRead = chapter.lastPageRead
                    },
                )
            }
        }
    }

    private suspend fun updateChapterProgressOnComplete(readerChapter: ReaderChapter) {
        updateTrackChapterRead(readerChapter)
        deleteChapterIfNeeded(readerChapter)

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        if (!markDuplicateAsRead) return

        val duplicateUnreadChapters = getUnfilteredChapterList()
            .mapNotNull { chapter ->
                if (
                    !chapter.read &&
                    chapter.isRecognizedNumber &&
                    chapter.chapterNumber == readerChapter.chapter.chapterNumber
                ) {
                    ChapterUpdate(chapter.id) { read = true }
                } else {
                    null
                }
            }
        updateChapter.awaitAll(duplicateUnreadChapters)
    }

    fun restartReadTimer() {
        chapterReadStartTime = Clock.System.now()
    }

    /**
     * Saves the chapter last read history on the app scope, so it's written even when the reader is closing.
     */
    fun saveHistory() {
        // Immediate so the read time is taken when the reader pauses
        appScope.launch(Dispatchers.Main.immediate) { updateHistory() }
    }

    /**
     * Saves the chapter last read history if incognito mode isn't on.
     */
    private suspend fun updateHistory() {
        saveChapterProgress()
        getCurrentChapter()?.let { readerChapter ->
            if (incognitoMode) return@let

            val chapterId = readerChapter.chapter.id
            val endTime = Clock.System.now()
            val sessionReadDuration = chapterReadStartTime?.let { (endTime - it).inWholeMilliseconds } ?: 0
            chapterReadStartTime = null

            upsertHistory.await(HistoryUpdate(chapterId, endTime, sessionReadDuration))
        }
    }

    /**
     * Called from the activity to load and set the next chapter as active.
     */
    suspend fun loadNextChapter() {
        val nextChapter = state.value.viewerChapters?.nextChapter ?: return
        loadAdjacent(nextChapter)
    }

    /**
     * Called from the activity to load and set the previous chapter as active.
     */
    suspend fun loadPreviousChapter() {
        val prevChapter = state.value.viewerChapters?.prevChapter ?: return
        loadAdjacent(prevChapter)
    }

    /**
     * Returns the currently active chapter.
     */
    private fun getCurrentChapter(): ReaderChapter? {
        return state.value.currentChapter
    }

    fun getSource() = state.value.source as? HttpSource

    fun getChapterUrl(): String? {
        val sChapter = getCurrentChapter()?.chapter?.toSChapter() ?: return null
        val source = getSource() ?: return null

        return try {
            source.getChapterUrl(sChapter)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    /**
     * Bookmarks the currently active chapter.
     */
    fun toggleChapterBookmark() {
        val readerChapter = getCurrentChapter() ?: return
        val bookmarked = !readerChapter.chapter.bookmark
        readerChapter.update { it.copy(bookmark = bookmarked) }

        // On Main so quick toggles are saved in order
        viewModelScope.launch {
            updateChapter.await(
                ChapterUpdate(readerChapter.chapter.id) {
                    bookmark = bookmarked
                },
            )
        }

        mutableState.update {
            it.copy(
                bookmarked = bookmarked,
            )
        }
    }

    /**
     * Returns the viewer position used by this manga or the default one.
     */
    fun getMangaReadingMode(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultReadingMode.get()
        val readingMode = ReadingMode.fromPreference(manga?.readingMode?.toInt())
        return when {
            resolveDefault && readingMode == ReadingMode.DEFAULT -> default
            else -> manga?.readingMode?.toInt() ?: default
        }
    }

    private var readingModeJob: Job? = null

    /**
     * Updates the viewer position for the open manga.
     */
    fun setMangaReadingMode(readingMode: ReadingMode) {
        val manga = manga ?: return
        // Only the latest pick matters, and letting an older one finish last would restore its choice
        readingModeJob?.cancel()
        readingModeJob = viewModelScope.launch(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetReadingMode(manga.id, readingMode.flagValue.toLong())
            val updatedManga = getManga.await(manga.id)
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.lastPageRead

                mutableState.update { it.copy(manga = updatedManga) }
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    /**
     * Returns the orientation type used by this manga or the default one.
     */
    fun getMangaOrientation(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultOrientationType.get()
        val orientation = ReaderOrientation.fromPreference(manga?.readerOrientation?.toInt())
        return when {
            resolveDefault && orientation == ReaderOrientation.DEFAULT -> default
            else -> manga?.readerOrientation?.toInt() ?: default
        }
    }

    private var orientationJob: Job? = null

    /**
     * Updates the orientation type for the open manga.
     */
    fun setMangaOrientationType(orientation: ReaderOrientation) {
        val manga = manga ?: return
        // Only the latest pick matters, and letting an older one finish last would restore its choice
        orientationJob?.cancel()
        orientationJob = viewModelScope.launch(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetOrientation(manga.id, orientation.flagValue.toLong())
            val updatedManga = getManga.await(manga.id)
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = currChapter.chapter.lastPageRead

                mutableState.update { it.copy(manga = updatedManga) }
                eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    fun toggleCropBorders(): Boolean {
        val isPagerType = ReadingMode.isPagerType(getMangaReadingMode())
        return if (isPagerType) {
            readerPreferences.cropBorders.toggle()
        } else {
            readerPreferences.cropBordersWebtoon.toggle()
        }
    }

    /**
     * Generate a filename for the given [manga] and [page]
     */
    private fun generateFilename(
        manga: Manga,
        page: ReaderPage,
    ): String {
        val chapter = page.chapter.chapter
        val filenameSuffix = " - ${page.number}"
        return DiskUtil.buildValidFilename(
            "${manga.title} - ${chapter.name}",
            DiskUtil.MAX_FILE_NAME_BYTES - filenameSuffix.byteSize(),
        ) + filenameSuffix
    }

    fun showMenus(visible: Boolean) {
        mutableState.update { it.copy(menuVisible = visible) }
    }

    fun openReadingModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.ReadingModeSelect) }
    }

    fun openOrientationModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.OrientationModeSelect) }
    }

    fun openPageDialog(page: ReaderPage) {
        mutableState.update { it.copy(dialog = Dialog.PageActions(page)) }
    }

    fun openSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.Settings) }
    }

    fun closeDialog() {
        mutableState.update { it.copy(dialog = null) }
    }

    /**
     * Saves the image of the selected page on the pictures directory and notifies the UI of the result.
     * There's also a notification to allow sharing the image somewhere else or deleting it.
     */
    fun saveImage() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return

        val notifier = SaveImageNotifier(context)
        notifier.onClear()

        val filename = generateFilename(manga, page)

        // Pictures directory.
        val relativePath = if (readerPreferences.folderPerManga.get()) {
            DiskUtil.buildValidFilename(
                manga.title,
            )
        } else {
            ""
        }

        // The save and its notification outlive the reader, the result event doesn't
        viewModelScope.launch {
            val result = appScope.async {
                try {
                    val uri = imageSaver.save(
                        image = Image.Page(
                            inputStream = page.stream!!,
                            name = filename,
                            location = Location.Pictures.create(relativePath),
                        ),
                    )
                    withContext(Dispatchers.Main) { notifier.onComplete(uri) }
                    SaveImageResult.Success(uri)
                } catch (e: Throwable) {
                    notifier.onError(e.message)
                    SaveImageResult.Error(e)
                }
            }.await()
            eventChannel.send(Event.SavedImage(result))
        }
    }

    /**
     * Shares the image of the selected page and notifies the UI with the path of the file to share.
     * The image must be first copied to the internal partition because there are many possible
     * formats it can come from, like a zipped chapter, in which case it's not possible to directly
     * get a path to the file and it has to be decompressed somewhere first. Only the last shared
     * image will be kept so it won't be taking lots of internal disk space.
     */
    fun shareImage(copyToClipboard: Boolean) {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return

        val destDir = context.cacheImageDir

        val filename = generateFilename(manga, page)

        viewModelScope.launch(Dispatchers.IO) {
            try {
                destDir.deleteRecursively()
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = page.stream!!,
                        name = filename,
                        location = Location.Cache,
                    ),
                )
                eventChannel.send(if (copyToClipboard) Event.CopyImage(uri) else Event.ShareImage(uri, page))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /** A translated page: the page image with the Arabic drawn on it. */
    private class TranslatedPage(val image: ByteArray)

    private companion object {
        /** A breath between pages of the background pass, so his key is not hammered. */
        const val CHAPTER_PAGE_GAP_MS = 400L

        /** How many long waits one page gets before the sweep at the end of the pass takes it. */
        const val QUOTA_WAITS = 3

        /** The one-line notice that page text goes to Google, once per app run, not per page. */
        @Volatile
        private var onlineNoticeShown = false
    }

    /** Recently translated pages, so showing the translation again needs no second OCR pass. */
    private val translatedPages = object : LinkedHashMap<ReaderPage, TranslatedPage>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ReaderPage, TranslatedPage>?): Boolean {
            return size > 6
        }
    }

    private sealed interface TranslationOutcome {
        class Done(val image: ByteArray, val note: String?) : TranslationOutcome
        class Failed(val error: String, val retryable: Boolean) : TranslationOutcome
    }

    /**
     * Whether the engine he picked sends the page's text off the device. The on-device engine sends
     * nothing, so a background pass has nothing to do on it. The key engine only counts when a key
     * is stored, because without one the page quietly falls through to the online engine.
     */
    private fun sendsTextOffDevice(engine: TranslationEngine, apiKey: String?): Boolean = when (engine) {
        TranslationEngine.ONLINE -> true
        TranslationEngine.AI_KEY -> !apiKey.isNullOrBlank()
        TranslationEngine.DEVICE -> false
    }

    /**
     * The first time a page is sent to Google, say so in one line and say where to change it. Once
     * per app run, never a dialog, and never when he has picked an engine himself.
     */
    private fun warnIfOnline(engine: TranslationEngine, apiKey: String?) {
        if (onlineNoticeShown || translationEngineChosen) return
        val sends = engine == TranslationEngine.ONLINE ||
            (engine == TranslationEngine.AI_KEY && apiKey.isNullOrBlank())
        if (!sends) return
        onlineNoticeShown = true
        eventChannel.trySend(
            Event.PageTranslationNotice("نص الصفحة بيتبعت لجوجل للترجمة · تغيّرها من إعدادات الترجمة"),
        )
    }

    /**
     * How long a pass waits after the provider refuses on quota. A minute, then longer: the free tier
     * refills per minute, so a short retry is just another refusal.
     */
    private fun quotaWaitMs(attempt: Int): Long = when {
        attempt <= 1 -> 60_000L
        attempt == 2 -> 120_000L
        else -> 300_000L
    }

    /** The chapter open right now, so a pass that outlives its chapter can stop instead of guessing. */
    private fun currentChapterUrl(): String? = state.value.viewerChapters?.currChapter?.chapter?.url

    /**
     * Translates every page of the open chapter in the background, one request per page, one page at
     * a time. Pages appear as they land, the reader never waits on it, and a page whose text is
     * already on disk is redrawn instead of being paid for again.
     *
     * This spends his quota, so it runs only on an engine that sends text off the device, and only
     * after he has picked that engine in the sheet. Leaving the chapter, or the cross on the chip,
     * cancels the coroutine and nothing further is issued.
     */
    fun maybeStartChapterPass(chapter: ReaderChapter) {
        if (!autoTranslate) return
        val pages = chapter.pages ?: return
        if (pages.isEmpty()) return
        val url = chapter.chapter.url
        if (_chapterPass.value?.chapterUrl == url && chapterPassJob?.isActive == true) return
        if (!translationEngineChosen) {
            // Nothing is sent to anyone until he has picked an engine in the sheet, where the card
            // says what that engine does with the page. Say so once, rather than look broken.
            TranslationTrace.add("الفصل: مفيش محرك متختار، مفيش باص")
            if (!chapterPassHintShown) {
                chapterPassHintShown = true
                _chapterPass.value = ChapterPassState(
                    url,
                    chapter.chapter.name,
                    pages.size,
                    0,
                    0,
                    running = false,
                    note = "اختار محرك من إعدادات الترجمة",
                )
            }
            return
        }
        if (!sendsTextOffDevice(autoTranslationEngine, autoTranslationKey)) {
            TranslationTrace.add("الفصل: ${engineLabel(autoTranslationEngine)} مش بيبعت نص، مفيش باص")
            return
        }
        chapterPassJob?.cancel()
        val passId = ++chapterPassId
        _chapterPass.value = ChapterPassState(url, chapter.chapter.name, pages.size, 0, 0, true)
        chapterPassJob = viewModelScope.launch {
            var done = 0
            var failed = 0
            var streak = 0
            var note: String? = null
            val retry = ArrayList<ReaderPage>()

            // A cancelled pass must never write over the state of the pass that replaced it.
            fun publish(running: Boolean) {
                if (chapterPassId != passId) return
                _chapterPass.value = ChapterPassState(
                    url,
                    chapter.chapter.name,
                    pages.size,
                    done,
                    failed,
                    running = running,
                    note = note,
                )
            }
            suspend fun onePage(page: ReaderPage): TranslationOutcome? {
                if (page is InsertPage) return null
                if (translatedPages[page] != null) return null
                val imageKey = TranslationStore.imageKey(look, autoTranslationEngine)
                val cached = TranslationStore.load(context, url, page.index, imageKey)
                if (cached != null) {
                    install(page, cached)
                    return null
                }
                var waited = 0
                while (page.status != Page.State.Ready && waited < 60) {
                    delay(250)
                    waited++
                }
                if (page.status != Page.State.Ready) {
                    return TranslationOutcome.Failed("الصفحة مش جاهزة", retryable = true)
                }
                if (autoTranslationPage === page) return null
                // The page in front of him is the reader's own job: it is the one page that also
                // gets the careful re-read at the top of the dial, so the pass leaves it alone.
                val now = state.value
                val onScreen = now.viewerChapters?.currChapter?.pages?.getOrNull(now.currentPage - 1)
                if (onScreen === page) return null
                // A pass cancelled while this page was being waited on asks for nothing more.
                currentCoroutineContext().ensureActive()
                val outcome = withContext(Dispatchers.IO) {
                    translateAndRender(
                        page,
                        {},
                        autoTranslationKey,
                        autoTranslationEngine,
                        batch = true,
                        chapterUrl = url,
                    )
                }
                if (outcome is TranslationOutcome.Done) {
                    TranslationStore.save(context, url, page.index, imageKey, outcome.image)
                    install(page, outcome.image)
                }
                return outcome
            }
            try {
                // A pass started from the constructor must not touch a field declared further down.
                delay(600)
                TranslationTrace.add("الفصل: بدأت ${pages.size} صفحة")
                for (page in pages) {
                    // He turned the switch off, left the chapter, or stopped the pass: nothing more.
                    if (!autoTranslate || currentChapterUrl() != url) {
                        note = "اتوقفت"
                        break
                    }
                    ensureActive()
                    when (val outcome = onePage(page)) {
                        null -> done++
                        is TranslationOutcome.Failed -> {
                            if (TranslationStore.isRateLimited(outcome.error)) {
                                // The provider is asking us to slow down, not failing us. The pass
                                // waits it out, stays alive, and comes back to this same page, so a
                                // quota minute costs time and never a page.
                                streak++
                                note = "المزود رفض دلوقتي، هنكمل بعد شوية"
                                publish(true)
                                var settled = false
                                var waits = 0
                                while (waits < QUOTA_WAITS) {
                                    delay(quotaWaitMs(streak + waits))
                                    ensureActive()
                                    if (!autoTranslate || currentChapterUrl() != url) break
                                    when (onePage(page)) {
                                        null, is TranslationOutcome.Done -> {
                                            done++
                                            settled = true
                                            streak = 0
                                            note = null
                                            break
                                        }
                                        else -> waits++
                                    }
                                }
                                if (!settled) {
                                    // Still refused after the long waits: stop here and say so
                                    // plainly. Nothing is counted as failed, and the next time he
                                    // opens the chapter the pass picks up where this one stopped.
                                    note = "المزود لسه بيرفض، هنكمل لما تفتح الفصل تاني"
                                    break
                                }
                            } else {
                                failed++
                                retry += page
                                streak = 0
                            }
                        }
                        else -> done++
                    }
                    publish(true)
                    delay(CHAPTER_PAGE_GAP_MS)
                }
                if (retry.isNotEmpty() && autoTranslate && note == null && currentChapterUrl() == url) {
                    note = "بحاول في اللي فشل"
                    publish(true)
                    for (page in retry) {
                        if (!autoTranslate || currentChapterUrl() != url) break
                        ensureActive()
                        when (onePage(page)) {
                            null, is TranslationOutcome.Done -> {
                                failed = (failed - 1).coerceAtLeast(0)
                                done++
                            }
                            else -> Unit
                        }
                        publish(true)
                        delay(CHAPTER_PAGE_GAP_MS)
                    }
                }
            } catch (e: CancellationException) {
                note = note ?: "اتوقفت"
                throw e
            } finally {
                publish(false)
                TranslationTrace.add("الفصل خلص: $done/${pages.size} · فشل $failed")
            }
            // One chapter ahead, never the series: the pages he is about to turn to are translated
            // while he finishes this one, so they are ready instead of starting from zero.
            startAheadPass()
        }
    }

    private var aheadJob: Job? = null
    private var aheadChapterUrl: String? = null

    /**
     * Translates the next chapter's pages in the background and stores them, without moving the
     * reader. Only ever one chapter ahead, and only when he is already translating this one.
     */
    private fun startAheadPass() {
        if (!autoTranslate || !translationEngineChosen) return
        val next = state.value.viewerChapters?.nextChapter ?: return
        val url = next.chapter.url
        if (aheadChapterUrl == url) return
        aheadJob?.cancel()
        aheadChapterUrl = url
        aheadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                preload(next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TranslationTrace.add("الفصل الجاي: مش قادر أحمّله")
                return@launch
            }
            val nextPages = next.pages.orEmpty()
            if (nextPages.isEmpty()) return@launch
            TranslationTrace.add("الفصل الجاي: بدأت ${nextPages.size} صفحة")
            for (page in nextPages) {
                if (!autoTranslate) break
                ensureActive()
                page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                if (page.status != Page.State.Ready) continue
                translateAndRender(
                    page = page,
                    onStatus = {},
                    apiKey = autoTranslationKey,
                    engine = autoTranslationEngine,
                    batch = true,
                    chapterUrl = url,
                )
            }
        }
    }

    /**
     * Stops the background pass where it is: the coroutine is cancelled, so no further page is asked
     * for, and the pages already done stay.
     */
    fun stopChapterPass() {
        val job = chapterPassJob
        chapterPassJob = null
        job?.cancel()
        TranslationTrace.add("الفصل: وقفناه")
        val now = _chapterPass.value ?: return
        if (now.running) {
            _chapterPass.value = now.copy(running = false, note = now.note ?: "اتوقفت")
        }
    }

    /** Puts a finished page in place, and on screen at once when it is the page he is reading. */
    private fun install(page: ReaderPage, image: ByteArray) {
        translatedPages[page] = TranslatedPage(image)
        page.translatedStream = { ByteArrayInputStream(image) }
        val current = state.value
        val onScreen = current.viewerChapters?.currChapter?.pages?.getOrNull(current.currentPage - 1)
        if (onScreen === page) {
            translationOn = true
            _translationShown.value = true
            reloadPage(page)
        }
    }

    /**
     * The engine and key the auto pass uses before he has translated anything by hand, so the very
     * first page he lands on is translated with the engine he picked rather than a guess.
     */
    fun setTranslationDefaults(apiKey: String?, engine: TranslationEngine) {
        autoTranslationKey = apiKey
        autoTranslationEngine = engine
        TranslationTrace.add("افتراضي: ${engineLabel(engine)} · مفتاح=${!apiKey.isNullOrBlank()}")
    }

    /**
     * He picked an engine in the sheet, where the card says what that engine does with the page. From
     * here the background pass may run on it, so a chapter he is already in gets one now instead of
     * waiting for the next chapter.
     */
    fun onEngineChosen(apiKey: String?, engine: TranslationEngine) {
        translationEngineChosen = true
        setTranslationDefaults(apiKey, engine)
        translatedPages.clear()
        val chapter = state.value.viewerChapters?.currChapter ?: return
        maybeStartChapterPass(chapter)
    }

    /**
     * The lettering changed. Nothing about the text changed, so the pages drawn in this session are
     * dropped and the page on screen is redrawn from the text on disk: a change of font, colour, size
     * or fill costs no request.
     */
    fun onLookChanged(look: TranslationLook) {
        val previous = this.look
        this.look = look
        val redraw = previous.font != look.font ||
            previous.colour != look.colour ||
            previous.sizePercent != look.sizePercent ||
            previous.letterCase != look.letterCase ||
            previous.fill != look.fill ||
            previous.careful != look.careful ||
            // A changed instruction is a different translation, so the page is asked for again.
            previous.instructions != look.instructions
        if (!redraw || translatedPages.isEmpty()) return
        translatedPages.clear()
        if (!_translationShown.value) return
        // A slider sends one change per pixel: only the last one is drawn.
        restyleJob?.cancel()
        restyleJob = viewModelScope.launch {
            delay(250)
            val current = state.value
            val page = current.viewerChapters?.currChapter?.pages?.getOrNull(current.currentPage - 1)
                ?: return@launch
            val outcome = withContext(Dispatchers.IO) {
                translateAndRender(page, {}, autoTranslationKey, autoTranslationEngine)
            }
            if (outcome is TranslationOutcome.Done) {
                translatedPages[page] = TranslatedPage(outcome.image)
                applyTranslation(page, outcome.image)
            }
        }
    }

    /**
     * Translates the page on screen and draws the Arabic over the bubbles it came from. The page is
     * shown again with that image; [showOriginal] puts the untouched page back.
     */
    fun translatePage(apiKey: String? = null, engine: TranslationEngine = TranslationEngine.ONLINE) {
        autoTranslationKey = apiKey
        autoTranslationEngine = engine
        // One page is translated at a time: a second tap while the first is running must not start
        // the page over from the beginning.
        if (pageTranslationJob?.isActive == true) {
            eventChannel.trySend(Event.PageTranslationStatus("الترجمة شغالة خلاص..."))
            return
        }
        val current = state.value
        val page = current.viewerChapters?.currChapter?.pages?.getOrNull(current.currentPage - 1)
        pageTranslationJob = viewModelScope.launch {
            closeDialog()
            if (page == null) {
                eventChannel.send(Event.PageTranslation("مفيش صفحة حالية"))
                return@launch
            }
            translatedPages[page]?.let { cached ->
                applyTranslation(page, cached.image)
                return@launch
            }
            eventChannel.send(Event.PageTranslationStatus("بقرا الصفحة..."))
            _gateHeld.value = page
            val onStatus: (String) -> Unit = { message ->
                eventChannel.trySend(Event.PageTranslationStatus(message))
            }
            // A page that failed once is tried again before he is told: a dropped pass should not
            // cost him a page.
            var outcome = withContext(Dispatchers.IO) { translateAndRender(page, onStatus, apiKey, engine) }
            var attempts = 1
            while (outcome is TranslationOutcome.Failed && outcome.retryable && attempts < 3) {
                delay(700)
                onStatus("بحاول تاني...")
                outcome = withContext(Dispatchers.IO) { translateAndRender(page, onStatus, apiKey, engine) }
                attempts++
            }
            when (outcome) {
                is TranslationOutcome.Failed -> {
                    // Nothing to draw means nothing to hide: the page comes back sharp.
                    _gateHeld.value = null
                    reloadPage(page)
                    eventChannel.send(Event.PageTranslation(outcome.error, outcome.retryable))
                }
                is TranslationOutcome.Done -> {
                    _gateHeld.value = null
                    translatedPages[page] = TranslatedPage(outcome.image)
                    applyTranslation(page, outcome.image)
                    eventChannel.send(Event.PageTranslationEngine(engineLabel(engine)))
                    // A null message closes the dialog; a note names whatever was left alone.
                    eventChannel.send(Event.PageTranslation(outcome.note))
                }
            }
        }
    }

    /**
     * Translates the page he just moved to, while translation is on and the setting allows it. It
     * never runs ahead of the page on screen, waits for the page image instead of failing, and says
     * nothing when it cannot: the page itself is never held back by it.
     */
    fun translatePageOnChange() {
        // The switch in the sheet is the whole condition. It used to need a manual translate first,
        // which meant a fresh reading session, or one tap on "show original", silently stopped the
        // following pages while the switch still read on.
        if (!autoTranslate) {
            TranslationTrace.auto("متوقف: المفتاح مقفول")
            return
        }
        val current = state.value
        val page = current.viewerChapters?.currChapter?.pages?.getOrNull(current.currentPage - 1)
        if (page == null) {
            TranslationTrace.auto("متوقف: مفيش صفحة ${current.currentPage}")
            return
        }
        if (page is InsertPage) return
        if (_gateHeld.value != null && _gateHeld.value !== page) {
            // A pass that was cancelled by a page change must not keep holding its page back.
            _gateHeld.value = null
        }
        translatedPages[page]?.let { cached ->
            TranslationTrace.auto("من الكاش: صفحة ${page.index + 1}")
            applyTranslation(page, cached.image)
            return
        }
        if (autoTranslationPage === page && autoTranslationJob?.isActive == true) {
            TranslationTrace.auto("شغالة خلاص على صفحة ${page.index + 1}")
            return
        }
        autoTranslationJob?.cancel()
        autoTranslationPage = page
        autoAttempts[page] = (autoAttempts[page] ?: 0) + 1
        autoTranslationJob = viewModelScope.launch {
            TranslationTrace.auto("بدأت صفحة ${page.index + 1} · ${page.status}")
            var waited = 0
            while (page.status != Page.State.Ready && waited < 60) {
                delay(250)
                waited++
            }
            if (page.status != Page.State.Ready) {
                TranslationTrace.auto("وقفت: الصفحة مش جاهزة (${page.status})")
                _gateHeld.value = null
                reloadPage(page)
                TranslationTrace.auto("رجعت الصفحة واضحة من غير ستارة")
                return@launch
            }
            if (!autoTranslate) {
                TranslationTrace.auto("وقفت: المفتاح اتقفل")
                _gateHeld.value = null
                reloadPage(page)
                return@launch
            }
            _gateHeld.value = page
            val onStatus: (String) -> Unit = { }
            var outcome = withContext(Dispatchers.IO) {
                translateAndRender(page, onStatus, autoTranslationKey, autoTranslationEngine)
            }
            var attempts = 1
            while (outcome is TranslationOutcome.Failed && outcome.retryable && attempts < 3) {
                delay(700)
                outcome = withContext(Dispatchers.IO) {
                    translateAndRender(page, onStatus, autoTranslationKey, autoTranslationEngine)
                }
                attempts++
            }
            when (outcome) {
                is TranslationOutcome.Failed -> {
                    TranslationTrace.auto("فشلت: ${outcome.error}")
                    _gateHeld.value = null
                    reloadPage(page)
                    TranslationTrace.auto("رجعت الصفحة واضحة من غير ستارة")
                    // One more try on its own, once, a few seconds later: a dark page that failed
                    // once should not wait for his finger on every page of the chapter.
                    if ((autoAttempts[page] ?: 1) < 2) {
                        TranslationTrace.auto("محاولة تانية بعد ٣ ثواني")
                        viewModelScope.launch {
                            delay(3000)
                            if (!autoTranslate) return@launch
                            val now = state.value
                            val onScreen = now.viewerChapters?.currChapter?.pages
                                ?.getOrNull(now.currentPage - 1)
                            if (onScreen === page) translatePageOnChange()
                        }
                    }
                    eventChannel.trySend(Event.PageTranslationNotice("الصفحة دي ما اترجمتش، تقدر تدوس ترجمة"))
                }
                is TranslationOutcome.Done -> {
                    TranslationTrace.auto("خلصت صفحة ${page.index + 1}")
                    _gateHeld.value = null
                    translatedPages[page] = TranslatedPage(outcome.image)
                    applyTranslation(page, outcome.image)
                    eventChannel.trySend(Event.PageTranslationEngine(engineLabel(autoTranslationEngine)))
                }
            }
        }
    }

    /** The engine that actually produced the Arabic, named the way the settings name it. */
    private fun engineLabel(engine: TranslationEngine): String = when (engine) {
        TranslationEngine.AI_KEY -> "مفتاحك (Gemini)"
        TranslationEngine.ONLINE -> "أونلاين (Google)"
        TranslationEngine.DEVICE -> "على الجهاز (ML Kit)"
    }

    /**
     * A debug dump of the page on screen: the page size, every recogniser's block, line and word
     * rects, which blocks the merge grouped together, and the rect each painted block got. Returns
     * the JSON, or a message saying why there is none.
     */
    suspend fun exportPageDump(
        apiKey: String? = null,
        engine: TranslationEngine = TranslationEngine.ONLINE,
    ): Pair<String?, String?> {
        val current = state.value
        val page = current.viewerChapters?.currChapter?.pages?.getOrNull(current.currentPage - 1)
            ?: return null to "مفيش صفحة حالية"
        val stream = page.stream ?: return null to "مفيش ملف للصفحة دي"
        val bitmap = runCatching { stream()?.use { BitmapFactory.decodeStream(it) } }.getOrNull()
            ?: return null to "تعذّر فتح صورة الصفحة"
        return try {
            PageTranslator.dumpJson(bitmap, apiKey = apiKey, engine = engine) to null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null to "خطأ: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            bitmap.recycle()
        }
    }

    /** Puts the untouched page back on screen, for the page that is showing now. */
    fun showOriginal() {
        val current = state.value
        val page = current.viewerChapters?.currChapter?.pages?.getOrNull(current.currentPage - 1) ?: return
        if (translatedPages[page] == null) return
        TranslationTrace.add("رجعت الأصل على صفحة ${page.index + 1}")
        page.translatedStream = null
        autoTranslationJob?.cancel()
        translationOn = false
        _translationShown.value = false
        reloadPage(page)
    }

    /**
     * Reads the page, translates it and draws the Arabic over it. The two caches are separate: the
     * drawing is keyed by the lettering, the text by the engine, the dial and the source language.
     * A page whose drawing is on disk is used as it is; a page whose text is on disk but whose look
     * changed is redrawn from that text, so a change of font or colour costs no request.
     */
    // Whether the next tap on a translated balloon opens the correction sheet instead of turning
    // the page. Set from the translation pill, cleared when he cancels.
    var correctingWords = false

    /** A word he tapped inside a translated balloon, waiting for what it should say. */
    data class CorrectionTarget(val balloon: String, val word: String, val source: String = "")

    private val _correction = MutableStateFlow<CorrectionTarget?>(null)

    /** The correction sheet's target, or null when it is closed. */
    val correction = _correction.asStateFlow()

    /** A tap on the page while correcting: opens the sheet for the word under it. */
    fun startCorrection(pageIndex: Int, x: Float, y: Float): Boolean {
        if (!correctingWords) return false
        val hit = translatedWordAt(pageIndex, x, y) ?: return false
        if (hit.second.isBlank()) return false
        _correction.value = CorrectionTarget(hit.first, hit.second, hit.third)
        return true
    }

    fun cancelCorrection() {
        _correction.value = null
    }

    /**
     * Remembers what the word should say and redraws the page he is on from its stored text, so the
     * correction is visible immediately and on every page after it.
     */
    fun applyCorrection(right: String) {
        val target = _correction.value ?: return
        WordCorrections.remember(context, target.word, right)
        _correction.value = null
        val current = state.value
        val page = current.viewerChapters?.currChapter?.pages?.getOrNull(current.currentPage - 1) ?: return
        val url = currentChapterUrl()
        if (url != null) TranslationStore.invalidate(context, url, page.index)
        translatedPages.remove(page)
        restyleJob?.cancel()
        restyleJob = viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                translateAndRender(page, {}, autoTranslationKey, autoTranslationEngine)
            }
            if (outcome is TranslationOutcome.Done) {
                translatedPages[page] = TranslatedPage(outcome.image)
                applyTranslation(page, outcome.image)
            }
        }
    }

    // What each page's translated words ended up as on screen: the block's Arabic and every word's
    // rect. The tap layer reads this so a tap lands on the word he actually sees.
    private val paintedPages = LinkedHashMap<Int, List<PageTranslator.PaintedBlock>>()

    // The balloon and the word under a tap, in page-bitmap coordinates.
    fun translatedWordAt(pageIndex: Int, x: Float, y: Float): Triple<String, String, String>? {
        val painted = paintedPages[pageIndex] ?: return null
        for (block in painted) {
            if (x < block.left || x > block.right || y < block.top || y > block.bottom) continue
            val word = block.words.firstOrNull { x >= it.left && x <= it.right && y >= it.top && y <= it.bottom }
                ?: block.words.minByOrNull { word ->
                    val dx = max(0f, max(word.left - x, x - word.right))
                    val dy = max(0f, max(word.top - y, y - word.bottom))
                    dx * dx + dy * dy
                }
                ?: return Triple(block.text, "", block.source)
            return Triple(block.text, word.text, block.source)
        }
        return null
    }

    // Remembers what a page's painted words look like, keeping only the pages he can still reach.
    private fun rememberPainted(pageIndex: Int, blocks: List<PageTranslator.PaintedBlock>) {
        paintedPages[pageIndex] = blocks
        if (paintedPages.size > 8) {
            val oldest = paintedPages.keys.firstOrNull()
            if (oldest != null) paintedPages.remove(oldest)
        }
    }

    private suspend fun translateAndRender(
        page: ReaderPage,
        onStatus: (String) -> Unit,
        apiKey: String?,
        engine: TranslationEngine,
        batch: Boolean = false,
        chapterUrl: String? = null,
    ): TranslationOutcome {
        if (page.status != Page.State.Ready) {
            return TranslationOutcome.Failed("الصفحة مش جاهزة: ${page.status}", retryable = true)
        }
        val url = chapterUrl ?: currentChapterUrl()
        val imageKey = TranslationStore.imageKey(look, engine)
        if (url != null) {
            TranslationStore.load(context, url, page.index, imageKey)?.let { saved ->
                TranslationTrace.add("رسم محفوظ: صفحة ${page.index + 1}")
                return TranslationOutcome.Done(saved, null)
            }
        }
        var pageNames: List<String> = emptyList()
        val stream = page.stream
            ?: return TranslationOutcome.Failed("مفيش ملف للصفحة دي", retryable = false)
        val decoded = runCatching { stream()?.use { BitmapFactory.decodeStream(it) } }
        val bitmap = decoded.getOrNull()
        if (bitmap == null) {
            val why = decoded.exceptionOrNull()
                ?.let { "${it.javaClass.simpleName}: ${it.message}" }
                ?: "decodeStream رجع null"
            return TranslationOutcome.Failed("تعذّر فتح صورة الصفحة: $why", retryable = true)
        }
        // This bitmap is ours: decoded from the page stream just above, never one of the image
        // loader's. Release it here so a translation pass does not leave a full page bitmap behind.
        return try {
            val textKey = TranslationTextStore.textKey(look, engine)
            val savedText = if (url != null) {
                TranslationTextStore.load(context, url, page.index, textKey)
            } else {
                null
            }
            val blocks: List<TranslatedBlock>
            var note: String? = null
            var cacheable = true
            if (savedText != null) {
                // The look changed, or the drawing was cleared: redraw what he already paid for.
                TranslationTrace.add("نص محفوظ: صفحة ${page.index + 1}")
                // A correction he made after this page was cached still reaches it.
                TranslationSettings.migrateCache(context)
                WordCorrections.init(context)
                NameTransliteration.init(context)
                blocks = savedText.map { it.copy(text = WordCorrections.apply(it.text)) }
            } else {
                warnIfOnline(engine, apiKey)
                TranslationSettings.migrateCache(context)
                WordCorrections.init(context)
                NameTransliteration.init(context)
                val result = runCatching {
                    PageTranslator.translate(
                        bitmap,
                        onStatus,
                        apiKey,
                        engine,
                        look,
                        batch = batch,
                        freeFallback = TranslationSettings.freeFallback(context),
                        freeEngine = TranslationSettings.freeEngine(context),
                    )
                }
                    .getOrElse { e ->
                        return TranslationOutcome.Failed(
                            "خطأ: ${e.javaClass.simpleName}: ${e.message}",
                            retryable = true,
                        )
                    }
                if (result.blocks.isEmpty()) {
                    return TranslationOutcome.Failed(result.error ?: "مفيش كلام في الصفحة دي", result.retryable)
                }
                blocks = result.blocks
                pageNames = result.names
                note = result.note
                cacheable = result.cache
                if (cacheable && url != null) TranslationTextStore.save(context, url, page.index, textKey, blocks)
            }
            val paintedBlocks = ArrayList<PageTranslator.PaintedBlock>()
            val image = PageTranslator.renderOverlay(bitmap, blocks, painted = paintedBlocks, look = look)
                ?: return TranslationOutcome.Failed(
                    "تعذّر تجهيز صورة الترجمة",
                    retryable = true,
                )
            rememberPainted(page.index, paintedBlocks)
            // The names' Arabic forms are asked for after the page is drawn, never before it.
            if (pageNames.isNotEmpty()) {
                viewModelScope.launch { NameTransliteration.fetch(context, pageNames) }
            }
            if (cacheable && url != null) TranslationStore.save(context, url, page.index, imageKey, image)
            TranslationOutcome.Done(image, note)
        } finally {
            bitmap.recycle()
        }
    }

    private fun applyTranslation(page: ReaderPage, image: ByteArray) {
        TranslationTrace.add("رسمت العربية على صفحة ${page.index + 1}")
        translationOn = true
        page.translatedStream = { ByteArrayInputStream(image) }
        _translationShown.value = true
        reloadPage(page)
    }

    /**
     * Asks the viewer to draw the page again after its stream changed. The page holders follow the
     * page status, so a short trip through LoadPage and back to Ready re-renders it.
     */
    private fun reloadPage(page: ReaderPage) {
        page.status = Page.State.LoadPage
        viewModelScope.launch {
            delay(80)
            page.status = Page.State.Ready
        }
    }

    /**
     * Sets the image of the selected page as cover and notifies the UI of the result.
     */
    fun setAsCover() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page
        if (page?.status != Page.State.Ready) return
        val manga = manga ?: return
        val stream = page.stream ?: return

        viewModelScope.launch {
            val result = appScope.async {
                try {
                    manga.editCover(coverManager, stream(), updateManga, coverCache)
                    if (manga.isLocal() || manga.favorite) {
                        SetAsCoverResult.Success
                    } else {
                        SetAsCoverResult.AddToLibraryFirst
                    }
                } catch (e: Exception) {
                    SetAsCoverResult.Error
                }
            }.await()
            eventChannel.send(Event.SetCoverResult(result))
        }
    }

    enum class SetAsCoverResult {
        Success,
        AddToLibraryFirst,
        Error,
    }

    sealed interface SaveImageResult {
        class Success(val uri: Uri) : SaveImageResult
        class Error(val error: Throwable) : SaveImageResult
    }

    /**
     * Starts the service that updates the last chapter read in sync services. This operation
     * will run in a background thread and errors are ignored.
     */
    private fun updateTrackChapterRead(readerChapter: ReaderChapter) {
        if (incognitoMode) return
        if (!trackPreferences.autoUpdateTrack.get()) return

        val manga = manga ?: return

        // Reading the last page and leaving right away is common, so it outlives the reader
        appScope.launch {
            trackChapter.await(context, manga.id, readerChapter.chapter.chapterNumber)
        }
    }

    /**
     * Enqueues these [chapters] to be deleted when [deletePendingChapters] is called. The download
     * manager handles persisting them across process deaths.
     */
    private suspend fun enqueueDeleteChapters(chapters: List<Chapter>) {
        val manga = manga ?: return
        downloadManager.enqueueChaptersToDelete(chapters, manga)
    }

    /**
     * Deletes all the pending chapters. This operation will run in a background thread and errors
     * are ignored.
     */
    private fun deletePendingChapters() {
        appScope.launch {
            // Progress writes started before leaving may still enqueue the chapter just finished
            progressWrites.withLock {}
            downloadManager.deletePendingChapters()
        }
    }

    @Immutable
    data class State(
        val manga: Manga? = null,
        val source: Source? = null,
        val initError: Throwable? = null,
        val viewerChapters: ViewerChapters? = null,
        val bookmarked: Boolean = false,
        val isLoadingAdjacentChapter: Boolean = false,
        val currentPage: Int = -1,
        val dialog: Dialog? = null,
        val menuVisible: Boolean = false,
    ) {
        val currentChapter: ReaderChapter?
            get() = viewerChapters?.currChapter

        val totalPages: Int
            get() = currentChapter?.pages?.size ?: -1
    }

    sealed interface Dialog {
        data object Settings : Dialog
        data object ReadingModeSelect : Dialog
        data object OrientationModeSelect : Dialog
        data class PageActions(val page: ReaderPage) : Dialog
    }

    sealed interface Event {
        data object ReloadViewerChapters : Event
        data object PageChanged : Event
        data class SetOrientation(val orientation: Int) : Event
        data class SetCoverResult(val result: SetAsCoverResult) : Event

        data class SavedImage(val result: SaveImageResult) : Event
        data class ShareImage(val uri: Uri, val page: ReaderPage) : Event
        data class CopyImage(val uri: Uri) : Event

        data class PageTranslation(
            val message: String?,
            val retryable: Boolean = false,
        ) : Event

        data class PageTranslationStatus(val message: String) : Event

        /** One short line about a page that could not be translated, without stopping the reader. */
        data class PageTranslationNotice(val message: String) : Event

        /** Which engine actually produced the Arabic for the page on screen. */
        data class PageTranslationEngine(val label: String) : Event
    }
}

private val PROGRESS_SAVE_DELAY = 2.seconds
