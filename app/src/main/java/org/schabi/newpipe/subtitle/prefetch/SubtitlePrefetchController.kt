/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.prefetch

import android.content.Context
import android.content.SharedPreferences
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.Tracks
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.player.Player
import org.schabi.newpipe.player.helper.PlayerHelper
import org.schabi.newpipe.subtitle.ContextualTranslationOutcome
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.SubtitleTranslationPreferences
import org.schabi.newpipe.subtitle.SubtitleTranslationProtocol
import org.schabi.newpipe.subtitle.SubtitleTranslationRequest
import org.schabi.newpipe.subtitle.SubtitleTranslationService
import org.schabi.newpipe.subtitle.TranslationException
import org.schabi.newpipe.subtitle.TranslationFailure
import org.schabi.newpipe.subtitle.TranslationGlossaryTerm
import org.schabi.newpipe.subtitle.TranslationProvider
import org.schabi.newpipe.subtitle.TranslationStrategy
import org.schabi.newpipe.subtitle.TranslationTarget
import org.schabi.newpipe.subtitle.cache.CachedTimeline
import org.schabi.newpipe.subtitle.cache.CachedTranslation
import org.schabi.newpipe.subtitle.cache.SubtitleCacheKeys
import org.schabi.newpipe.subtitle.cache.SubtitleCacheScope
import org.schabi.newpipe.subtitle.cache.SubtitleTranslationRepository
import org.schabi.newpipe.subtitle.ondevice.OnDeviceModelProfile
import org.schabi.newpipe.subtitle.ondevice.OnDeviceRuntime
import org.schabi.newpipe.subtitle.timeline.SubtitleCue
import org.schabi.newpipe.subtitle.timeline.SubtitleLoadException
import org.schabi.newpipe.subtitle.timeline.SubtitleTimelineLoader
import org.schabi.newpipe.subtitle.timeline.SubtitleTrackDescriptor

/**
 * Player-owned pre-translation controller.
 *
 * It is deliberately attached to [Player] rather than to a player UI: inflating a different UI
 * (main / popup / audio) destroys and recreates the overlay, but the pre-translation session and
 * its in-flight inference must survive that. A light main-thread poller snapshots the selected
 * track, position, speed and settings. A worker coroutine handles timeline loading, persistent
 * cache lookup, model fingerprinting and one-at-a-time translation.
 *
 * Scheduling rules:
 *  - only the currently selected text track of the current video is prefetched;
 *  - a hard change (video/track/target model/glossary/prefetch setting) restarts the session and
 *    cancels its in-flight request; cue display changes and seeks never cancel an active request;
 *  - seeks only change what the next [SubtitlePrefetchPlanner.selectBatch] call selects;
 *  - when the target buffer is contiguous and full the worker sleeps (no busy inference); a
 *    paused player keeps filling if [SubtitleTranslationConfig.prefetchContinueWhenPaused];
 *  - live/non-progressive tracks or a failed timeline load switch to `FALLBACK` so the overlay can
 *    use its queued real-time path (unless fallback is disabled).
 */
class SubtitlePrefetchController @JvmOverloads constructor(
    context: Context,
    private val player: Player,
    private val repository: SubtitleTranslationRepository = SubtitleTranslationRepository.get(context),
    private val service: SubtitleTranslationService = SubtitleTranslationService(),
    private val timelineLoader: SubtitleTimelineLoader = SubtitleTimelineLoader(),
    private val identityResolver: PrefetchModelIdentityResolver = PrefetchModelIdentityResolver(
        context.applicationContext
    )
) {
    private val appContext = context.applicationContext
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val state = kotlinx.coroutines.flow.MutableStateFlow(SubtitlePrefetchUiState())
    val uiState: kotlinx.coroutines.flow.StateFlow<SubtitlePrefetchUiState> = state

    @Volatile
    private var cachedConfig: SubtitleTranslationConfig = SubtitleTranslationPreferences.load(appContext)

    private val preferences = appContext.getSharedPreferences(
        SubtitleTranslationPreferences.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            cachedConfig = SubtitleTranslationPreferences.load(appContext)
        }

    @Volatile
    private var playbackSignal: PlaybackSignal? = null

    @Volatile
    private var workerJob: Job? = null

    @Volatile
    private var activeHardKey: String? = null

    @Volatile
    private var displayState: DisplayState? = null

    @Volatile
    private var retryNonce: Long = 0L

    init {
        OnDeviceRuntime.initialize(appContext)
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        mainScope.launch { pollLoop() }
    }

    /** Translation text for the cue at [positionMs], only when a prefetched timeline is active. */
    fun displayAt(positionMs: Long): PrefetchCueDisplay? {
        val state = displayState ?: return null
        val cueIndex = SubtitlePrefetchPlanner.activeCueIndex(state.cues, positionMs) ?: return null
        val cue = state.cues[cueIndex]
        val translation = state.translations[cue.index]
        return PrefetchCueDisplay(
            cueIndex = cue.index,
            originalText = cue.text,
            translation = translation,
            buffered = translation != null
        )
    }

    /** Restart the current session (used by an explicit retry tap in the caption card). */
    fun retryCurrent() {
        retryNonce++
        activeHardKey = null
    }

    /** Returns whether the active session has a prefetched timeline (vs. real-time fallback). */
    fun hasPrefetchedTimeline(): Boolean = displayState != null

    fun destroy() {
        mainScope.cancel()
        workerJob?.cancel()
        workerJob = null
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        displayState = null
        activeHardKey = null
    }

    // ---------------------------------------------------------------------------------------
    // Main-thread poller
    // ---------------------------------------------------------------------------------------

    private suspend fun pollLoop() {
        while (currentCoroutineContext().isActive) {
            val config = cachedConfig
            val signal = try {
                buildPlaybackSignal(config)
            } catch (_: Exception) {
                null
            }
            playbackSignal = signal
            val hard = if (signal != null && config.enabled && config.isUsable()) {
                hardKey(signal, config)
            } else {
                null
            }
            if (hard != activeHardKey) {
                activeHardKey = hard
                workerJob?.cancel()
                workerJob = null
                displayState = null
                if (hard == null) {
                    publish(SubtitlePrefetchUiState())
                } else if (signal != null) {
                    workerJob = mainScope.launch(Dispatchers.Default) {
                        runSession(signal, config, hard)
                    }
                }
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private fun buildPlaybackSignal(config: SubtitleTranslationConfig): PlaybackSignal? {
        if (player.exoPlayerIsNull()) {
            return null
        }
        val exo = player.exoPlayer
        val info: StreamInfo = player.currentStreamInfo.orElse(null) ?: return null
        val selectedFormat: Format = selectedTextFormat(exo.currentTracks) ?: return null
        val trackIndex = resolveTrackIndex(info, selectedFormat) ?: return null
        val subtitle = info.subtitles?.getOrNull(trackIndex) ?: return null
        val format = subtitle.format ?: return null
        val suffix = format.suffix?.lowercase(Locale.ROOT).orEmpty()
        val mimeType = format.mimeType.orEmpty()
        val supported = suffix in SUPPORTED_SUBTITLE_SUFFIXES ||
            mimeType in SUPPORTED_SUBTITLE_MIME_TYPES
        val descriptor = try {
            SubtitleTrackDescriptor.from(info, trackIndex)
        } catch (_: Exception) {
            return null
        }
        val contentUrl = subtitle.content.orEmpty()
        val live = info.streamType == StreamType.LIVE_STREAM ||
            info.streamType == StreamType.AUDIO_LIVE_STREAM
        return PlaybackSignal(
            descriptor = descriptor,
            contentUrl = contentUrl,
            supported = supported && contentUrl.isNotBlank(),
            live = live,
            positionMs = exo.currentPosition.coerceAtLeast(0L),
            speed = exo.playbackParameters.speed,
            isPlaying = exo.isPlaying,
            audioOnly = player.isAudioOnly,
            retryNonce = retryNonce,
            prefetchEnabled = config.prefetchEnabled,
            fallbackRealtime = config.prefetchFallbackRealtime
        )
    }

    private fun selectedTextFormat(tracks: Tracks): Format? {
        try {
            if (player.trackSelector.parameters.getRendererDisabled(player.captionRendererIndex)) {
                return null
            }
        } catch (_: Exception) {
            // If the track selector does not expose the parameter, fall through to the selected
            // text group check below.
        }
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT || !group.isSelected) {
                continue
            }
            val mediaTrackGroup = group.mediaTrackGroup
            if (mediaTrackGroup.length > 0) {
                return mediaTrackGroup.getFormat(0)
            }
        }
        return null
    }

    private fun resolveTrackIndex(info: StreamInfo, selected: Format): Int? {
        val subtitles = info.subtitles ?: return null
        if (subtitles.isEmpty()) {
            return null
        }
        SubtitleTrackDescriptor.parseTrackIndex(selected.id)?.let { index ->
            if (index in subtitles.indices) {
                return index
            }
        }
        // Backward-compatible fallback for players/tracks created before stable Format ids were
        // attached: match the same attributes the UI put into SubtitleConfiguration.
        val selectedMime = selected.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
        val selectedLanguage = selected.language
        val selectedAuto =
            (selected.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0
        var fallback: Int? = null
        for ((index, subtitle) in subtitles.withIndex()) {
            val format = subtitle.format ?: continue
            val mimeMatches = format.mimeType.orEmpty().lowercase(Locale.ROOT) == selectedMime
            if (!mimeMatches) {
                continue
            }
            val language = try {
                PlayerHelper.captionLanguageOf(appContext, subtitle)
            } catch (_: Exception) {
                subtitle.displayLanguageName
            }
            if (selectedLanguage != null && language != selectedLanguage) {
                continue
            }
            if (subtitle.isAutoGenerated == selectedAuto) {
                return index
            }
            if (fallback == null) {
                fallback = index
            }
        }
        return fallback
    }

    private fun hardKey(signal: PlaybackSignal, config: SubtitleTranslationConfig): String {
        return listOf(
            signal.descriptor.videoKey,
            signal.descriptor.trackKey,
            signal.descriptor.trackIndex.toString(),
            signal.supported.toString(),
            signal.live.toString(),
            signal.retryNonce.toString(),
            config.provider.id,
            config.targetLanguage,
            config.activeBaseUrl(),
            config.activeModel(),
            config.onDeviceContextSize.toString(),
            config.onDeviceThreads.toString(),
            config.glossary,
            identityResolver.quickStamp(config),
            config.prefetchEnabled.toString(),
            config.prefetchFallbackRealtime.toString()
        ).joinToString("|")
    }

    private fun publish(ui: SubtitlePrefetchUiState) {
        state.value = ui
    }

    // ---------------------------------------------------------------------------------------
    // Worker
    // ---------------------------------------------------------------------------------------

    private suspend fun runSession(
        signal: PlaybackSignal,
        initialConfig: SubtitleTranslationConfig,
        hard: String
    ) {
        val descriptor = signal.descriptor
        val sessionId = sessionCounter.incrementAndGet()
        val selected = uiState.value.copy(
            sessionId = sessionId,
            provider = initialConfig.provider,
            selectedTrackIndex = descriptor.trackIndex,
            phase = PrefetchPhase.LOADING_MODEL
        )
        publish(selected)

        if (signal.live || !signal.supported) {
            if (signal.live || signal.fallbackRealtime) {
                publish(
                    selected.copy(
                        phase = PrefetchPhase.FALLBACK,
                        fallbackRealtime = true,
                        prefetchActive = false,
                        targetBufferMs = 0L
                    )
                )
            } else {
                publish(selected.copy(phase = PrefetchPhase.ERROR))
            }
            return
        }

        if (!initialConfig.prefetchEnabled) {
            publish(
                selected.copy(
                    phase = PrefetchPhase.FALLBACK,
                    fallbackRealtime = true,
                    prefetchActive = false
                )
            )
            return
        }

        val glossary = SubtitleTranslationRequest.parseGlossary(initialConfig.glossary)
        val glossaryVersion = glossaryVersion(glossary)
        val modelIdentity = try {
            withContext(Dispatchers.IO) { identityResolver.resolve(initialConfig) }
        } catch (_: Exception) {
            PrefetchModelIdentity(initialConfig.activeModel(), "", "error")
        }
        val strategy = resolveStrategy(initialConfig)
        val promptVersion = when (strategy) {
            TranslationStrategy.DEDICATED_MT -> PROMPT_VERSION_DEDICATED_MT
            else -> SubtitleTranslationProtocol.CONTEXT_PROMPT_VERSION
        }
        val contextVersion = SubtitleCacheKeys.CONTEXT_VERSION
        val scope = try {
            SubtitleCacheScope.create(
                serviceId = descriptor.serviceId,
                videoId = descriptor.videoId,
                trackKey = descriptor.trackKey,
                trackLanguage = descriptor.languageTag.ifBlank { descriptor.displayName },
                targetLanguage = initialConfig.targetLanguage,
                provider = initialConfig.provider.id,
                modelId = modelIdentity.modelId,
                modelVersion = modelIdentity.modelVersion,
                modelFingerprint = modelIdentity.modelFingerprint,
                videoUrl = descriptor.videoUrl,
                videoTitle = descriptor.videoTitle,
                videoKey = descriptor.videoKey,
                autoGenerated = descriptor.autoGenerated,
                format = descriptor.formatSuffix,
                promptVersion = promptVersion,
                strategyVersion = strategy.id,
                contextVersion = contextVersion
            )
        } catch (_: Exception) {
            publish(selected.copy(phase = PrefetchPhase.ERROR))
            return
        }

        publish(selected.copy(phase = PrefetchPhase.LOADING_TIMELINE))
        val cues: List<SubtitleCue> = try {
            loadTimeline(descriptor, signal.contentUrl, scope)
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (_: Exception) {
            null
        } ?: run {
            if (signal.fallbackRealtime) {
                publish(
                    selected.copy(
                        phase = PrefetchPhase.FALLBACK,
                        fallbackRealtime = true,
                        prefetchActive = false,
                        targetBufferMs = 0L
                    )
                )
            } else {
                publish(selected.copy(phase = PrefetchPhase.ERROR))
            }
            return
        }

        if (cues.isEmpty()) {
            if (signal.fallbackRealtime) {
                publish(
                    selected.copy(
                        phase = PrefetchPhase.FALLBACK,
                        fallbackRealtime = true,
                        prefetchActive = false
                    )
                )
            } else {
                publish(selected.copy(phase = PrefetchPhase.ERROR))
            }
            return
        }

        val expectedCacheKeys = HashMap<Int, String>(cues.size)
        val contextHashes = HashMap<Int, String>(cues.size)
        for (cue in cues) {
            val context = SubtitlePrefetchPlanner.contextAround(cues, cue.index)
            val contextHash = SubtitleCacheKeys.contextHash(
                contextVersion = contextVersion,
                previousTexts = context.before,
                nextTexts = context.after,
                title = descriptor.videoTitle,
                glossaryVersion = glossaryVersion
            )
            contextHashes[cue.index] = contextHash
            expectedCacheKeys[cue.index] = SubtitleCacheKeys.cacheKey(
                scopeKey = scope.scopeKey,
                cueIndex = cue.index,
                startMs = cue.startMs,
                endMs = cue.endMs,
                originalHash = SubtitleCacheKeys.originalHash(cue.text),
                contextHash = contextHash,
                cueGroupHash = ""
            )
        }

        val translations = HashMap<Int, String>()
        try {
            val stored = withContext(Dispatchers.IO) { repository.loadEntries(scope.scopeKey) }
            val validKeys = expectedCacheKeys.values.toSet()
            for ((key, entry) in stored) {
                if (key in validKeys && entry.cueIndex in expectedCacheKeys) {
                    translations[entry.cueIndex] = entry.translatedText
                }
            }
            withContext(Dispatchers.IO) { repository.trim(protectScopeKey = scope.scopeKey) }
        } catch (_: Exception) {
            // A cache failure must not prevent fresh translation.
        }
        displayState = DisplayState(cues, HashMap(translations))
        val initialTargetMs = SubtitlePrefetchPlanner.targetBufferMs(
            initialConfig.prefetchBufferMode,
            signal.speed,
            null
        )
        publish(
            selected.copy(
                phase = PrefetchPhase.PREFETCHING,
                totalCues = cues.size,
                translatedCues = translations.size,
                bufferedAheadMs = SubtitlePrefetchPlanner.bufferedAheadMs(
                    cues,
                    translations.keys,
                    signal.positionMs
                ),
                targetBufferMs = initialTargetMs,
                prefetchActive = true,
                fallbackRealtime = false
            )
        )

        var measuredThroughput: Double? = null
        val failedIndexes = HashSet<Int>()
        var consecutiveErrors = 0
        var persistedSinceTrim = 0

        while (currentCoroutineContext().isActive) {
            val currentSignal = playbackSignal ?: break
            if (currentSignal.retryNonce != signal.retryNonce) break
            val config = cachedConfig
            if (!config.enabled) break
            val position = currentSignal.positionMs
            val speed = currentSignal.speed
            val targetBufferMs = SubtitlePrefetchPlanner.targetBufferMs(
                config.prefetchBufferMode,
                speed,
                measuredThroughput
            )
            val translatedIndexes = translations.keys.toSet()
            val buffered = SubtitlePrefetchPlanner.bufferedAheadMs(cues, translatedIndexes, position)
            publish(
                state.value.copy(
                    phase = if (buffered >= targetBufferMs) {
                        PrefetchPhase.BUFFERED
                    } else {
                        PrefetchPhase.PREFETCHING
                    },
                    totalCues = cues.size,
                    translatedCues = translations.size,
                    bufferedAheadMs = buffered,
                    targetBufferMs = targetBufferMs,
                    prefetchActive = true,
                    fallbackRealtime = false
                )
            )

            val pausedAndShouldStop = !currentSignal.isPlaying &&
                !config.prefetchContinueWhenPaused
            val audioOnly = currentSignal.audioOnly
            val targetReached = buffered >= targetBufferMs
            if (audioOnly || pausedAndShouldStop || targetReached) {
                delay(LOOP_IDLE_MS)
                continue
            }

            val maxBatch = batchSizeFor(config, strategy)
            val selectedBatch = SubtitlePrefetchPlanner.selectBatch(
                cues = cues,
                translatedIndexes = translatedIndexes + failedIndexes,
                inFlightIndexes = emptySet(),
                positionMs = position,
                windowEndMs = position + targetBufferMs,
                maxBatch = maxBatch
            )
            if (selectedBatch.isEmpty()) {
                delay(LOOP_IDLE_MS)
                continue
            }

            val targets = mutableListOf<SubtitleCue>()
            var chars = 0
            for (cue in selectedBatch) {
                if (targets.isNotEmpty() && chars + cue.text.length > MAX_BATCH_CHARS) {
                    break
                }
                targets.add(cue)
                chars += cue.text.length
            }

            val batchStarted = System.nanoTime()
            val collected = LinkedHashMap<Int, String>()
            var pending: List<SubtitleCue> = targets
            var attempts = 0
            var lastFailure: TranslationFailure? = null
            while (pending.isNotEmpty() && attempts < MAX_BATCH_ATTEMPTS) {
                attempts++
                try {
                    val outcome = translateCues(
                        config = config,
                        descriptor = descriptor,
                        cues = cues,
                        targets = pending,
                        glossary = glossary,
                        glossaryVersion = glossaryVersion,
                        contextVersion = contextVersion,
                        strategy = strategy,
                        promptVersion = promptVersion
                    )
                    for ((id, text) in outcome.translations) {
                        if (pending.any { it.index == id } && text.isNotBlank()) {
                            collected[id] = text
                        }
                    }
                    val missing = pending.filter { it.index !in collected }
                    if (missing.isEmpty()) {
                        lastFailure = null
                        break
                    }
                    pending = missing
                    lastFailure = TranslationFailure.INVALID_RESPONSE
                    if (attempts < MAX_BATCH_ATTEMPTS) {
                        delay(RETRY_DELAY_MS)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TranslationException) {
                    lastFailure = e.failure
                    if (attempts < MAX_BATCH_ATTEMPTS) {
                        delay(RETRY_DELAY_MS)
                    }
                } catch (_: Exception) {
                    lastFailure = TranslationFailure.UNKNOWN
                    if (attempts < MAX_BATCH_ATTEMPTS) {
                        delay(RETRY_DELAY_MS)
                    }
                }
            }

            if (collected.isNotEmpty()) {
                val wallMs = (System.nanoTime() - batchStarted) / 1_000_000L
                val mediaMs = targets.filter { it.index in collected }.sumOf { it.durationMs }
                SubtitlePrefetchPlanner.sanitizeThroughput(mediaMs, wallMs)?.let { sample ->
                    measuredThroughput = SubtitlePrefetchPlanner.smoothThroughput(
                        measuredThroughput,
                        sample
                    )
                }
                val entries = collected.mapNotNull { (cueIndex, translation) ->
                    val cue = cues.getOrNull(cueIndex) ?: return@mapNotNull null
                    val contextHash = contextHashes[cue.index] ?: return@mapNotNull null
                    val entry = CachedTranslation.create(
                        scopeKey = scope.scopeKey,
                        cueIndex = cue.index,
                        startMs = cue.startMs,
                        endMs = cue.endMs,
                        originalText = cue.text,
                        translatedText = translation,
                        contextHash = contextHash
                    )
                    if (entry.cacheKey == expectedCacheKeys[cue.index]) entry else null
                }
                if (entries.isNotEmpty()) {
                    try {
                        withContext(Dispatchers.IO) {
                            repository.putEntries(scope, entries)
                            persistedSinceTrim += entries.size
                            if (persistedSinceTrim >= TRIM_EVERY_ENTRIES) {
                                persistedSinceTrim = 0
                                repository.trim(protectScopeKey = scope.scopeKey)
                            }
                        }
                    } catch (_: Exception) {
                        // Still show the fresh translations even if the disk write failed.
                    }
                    translations.putAll(collected)
                    displayState = DisplayState(cues, HashMap(translations))
                }
            }

            val stillMissing = targets.filter { it.index !in collected }
            if (stillMissing.isNotEmpty()) {
                failedIndexes.addAll(stillMissing.map { it.index })
                consecutiveErrors++
                publish(
                    state.value.copy(
                        phase = PrefetchPhase.PREFETCHING,
                        error = lastFailure ?: TranslationFailure.INVALID_RESPONSE,
                        totalCues = cues.size,
                        translatedCues = translations.size,
                        bufferedAheadMs = SubtitlePrefetchPlanner.bufferedAheadMs(
                            cues,
                            translations.keys,
                            currentSignal.positionMs
                        ),
                        targetBufferMs = targetBufferMs
                    )
                )
                if (consecutiveErrors >= MAX_CONSECUTIVE_BATCH_FAILURES) {
                    publish(state.value.copy(phase = PrefetchPhase.ERROR))
                    return
                }
            } else {
                consecutiveErrors = 0
                if (lastFailure != null && collected.isEmpty()) {
                    // All attempts failed without producing text; retry the same cues on the next
                    // loop after a short pause, but stop after repeated failures.
                    publish(
                        state.value.copy(
                            phase = PrefetchPhase.PREFETCHING,
                            error = lastFailure
                        )
                    )
                } else {
                    publish(state.value.copy(error = null))
                }
            }
            delay(LOOP_ACTIVE_MS)
        }
    }

    private suspend fun translateCues(
        config: SubtitleTranslationConfig,
        descriptor: SubtitleTrackDescriptor,
        cues: List<SubtitleCue>,
        targets: List<SubtitleCue>,
        glossary: List<TranslationGlossaryTerm>,
        glossaryVersion: String,
        contextVersion: String,
        strategy: TranslationStrategy,
        promptVersion: String
    ): ContextualTranslationOutcome {
        val context = SubtitlePrefetchPlanner.contextForBatch(cues, targets)
        val request = SubtitleTranslationRequest(
            targetLanguage = config.targetLanguageInfo(),
            targets = targets.map { TranslationTarget(it.index, it.text) },
            contextBefore = context.before,
            contextAfter = context.after,
            videoTitle = descriptor.videoTitle,
            glossary = glossary
        )
        return service.translateContextual(config, request)
    }

    private suspend fun loadTimeline(
        descriptor: SubtitleTrackDescriptor,
        contentUrl: String,
        scope: SubtitleCacheScope
    ): List<SubtitleCue>? {
        val cached = try {
            withContext(Dispatchers.IO) {
                repository.loadTimeline(descriptor.videoKey, descriptor.trackKey)
            }
        } catch (_: Exception) {
            null
        }
        if (cached != null) {
            decodeCues(cached.cuesJson)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (contentUrl.isBlank()) {
            return null
        }
        val loaded = try {
            timelineLoader.load(descriptor, contentUrl)
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (_: SubtitleLoadException) {
            return null
        } catch (_: Exception) {
            return null
        }
        if (loaded.isEmpty()) {
            return null
        }
        val cuesJson = encodeCues(loaded)
        try {
            withContext(Dispatchers.IO) {
                repository.saveTimeline(
                    CachedTimeline.create(
                        videoKey = descriptor.videoKey,
                        trackKey = descriptor.trackKey,
                        format = descriptor.formatSuffix,
                        languageTag = descriptor.languageTag,
                        autoGenerated = descriptor.autoGenerated,
                        cuesJson = cuesJson,
                        contentHash = SubtitleCacheKeys.sha256Hex(cuesJson),
                        videoTitle = descriptor.videoTitle
                    )
                )
                repository.upsertScope(scope)
            }
        } catch (_: Exception) {
            // Parsed timeline works for this session even if persistence failed.
        }
        return loaded
    }

    private fun encodeCues(cues: List<SubtitleCue>): String {
        return buildJsonArray {
            cues.forEach { cue ->
                add(
                    buildJsonObject {
                        put("index", cue.index)
                        put("startMs", cue.startMs)
                        put("endMs", cue.endMs)
                        put("text", cue.text)
                    }
                )
            }
        }.toString()
    }

    private fun decodeCues(json: String): List<SubtitleCue>? {
        return try {
            val array = Json.parseToJsonElement(json) as? JsonArray ?: return null
            array.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val index = obj["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val start = obj["startMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    ?: return@mapNotNull null
                val end = obj["endMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    ?: return@mapNotNull null
                val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (text.isBlank() || end <= start) null else SubtitleCue(index, start, end, text)
            }.sortedBy { it.startMs }
        } catch (_: Exception) {
            null
        }
    }

    private fun glossaryVersion(glossary: List<TranslationGlossaryTerm>): String {
        if (glossary.isEmpty()) {
            return ""
        }
        return SubtitleCacheKeys.sha256Hex(
            glossary.joinToString("\u0001") { "${it.source}\u0000${it.target}" }
        )
    }

    private fun resolveStrategy(config: SubtitleTranslationConfig): TranslationStrategy {
        if (config.provider != TranslationProvider.ON_DEVICE) {
            return TranslationStrategy.CHAT_JSON
        }
        val profile = OnDeviceModelProfile.detectFromFileName(config.activeModel())
        return if (profile?.strategyId == TranslationStrategy.DEDICATED_MT.id) {
            TranslationStrategy.DEDICATED_MT
        } else {
            TranslationStrategy.CHAT_JSON
        }
    }

    private fun batchSizeFor(
        config: SubtitleTranslationConfig,
        strategy: TranslationStrategy
    ): Int {
        return when {
            strategy == TranslationStrategy.DEDICATED_MT -> 1
            config.provider == TranslationProvider.ON_DEVICE -> 2
            else -> 4
        }
    }

    private data class PlaybackSignal(
        val descriptor: SubtitleTrackDescriptor,
        val contentUrl: String,
        val supported: Boolean,
        val live: Boolean,
        val positionMs: Long,
        val speed: Float,
        val isPlaying: Boolean,
        val audioOnly: Boolean,
        val retryNonce: Long,
        val prefetchEnabled: Boolean,
        val fallbackRealtime: Boolean
    )

    private data class DisplayState(
        val cues: List<SubtitleCue>,
        val translations: Map<Int, String>
    )

    private companion object {
        const val POLL_INTERVAL_MS = 250L
        const val LOOP_IDLE_MS = 250L
        const val LOOP_ACTIVE_MS = 20L
        const val RETRY_DELAY_MS = 900L
        const val MAX_BATCH_ATTEMPTS = 2
        const val MAX_BATCH_CHARS = 600
        const val MAX_CONSECUTIVE_BATCH_FAILURES = 4
        const val TRIM_EVERY_ENTRIES = 40

        const val PROMPT_VERSION_DEDICATED_MT = "dedicated-mt-v1"

        val SUPPORTED_SUBTITLE_SUFFIXES = setOf("vtt", "ttml", "srt")
        val SUPPORTED_SUBTITLE_MIME_TYPES = setOf(
            "text/vtt",
            "application/ttml+xml",
            "text/srt"
        )

        val sessionCounter = java.util.concurrent.atomic.AtomicLong(0L)
    }
}
