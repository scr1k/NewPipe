/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.launch
import org.schabi.newpipe.R
import org.schabi.newpipe.databinding.PlayerBinding
import org.schabi.newpipe.subtitle.ondevice.OnDeviceRuntime

/**
 * Owns all AI subtitle translation behaviour for one [PlayerBinding].
 *
 * Original ExoPlayer cues are left untouched when translation is disabled. When translation is
 * active the regular [com.google.android.exoplayer2.ui.SubtitleView] is cleared and a liquid-glass
 * caption card renders the original and/or translated text. New cues cancel the previous request,
 * and an incrementing generation prevents a late response from overwriting newer captions.
 */
class SubtitleTranslationOverlay(
    private val context: Context,
    private val binding: PlayerBinding
) {
    private val appContext = context.applicationContext.also { OnDeviceRuntime.initialize(it) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val preferences = appContext.getSharedPreferences(
        SubtitleTranslationPreferences.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val service = SubtitleTranslationService()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var config: SubtitleTranslationConfig = SubtitleTranslationPreferences.load(appContext)
    private var lastCues: List<Cue> = emptyList()
    private var generation = 0
    private var translationJob: Job? = null
    private var hasTextTracks = false
    private var isErrorState = false

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            mainHandler.post { reloadPreferences() }
        }

    init {
        setupViews()
        applyCaptionInsets()
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        refreshButton()
    }

    /**
     * The player controls are padded by the system bars (edge-to-edge), which moves the bottom
     * control bar up by the navigation-bar inset. Keep the AI caption card above it by adding the
     * same inset to its existing bottom margin; in fullscreen the inset is 0.
     */
    private fun applyCaptionInsets() {
        val container = binding.aiCaptionContainer
        val params = container.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val baseBottomMargin = params.bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val layoutParams = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (layoutParams != null) {
                val target = baseBottomMargin + bars.bottom
                if (layoutParams.bottomMargin != target) {
                    layoutParams.bottomMargin = target
                    view.layoutParams = layoutParams
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(container)
    }

    /**
     * Called for every cue update from the player. When translation is unavailable or disabled,
     * this restores the native ExoPlayer subtitle rendering unchanged.
     */
    fun onCues(cues: List<Cue>) {
        lastCues = cues.toList()
        renderCurrent(forceRefresh = false)
    }

    /**
     * Called whenever ExoPlayer reports new text tracks. The AI chip is only useful when the
     * current stream exposes at least one subtitle track.
     */
    fun onTextTracksChanged(available: Boolean) {
        hasTextTracks = available
        refreshButton()
    }

    fun destroy() {
        translationJob?.cancel()
        translationJob = null
        generation++
        scope.cancel()
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        mainHandler.removeCallbacksAndMessages(null)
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
                renderCurrent(forceRefresh = true)
            }
        }
        binding.aiCaptionContainer.setOnLongClickListener {
            openSettings()
            true
        }
        setErrorState(false)
    }

    private fun reloadPreferences() {
        val updated = SubtitleTranslationPreferences.load(appContext)
        if (updated == config) {
            return
        }
        config = updated
        refreshButton()
        renderCurrent(forceRefresh = false)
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
        renderCurrent(forceRefresh = false)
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

    private fun renderCurrent(forceRefresh: Boolean) {
        generation++
        val expectedGeneration = generation
        translationJob?.cancel()
        translationJob = null

        val cues = lastCues
        val configSnapshot = config
        val cueTexts = cues.mapNotNull { cue ->
            cue.text?.toString()?.let { SubtitleTranslationService.normalizeCueText(it) }
        }.filter { it.isNotEmpty() }

        if (cues.isEmpty() || !configSnapshot.isUsable() || cueTexts.isEmpty()) {
            restoreNativeSubtitles(cues)
            return
        }

        val originalText = cueTexts.joinToString("\n")
        binding.subtitleView.setCues(emptyList())
        binding.subtitleView.visibility = View.VISIBLE
        binding.aiCaptionContainer.visibility = View.VISIBLE
        ViewCompat.requestApplyInsets(binding.aiCaptionContainer)
        binding.aiCaptionOriginal.text = originalText
        binding.aiCaptionOriginal.visibility = View.VISIBLE
        binding.aiCaptionTranslation.text = ""
        binding.aiCaptionTranslation.visibility = View.GONE
        binding.aiCaptionStatus.text =
            SubtitleTranslationMessages.loadingStatus(context, configSnapshot.provider)
        setErrorState(false)

        translationJob = scope.launch {
            val outcome = try {
                service.translate(configSnapshot, cueTexts, forceRefresh)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                TranslationOutcome(
                    success = false,
                    translations = emptyMap(),
                    failure = TranslationFailure.UNKNOWN,
                    provider = configSnapshot.provider,
                    targetLanguage = configSnapshot.targetLanguage,
                    fromCache = false
                )
            }
            if (expectedGeneration != generation) {
                return@launch
            }
            applyOutcome(outcome, cueTexts, configSnapshot)
        }
    }

    private fun applyOutcome(
        outcome: TranslationOutcome,
        cueTexts: List<String>,
        configSnapshot: SubtitleTranslationConfig
    ) {
        val originalText = cueTexts.joinToString("\n")
        if (outcome.success) {
            val translatedText = cueTexts.joinToString("\n") { text ->
                outcome.translations[text] ?: text
            }
            binding.aiCaptionOriginal.text = originalText
            binding.aiCaptionOriginal.visibility =
                if (configSnapshot.showOriginal) View.VISIBLE else View.GONE
            binding.aiCaptionTranslation.text = translatedText
            binding.aiCaptionTranslation.visibility = View.VISIBLE
            binding.aiCaptionStatus.text =
                SubtitleTranslationMessages.doneStatus(context, configSnapshot.provider)
            setErrorState(false)
        } else {
            // Keep the original subtitle readable, even in translation-only mode, so an error
            // never leaves the viewer with a blank screen or a lost line.
            binding.aiCaptionOriginal.text = originalText
            binding.aiCaptionOriginal.visibility = View.VISIBLE
            binding.aiCaptionTranslation.text = ""
            binding.aiCaptionTranslation.visibility = View.GONE
            binding.aiCaptionStatus.text =
                SubtitleTranslationMessages.failureMessage(context, outcome.failure)
            setErrorState(true)
        }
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

    private fun setErrorState(error: Boolean) {
        isErrorState = error
        binding.aiCaptionContainer.isClickable = error
        binding.aiCaptionContainer.isFocusable = error
    }
}
