/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import android.content.Context
import android.content.SharedPreferences
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.exoplayer2.text.Cue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.schabi.newpipe.R
import org.schabi.newpipe.databinding.PlayerBinding
import org.schabi.newpipe.player.Player
import org.schabi.newpipe.subtitle.ondevice.OnDeviceRuntime
import org.schabi.newpipe.subtitle.ondevice.OnDeviceTranslationEngine
import org.schabi.newpipe.subtitle.prefetch.PrefetchCueDisplay
import org.schabi.newpipe.subtitle.prefetch.PrefetchPhase
import org.schabi.newpipe.subtitle.prefetch.SubtitlePrefetchController
import org.schabi.newpipe.subtitle.prefetch.SubtitlePrefetchUiState

/**
 * Renders AI subtitle cards for one [PlayerBinding].
 *
 * The overlay is deliberately a renderer: when a [SubtitlePrefetchController] is attached it only
 * reads the controller's current cue/translation by playback position. It never cancels or starts
 * model inference in [onCues]. When the timeline is unavailable (live streams, unsupported or
 * unreachable subtitle tracks, or a controller-less debug preview) it falls back to a queued
 * real-time path: a cue change enqueues the new cue and the active request is allowed to finish;
 * stale results are kept for later reuse but are never displayed for a different cue.
 */
class SubtitleTranslationOverlay(
    private val context: Context,
    private val binding: PlayerBinding,
    private val player: Player? = null
) {
    private val appContext = context.applicationContext.also { OnDeviceRuntime.initialize(it) }
    private val prefetchController: SubtitlePrefetchController? =
        player?.subtitlePrefetchController
    private val preferences = appContext.getSharedPreferences(
        SubtitleTranslationPreferences.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val service = SubtitleTranslationService()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var config: SubtitleTranslationConfig = SubtitleTranslationPreferences.load(appContext)
    private var prefetchState: SubtitlePrefetchUiState = SubtitlePrefetchUiState()
    private var lastCues: List<Cue> = emptyList()
    private var hasTextTracks = false
    private var isErrorState = false

    private val realtimeQueue = ArrayDeque<RealtimeTask>()
    private var realtimeJob: Job? = null
    private var realtimeCurrent: RealtimeTask? = null
    private var realtimeFailure: TranslationFailure? = null
    private val realtimeTranslations = LinkedHashMap<String, String>()
    private val recentCueTexts = ArrayDeque<String>()
    private var lastAddedCueText: String? = null

    private var captionBaseBottomMargin: Int = 0
    private var captionBaseOriginalSizePx: Float = 15f
    private var captionBaseTranslationSizePx: Float = 18f
    private var captionBaseStatusSizePx: Float = 11f
    private var captionBaseApplied = false

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            scope.launch { reloadPreferences() }
        }

    init {
        setupViews()
        captureCaptionGeometry()
        applyCaptionInsets()
        applyAppearance()
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        if (prefetchController != null) {
            scope.launch {
                prefetchController.uiState.collect { state ->
                    prefetchState = state
                    render()
                }
            }
        }
        // The controller emits on every buffer change while it is working; this light ticker
        // keeps the buffer/loading text and gap handling current while the worker is blocked in a
        // long model load or inference (when no new state snapshot can be published).
        scope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(500L)
                if (config.enabled && prefetchController != null &&
                    prefetchState.phase != PrefetchPhase.IDLE &&
                    prefetchState.phase != PrefetchPhase.FALLBACK
                ) {
                    render()
                }
            }
        }
        refreshButton()
    }

    /**
     * Called for every cue update from the player. Updates only display state and the real-time
     * fallback queue; an active prefetch or real-time translation is never cancelled here.
     */
    fun onCues(cues: List<Cue>) {
        lastCues = cues.toList()
        val current = currentNormalizedOriginal()
        if (current != null && current != lastAddedCueText) {
            lastAddedCueText = current
            recentCueTexts.addLast(current)
            while (recentCueTexts.size > RECENT_CONTEXT_LIMIT) {
                recentCueTexts.removeFirst()
            }
        }
        render()
    }

    /** Called whenever ExoPlayer reports a text-track change. */
    fun onTextTracksChanged(available: Boolean) {
        hasTextTracks = available
        refreshButton()
        render()
    }

    fun destroy() {
        cancelRealtime()
        scope.cancel()
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        binding.aiTranslateButton.setOnClickListener(null)
        binding.aiTranslateButton.setOnLongClickListener(null)
        binding.aiCaptionContainer.setOnClickListener(null)
        binding.aiCaptionContainer.setOnLongClickListener(null)
    }

    private fun setupViews() {
        binding.aiTranslateButton.setOnClickListener { onTranslateButtonClicked() }
        binding.aiTranslateButton.setOnLongClickListener {
            openSettings()
            true
        }
        binding.aiCaptionContainer.setOnClickListener {
            if (isErrorState) {
                retryCurrent()
            }
        }
        binding.aiCaptionContainer.setOnLongClickListener {
            openSettings()
            true
        }
        setErrorState(false)
    }

    private fun captureCaptionGeometry() {
        val params = binding.aiCaptionContainer.layoutParams as? ViewGroup.MarginLayoutParams
        captionBaseBottomMargin = params?.bottomMargin ?: 0
        captionBaseOriginalSizePx = binding.aiCaptionOriginal.textSize
        captionBaseTranslationSizePx = binding.aiCaptionTranslation.textSize
        captionBaseStatusSizePx = binding.aiCaptionStatus.textSize
        captionBaseApplied = true
    }

    /**
     * Keeps the caption above the bottom control bar: the control bar is padded by the system
     * navigation-bar inset, so the card adds the same inset plus the user's bottom offset.
     */
    private fun applyCaptionInsets() {
        val container = binding.aiCaptionContainer
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val density = appContext.resources.displayMetrics.density
            val userOffset = (config.captionBottomOffsetDp * density).toInt()
            val layoutParams = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (layoutParams != null) {
                val target = (captionBaseBottomMargin + userOffset + bars.bottom).coerceAtLeast(0)
                if (layoutParams.bottomMargin != target) {
                    layoutParams.bottomMargin = target
                    view.layoutParams = layoutParams
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(container)
    }

    private fun applyAppearance() {
        if (!captionBaseApplied) {
            captureCaptionGeometry()
        }
        val scale = config.captionFontScale.coerceIn(
            SubtitleTranslationPreferences.MIN_CAPTION_FONT_SCALE,
            SubtitleTranslationPreferences.MAX_CAPTION_FONT_SCALE
        )
        binding.aiCaptionOriginal.setTextSize(
            TypedValue.COMPLEX_UNIT_PX,
            captionBaseOriginalSizePx * scale
        )
        binding.aiCaptionTranslation.setTextSize(
            TypedValue.COMPLEX_UNIT_PX,
            captionBaseTranslationSizePx * scale
        )
        binding.aiCaptionStatus.setTextSize(
            TypedValue.COMPLEX_UNIT_PX,
            captionBaseStatusSizePx * scale
        )
        binding.aiCaptionContainer.alpha = config.captionOpacity.coerceIn(
            SubtitleTranslationPreferences.MIN_CAPTION_OPACITY,
            1.0f
        )
        ViewCompat.requestApplyInsets(binding.aiCaptionContainer)
    }

    private fun reloadPreferences() {
        val updated = SubtitleTranslationPreferences.load(appContext)
        if (updated == config) {
            return
        }
        val old = config
        config = updated
        applyAppearance()
        refreshButton()
        if (translationRelevantChanged(old, updated)) {
            cancelRealtime()
        }
        render()
    }

    private fun translationRelevantChanged(
        old: SubtitleTranslationConfig,
        new: SubtitleTranslationConfig
    ): Boolean {
        return old.copy(
            showOriginal = true,
            captionFontScale = 1f,
            captionBottomOffsetDp = 0,
            captionOpacity = 1f
        ) != new.copy(
            showOriginal = true,
            captionFontScale = 1f,
            captionBottomOffsetDp = 0,
            captionOpacity = 1f
        )
    }

    private fun onTranslateButtonClicked() {
        val current = config
        when {
            current.isUsable() -> updateEnabled(false)
            current.validationFailure() != null -> openSettings()
            else -> updateEnabled(true)
        }
    }

    private fun updateEnabled(enabled: Boolean) {
        config = config.copy(enabled = enabled)
        SubtitleTranslationPreferences.setEnabled(appContext, enabled)
        refreshButton()
        render()
    }

    private fun openSettings() {
        SubtitleTranslationPreferences.openSettings(context)
    }

    private fun refreshButton() {
        binding.aiTranslateButton.visibility = if (hasTextTracks) View.VISIBLE else View.GONE
        val active = config.isUsable()
        binding.aiTranslateButton.setBackgroundResource(
            if (active) R.drawable.bg_glass_chip_active else R.drawable.bg_glass_chip
        )
        binding.aiTranslateButton.contentDescription = context.getString(
            if (active) {
                R.string.ai_translate_on_description
            } else {
                R.string.ai_translate_off_description
            }
        )
    }

    // ---------------------------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------------------------

    private fun render() {
        val currentConfig = config
        if (!currentConfig.enabled || !currentConfig.isUsable()) {
            cancelRealtime()
            restoreNativeSubtitles(lastCues)
            return
        }
        val controller = prefetchController
        if (controller == null) {
            // Debug preview / legacy caller without a full player: queued real-time path.
            renderRealtime(currentConfig)
            return
        }
        when (prefetchState.phase) {
            PrefetchPhase.IDLE -> {
                cancelRealtime()
                restoreNativeSubtitles(lastCues)
            }

            PrefetchPhase.FALLBACK -> renderRealtime(currentConfig)

            else -> renderPrefetch(currentConfig, prefetchState, controller)
        }
    }

    private fun renderPrefetch(
        currentConfig: SubtitleTranslationConfig,
        state: SubtitlePrefetchUiState,
        controller: SubtitlePrefetchController
    ) {
        val position = player?.exoPlayer?.currentPosition ?: 0L
        val display: PrefetchCueDisplay? = controller.displayAt(position)
        if (display != null) {
            val translation = display.translation
            val status = prefetchStatus(currentConfig, state, display)
            showAiCaption(
                original = display.originalText,
                translation = translation,
                status = status,
                error = translation == null && state.error != null
            )
            return
        }
        val exoOriginal = currentNormalizedOriginal()
        if (exoOriginal != null) {
            showAiCaption(
                original = exoOriginal,
                translation = null,
                status = prefetchStatus(currentConfig, state, null),
                error = state.error != null
            )
        } else {
            clearSubtitleViews()
        }
    }

    private fun prefetchStatus(
        currentConfig: SubtitleTranslationConfig,
        state: SubtitlePrefetchUiState,
        display: PrefetchCueDisplay?
    ): String {
        if (state.phase == PrefetchPhase.LOADING_MODEL) {
            return context.getString(R.string.ai_translate_prefetch_loading_model)
        }
        if (state.phase == PrefetchPhase.LOADING_TIMELINE) {
            return context.getString(R.string.ai_translate_prefetch_loading_timeline)
        }
        if (currentConfig.provider == TranslationProvider.ON_DEVICE &&
            !OnDeviceTranslationEngine.shared.isLoaded &&
            display?.translation == null
        ) {
            return context.getString(R.string.ai_translate_prefetch_loading_model)
        }
        if (display?.translation == null && state.error != null) {
            return SubtitleTranslationMessages.failureMessage(context, state.error)
        }
        if (state.phase == PrefetchPhase.ERROR) {
            return SubtitleTranslationMessages.failureMessage(
                context,
                state.error ?: TranslationFailure.UNKNOWN
            )
        }
        val provider = SubtitleTranslationMessages.providerName(context, currentConfig.provider)
        val bufferedSeconds = (state.bufferedAheadMs / 1000L).coerceAtLeast(0L)
        if (display?.translation != null) {
            return context.getString(
                R.string.ai_translate_prefetch_ready,
                provider,
                bufferedSeconds
            )
        }
        val targetSeconds = (state.targetBufferMs / 1000L).coerceAtLeast(0L)
        return context.getString(
            R.string.ai_translate_prefetch_buffering,
            provider,
            bufferedSeconds,
            targetSeconds
        )
    }

    private fun renderRealtime(currentConfig: SubtitleTranslationConfig) {
        val original = currentNormalizedOriginal()
        if (original == null) {
            clearSubtitleViews()
            return
        }
        enqueueRealtime(original)
        val translation = realtimeTranslations[original]
        val status = when {
            translation != null -> SubtitleTranslationMessages.doneStatus(
                context,
                currentConfig.provider
            )

            realtimeFailure != null -> SubtitleTranslationMessages.failureMessage(
                context,
                realtimeFailure
            )

            else -> SubtitleTranslationMessages.loadingStatus(context, currentConfig.provider)
        }
        showAiCaption(
            original = original,
            translation = translation,
            status = status,
            error = translation == null && realtimeFailure != null
        )
    }

    private fun showAiCaption(
        original: String,
        translation: String?,
        status: String,
        error: Boolean
    ) {
        binding.subtitleView.setCues(emptyList())
        binding.subtitleView.visibility = View.VISIBLE
        binding.aiCaptionContainer.visibility = View.VISIBLE
        ViewCompat.requestApplyInsets(binding.aiCaptionContainer)
        binding.aiCaptionOriginal.text = original
        binding.aiCaptionTranslation.text = translation.orEmpty()
        binding.aiCaptionTranslation.visibility = if (translation != null) View.VISIBLE else View.GONE
        // While the translation is loading or failed, keep the original readable even when the
        // bilingual mode has been switched off.
        binding.aiCaptionOriginal.visibility = if (translation == null || config.showOriginal) {
            View.VISIBLE
        } else {
            View.GONE
        }
        binding.aiCaptionStatus.text = status
        setErrorState(error)
    }

    private fun restoreNativeSubtitles(cues: List<Cue>) {
        binding.subtitleView.visibility = View.VISIBLE
        binding.subtitleView.setCues(cues)
        binding.aiCaptionContainer.visibility = View.GONE
        binding.aiCaptionOriginal.text = ""
        binding.aiCaptionTranslation.text = ""
        binding.aiCaptionStatus.text = ""
        setErrorState(false)
    }

    private fun clearSubtitleViews() {
        binding.subtitleView.setCues(emptyList())
        binding.aiCaptionContainer.visibility = View.GONE
        binding.aiCaptionOriginal.text = ""
        binding.aiCaptionTranslation.text = ""
        binding.aiCaptionStatus.text = ""
        setErrorState(false)
    }

    private fun setErrorState(error: Boolean) {
        isErrorState = error
        binding.aiCaptionContainer.isClickable = error
        binding.aiCaptionContainer.isFocusable = error
    }

    private fun retryCurrent() {
        val controller = prefetchController
        if (controller != null && prefetchState.phase != PrefetchPhase.IDLE &&
            prefetchState.phase != PrefetchPhase.FALLBACK
        ) {
            controller.retryCurrent()
            return
        }
        realtimeFailure = null
        val original = currentNormalizedOriginal() ?: return
        realtimeTranslations.remove(original)
        enqueueRealtime(original)
        render()
    }

    private fun currentNormalizedOriginal(): String? {
        val texts = lastCues.mapNotNull { cue ->
            cue.text?.toString()?.let { SubtitleTranslationService.normalizeCueText(it) }
        }.filter { it.isNotEmpty() }
        if (texts.isEmpty()) {
            return null
        }
        return texts.joinToString("\n")
    }

    // ---------------------------------------------------------------------------------------
    // Queued real-time fallback
    // ---------------------------------------------------------------------------------------

    private fun enqueueRealtime(original: String) {
        if (realtimeCurrent?.text == original ||
            realtimeQueue.any { it.text == original } ||
            realtimeTranslations.containsKey(original)
        ) {
            ensureRealtimeWorker()
            return
        }
        val before = recentCueTexts.dropLast(1).takeLast(2)
        if (realtimeQueue.size >= MAX_REALTIME_QUEUE) {
            realtimeQueue.removeFirst()
        }
        realtimeQueue.addLast(RealtimeTask(original, before))
        ensureRealtimeWorker()
    }

    private fun ensureRealtimeWorker() {
        if (realtimeJob?.isActive == true) {
            return
        }
        realtimeJob = scope.launch {
            while (isActive) {
                val task = realtimeQueue.removeFirstOrNull() ?: break
                if (realtimeTranslations.containsKey(task.text)) {
                    continue
                }
                realtimeCurrent = task
                realtimeFailure = null
                render()
                val currentConfig = config
                try {
                    val glossary = SubtitleTranslationRequest.parseGlossary(currentConfig.glossary)
                    val request = SubtitleTranslationRequest(
                        targetLanguage = currentConfig.targetLanguageInfo(),
                        targets = listOf(TranslationTarget(0, task.text)),
                        contextBefore = task.before,
                        videoTitle = currentVideoTitle(),
                        glossary = glossary
                    )
                    val outcome = service.translateContextual(currentConfig, request)
                    val translation = outcome.translations[0]?.trim().orEmpty()
                    if (translation.isNotEmpty()) {
                        realtimeTranslations[task.text] = translation
                        while (realtimeTranslations.size > MAX_REALTIME_TRANSLATIONS) {
                            val iterator = realtimeTranslations.entries.iterator()
                            if (!iterator.hasNext()) {
                                break
                            }
                            iterator.next()
                            iterator.remove()
                        }
                        realtimeFailure = null
                    } else {
                        realtimeFailure = TranslationFailure.INVALID_RESPONSE
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TranslationException) {
                    realtimeFailure = e.failure
                } catch (_: Exception) {
                    realtimeFailure = TranslationFailure.UNKNOWN
                }
                realtimeCurrent = null
                render()
            }
            realtimeJob = null
        }
    }

    private fun cancelRealtime() {
        realtimeJob?.cancel()
        realtimeJob = null
        realtimeQueue.clear()
        realtimeCurrent = null
        realtimeFailure = null
        realtimeTranslations.clear()
    }

    private fun currentVideoTitle(): String {
        return try {
            player?.currentStreamInfo?.orElse(null)?.name.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private data class RealtimeTask(val text: String, val before: List<String>)

    private companion object {
        const val MAX_REALTIME_QUEUE = 3
        const val MAX_REALTIME_TRANSLATIONS = 64
        const val RECENT_CONTEXT_LIMIT = 4
    }
}
