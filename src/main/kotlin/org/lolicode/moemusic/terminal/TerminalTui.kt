package org.lolicode.moemusic.terminal

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalTextUtils
import com.googlecode.lanterna.TextCharacter
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.graphics.TextGraphics
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.screen.Screen
import com.googlecode.lanterna.screen.TerminalScreen
import com.googlecode.lanterna.terminal.DefaultTerminalFactory
import com.googlecode.lanterna.terminal.MouseCaptureMode
import com.googlecode.lanterna.terminal.Terminal
import kotlinx.coroutines.launch
import org.lolicode.moemusic.api.client.ContentFilterMutationTarget
import org.lolicode.moemusic.api.client.QueueClearScope
import org.lolicode.moemusic.api.debugString
import org.lolicode.moemusic.api.model.*
import org.lolicode.moemusic.api.service.PlaybackAction
import org.lolicode.moemusic.clientcore.search.RemoteSearchPaging
import org.lolicode.moemusic.core.config.ClientVolume
import org.lolicode.moemusic.core.playback.ParsedLyrics
import org.lolicode.moemusic.core.playback.parseLyrics
import java.awt.GraphicsEnvironment
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class TerminalTui(
    private val app: TerminalApplication,
    private val terminal: Terminal,
    private val options: Options = Options(),
) {

    data class Options(
        val mouseMode: MouseMode = MouseMode.AUTO,
        val coverMode: CoverMode = CoverMode.AUTO,
    )

    private enum class Tab(
        val number: Char,
        val label: String,
    ) {
        NOW_PLAYING('1', "Now Playing"),
        SEARCH('2', "Search"),
        QUEUE('3', "Queue"),
    }

    private enum class PromptMode(
        val label: String,
    ) {
        SEARCH("Search"),
        SUBMIT("Submit URL or identifier"),
    }

    private enum class DragTarget {
        SEEK,
        VOLUME,
    }

    private data class Rect(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
    ) {
        val right: Int get() = x + width - 1
        val bottom: Int get() = y + height - 1

        fun contains(px: Int, py: Int): Boolean =
            width > 0 && height > 0 && px in x..right && py in y..bottom

        fun inset(amount: Int): Rect =
            Rect(x + amount, y + amount, (width - amount * 2).coerceAtLeast(0), (height - amount * 2).coerceAtLeast(0))
    }

    private data class HitRegion(
        val rect: Rect,
        val activateOnPress: Boolean = false,
        val onClick: (Int, Int) -> Unit,
    )

    private data class ButtonSpec(
        val label: String,
        val background: TextColor,
        val action: () -> Unit,
    )

    private data class LyricDisplayRow(
        val text: String,
        val color: TextColor,
        val modifier: SGR? = null,
    )

    private val running = AtomicBoolean(true)
    private val coverRenderer = TerminalCoverArtRenderer(app.scope)
    private var currentTab = Tab.NOW_PLAYING
    private var selectedSearchIndex = 0
    private var selectedQueueIndex = 0
    private var selectedSearchSourceId: String? = null
    private var promptMode: PromptMode? = null
    private val promptBuffer = StringBuilder()
    private var needsClear = true
    private var forceCompleteRefresh = true
    private var hitRegions: List<HitRegion> = emptyList()
    private var nextHitRegions = mutableListOf<HitRegion>()
    private var activeDrag: DragTarget? = null
    private var activeDragRect: Rect? = null
    private var seekPreviewProgress: Float? = null
    private var lastSearchListRect: Rect? = null
    private var lastQueueListRect: Rect? = null
    private var pendingClickRegion: HitRegion? = null
    private var ignoreMouseEventsUntilNanos = 0L
    @Volatile
    private var searchLoading = false
    @Volatile
    private var consecutiveRemoteEmptyFilterRefills = 0

    fun run() {
        val screen = TerminalScreen(terminal)
        screen.startScreen()
        screen.cursorPosition = null
        screen.clear()
        suppressMouseEvents()
        requestQueue()

        try {
            while (running.get()) {
                if (screen.doResizeIfNecessary() != null) {
                    needsClear = true
                    forceCompleteRefresh = true
                    resetMouseState()
                    suppressMouseEvents()
                }
                var key = screen.pollInput()
                while (key != null) {
                    handleInput(key)
                    key = screen.pollInput()
                }
                render(screen)
                screen.refresh(if (forceCompleteRefresh) Screen.RefreshType.COMPLETE else Screen.RefreshType.DELTA)
                coverRenderer.flushTerminalGraphics(terminal)
                forceCompleteRefresh = false
                Thread.sleep(250)
            }
        } finally {
            coverRenderer.clearTerminalGraphics(terminal)
            screen.stopScreen()
        }
    }

    private fun handleInput(key: KeyStroke) {
        if (key is MouseAction) {
            handleMouse(key)
            return
        }

        val mode = promptMode
        if (mode != null) {
            handlePromptKey(mode, key)
            return
        }

        when (key.keyType) {
            KeyType.Escape -> running.set(false)
            KeyType.Tab, KeyType.ArrowRight -> selectRelativeTab(1)
            KeyType.ReverseTab, KeyType.ArrowLeft -> selectRelativeTab(-1)
            KeyType.ArrowUp -> moveSelection(-1)
            KeyType.ArrowDown -> moveSelection(1)
            KeyType.PageUp -> moveSelection(-5)
            KeyType.PageDown -> moveSelection(5)
            KeyType.Enter -> activateSelection()
            KeyType.Character -> handleCommand(key.character)
            else -> Unit
        }
    }

    private fun handlePromptKey(mode: PromptMode, key: KeyStroke) {
        when (key.keyType) {
            KeyType.Escape -> {
                promptMode = null
                promptBuffer.clear()
            }

            KeyType.Backspace, KeyType.Delete -> {
                if (promptBuffer.isNotEmpty()) {
                    promptBuffer.deleteAt(promptBuffer.length - 1)
                }
            }

            KeyType.Enter -> {
                val value = promptBuffer.toString().trim()
                promptMode = null
                promptBuffer.clear()
                if (value.isNotBlank()) {
                    when (mode) {
                        PromptMode.SEARCH -> search(value)
                        PromptMode.SUBMIT -> submitIdentifier(value)
                    }
                }
            }

            KeyType.Character -> promptBuffer.append(key.character)
            else -> Unit
        }
    }

    private fun handleCommand(character: Char?) {
        when (character) {
            'C' -> clearQueueTracks()
            'c' -> reloadConfig()
            else -> when (character?.lowercaseChar()) {
                'q' -> running.set(false)
                '1' -> currentTab = Tab.NOW_PLAYING
                '2' -> currentTab = Tab.SEARCH
                '3' -> currentTab = Tab.QUEUE
                '/' -> openPrompt(PromptMode.SEARCH, Tab.SEARCH)
                'u' -> openPrompt(PromptMode.SUBMIT, currentTab)
                'a' -> submitSelectedSearchResult(TrackAddMode.NORMAL)
                'p' -> playSelectedNow()
                'b' -> blockActiveTrack()
                'r' -> requestQueue()
                'x' -> removeSelectedQueueTrack()
                'm' -> requestMoreSearchResults()
                ' ' -> togglePause()
                'n' -> playbackControl(PlaybackAction.SKIP)
                's' -> playbackControl(PlaybackAction.STOP)
                'o' -> cycleSearchSource()
                '+' -> adjustVolume(5)
                '-' -> adjustVolume(-5)
                'j' -> moveSelection(1)
                'k' -> moveSelection(-1)
                else -> Unit
            }
        }
    }

    private fun handleMouse(mouse: MouseAction) {
        if (options.mouseMode == MouseMode.OFF) return
        if (isSuppressingMouseEvents()) return
        val x = mouse.position.column
        val y = mouse.position.row
        when (mouse.actionType) {
            MouseActionType.SCROLL_UP -> scrollAt(x, y, -3)
            MouseActionType.SCROLL_DOWN -> scrollAt(x, y, 3)
            MouseActionType.DRAG -> updateDrag(x)
            MouseActionType.CLICK_RELEASE -> finishClickOrDrag(x, y)
            MouseActionType.CLICK_DOWN -> {
                resetActiveDrag()
                pendingClickRegion = null
                if (mouse.button == LEFT_MOUSE_BUTTON) {
                    val hit = hitRegions.asReversed().firstOrNull { it.rect.contains(x, y) }
                    if (hit?.activateOnPress == true) {
                        hit.onClick(x, y)
                    } else {
                        pendingClickRegion = hit
                    }
                }
            }

            MouseActionType.MOVE -> Unit
        }
    }

    private fun selectRelativeTab(delta: Int) {
        val tabs = Tab.entries
        val index = tabs.indexOf(currentTab).coerceAtLeast(0)
        currentTab = tabs[(index + delta).floorMod(tabs.size)]
    }

    private fun openPrompt(mode: PromptMode, tab: Tab) {
        currentTab = tab
        promptMode = mode
        promptBuffer.clear()
    }

    private fun activateSelection() {
        when (currentTab) {
            Tab.NOW_PLAYING -> togglePause()
            Tab.SEARCH -> submitSelectedSearchResult(TrackAddMode.NORMAL)
            Tab.QUEUE -> playSelectedQueueTrack()
        }
    }

    private fun moveSelection(delta: Int) {
        when (currentTab) {
            Tab.NOW_PLAYING -> Unit
            Tab.SEARCH -> {
                val size = app.client.searchResults.size
                selectedSearchIndex = if (size == 0) 0 else (selectedSearchIndex + delta).coerceIn(0, size - 1)
                maybeLoadMoreSearchResults()
            }

            Tab.QUEUE -> {
                val size = app.client.queueTracks.size
                selectedQueueIndex = if (size == 0) 0 else (selectedQueueIndex + delta).coerceIn(0, size - 1)
            }
        }
    }

    private fun scrollAt(x: Int, y: Int, delta: Int) {
        when {
            lastSearchListRect?.contains(x, y) == true -> {
                currentTab = Tab.SEARCH
                moveSelection(delta)
            }

            lastQueueListRect?.contains(x, y) == true -> {
                currentTab = Tab.QUEUE
                moveSelection(delta)
            }

            else -> moveSelection(delta)
        }
    }

    private fun search(query: String) {
        val sourceId = currentSearchSourceId()
        if (sourceId.isNullOrBlank()) {
            app.client.setStatus("No searchable sources")
            return
        }
        selectedSearchIndex = 0
        consecutiveRemoteEmptyFilterRefills = 0
        requestSearchPage(query = query, sourceId = sourceId, offset = 0, resetSelection = true)
    }

    private fun requestMoreSearchResults() {
        if (!canLoadMoreSearchResults()) return
        val sourceId = app.client.searchResultSourceId.ifBlank { currentSearchSourceId().orEmpty() }
        requestSearchPage(
            query = app.client.searchQuery,
            sourceId = sourceId,
            offset = app.client.searchLoadedCount,
            resetSelection = false,
        )
    }

    private fun canLoadMoreSearchResults(): Boolean =
        !searchLoading &&
            app.client.searchQuery.isNotBlank() &&
            app.client.searchHasMore &&
            app.client.searchResultSourceId.isNotBlank() &&
            app.client.searchResultSourceId == currentSearchSourceId().orEmpty()

    private fun maybeLoadMoreSearchResults() {
        if (!canLoadMoreSearchResults()) return
        if (consecutiveRemoteEmptyFilterRefills >= RemoteSearchPaging.DEFAULT_MAX_EMPTY_FILTER_REFILLS) return
        val results = app.client.searchResults
        if (
            RemoteSearchPaging.shouldPrefetch(
                visibleCount = results.size,
                rawCount = app.client.searchLoadedCount,
                hasMore = app.client.searchHasMore,
                cursorEndIndex = selectedSearchIndex,
                prefetchThreshold = SEARCH_PREFETCH_THRESHOLD,
            )
        ) {
            requestMoreSearchResults()
        }
    }

    private fun requestSearchPage(query: String, sourceId: String, offset: Int, resetSelection: Boolean) {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isBlank() || sourceId.isBlank() || searchLoading) return
        val normalizedOffset = offset.coerceAtLeast(0)
        val previousVisibleCount = if (normalizedOffset == 0) 0 else app.client.searchResults.size
        if (normalizedOffset == 0) {
            consecutiveRemoteEmptyFilterRefills = 0
        }
        searchLoading = true
        app.client.setStatus(if (normalizedOffset == 0) "Searching..." else "Loading more search results...")
        app.scope.launch {
            val result = runCatching {
                app.client.requestService.search(
                    SearchQuery(
                        query = normalizedQuery,
                        sourceId = sourceId,
                        limit = SEARCH_PAGE_SIZE,
                        offset = normalizedOffset,
                    ),
                )
            }
            result.onSuccess { page ->
                if (resetSelection) {
                    selectedSearchIndex = 0
                }
                val visibleCount = app.client.searchResults.size
                if (page.failureMessage == null) {
                    consecutiveRemoteEmptyFilterRefills = RemoteSearchPaging.nextConsecutiveEmptyFilterRefills(
                        previousConsecutive = consecutiveRemoteEmptyFilterRefills,
                        offset = normalizedOffset,
                        pageEntryCount = page.result.entries.size,
                        addedVisibleRows = visibleCount - previousVisibleCount,
                    )
                }
                selectedSearchIndex = selectedSearchIndex.coerceSelection(visibleCount)
            }.onFailure {
                app.client.setStatus("Search failed: ${it.message}")
            }
            searchLoading = false
            val page = result.getOrNull()
            if (page != null && page.failureMessage == null && page.result.entries.isNotEmpty() && app.client.searchLoadedCount > normalizedOffset) {
                maybeLoadMoreSearchResults()
            }
        }
    }

    private fun submitIdentifier(identifier: String) {
        app.client.setStatus("Submitting...")
        app.scope.launch {
            runCatching {
                app.client.requestService.submitIdentifier(identifier, TrackAddMode.NORMAL)
            }.onFailure { app.client.setStatus("Submit failed: ${it.message}") }
        }
    }

    private fun submitSelectedSearchResult(mode: TrackAddMode) {
        val entry = app.client.searchResults.getOrNull(selectedSearchIndex) ?: return
        submitSearchResult(entry, mode)
    }

    private fun submitSearchResult(entry: SelectionEntry, mode: TrackAddMode) {
        app.client.setStatus(if (mode == TrackAddMode.PLAY_NOW) "Playing selection..." else "Submitting selection...")
        app.scope.launch {
            runCatching {
                app.client.requestService.submitSelection(entry, mode)
            }.onFailure { app.client.setStatus("Selection failed: ${it.message}") }
        }
    }

    private fun requestQueue() {
        app.scope.launch {
            runCatching { app.client.requestService.requestFullQueue() }
                .onFailure { app.client.setStatus("Queue request failed: ${it.message}") }
        }
    }

    private fun removeSelectedQueueTrack() {
        val track = app.client.queueTracks.getOrNull(selectedQueueIndex) ?: return
        removeQueueTrack(track)
    }

    private fun removeQueueTrack(track: TrackInfo) {
        val sourceId = track.sourceId ?: return
        app.scope.launch {
            runCatching {
                app.client.requestService.removeQueuedTrack(sourceId, track.id, track.queueEntryId)
            }.onFailure { app.client.setStatus("Remove failed: ${it.message}") }
        }
    }

    private fun clearQueueTracks() {
        app.scope.launch {
            runCatching {
                val result = app.client.requestService.clearQueue(QueueClearScope.ALL)
                if (result.failureMessage != null) {
                    app.client.setStatus("Clear queue failed: ${result.failureMessage}")
                } else {
                    app.client.setStatus(result.successMessage ?: "Cleared ${result.removedCount} track(s)")
                }
            }.onFailure { app.client.setStatus("Clear queue failed: ${it.message}") }
        }
    }

    private fun blockActiveTrack() {
        when (currentTab) {
            Tab.NOW_PLAYING -> {
                val track = app.client.currentContext?.track
                if (track == null) {
                    app.client.setStatus("No current track to block")
                } else {
                    blockTrack(track)
                }
            }

            Tab.SEARCH -> {
                val entry = app.client.searchResults.getOrNull(selectedSearchIndex)
                if (entry == null) {
                    app.client.setStatus("No search result to block")
                } else {
                    blockSelectionEntry(entry)
                }
            }

            Tab.QUEUE -> {
                val track = app.client.queueTracks.getOrNull(selectedQueueIndex)
                if (track == null) {
                    app.client.setStatus("No queued track to block")
                } else {
                    blockTrack(track)
                }
            }
        }
    }

    private fun blockTrack(track: TrackInfo) {
        blockTrackIdentity(
            sourceId = track.sourceId,
            trackId = track.id,
            label = track.title.ifBlank { track.id },
        )
    }

    private fun blockSelectionEntry(entry: SelectionEntry) {
        val trackId = entry.directTrackId
        if (trackId == null) {
            app.client.setStatus("Only direct track results can be blocked before playback")
            return
        }
        blockTrackIdentity(
            sourceId = entry.sourceId,
            trackId = trackId,
            label = entry.title.ifBlank { trackId },
        )
    }

    private fun blockTrackIdentity(sourceId: String?, trackId: String, label: String) {
        val normalizedSourceId = sourceId?.takeIf { it.isNotBlank() }
        if (normalizedSourceId == null) {
            app.client.setStatus("Cannot block track without a source id")
            return
        }
        if (trackId.isBlank()) {
            app.client.setStatus("Cannot block track without a track id")
            return
        }

        app.client.setStatus("Blocking $label...")
        app.scope.launch {
            runCatching {
                app.client.requestService.updateContentFilter(
                    target = ContentFilterMutationTarget.TRACK,
                    sourceId = normalizedSourceId,
                    valueId = trackId,
                    note = label,
                    ban = true,
                )
            }.onSuccess { result ->
                app.client.refreshVisibleContentFilterState()
                if (result.blockedNow && app.client.currentContext?.track?.matchesIdentity(normalizedSourceId, trackId) == true) {
                    app.client.requestService.controlPlayback(PlaybackAction.SKIP)
                }
                requestQueue()
                app.client.setStatus(result.failureMessage ?: result.successMessage ?: "Blocked $label")
            }.onFailure { app.client.setStatus("Block failed: ${it.message}") }
        }
    }

    private fun TrackInfo.matchesIdentity(sourceId: String, trackId: String): Boolean =
        this.sourceId.equals(sourceId, ignoreCase = true) && id.equals(trackId, ignoreCase = true)

    private fun playSelectedNow() {
        when (currentTab) {
            Tab.NOW_PLAYING -> togglePause()
            Tab.SEARCH -> submitSelectedSearchResult(TrackAddMode.PLAY_NOW)
            Tab.QUEUE -> playSelectedQueueTrack()
        }
    }

    private fun playSelectedQueueTrack() {
        val track = app.client.queueTracks.getOrNull(selectedQueueIndex) ?: return
        app.client.setStatus("Playing queued track...")
        app.scope.launch {
            runCatching {
                app.client.requestService.submitTrack(track, TrackAddMode.PLAY_NOW)
            }.onFailure { app.client.setStatus("Play now failed: ${it.message}") }
        }
    }

    private fun togglePause() {
        when (app.client.currentContext?.state) {
            is PlaybackState.Playing -> playbackControl(PlaybackAction.PAUSE)
            is PlaybackState.Paused -> playbackControl(PlaybackAction.RESUME)
            else -> Unit
        }
    }

    private fun playbackControl(action: PlaybackAction, positionMs: Long = 0L) {
        app.scope.launch {
            runCatching { app.client.requestService.controlPlayback(action, positionMs) }
                .onFailure { app.client.setStatus("Playback control failed: ${it.message}") }
        }
    }

    private fun adjustVolume(delta: Int) {
        val current = app.client.playbackService.configuredVolumePercent
        app.client.playbackService.setConfiguredVolumePercent(ClientVolume.normalizePercent(current + delta))
    }

    private fun setVolumeFromRatio(ratio: Float) {
        val percent = ClientVolume.gainToPercent(ratio.coerceIn(0f, 1f))
        app.client.playbackService.setConfiguredVolumePercent(percent)
    }

    private fun reloadConfig() {
        app.scope.launch {
            runCatching { app.reloadConfig() }
                .onFailure { app.client.setStatus("Reload failed: ${it.message}") }
        }
    }

    private fun cycleSearchSource() {
        val sources = searchableSources()
        if (sources.isEmpty()) {
            selectedSearchSourceId = null
            app.client.setStatus("No searchable sources")
            return
        }
        val current = currentSearchSourceId()
        val index = sources.indexOfFirst { it.id == current }.takeIf { it >= 0 } ?: -1
        val next = sources[(index + 1).floorMod(sources.size)]
        selectedSearchSourceId = next.id
        consecutiveRemoteEmptyFilterRefills = 0
        app.client.setStatus("Search source: ${next.displayName}")
    }

    private fun beginDrag(target: DragTarget, rect: Rect, x: Int) {
        activeDrag = target
        activeDragRect = rect
        updateDrag(x)
    }

    private fun updateDrag(x: Int) {
        val target = activeDrag ?: return
        val rect = activeDragRect ?: return
        val ratio = ((x - rect.x).toFloat() / rect.width.coerceAtLeast(1)).coerceIn(0f, 1f)
        when (target) {
            DragTarget.SEEK -> seekPreviewProgress = ratio
            DragTarget.VOLUME -> setVolumeFromRatio(ratio)
        }
    }

    private fun finishDrag(x: Int) {
        val target = activeDrag
        if (target != null) updateDrag(x)
        when (target) {
            DragTarget.SEEK -> {
                val ctx = app.client.currentContext
                val duration = ctx?.track?.durationMs ?: 0L
                val progress = seekPreviewProgress
                if (duration > 0 && progress != null) {
                    playbackControl(PlaybackAction.SEEK, (duration * progress).toLong().coerceIn(0L, duration))
                }
                seekPreviewProgress = null
            }

            DragTarget.VOLUME, null -> Unit
        }
        activeDrag = null
        activeDragRect = null
    }

    private fun finishClickOrDrag(x: Int, y: Int) {
        if (activeDrag != null) {
            finishDrag(x)
            pendingClickRegion = null
            return
        }
        val hit = pendingClickRegion
        pendingClickRegion = null
        if (hit?.rect?.contains(x, y) == true) {
            hit.onClick(x, y)
        }
    }

    private fun resetMouseState() {
        hitRegions = emptyList()
        lastSearchListRect = null
        lastQueueListRect = null
        pendingClickRegion = null
        resetActiveDrag()
    }

    private fun resetActiveDrag() {
        activeDrag = null
        activeDragRect = null
        seekPreviewProgress = null
    }

    private fun suppressMouseEvents() {
        // Mouse tracking can emit stale press/release events while entering private mode or resizing.
        ignoreMouseEventsUntilNanos = System.nanoTime() + MOUSE_SUPPRESSION_NANOS
    }

    private fun isSuppressingMouseEvents(): Boolean =
        System.nanoTime() < ignoreMouseEventsUntilNanos

    private fun render(screen: TerminalScreen) {
        val size = screen.terminalSize
        val width = drawableColumns(size.columns)
        val height = size.rows
        if (width <= 0 || height <= 0) return

        selectedSearchIndex = selectedSearchIndex.coerceSelection(app.client.searchResults.size)
        selectedQueueIndex = selectedQueueIndex.coerceSelection(app.client.queueTracks.size)
        lastSearchListRect = null
        lastQueueListRect = null
        nextHitRegions = mutableListOf()

        val graphics = screen.newTextGraphics()
        if (needsClear) {
            screen.clear()
            coverRenderer.invalidateTerminalGraphics()
            needsClear = false
        }
        coverRenderer.beginFrame(terminal, options.coverMode)
        clearVirtualFrame(graphics, width, height)

        val helpLines = helpLines(width)
        val promptLineCount = if (promptMode != null) 1 else 0
        val footerStart = (height - helpLines.size - promptLineCount).coerceAtLeast(2)
        val content = Rect(0, 2, width, (footerStart - 2).coerceAtLeast(0))

        drawHeader(graphics, width)
        drawTabs(graphics, width)
        drawContent(graphics, content)
        drawPromptAndFooter(graphics, width, height, footerStart, helpLines)

        hitRegions = nextHitRegions
    }

    private fun drawHeader(graphics: TextGraphics, width: Int) {
        fillRect(graphics, Rect(0, 0, width, 1), HEADER_BG)
        val status = app.client.statusMessage
        val header = if (width >= 100) {
            " MoeMusic Terminal | $status"
        } else {
            " MoeMusic | $status"
        }
        putText(graphics, 0, 0, width, header, HEADER_FG, HEADER_BG, SGR.BOLD)
    }

    private fun drawTabs(graphics: TextGraphics, width: Int) {
        fillRect(graphics, Rect(0, 1, width, 1), TAB_BG)
        var x = 1
        Tab.entries.forEach { tab ->
            val label = " ${tab.number} ${tab.label} "
            val selected = tab == currentTab
            val fg = if (selected) TAB_SELECTED_FG else TAB_FG
            val bg = if (selected) TAB_SELECTED_BG else TAB_BG
            val rect = Rect(x, 1, label.length.coerceAtMost((width - x).coerceAtLeast(0)), 1)
            if (rect.width > 0) {
                putText(graphics, x, 1, rect.width, label, fg, bg, if (selected) SGR.BOLD else null)
                addHit(rect) { currentTab = tab }
            }
            x += label.length + 1
        }
    }

    private fun drawContent(graphics: TextGraphics, content: Rect) {
        if (content.height <= 0 || content.width <= 0) return

        if (content.width >= WIDE_LAYOUT_MIN_WIDTH && content.height >= 14) {
            val nowWidth = (content.width * 36 / 100).coerceIn(34, 48)
            val nowRect = Rect(content.x, content.y, nowWidth, content.height)
            val mainRect = Rect(content.x + nowWidth, content.y, content.width - nowWidth, content.height)
            drawNowPlayingPane(graphics, nowRect, compact = false, showInlineLyric = currentTab != Tab.NOW_PLAYING)
            if (currentTab == Tab.NOW_PLAYING) {
                drawNowPlayingDetailsPane(graphics, mainRect)
            } else {
                drawActiveTab(graphics, mainRect)
            }
            return
        }

        if (currentTab != Tab.NOW_PLAYING && content.height >= 10) {
            val miniHeight = 4
            drawMiniNowPlaying(graphics, Rect(content.x, content.y, content.width, miniHeight))
            drawActiveTab(graphics, Rect(content.x, content.y + miniHeight, content.width, content.height - miniHeight))
        } else {
            drawActiveTab(graphics, content)
        }
    }

    private fun drawActiveTab(graphics: TextGraphics, rect: Rect) {
        when (currentTab) {
            Tab.NOW_PLAYING -> drawNowPlayingPane(graphics, rect, compact = rect.width < 74)
            Tab.SEARCH -> drawSearchPane(graphics, rect)
            Tab.QUEUE -> drawQueuePane(graphics, rect)
        }
    }

    private fun drawMiniNowPlaying(graphics: TextGraphics, rect: Rect) {
        fillRect(graphics, rect, PANEL_BG)
        val ctx = app.client.currentContext
        val state = playbackStateLabel(ctx?.state)
        putText(graphics, rect.x + 1, rect.y, rect.width - 2, "Now Playing [$state]", ACCENT, PANEL_BG, SGR.BOLD)
        if (ctx == null) {
            putText(graphics, rect.x + 1, rect.y + 1, rect.width - 2, "No track loaded.", MUTED, PANEL_BG)
            return
        }
        val title = ctx.track.title.ifBlank { ctx.track.id }
        val artist = ctx.track.artistDisplay.ifBlank { "-" }
        putText(graphics, rect.x + 1, rect.y + 1, rect.width - 2, title, TEXT, PANEL_BG, SGR.BOLD)
        putText(graphics, rect.x + 1, rect.y + 2, rect.width - 2, artist, MUTED, PANEL_BG)
        drawPlaybackProgress(graphics, Rect(rect.x + 1, rect.y + 3, rect.width - 2, 1), interactive = false)
    }

    private fun drawNowPlayingPane(
        graphics: TextGraphics,
        rect: Rect,
        compact: Boolean,
        showInlineLyric: Boolean = true,
    ) {
        drawPanel(graphics, rect, "Now Playing")
        val body = rect.inset(1)
        if (body.width <= 0 || body.height <= 0) return

        val ctx = app.client.currentContext
        val state = playbackStateLabel(ctx?.state)
        putText(graphics, body.x, body.y, body.width, "State: $state", MUTED, PANEL_BG)

        if (ctx == null) {
            putText(graphics, body.x, body.y + 2, body.width, "No track loaded.", MUTED, PANEL_BG)
            val expandedControls = body.height >= EXPANDED_CONTROL_MIN_HEIGHT
            val controlsHeight = if (expandedControls) 2 else 1
            drawVolumeOnlyControls(graphics, bottomRect(body, controlsHeight), expandedControls)
            return
        }

        val track = ctx.track
        val coverWidth = coverWidthFor(body, compact)
        val hasCover = coverWidth > 0 && options.coverMode != CoverMode.OFF
        var textX = body.x
        var textY = body.y + 2
        var textWidth = body.width
        if (hasCover) {
            val coverHeight = coverWidth / 2
            val coverX = if (body.width >= 70) body.x else body.x + ((body.width - coverWidth) / 2).coerceAtLeast(0)
            val coverY = body.y + 2
            coverRenderer.draw(
                graphics,
                track,
                coverX,
                coverY,
                coverWidth,
                coverHeight,
                options.coverMode,
                terminalImageBackground = PANEL_BG,
            )
            if (body.width >= 70) {
                textX = coverX + coverWidth + 2
                textY = coverY
                textWidth = (body.right - textX + 1).coerceAtLeast(0)
            } else {
                textY = coverY + coverHeight + 1
            }
        }

        putText(graphics, textX, textY, textWidth, track.title.ifBlank { track.id }, TEXT, PANEL_BG, SGR.BOLD)
        putText(graphics, textX, textY + 1, textWidth, track.artistDisplay.ifBlank { "-" }, MUTED, PANEL_BG)
        putText(graphics, textX, textY + 2, textWidth, "Album: ${track.album ?: "-"}", WARM, PANEL_BG)
        putText(graphics, textX, textY + 3, textWidth, "Source: ${sourceDisplayName(track.sourceId).ifBlank { "-" }}", SOURCE, PANEL_BG)
        val position = app.client.currentPositionMs(ctx)
        val expandedControls = body.height >= EXPANDED_CONTROL_MIN_HEIGHT
        val controlsHeight = if (expandedControls) 5 else 3
        val controls = bottomRect(body, controlsHeight)

        inlineLyricRows(track, position).takeIf { showInlineLyric && it.isNotEmpty() }?.let { rows ->
            val lyricY = (controls.y - rows.size).coerceAtLeast(textY + 5)
            rows.take((controls.y - lyricY).coerceAtLeast(0)).forEachIndexed { index, row ->
                putText(graphics, body.x, lyricY + index, body.width, row.text, row.color, PANEL_BG, row.modifier)
            }
        }

        drawPlaybackControls(graphics, controls, expandedControls)
    }

    private fun drawNowPlayingDetailsPane(graphics: TextGraphics, rect: Rect) {
        drawPanel(graphics, rect, "Playback Details")
        val body = rect.inset(1)
        if (body.width <= 0 || body.height <= 0) return

        val ctx = app.client.currentContext
        if (ctx == null) {
            putText(graphics, body.x, body.y, body.width, "No track loaded.", MUTED, PANEL_BG)
            drawUpcomingTracks(graphics, Rect(body.x, body.y + 2, body.width, body.height - 2))
            return
        }

        val lyricHeight = when {
            body.height >= 22 -> (body.height * 55 / 100).coerceIn(8, body.height - 9)
            body.height >= 14 -> (body.height - 7).coerceAtLeast(5)
            else -> (body.height - 1).coerceAtLeast(0)
        }

        var y = body.y
        drawSectionHeader(graphics, body.x, y, body.width, "Lyrics")
        drawLyricPreview(graphics, Rect(body.x, y + 1, body.width, lyricHeight), ctx.track, app.client.currentPositionMs(ctx))
        y += lyricHeight + 2
        if (y > body.bottom) return

        drawUpcomingTracks(graphics, Rect(body.x, y, body.width, body.bottom - y + 1))
    }

    private fun drawSectionHeader(graphics: TextGraphics, x: Int, y: Int, width: Int, title: String) {
        putText(graphics, x, y, width, " $title ", ACCENT, PANEL_TITLE_BG, SGR.BOLD)
    }

    private fun drawLyricPreview(graphics: TextGraphics, rect: Rect, track: TrackInfo, positionMs: Long) {
        if (rect.width <= 0 || rect.height <= 0) return
        val primaryParsed = parseLyrics(track.lyricLrc)
        val parsed = primaryParsed ?: parseLyrics(track.secondaryLyricLrc)
        if (parsed == null) {
            val message = if (track.lyricsFetched) "No lyrics available." else "Lyrics not loaded."
            putText(graphics, rect.x, rect.y, rect.width, message, MUTED, PANEL_BG)
            return
        }
        val secondaryParsed = parseLyrics(track.secondaryLyricLrc).takeIf { primaryParsed != null }

        val effectiveMs = positionMs - parsed.offsetMs
        val activeIndex = parsed.lines.indexOfLast { it.startMs <= effectiveMs }
        val rowsPerLine = if (secondaryParsed == null) 1 else 2
        val visibleLyricLines = (rect.height / rowsPerLine).coerceAtLeast(1)
        val start = if (activeIndex < 0) {
            0
        } else {
            (activeIndex - visibleLyricLines / 2)
                .coerceAtLeast(0)
                .coerceAtMost((parsed.lines.size - visibleLyricLines).coerceAtLeast(0))
        }

        var row = 0
        var lineIndex = start
        while (row < rect.height) {
            val line = parsed.lines.getOrNull(lineIndex) ?: break
            val active = lineIndex == activeIndex
            val primaryPrefix = "${if (active) ">" else " "} ${formatTime(line.startMs)}  "
            putText(
                graphics,
                rect.x,
                rect.y + row,
                rect.width,
                "$primaryPrefix${line.text}",
                if (active) LYRIC else MUTED,
                PANEL_BG,
                if (active) SGR.BOLD else null,
            )
            row += 1
            val secondaryText = secondaryLyricTextAt(parsed, secondaryParsed, line.startMs)
            if (secondaryText != null && row < rect.height) {
                putText(
                    graphics,
                    rect.x,
                    rect.y + row,
                    rect.width,
                    "${" ".repeat(columnWidth(primaryPrefix))}$secondaryText",
                    if (active) LYRIC_SECONDARY else MUTED,
                    PANEL_BG,
                    if (active) SGR.BOLD else null,
                )
                row += 1
            }
            lineIndex += 1
        }
    }

    private fun drawUpcomingTracks(graphics: TextGraphics, rect: Rect) {
        if (rect.width <= 0 || rect.height <= 0) return
        drawSectionHeader(graphics, rect.x, rect.y, rect.width, "Up Next")
        val listRect = Rect(rect.x, rect.y + 1, rect.width, rect.height - 1)
        if (listRect.height <= 0) return

        val tracks = app.client.queueTracks
        if (tracks.isEmpty()) {
            putText(graphics, listRect.x, listRect.y, listRect.width, "Queue is empty.", MUTED, PANEL_BG)
            return
        }

        tracks.take(listRect.height).forEachIndexed { index, track ->
            val row = Rect(listRect.x, listRect.y + index, listRect.width, 1)
            val background = if (index % 2 == 0) ROW_BG else ROW_ALT_BG
            fillRect(graphics, row, background)
            val artist = track.artistDisplay.takeIf { it.isNotBlank() && it != "-" }
            val title = track.title.ifBlank { track.id }
            val label = if (artist == null) "${index + 1}. $title" else "${index + 1}. $title | $artist"
            putText(graphics, row.x + 1, row.y, row.width - 2, label, TEXT, background)
            addHit(row) {
                currentTab = Tab.QUEUE
                selectedQueueIndex = index.coerceSelection(app.client.queueTracks.size)
            }
        }
    }

    private fun drawSearchPane(graphics: TextGraphics, rect: Rect) {
        drawPanel(graphics, rect, "Search")
        val body = rect.inset(1)
        if (body.height <= 0 || body.width <= 0) return

        val sourceLabel = "Source: ${currentSearchSourceName().ifBlank { "none" }}"
        val sourceRect = Rect(body.x, body.y, minOf(body.width, maxOf(18, columnWidth(sourceLabel) + 2)), 1)
        putText(graphics, sourceRect.x, sourceRect.y, sourceRect.width, sourceLabel, SOURCE, BUTTON_BG, SGR.BOLD)
        addHit(sourceRect) { cycleSearchSource() }

        val hintX = sourceRect.x + sourceRect.width + 2
        val hint = if (body.width >= 78) {
            "/ search   Enter/Add queues selected   p play now   o source   m more"
        } else {
            "/ search  Enter add  p now  m more"
        }
        putText(graphics, hintX, body.y, (body.right - hintX + 1).coerceAtLeast(0), hint, MUTED, PANEL_BG)

        app.client.searchFailure?.let {
            putText(graphics, body.x, body.y + 1, body.width, it, ERROR, PANEL_BG)
        } ?: run {
            val loadLabel = when {
                searchLoading -> " Loading "
                canLoadMoreSearchResults() -> " More "
                else -> null
            }
            val loadWidth = loadLabel?.length ?: 0
            val summaryWidth = (body.width - loadWidth - if (loadLabel == null) 0 else 1).coerceAtLeast(0)
            putText(graphics, body.x, body.y + 1, summaryWidth, searchSummaryText(), MUTED, PANEL_BG)
            if (loadLabel != null && loadWidth > 0) {
                val loadRect = Rect(body.right - loadWidth + 1, body.y + 1, loadWidth, 1)
                putText(graphics, loadRect.x, loadRect.y, loadRect.width, loadLabel, TEXT, BUTTON_BG, SGR.BOLD)
                if (!searchLoading) {
                    addHit(loadRect) { requestMoreSearchResults() }
                }
            }
        }

        val listRect = Rect(body.x, body.y + 3, body.width, (body.height - 3).coerceAtLeast(0))
        lastSearchListRect = listRect
        drawSearchRows(graphics, listRect)
    }

    private fun searchSummaryText(): String {
        val query = app.client.searchQuery.ifBlank { "-" }
        val total = if (app.client.searchTotal >= 0) app.client.searchTotal.toString() else "?"
        val suffix = when {
            searchLoading -> "   loading"
            app.client.searchHasMore -> "   more available"
            app.client.searchQuery.isNotBlank() -> "   all loaded"
            else -> ""
        }
        return "Query: $query   Results: ${app.client.searchResults.size} visible, ${app.client.searchLoadedCount}/$total loaded$suffix"
    }

    private fun drawQueuePane(graphics: TextGraphics, rect: Rect) {
        drawPanel(graphics, rect, "Queue")
        val body = rect.inset(1)
        if (body.height <= 0 || body.width <= 0) return

        val refreshRect = Rect(body.x, body.y, minOf(12, body.width), 1)
        putText(graphics, refreshRect.x, refreshRect.y, refreshRect.width, " Refresh ", TEXT, BUTTON_BG, SGR.BOLD)
        addHit(refreshRect) { requestQueue() }
        val countText = "Queue: ${app.client.queueTracks.size}"
        putText(graphics, refreshRect.x + refreshRect.width + 2, body.y, body.width - refreshRect.width - 2, countText, MUTED, PANEL_BG)
        app.client.queueFailure?.let {
            putText(graphics, body.x, body.y + 1, body.width, it, ERROR, PANEL_BG)
        }

        var listY = body.y + 2
        app.client.currentContext?.track?.let { track ->
            drawPinnedCurrentTrack(graphics, Rect(body.x, listY, body.width, 2), track)
            listY += 3
        }

        val listRect = Rect(body.x, listY, body.width, (body.bottom - listY + 1).coerceAtLeast(0))
        lastQueueListRect = listRect
        drawQueueRows(graphics, listRect)
    }

    private fun drawSearchRows(graphics: TextGraphics, rect: Rect) {
        val results = app.client.searchResults
        if (rect.height <= 0) return
        if (results.isEmpty()) {
            val message = when {
                searchLoading -> "Loading search results..."
                app.client.searchQuery.isNotBlank() && app.client.searchHasMore ->
                    "No visible results in loaded pages. Press m to load more."

                else -> "No search results yet. Press / to search."
            }
            putText(graphics, rect.x, rect.y, rect.width, message, MUTED, PANEL_BG)
            return
        }

        val visibleRows = (rect.height / SEARCH_ROW_HEIGHT).coerceAtLeast(1)
        val start = scrollStart(selectedSearchIndex, visibleRows, results.size)
        val showPlayNow = rect.width >= 70
        val showBlock = rect.width >= 88
        val actionWidth = when {
            showBlock -> 24
            showPlayNow -> 16
            else -> 8
        }
        val textWidth = (rect.width - actionWidth - 1).coerceAtLeast(10)

        results.drop(start).take(visibleRows).forEachIndexed { index, entry ->
            val actualIndex = start + index
            val row = Rect(rect.x, rect.y + index * SEARCH_ROW_HEIGHT, rect.width, SEARCH_ROW_HEIGHT)
            val selected = actualIndex == selectedSearchIndex
            fillRect(graphics, row, if (selected) SELECTED_BG else if (index % 2 == 0) ROW_BG else ROW_ALT_BG)
            addHit(row) {
                currentTab = Tab.SEARCH
                selectedSearchIndex = actualIndex
            }

            val title = "${actualIndex + 1}. ${entry.title.ifBlank { entry.selectionId }}"
            val duration = formatTime(entry.durationMs)
            putText(graphics, row.x + 1, row.y, textWidth - 1, "$title  $duration", if (selected) SELECTED_FG else TEXT, rowBg(selected, index), SGR.BOLD)
            val meta = listOfNotNull(
                entry.artistDisplay.takeIf { it.isNotBlank() && it != "-" },
                entry.album?.takeIf { it.isNotBlank() },
                entry.unavailableReason?.debugString()?.takeIf { it.isNotBlank() },
            ).joinToString(" | ").ifBlank { "-" }
            putText(graphics, row.x + 1, row.y + 1, textWidth - 1, meta, if (entry.unavailableReason == null) MUTED else ERROR, rowBg(selected, index))

            var actionX = row.right - actionWidth + 1
            actionX = drawRowButton(graphics, row, actionX, " Add ", BUTTON_BG) {
                selectedSearchIndex = actualIndex
                submitSearchResult(entry, TrackAddMode.NORMAL)
            }
            if (showPlayNow) {
                actionX = drawRowButton(graphics, row, actionX, " Now ", BUTTON_BG) {
                    selectedSearchIndex = actualIndex
                    submitSearchResult(entry, TrackAddMode.PLAY_NOW)
                }
            }
            if (showBlock && entry.directTrackId != null) {
                drawRowButton(graphics, row, actionX, " Block ", DANGER_BG) {
                    selectedSearchIndex = actualIndex
                    blockSelectionEntry(entry)
                }
            }
        }
    }

    private fun drawQueueRows(graphics: TextGraphics, rect: Rect) {
        val tracks = app.client.queueTracks
        if (rect.height <= 0) return
        if (tracks.isEmpty()) {
            putText(graphics, rect.x, rect.y, rect.width, "Queue is empty.", MUTED, PANEL_BG)
            return
        }

        val visibleRows = (rect.height / QUEUE_ROW_HEIGHT).coerceAtLeast(1)
        val start = scrollStart(selectedQueueIndex, visibleRows, tracks.size)
        val showDelete = rect.width >= 70
        val showBlock = rect.width >= 88
        val actionWidth = when {
            showBlock -> 24
            showDelete -> 16
            else -> 8
        }
        val textWidth = (rect.width - actionWidth - 1).coerceAtLeast(10)

        tracks.drop(start).take(visibleRows).forEachIndexed { index, track ->
            val actualIndex = start + index
            val row = Rect(rect.x, rect.y + index * QUEUE_ROW_HEIGHT, rect.width, QUEUE_ROW_HEIGHT)
            val selected = actualIndex == selectedQueueIndex
            fillRect(graphics, row, if (selected) SELECTED_BG else if (index % 2 == 0) ROW_BG else ROW_ALT_BG)
            addHit(row) {
                currentTab = Tab.QUEUE
                selectedQueueIndex = actualIndex
            }

            val title = "${actualIndex + 1}. ${track.title.ifBlank { track.id }}"
            putText(graphics, row.x + 1, row.y, textWidth - 1, title, if (selected) SELECTED_FG else TEXT, rowBg(selected, index), SGR.BOLD)
            val meta = listOfNotNull(
                track.artistDisplay.takeIf { it.isNotBlank() && it != "-" },
                track.submittedByUserName?.takeIf { it.isNotBlank() }?.let { "@$it" },
                sourceDisplayName(track.sourceId).takeIf { it.isNotBlank() },
            ).joinToString(" | ").ifBlank { "-" }
            putText(graphics, row.x + 1, row.y + 1, textWidth - 1, meta, MUTED, rowBg(selected, index))

            var actionX = row.right - actionWidth + 1
            actionX = drawRowButton(graphics, row, actionX, " Play ", BUTTON_BG) {
                selectedQueueIndex = actualIndex
                playSelectedQueueTrack()
            }
            if (showDelete) {
                actionX = drawRowButton(graphics, row, actionX, " Del ", DANGER_BG) {
                    selectedQueueIndex = actualIndex
                    removeQueueTrack(track)
                }
            }
            if (showBlock) {
                drawRowButton(graphics, row, actionX, " Block ", DANGER_BG) {
                    selectedQueueIndex = actualIndex
                    blockTrack(track)
                }
            }
        }
    }

    private fun drawRowButton(
        graphics: TextGraphics,
        row: Rect,
        x: Int,
        label: String,
        background: TextColor,
        action: () -> Unit,
    ): Int {
        val width = label.length.coerceAtMost((row.right - x + 1).coerceAtLeast(0))
        val rect = Rect(x, row.y, width, 1)
        if (rect.width > 0) {
            putText(graphics, rect.x, rect.y, rect.width, label, TEXT, background, SGR.BOLD)
            addHit(rect, action)
        }
        return x + label.length + 1
    }

    private fun drawPinnedCurrentTrack(graphics: TextGraphics, rect: Rect, track: TrackInfo) {
        fillRect(graphics, rect, PINNED_BG)
        putText(graphics, rect.x + 1, rect.y, rect.width - 2, "Playing: ${track.title.ifBlank { track.id }}", WARM, PINNED_BG, SGR.BOLD)
        putText(graphics, rect.x + 1, rect.y + 1, rect.width - 2, track.artistDisplay.ifBlank { "-" }, MUTED, PINNED_BG)
    }

    private fun drawVolumeOnlyControls(graphics: TextGraphics, rect: Rect, expanded: Boolean) {
        if (rect.width <= 0 || rect.height <= 0) return
        if (expanded && rect.height >= 2) {
            putText(graphics, rect.x, rect.y, rect.width, volumeLabel(), MUTED, PANEL_BG)
            drawVolumeBar(graphics, Rect(rect.x, rect.y + 1, rect.width, 1), interactive = true, inlineLabel = false)
        } else {
            drawVolumeBar(graphics, Rect(rect.x, rect.y, rect.width, 1), interactive = true, inlineLabel = true)
        }
    }

    private fun drawPlaybackControls(graphics: TextGraphics, rect: Rect, expanded: Boolean) {
        if (rect.width <= 0 || rect.height <= 0) return
        if (expanded && rect.height >= 5) {
            putText(graphics, rect.x, rect.y, rect.width, volumeLabel(), MUTED, PANEL_BG)
            drawVolumeBar(graphics, Rect(rect.x, rect.y + 1, rect.width, 1), interactive = true, inlineLabel = false)
            putText(graphics, rect.x, rect.y + 2, rect.width, progressLabel(), MUTED, PANEL_BG)
            drawPlaybackProgress(graphics, Rect(rect.x, rect.y + 3, rect.width, 1), interactive = true, inlineLabel = false)
            drawPlaybackButtons(graphics, Rect(rect.x, rect.y + 4, rect.width, 1))
        } else {
            drawVolumeBar(graphics, Rect(rect.x, rect.y, rect.width, 1), interactive = true, inlineLabel = true)
            if (rect.height >= 2) {
                drawPlaybackProgress(graphics, Rect(rect.x, rect.y + 1, rect.width, 1), interactive = true, inlineLabel = true)
            }
            if (rect.height >= 3) {
                drawPlaybackButtons(graphics, Rect(rect.x, rect.y + 2, rect.width, 1))
            }
        }
    }

    private fun drawVolumeBar(
        graphics: TextGraphics,
        rect: Rect,
        interactive: Boolean,
        inlineLabel: Boolean = true,
    ) {
        if (rect.width <= 0 || rect.height <= 0) return
        val percent = app.client.playbackService.effectiveVolumePercent
        val barRect = drawBar(
            graphics,
            rect,
            percent / 100f,
            VOLUME_BG,
            VOLUME_FG,
            inlineLabel = volumeLabel(percent).takeIf { inlineLabel },
        )
        if (interactive) {
            addHitAt(barRect) { x, _ -> beginDrag(DragTarget.VOLUME, barRect, x) }
        }
    }

    private fun drawPlaybackProgress(
        graphics: TextGraphics,
        rect: Rect,
        interactive: Boolean,
        inlineLabel: Boolean = true,
    ) {
        if (rect.width <= 0 || rect.height <= 0) return
        val ctx = app.client.currentContext
        val duration = ctx?.track?.durationMs ?: 0L
        val position = ctx?.let(app.client::currentPositionMs) ?: 0L
        val progress = seekPreviewProgress ?: if (duration > 0) {
            (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val barRect = drawBar(
            graphics,
            rect,
            progress,
            BAR_BG,
            if (ctx?.state is PlaybackState.Paused) PAUSED else ACCENT,
            inlineLabel = progressLabel(position, duration).takeIf { inlineLabel },
        )
        if (interactive && duration > 0) {
            addHitAt(barRect) { x, _ -> beginDrag(DragTarget.SEEK, barRect, x) }
        }
    }

    private fun drawPlaybackButtons(graphics: TextGraphics, rect: Rect) {
        if (rect.width <= 0) return
        val ctx = app.client.currentContext
        val playLabel = if (ctx?.state is PlaybackState.Playing) " Pause " else " Resume "
        var x = rect.x
        val buttons = listOf(
            ButtonSpec(playLabel, BUTTON_BG) { togglePause() },
            ButtonSpec(" Skip ", BUTTON_BG) { playbackControl(PlaybackAction.SKIP) },
            ButtonSpec(" Stop ", BUTTON_BG) { playbackControl(PlaybackAction.STOP) },
            ButtonSpec(" Block ", DANGER_BG) { blockActiveTrack() },
        )
        buttons.forEach { buttonSpec ->
            val label = buttonSpec.label
            val button = Rect(x, rect.y, label.length.coerceAtMost((rect.right - x + 1).coerceAtLeast(0)), 1)
            if (button.width > 0) {
                putText(graphics, button.x, button.y, button.width, label, TEXT, buttonSpec.background, SGR.BOLD)
                addHit(button, buttonSpec.action)
            }
            x += label.length + 1
        }
    }

    private fun drawPromptAndFooter(
        graphics: TextGraphics,
        width: Int,
        height: Int,
        footerStart: Int,
        helpLines: List<String>,
    ) {
        val prompt = promptMode
        if (prompt != null) {
            putText(
                graphics,
                0,
                footerStart,
                width,
                "${prompt.label}: $promptBuffer",
                PROMPT,
                FOOTER_BG,
                SGR.BOLD,
            )
        }
        helpLines.forEachIndexed { index, line ->
            putText(graphics, 0, height - helpLines.size + index, width, line, FOOTER_FG, FOOTER_BG)
        }
    }

    private fun drawPanel(graphics: TextGraphics, rect: Rect, title: String) {
        fillRect(graphics, rect, PANEL_BG)
        if (rect.width <= 0 || rect.height <= 0) return
        val active = title == currentTab.label || title == "Now Playing" && currentTab == Tab.NOW_PLAYING
        putText(
            graphics,
            rect.x,
            rect.y,
            rect.width,
            " $title ",
            if (active) TAB_SELECTED_FG else ACCENT,
            if (active) TAB_SELECTED_BG else PANEL_TITLE_BG,
            SGR.BOLD,
        )
    }

    private fun drawBar(
        graphics: TextGraphics,
        rect: Rect,
        progress: Float,
        background: TextColor,
        foreground: TextColor,
        inlineLabel: String? = null,
    ): Rect {
        val filled = (rect.width * progress.coerceIn(0f, 1f)).roundToInt().coerceIn(0, rect.width)
        fillRect(graphics, rect, background)
        if (filled > 0) {
            fillRect(graphics, Rect(rect.x, rect.y, filled, rect.height), foreground)
        }
        if (inlineLabel != null) {
            drawInlineBarLabel(graphics, rect, inlineLabel, filled, background, foreground)
        }
        return rect
    }

    private fun drawInlineBarLabel(
        graphics: TextGraphics,
        rect: Rect,
        label: String,
        filled: Int,
        background: TextColor,
        foreground: TextColor,
    ) {
        val text = TerminalTextUtils.fitString(" ${label.sanitizeForTerminal()} ", rect.width)
        text.forEachIndexed { index, char ->
            if (index >= rect.width) return
            val inFilledRegion = index < filled
            graphics.setCharacter(
                rect.x + index,
                rect.y,
                TextCharacter.fromCharacter(
                    char,
                    if (inFilledRegion) BAR_LABEL_ON_FILL else TEXT,
                    if (inFilledRegion) foreground else background,
                    SGR.BOLD,
                )[0],
            )
        }
    }

    private fun fillRect(graphics: TextGraphics, rect: Rect, background: TextColor) {
        if (rect.width <= 0 || rect.height <= 0) return
        val character = TextCharacter.fromCharacter(' ', TEXT, background)[0]
        for (row in 0 until rect.height) {
            for (col in 0 until rect.width) {
                graphics.setCharacter(rect.x + col, rect.y + row, character)
            }
        }
    }

    private fun putText(
        graphics: TextGraphics,
        x: Int,
        y: Int,
        width: Int,
        text: String,
        color: TextColor,
        background: TextColor = TextColor.ANSI.DEFAULT,
        modifier: SGR? = null,
    ) {
        if (width <= 0 || y < 0) return
        graphics.foregroundColor = color
        graphics.backgroundColor = background
        val safe = fitAndPadColumns(text, width)
        if (modifier == null) {
            graphics.putString(x, y, safe)
        } else {
            graphics.putString(x, y, safe, modifier)
        }
    }

    private fun fitAndPadColumns(text: String, width: Int): String {
        if (width <= 0) return ""
        val fitted = TerminalTextUtils.fitString(text.sanitizeForTerminal(), width)
        val padding = (width - columnWidth(fitted)).coerceAtLeast(0)
        return fitted + " ".repeat(padding)
    }

    private fun columnWidth(text: String): Int =
        TerminalTextUtils.getColumnWidth(text.sanitizeForTerminal())

    private fun volumeLabel(percent: Int = app.client.playbackService.effectiveVolumePercent): String =
        "Volume $percent%"

    private fun progressLabel(): String {
        val ctx = app.client.currentContext
        val duration = ctx?.track?.durationMs ?: 0L
        val position = ctx?.let(app.client::currentPositionMs) ?: 0L
        return progressLabel(position, duration)
    }

    private fun progressLabel(positionMs: Long, durationMs: Long): String =
        "Progress ${formatTime(positionMs)} / ${formatTime(durationMs)}"

    private fun inlineLyricRows(track: TrackInfo, positionMs: Long): List<LyricDisplayRow> {
        val primary = parseLyrics(track.lyricLrc)
            ?.lineAt(positionMs)
            ?.text
            ?.takeIf { it.isNotBlank() }
        val secondary = parseLyrics(track.secondaryLyricLrc)
            ?.lineAt(positionMs)
            ?.text
            ?.takeIf { it.isNotBlank() }
        return buildList {
            if (primary != null) {
                add(LyricDisplayRow(primary, LYRIC, SGR.BOLD))
            }
            if (secondary != null && secondary != primary) {
                add(LyricDisplayRow(secondary, if (primary == null) LYRIC else LYRIC_SECONDARY))
            }
        }
    }

    private fun secondaryLyricTextAt(primaryLyrics: ParsedLyrics, secondaryLyrics: ParsedLyrics?, primaryStartMs: Long): String? =
        secondaryLyrics
            ?.lineAt(primaryStartMs + primaryLyrics.offsetMs)
            ?.text
            ?.takeIf { it.isNotBlank() }

    private fun String.sanitizeForTerminal(): String =
        replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')

    private fun clearVirtualFrame(graphics: TextGraphics, width: Int, height: Int) {
        fillRect(graphics, Rect(0, 0, width, height), TextColor.ANSI.DEFAULT)
    }

    private fun bottomRect(rect: Rect, height: Int): Rect {
        val actualHeight = height.coerceIn(0, rect.height)
        return Rect(rect.x, rect.bottom - actualHeight + 1, rect.width, actualHeight)
    }

    private fun addHit(rect: Rect, action: () -> Unit) {
        if (rect.width > 0 && rect.height > 0) {
            nextHitRegions += HitRegion(rect) { _, _ -> action() }
        }
    }

    private fun addHitAt(rect: Rect, action: (Int, Int) -> Unit) {
        if (rect.width > 0 && rect.height > 0) {
            nextHitRegions += HitRegion(rect, activateOnPress = true, onClick = action)
        }
    }

    private fun rowBg(selected: Boolean, index: Int): TextColor =
        if (selected) SELECTED_BG else if (index % 2 == 0) ROW_BG else ROW_ALT_BG

    private fun coverWidthFor(rect: Rect, compact: Boolean): Int {
        if (options.coverMode == CoverMode.OFF) return 0
        if (rect.height < 14 || rect.width < 28) return 0
        val maxByHeight = ((rect.height - 8).coerceAtLeast(0)) * 2
        val maxByWidth = if (compact || rect.width < 70) rect.width - 4 else rect.width / 3
        return minOf(30, maxByHeight, maxByWidth).coerceAtLeast(0).let { width ->
            if (width >= 12) width else 0
        }
    }

    private fun searchableSources() =
        app.client.sourceCatalog?.sources?.filter { it.searchable }.orEmpty()

    private fun currentSearchSourceId(): String? {
        val sources = searchableSources()
        if (sources.isEmpty()) {
            selectedSearchSourceId = null
            return null
        }
        val validIds = sources.mapTo(linkedSetOf()) { it.id }
        selectedSearchSourceId = sequenceOf(
            selectedSearchSourceId,
            app.client.sourceCatalog?.defaultSourceId?.takeIf { it.isNotBlank() },
            sources.firstOrNull()?.id,
        ).filterNotNull().firstOrNull { it in validIds }
        return selectedSearchSourceId
    }

    private fun currentSearchSourceName(): String =
        currentSearchSourceId()?.let(::sourceDisplayName).orEmpty()

    private fun sourceDisplayName(sourceId: String?): String {
        val id = sourceId?.takeIf { it.isNotBlank() } ?: return ""
        return app.client.sourceCatalog?.sources?.firstOrNull { it.id == id }?.displayName ?: id
    }

    private fun playbackStateLabel(state: PlaybackState?): String =
        when (state) {
            is PlaybackState.Playing -> "playing"
            is PlaybackState.Paused -> "paused"
            PlaybackState.Stopped, null -> "stopped"
            else -> "unknown"
        }

    private fun helpLines(width: Int): List<String> {
        val commands = listOf(
            "1/2/3 tabs",
            "/ search",
            "u URL",
            "enter add/play",
            "p play now",
            "b block",
            "space pause",
            "n skip",
            "s stop",
            "+/- volume",
            "o source",
            "m more",
            "r refresh",
            "x remove",
            "C clear",
            "j/k move",
            "c reload",
            "q quit",
        )
        return fitHelpCommands(commands, width, maxHelpLines(width))
    }

    private fun maxHelpLines(width: Int): Int =
        when {
            width >= 96 -> 2
            width >= 52 -> 3
            else -> 4
        }

    private fun fitHelpCommands(commands: List<String>, width: Int, maxLines: Int): List<String> {
        if (width <= 0 || maxLines <= 0) return emptyList()
        val mandatory = setOf("1/2/3 tabs", "/ search", "enter add/play", "space pause", "q quit")
        val fittedCommands = commands.toMutableList()
        var lines = packHelpCommands(fittedCommands, width)
        while (lines.size > maxLines && fittedCommands.any { it !in mandatory }) {
            val index = fittedCommands.indexOfLast { it !in mandatory }
            fittedCommands.removeAt(index)
            lines = packHelpCommands(fittedCommands, width)
        }
        return lines.take(maxLines)
    }

    private fun packHelpCommands(commands: List<String>, width: Int): List<String> {
        val lines = mutableListOf<String>()
        var line = ""
        commands.forEach { command ->
            val candidate = if (line.isEmpty()) command else "$line | $command"
            if (line.isNotEmpty() && TerminalTextUtils.getColumnWidth(candidate) > width) {
                lines += TerminalTextUtils.fitString(line, width)
                line = command
            } else {
                line = candidate
            }
        }
        if (line.isNotEmpty()) {
            lines += TerminalTextUtils.fitString(line, width)
        }
        return lines
    }

    private fun scrollStart(index: Int, visibleRows: Int, total: Int): Int {
        if (visibleRows <= 0 || total <= visibleRows) return 0
        return index.coerceIn(0, total - 1)
            .let { selected -> (selected - visibleRows + 1).coerceAtLeast(0).coerceAtMost(total - visibleRows) }
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0) return "--:--"
        val seconds = ms / 1_000L
        return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    }

    private fun Int.floorMod(divisor: Int): Int =
        ((this % divisor) + divisor) % divisor

    private fun Int.coerceSelection(size: Int): Int =
        if (size <= 0) 0 else coerceIn(0, size - 1)

    private fun drawableColumns(terminalColumns: Int): Int =
        (terminalColumns - LAST_COLUMN_WRAP_GUARD).coerceAtLeast(0)

    companion object {
        fun createTerminal(terminalMode: TerminalMode, mouseMode: MouseMode = MouseMode.AUTO): Terminal {
            val textFactory = newTerminalFactory(mouseMode).setForceTextTerminal(true)
            return when (terminalMode) {
                TerminalMode.TEXT -> createTextTerminal(textFactory, mouseMode)
                TerminalMode.SWING -> newTerminalFactory(mouseMode).createTerminalEmulator()
                TerminalMode.AUTO -> runCatching {
                    createTextTerminal(textFactory, mouseMode)
                }.getOrElse { textError ->
                    if (isAwtHeadless()) {
                        throw textError.asTerminalUnavailable()
                    }
                    newTerminalFactory(mouseMode).createTerminalEmulator()
                }
            }
        }

        private fun createTextTerminal(factory: DefaultTerminalFactory, mouseMode: MouseMode): Terminal =
            try {
                if (isOperatingSystemWindows()) {
                    JLineTextTerminal.open(mouseMode)
                } else {
                    factory.createTerminal()
                }
            } catch (e: Throwable) {
                throw e.asTerminalUnavailable()
            }

        private fun newTerminalFactory(mouseMode: MouseMode): DefaultTerminalFactory =
            DefaultTerminalFactory()
                .setInputTimeout(50)
                .setTerminalEmulatorTitle("MoeMusic Terminal")
                .apply {
                    if (mouseMode != MouseMode.OFF) {
                        setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE_DRAG)
                    }
                }

        private fun terminalUnavailable(cause: Throwable): TerminalUnavailableException =
            TerminalUnavailableException(
                buildString {
                    appendLine("MoeMusic terminal could not open a text terminal.")
                    if (isOperatingSystemWindows()) {
                        appendLine("A Windows console session was not available to the text terminal backend.")
                        appendLine()
                        appendLine("Recommended:")
                        appendLine("  gradlew.bat installDist")
                        appendLine("  build\\install\\moemusic-terminal\\bin\\moemusic-terminal.bat")
                        appendLine()
                        appendLine("Alternatives:")
                        appendLine("  Run --terminal text from Windows Terminal, PowerShell, or cmd.")
                        appendLine("  Use --terminal swing when launching from a detached IDE/Gradle process.")
                    } else {
                        appendLine("Lanterna needs a controlling TTY for its Unix backend, but this process has none.")
                        appendLine()
                        appendLine("Recommended:")
                        appendLine("  ./gradlew -p . installDist")
                        appendLine("  ./build/install/moemusic-terminal/bin/moemusic-terminal")
                        appendLine()
                        appendLine("Alternatives:")
                        appendLine("  Use --terminal swing on desktop systems.")
                        appendLine("  Use --terminal text only when running from a real terminal, not a detached Gradle/IDE process.")
                    }
                    append("Cause: ")
                    append(cause.message ?: cause.javaClass.simpleName)
                },
                cause,
            )

        private fun Throwable.asTerminalUnavailable(): TerminalUnavailableException =
            this as? TerminalUnavailableException ?: terminalUnavailable(this)

        private fun isAwtHeadless(): Boolean =
            runCatching { GraphicsEnvironment.isHeadless() }.getOrDefault(true)

        private fun isOperatingSystemWindows(): Boolean =
            System.getProperty("os.name").orEmpty().lowercase().startsWith("windows")

        private const val WIDE_LAYOUT_MIN_WIDTH = 112
        private const val SEARCH_ROW_HEIGHT = 2
        private const val QUEUE_ROW_HEIGHT = 2
        private const val LEFT_MOUSE_BUTTON = 1
        private const val MOUSE_SUPPRESSION_NANOS = 350_000_000L
        private const val SEARCH_PAGE_SIZE = 40
        private const val SEARCH_PREFETCH_THRESHOLD = 6
        private const val EXPANDED_CONTROL_MIN_HEIGHT = 12
        private const val LAST_COLUMN_WRAP_GUARD = 0 // 1

        private val TEXT = TextColor.RGB(234, 237, 243)
        private val BAR_LABEL_ON_FILL = TextColor.RGB(8, 12, 18)
        private val MUTED = TextColor.RGB(158, 166, 178)
        private val HEADER_FG = TextColor.RGB(246, 248, 252)
        private val HEADER_BG = TextColor.RGB(30, 37, 49)
        private val FOOTER_FG = TextColor.RGB(190, 198, 210)
        private val FOOTER_BG = TextColor.RGB(24, 28, 35)
        private val TAB_FG = TextColor.RGB(180, 190, 204)
        private val TAB_BG = TextColor.RGB(18, 20, 26)
        private val TAB_SELECTED_FG = TextColor.RGB(255, 255, 255)
        private val TAB_SELECTED_BG = TextColor.RGB(39, 83, 105)
        private val PANEL_BG = TextColor.RGB(15, 17, 22)
        private val PANEL_TITLE_BG = TextColor.RGB(25, 29, 38)
        private val ROW_BG = TextColor.RGB(22, 25, 32)
        private val ROW_ALT_BG = TextColor.RGB(27, 31, 40)
        private val SELECTED_BG = TextColor.RGB(49, 62, 82)
        private val SELECTED_FG = TextColor.RGB(255, 255, 255)
        private val PINNED_BG = TextColor.RGB(46, 39, 20)
        private val BUTTON_BG = TextColor.RGB(38, 70, 83)
        private val DANGER_BG = TextColor.RGB(100, 44, 50)
        private val BAR_BG = TextColor.RGB(51, 57, 70)
        private val VOLUME_BG = TextColor.RGB(40, 49, 64)
        private val VOLUME_FG = TextColor.RGB(86, 160, 211)
        private val ACCENT = TextColor.RGB(61, 185, 129)
        private val PAUSED = TextColor.RGB(229, 190, 92)
        private val WARM = TextColor.RGB(222, 184, 100)
        private val SOURCE = TextColor.RGB(97, 201, 176)
        private val LYRIC = TextColor.RGB(125, 218, 149)
        private val LYRIC_SECONDARY = TextColor.RGB(151, 206, 226)
        private val ERROR = TextColor.RGB(245, 104, 104)
        private val PROMPT = TextColor.RGB(135, 213, 168)
    }
}
