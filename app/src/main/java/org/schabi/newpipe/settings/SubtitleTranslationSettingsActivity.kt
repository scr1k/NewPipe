/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.settings

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.schabi.newpipe.R
import org.schabi.newpipe.databinding.ActivitySubtitleTranslationSettingsBinding
import org.schabi.newpipe.subtitle.DEFAULT_ON_DEVICE_CONTEXT_SIZE
import org.schabi.newpipe.subtitle.DEFAULT_ON_DEVICE_THREADS
import org.schabi.newpipe.subtitle.MAX_ON_DEVICE_CONTEXT_SIZE
import org.schabi.newpipe.subtitle.MAX_ON_DEVICE_THREADS
import org.schabi.newpipe.subtitle.MIN_ON_DEVICE_CONTEXT_SIZE
import org.schabi.newpipe.subtitle.MIN_ON_DEVICE_THREADS
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.SubtitleTranslationMessages
import org.schabi.newpipe.subtitle.SubtitleTranslationPreferences
import org.schabi.newpipe.subtitle.SubtitleTranslationService
import org.schabi.newpipe.subtitle.TranslationFailure
import org.schabi.newpipe.subtitle.TranslationLanguages
import org.schabi.newpipe.subtitle.TranslationProvider
import org.schabi.newpipe.subtitle.cache.CacheStats
import org.schabi.newpipe.subtitle.cache.SubtitleTranslationRepository
import org.schabi.newpipe.subtitle.model.ModelDownloadFailure
import org.schabi.newpipe.subtitle.model.ModelDownloadManager
import org.schabi.newpipe.subtitle.model.ModelDownloadState
import org.schabi.newpipe.subtitle.model.ModelTag
import org.schabi.newpipe.subtitle.model.RecommendedModel
import org.schabi.newpipe.subtitle.model.RecommendedModels
import org.schabi.newpipe.subtitle.ondevice.GgufModelFile
import org.schabi.newpipe.subtitle.ondevice.OnDeviceModelException
import org.schabi.newpipe.subtitle.ondevice.OnDeviceModelStore
import org.schabi.newpipe.subtitle.ondevice.OnDeviceRuntime
import org.schabi.newpipe.subtitle.ondevice.OnDeviceTranslationEngine
import org.schabi.newpipe.subtitle.prefetch.PrefetchBufferMode
import org.schabi.newpipe.util.ThemeHelper

/**
 * Dedicated liquid-glass configuration screen for AI subtitle translation.
 *
 * It deliberately does not use a generic PreferenceScreen: the hero card, engine selector, live
 * connection test and form validation are part of the visual identity of this fork.
 *
 * Three engines are offered: DeepSeek (cloud), an OpenAI-compatible local server (Ollama / LM
 * Studio / llama.cpp server) and fully on-device GGUF inference through the bundled llama.cpp.
 * The on-device section lets the user import / delete a GGUF model and tune context and threads.
 *
 * Edge-to-edge: the activity draws behind the system bars (target SDK 35 enforces it). The
 * scroll container receives systemBars + displayCutout + IME insets as padding, so the header
 * never sits under the status bar and the save/test buttons can always scroll above the keyboard.
 */
class SubtitleTranslationSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySubtitleTranslationSettingsBinding
    private val service = SubtitleTranslationService()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var selectedLanguageCode: String = "en"
    private var isTesting = false
    private var isImportingModel = false
    private var selectedOnDeviceModelPath: String = ""
    private var isClearingCache = false

    private var selectedBufferMode: PrefetchBufferMode = PrefetchBufferMode.AUTO
    private var captionFontScale: Float = 1.0f
    private var captionBottomOffsetDp: Int = 0
    private var captionOpacity: Float = 1.0f

    private var lastDownloadState: ModelDownloadState = ModelDownloadState.Idle
    private val recommendedCards = LinkedHashMap<String, RecommendedCardViews>()

    private val importModelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importModel(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(ThemeHelper.getSettingsThemeStyle(this))
        super.onCreate(savedInstanceState)
        // Draw behind the status / navigation bars on every supported API level and handle the
        // resulting insets ourselves (see applyEdgeToEdgeInsets).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        OnDeviceRuntime.initialize(applicationContext)

        binding = ActivitySubtitleTranslationSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        val config = SubtitleTranslationPreferences.load(this)
        selectedLanguageCode = config.targetLanguage
        selectedOnDeviceModelPath = config.onDeviceModelPath
        populateForm(config)
        setupListeners()
        setupModelManagement()
        observeModelDownloads()
        refreshInstalledModels()
        renderRecommendedCards()
        refreshResourceInfo()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LANGUAGE, selectedLanguageCode)
        outState.putString(KEY_ON_DEVICE_MODEL, selectedOnDeviceModelPath)
        outState.putString(KEY_BUFFER_MODE, selectedBufferMode.key)
        outState.putFloat(KEY_FONT_SCALE, captionFontScale)
        outState.putInt(KEY_BOTTOM_OFFSET, captionBottomOffsetDp)
        outState.putFloat(KEY_OPACITY, captionOpacity)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        selectedLanguageCode = savedInstanceState.getString(KEY_LANGUAGE) ?: selectedLanguageCode
        selectedOnDeviceModelPath = savedInstanceState.getString(KEY_ON_DEVICE_MODEL)
            ?: selectedOnDeviceModelPath
        selectedBufferMode = PrefetchBufferMode.fromKey(
            savedInstanceState.getString(KEY_BUFFER_MODE)
        )
        captionFontScale = savedInstanceState.getFloat(KEY_FONT_SCALE, captionFontScale)
        captionBottomOffsetDp = savedInstanceState.getInt(KEY_BOTTOM_OFFSET, captionBottomOffsetDp)
        captionOpacity = savedInstanceState.getFloat(KEY_OPACITY, captionOpacity)
        updateTargetLanguageLabel()
        updatePrefetchBufferLabel()
        updateAppearanceLabels()
        refreshOnDeviceSummary()
        refreshInstalledModels()
        renderRecommendedCards()
        updateProviderUi()
    }

    override fun onResume() {
        super.onResume()
        // Refresh cache statistics and free memory/storage every time the screen becomes visible.
        refreshCacheStats()
        refreshResourceInfo()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Reserves the system bar, display cutout and IME insets on the scroll container.
     *
     * The scroll view is padded (and clips to that padding) instead of the root, so the aurora
     * backdrop stays full-bleed behind the system bars while the form content starts below the
     * status bar and the bottom buttons scroll above an open keyboard.
     */
    private fun applyEdgeToEdgeInsets() {
        val scroll = binding.settingsScroll
        scroll.clipToPadding = true
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                bars.left,
                bars.top,
                bars.right,
                maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(scroll)
    }

    private fun populateForm(config: SubtitleTranslationConfig) {
        binding.providerGroup.check(
            when (config.provider) {
                TranslationProvider.DEEPSEEK -> R.id.providerDeepSeek
                TranslationProvider.LOCAL -> R.id.providerLocal
                TranslationProvider.ON_DEVICE -> R.id.providerOnDevice
            }
        )
        binding.deepSeekApiKey.setText(config.deepSeekApiKey)
        binding.deepSeekModel.setText(config.deepSeekModel)
        binding.deepSeekBaseUrl.setText(config.deepSeekBaseUrl)
        binding.localBaseUrl.setText(config.localBaseUrl)
        binding.localModel.setText(config.localModel)
        binding.localApiKey.setText(config.localApiKey)
        binding.onDeviceContextSize.setText(config.onDeviceContextSize.toString())
        binding.onDeviceThreads.setText(config.onDeviceThreads.toString())
        binding.enabledSwitch.isChecked = config.enabled
        binding.showOriginalSwitch.isChecked = config.showOriginal

        binding.prefetchEnabledSwitch.isChecked = config.prefetchEnabled
        selectedBufferMode = config.prefetchBufferMode
        updatePrefetchBufferLabel()
        binding.prefetchContinueSwitch.isChecked = config.prefetchContinueWhenPaused
        binding.prefetchFallbackSwitch.isChecked = config.prefetchFallbackRealtime
        binding.glossaryInput.filters = arrayOf<InputFilter>(
            InputFilter.LengthFilter(SubtitleTranslationPreferences.MAX_GLOSSARY_SETTING_CHARS)
        )
        binding.glossaryInput.setText(config.glossary)

        captionFontScale = config.captionFontScale
        captionBottomOffsetDp = config.captionBottomOffsetDp
        captionOpacity = config.captionOpacity
        updateAppearanceLabels()

        selectedOnDeviceModelPath = config.onDeviceModelPath
        refreshOnDeviceSummary()
        updateTargetLanguageLabel()
        updateProviderUi()
    }

    private fun setupListeners() {
        binding.backButton.setOnClickListener { finish() }
        binding.providerGroup.setOnCheckedChangeListener { _, _ -> updateProviderUi() }
        binding.targetLanguageButton.setOnClickListener { showLanguagePicker() }
        binding.saveButton.setOnClickListener { saveSettings() }
        binding.testButton.setOnClickListener { testConnection() }
        binding.importModelButton.setOnClickListener { pickModelFile() }
        binding.deleteModelButton.setOnClickListener { confirmDeleteModel() }
        binding.prefetchBufferButton.setOnClickListener { showBufferModePicker() }
        binding.captionFontScaleButton.setOnClickListener {
            captionFontScale = cycleFloatPreset(FONT_SCALE_PRESETS, captionFontScale)
            updateAppearanceLabels()
        }
        binding.captionBottomOffsetButton.setOnClickListener {
            captionBottomOffsetDp = cycleIntPreset(BOTTOM_OFFSET_PRESETS, captionBottomOffsetDp)
            updateAppearanceLabels()
        }
        binding.captionOpacityButton.setOnClickListener {
            captionOpacity = cycleFloatPreset(OPACITY_PRESETS, captionOpacity)
            updateAppearanceLabels()
        }
        binding.clearCacheButton.setOnClickListener { clearTranslationCache() }
    }

    private fun selectedProvider(): TranslationProvider {
        return when (binding.providerGroup.checkedRadioButtonId) {
            R.id.providerLocal -> TranslationProvider.LOCAL
            R.id.providerOnDevice -> TranslationProvider.ON_DEVICE
            else -> TranslationProvider.DEEPSEEK
        }
    }

    private fun updateProviderUi() {
        val provider = selectedProvider()
        binding.deepSeekFields.visibility =
            if (provider == TranslationProvider.DEEPSEEK) View.VISIBLE else View.GONE
        binding.localFields.visibility =
            if (provider == TranslationProvider.LOCAL) View.VISIBLE else View.GONE
        binding.onDeviceFields.visibility =
            if (provider == TranslationProvider.ON_DEVICE) View.VISIBLE else View.GONE
        binding.providerHint.setText(
            when (provider) {
                TranslationProvider.DEEPSEEK ->
                    R.string.ai_translate_provider_deepseek_hint

                TranslationProvider.LOCAL -> R.string.ai_translate_provider_local_hint

                TranslationProvider.ON_DEVICE ->
                    R.string.ai_translate_provider_ondevice_hint
            }
        )
        updateActionButtons()
    }

    /** Model card: shows the imported GGUF file or a "no model" hint. */
    private fun refreshOnDeviceSummary() {
        val path = selectedOnDeviceModelPath.trim()
        val file = if (path.isEmpty()) null else OnDeviceModelStore.findModel(this, path)
        if (file == null) {
            selectedOnDeviceModelPath = ""
            binding.onDeviceModelSummary.text =
                getString(R.string.ai_translate_ondevice_model_none)
            binding.deleteModelButton.isEnabled = false
            binding.deleteModelButton.alpha = 0.45f
            return
        }
        val size = OnDeviceModelStore.formatBytes(file.length())
        val header = GgufModelFile.describe(file)
        val catalog = RecommendedModels.findByFileName(file.name)
        binding.onDeviceModelSummary.text = buildString {
            append(file.name)
            append(" · ")
            append(size)
            if (catalog != null) {
                append(" · ")
                append(catalog.quantization)
            }
            if (!header.isNullOrBlank()) {
                append(" · ")
                append(header)
            }
        }
        binding.deleteModelButton.isEnabled = !isImportingModel && !isTesting
        binding.deleteModelButton.alpha = if (binding.deleteModelButton.isEnabled) 1f else 0.45f
    }

    private fun updateActionButtons() {
        val busy = isTesting || isImportingModel
        binding.testButton.isEnabled = !busy
        binding.saveButton.isEnabled = !busy
        binding.importModelButton.isEnabled = !busy
        binding.testButton.alpha = if (busy) 0.55f else 1f
        binding.importModelButton.alpha = if (busy) 0.55f else 1f
        val hasModel = selectedOnDeviceModelPath.isNotBlank()
        binding.deleteModelButton.isEnabled = !busy && hasModel
        binding.deleteModelButton.alpha = if (binding.deleteModelButton.isEnabled) 1f else 0.45f
    }

    private fun updateTargetLanguageLabel() {
        val language = TranslationLanguages.find(selectedLanguageCode)
        binding.targetLanguageButton.text = "${language.nativeName}  ▾"
    }

    private fun showLanguagePicker() {
        val languages = TranslationLanguages.ALL
        val checked = languages.indexOfFirst { it.code == selectedLanguageCode }.coerceAtLeast(0)
        AlertDialog.Builder(this, ThemeHelper.getDialogTheme(this))
            .setTitle(R.string.ai_translate_choose_language)
            .setSingleChoiceItems(
                languages.map { it.nativeName }.toTypedArray(),
                checked
            ) { dialog, which ->
                selectedLanguageCode = languages[which].code
                updateTargetLanguageLabel()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun readForm(): SubtitleTranslationConfig {
        val provider = selectedProvider()
        val contextSize = binding.onDeviceContextSize.text.toString().trim()
            .toIntOrNull() ?: DEFAULT_ON_DEVICE_CONTEXT_SIZE
        val threads = binding.onDeviceThreads.text.toString().trim()
            .toIntOrNull() ?: DEFAULT_ON_DEVICE_THREADS
        return SubtitleTranslationConfig(
            enabled = binding.enabledSwitch.isChecked,
            provider = provider,
            deepSeekApiKey = binding.deepSeekApiKey.text.toString().trim(),
            deepSeekBaseUrl = binding.deepSeekBaseUrl.text.toString().trim(),
            deepSeekModel = binding.deepSeekModel.text.toString().trim(),
            localBaseUrl = binding.localBaseUrl.text.toString().trim(),
            localModel = binding.localModel.text.toString().trim(),
            localApiKey = binding.localApiKey.text.toString().trim(),
            onDeviceModelPath = selectedOnDeviceModelPath.trim(),
            onDeviceContextSize = contextSize.coerceIn(
                MIN_ON_DEVICE_CONTEXT_SIZE,
                MAX_ON_DEVICE_CONTEXT_SIZE
            ),
            onDeviceThreads = threads.coerceIn(MIN_ON_DEVICE_THREADS, MAX_ON_DEVICE_THREADS),
            targetLanguage = selectedLanguageCode,
            showOriginal = binding.showOriginalSwitch.isChecked,
            prefetchEnabled = binding.prefetchEnabledSwitch.isChecked,
            prefetchBufferMode = selectedBufferMode,
            prefetchContinueWhenPaused = binding.prefetchContinueSwitch.isChecked,
            prefetchFallbackRealtime = binding.prefetchFallbackSwitch.isChecked,
            glossary = binding.glossaryInput.text.toString()
                .take(SubtitleTranslationPreferences.MAX_GLOSSARY_SETTING_CHARS),
            captionFontScale = captionFontScale.coerceIn(
                SubtitleTranslationPreferences.MIN_CAPTION_FONT_SCALE,
                SubtitleTranslationPreferences.MAX_CAPTION_FONT_SCALE
            ),
            captionBottomOffsetDp = captionBottomOffsetDp.coerceIn(
                SubtitleTranslationPreferences.MIN_CAPTION_BOTTOM_OFFSET_DP,
                SubtitleTranslationPreferences.MAX_CAPTION_BOTTOM_OFFSET_DP
            ),
            captionOpacity = captionOpacity.coerceIn(
                SubtitleTranslationPreferences.MIN_CAPTION_OPACITY,
                SubtitleTranslationPreferences.MAX_CAPTION_OPACITY
            )
        )
    }

    private fun saveSettings() {
        val form = readForm()
        val failure = form.validationFailure()
        if (failure != null) {
            showFormFailure(form, failure)
            return
        }
        SubtitleTranslationPreferences.save(this, form)
        // Reflect clamped on-device values back into the form.
        binding.onDeviceContextSize.setText(form.onDeviceContextSize.toString())
        binding.onDeviceThreads.setText(form.onDeviceThreads.toString())
        if (binding.glossaryInput.text.toString() != form.glossary) {
            binding.glossaryInput.setText(form.glossary)
        }
        hideKeyboard()
        showStatus(getString(R.string.ai_translate_settings_saved), R.color.glass_success)
    }

    private fun testConnection() {
        if (isTesting || isImportingModel) {
            return
        }
        val form = readForm().copy(enabled = true)
        val failure = form.validationFailure()
        if (failure != null) {
            showFormFailure(form, failure)
            return
        }
        hideKeyboard()
        setTesting(true)
        showStatus(getString(R.string.ai_translate_testing), R.color.glass_text_secondary)
        scope.launch {
            val outcome = try {
                service.testConnection(form)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            setTesting(false)
            if (outcome != null && outcome.success) {
                val sample = outcome.translations.values.firstOrNull().orEmpty()
                showStatus(getString(R.string.ai_translate_test_success, sample), R.color.glass_success)
            } else {
                val message = SubtitleTranslationMessages.failureMessage(
                    this@SubtitleTranslationSettingsActivity,
                    outcome?.failure ?: TranslationFailure.UNKNOWN
                )
                showStatus(message, R.color.glass_error)
            }
        }
    }

    // --- On-device GGUF model import / delete ------------------------------------------------

    private fun pickModelFile() {
        if (isImportingModel || isTesting) {
            return
        }
        try {
            // GGUF files have no standard MIME type; accept any document and validate the header
            // after copying (the import is rejected if the GGUF magic is missing).
            importModelLauncher.launch(arrayOf("*/*"))
        } catch (_: Exception) {
            showStatus(
                getString(R.string.ai_translate_ondevice_import_failed, "file picker unavailable"),
                R.color.glass_error
            )
        }
    }

    private fun importModel(uri: Uri) {
        if (isImportingModel) {
            return
        }
        isImportingModel = true
        updateActionButtons()
        showStatus(
            getString(R.string.ai_translate_ondevice_importing, ""),
            R.color.glass_text_secondary
        )
        scope.launch {
            try {
                val imported = OnDeviceModelStore.importFromUri(
                    this@SubtitleTranslationSettingsActivity,
                    uri
                ) { copied, total ->
                    val progress = if (total != null && total > 0L) {
                        "${OnDeviceModelStore.formatBytes(copied)} / " +
                            OnDeviceModelStore.formatBytes(total)
                    } else {
                        OnDeviceModelStore.formatBytes(copied)
                    }
                    runOnUiThread {
                        if (isImportingModel) {
                            binding.statusText.visibility = View.VISIBLE
                            binding.statusText.text = getString(
                                R.string.ai_translate_ondevice_importing,
                                progress
                            )
                            binding.statusText.setTextColor(
                                ContextCompat.getColor(
                                    this@SubtitleTranslationSettingsActivity,
                                    R.color.glass_text_secondary
                                )
                            )
                        }
                    }
                }
                isImportingModel = false
                selectedOnDeviceModelPath = imported.path
                refreshOnDeviceSummary()
                updateActionButtons()
                refreshInstalledModels()
                renderRecommendedCards()
                refreshResourceInfo()
                showStatus(
                    getString(
                        R.string.ai_translate_ondevice_imported,
                        imported.displayName
                    ) + " · " + getString(R.string.ai_translate_ondevice_imported_hint),
                    R.color.glass_success
                )
            } catch (e: CancellationException) {
                isImportingModel = false
                refreshOnDeviceSummary()
                updateActionButtons()
                throw e
            } catch (e: OnDeviceModelException) {
                isImportingModel = false
                refreshOnDeviceSummary()
                updateActionButtons()
                showStatus(
                    getString(
                        R.string.ai_translate_ondevice_import_failed,
                        e.message ?: getString(R.string.ai_translate_error_unknown)
                    ),
                    R.color.glass_error
                )
            } catch (e: Exception) {
                isImportingModel = false
                refreshOnDeviceSummary()
                updateActionButtons()
                showStatus(
                    getString(
                        R.string.ai_translate_ondevice_import_failed,
                        e.message ?: e.javaClass.simpleName
                    ),
                    R.color.glass_error
                )
            }
        }
    }

    private fun confirmDeleteModel() {
        if (isImportingModel || isTesting) {
            return
        }
        val path = selectedOnDeviceModelPath.trim()
        if (path.isEmpty()) {
            return
        }
        val file = OnDeviceModelStore.findModel(this, path)
        if (file == null) {
            selectedOnDeviceModelPath = ""
            refreshOnDeviceSummary()
            updateActionButtons()
            return
        }
        AlertDialog.Builder(this, ThemeHelper.getDialogTheme(this))
            .setTitle(R.string.ai_translate_ondevice_delete_title)
            .setMessage(getString(R.string.ai_translate_ondevice_delete_message, file.name))
            .setPositiveButton(R.string.ai_translate_ondevice_delete) { _, _ ->
                deleteImportedModel(path)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteImportedModel(path: String) {
        scope.launch {
            // Release the model first so its memory-mapped file is closed before deletion.
            try {
                OnDeviceTranslationEngine.shared.release()
            } catch (_: Exception) {
                // The release is best effort; deletion still proceeds.
            }
            val deleted = OnDeviceModelStore.deleteModel(this@SubtitleTranslationSettingsActivity, path)
            if (selectedOnDeviceModelPath == path) {
                selectedOnDeviceModelPath = ""
            }
            refreshOnDeviceSummary()
            updateActionButtons()
            refreshInstalledModels()
            renderRecommendedCards()
            refreshResourceInfo()
            if (deleted) {
                showStatus(getString(R.string.ai_translate_ondevice_deleted), R.color.glass_success)
            }
        }
    }

    // --- Model management: catalog downloads, installed list, cache stats, appearance ---------

    private fun setupModelManagement() {
        val container = binding.recommendedModelsContainer
        container.removeAllViews()
        recommendedCards.clear()
        for (model in RecommendedModels.ALL) {
            val card = buildRecommendedCard(model)
            recommendedCards[model.id] = card
            container.addView(card.root)
        }
    }

    private fun observeModelDownloads() {
        scope.launch {
            ModelDownloadManager.state.collect { state -> onDownloadStateChanged(state) }
        }
    }

    private fun onDownloadStateChanged(state: ModelDownloadState) {
        val previous = lastDownloadState
        lastDownloadState = state
        renderRecommendedCards()
        when (state) {
            is ModelDownloadState.Completed -> if (previous != state) {
                onDownloadCompleted(state)
                showStatus(
                    getString(
                        R.string.ai_translate_model_status_completed,
                        modelDisplayName(state.modelId)
                    ),
                    R.color.glass_success
                )
            }

            is ModelDownloadState.Failed -> if (previous != state) {
                showStatus(downloadFailureText(state), R.color.glass_error)
            }

            is ModelDownloadState.Cancelled -> if (previous != state) {
                val percent = if (state.total > 0L) {
                    ((state.bytes * 100L) / state.total).coerceIn(0L, 100L).toInt()
                } else {
                    0
                }
                showStatus(
                    getString(R.string.ai_translate_model_status_paused, percent),
                    R.color.glass_text_secondary
                )
            }

            else -> Unit
        }
    }

    private fun onDownloadCompleted(state: ModelDownloadState.Completed) {
        if (OnDeviceModelStore.findModel(this, state.path) == null) {
            return
        }
        if (selectedOnDeviceModelPath != state.path) {
            releaseEngineBestEffort()
            selectedOnDeviceModelPath = state.path
        }
        refreshOnDeviceSummary()
        updateActionButtons()
        refreshInstalledModels()
        refreshResourceInfo()
        renderRecommendedCards()
    }

    private fun selectInstalledModel(path: String, displayName: String) {
        if (OnDeviceModelStore.findModel(this, path) == null) {
            refreshInstalledModels()
            renderRecommendedCards()
            return
        }
        if (selectedOnDeviceModelPath != path) {
            // Free the previously loaded model before switching the preference.
            releaseEngineBestEffort()
            selectedOnDeviceModelPath = path
        }
        refreshOnDeviceSummary()
        updateActionButtons()
        refreshInstalledModels()
        renderRecommendedCards()
        showStatus(
            getString(R.string.ai_translate_model_selected_hint, displayName),
            R.color.glass_success
        )
    }

    private fun onUseRecommendedModel(model: RecommendedModel) {
        val path = ModelDownloadManager.installedPath(this, model) ?: return
        selectInstalledModel(path, model.displayName)
    }

    private fun onDownloadClicked(model: RecommendedModel) {
        if (!ModelDownloadManager.start(this, model)) {
            showStatus(
                getString(R.string.ai_translate_model_status_busy),
                R.color.glass_text_secondary
            )
            return
        }
        showStatus(
            getString(R.string.ai_translate_model_status_starting, model.displayName),
            R.color.glass_text_secondary
        )
    }

    private fun releaseEngineBestEffort() {
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    OnDeviceTranslationEngine.shared.release()
                } catch (_: Exception) {
                    // Best effort: the engine may not be loaded or may still be generating.
                }
            }
        }
    }

    private fun buildRecommendedCard(model: RecommendedModel): RecommendedCardViews {
        val pad = dp(12)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = ContextCompat.getDrawable(
                this@SubtitleTranslationSettingsActivity,
                R.drawable.bg_glass_input
            )
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = cardText(model.displayName, 15f, R.color.glass_text_primary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tag = cardText(
            getString(tagLabelRes(model.tag)),
            10.5f,
            R.color.glass_accent,
            bold = true
        )
        titleRow.addView(title)
        titleRow.addView(tag)
        card.addView(titleRow)

        card.addView(
            cardText(
                getString(
                    R.string.ai_translate_model_meta,
                    model.version,
                    model.quantization,
                    OnDeviceModelStore.formatBytes(model.sizeBytes)
                ),
                12f,
                R.color.glass_text_secondary
            ).apply { layoutParams = matchWidth(2) }
        )

        card.addView(
            cardText(modelDescription(model.id), 12.5f, R.color.glass_text_secondary).apply {
                layoutParams = matchWidth(6)
            }
        )

        val languages = if (model.languageCount != null) {
            getString(R.string.ai_translate_model_languages_count, model.languageCount)
        } else {
            getString(R.string.ai_translate_model_languages_multilingual)
        }
        card.addView(
            cardText(
                getString(R.string.ai_translate_model_info, model.licenseId, languages),
                11.5f,
                R.color.glass_text_secondary
            ).apply { layoutParams = matchWidth(4) }
        )
        card.addView(
            cardText(
                getString(
                    R.string.ai_translate_model_memory,
                    OnDeviceModelStore.formatBytes(model.minAvailableMemoryBytes),
                    model.recommendedDeviceRamGb
                ),
                11.5f,
                R.color.glass_text_secondary
            ).apply { layoutParams = matchWidth(2) }
        )

        val source = cardText(
            getString(R.string.ai_translate_model_source, sourceLabel(model)),
            11.5f,
            R.color.glass_accent,
            bold = true
        ).apply {
            layoutParams = matchWidth(4)
            isClickable = true
            isFocusable = true
            setOnClickListener { openSource(model.sourceUrl) }
        }
        card.addView(source)

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = false
            progressTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this@SubtitleTranslationSettingsActivity,
                    R.color.glass_accent
                )
            )
            layoutParams = matchWidth(8)
            visibility = View.GONE
        }
        card.addView(progress)

        val status = cardText("", 12f, R.color.glass_text_secondary).apply {
            layoutParams = matchWidth(6)
            visibility = View.GONE
        }
        card.addView(status)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWidth(8)
        }
        val primary = glassButton(R.string.ai_translate_model_download, primary = true)
        val cancel = glassButton(R.string.ai_translate_model_cancel, primary = false)
        val use = glassButton(R.string.ai_translate_model_use, primary = false)
        buttons.addView(primary, buttonParams(first = true))
        buttons.addView(cancel, buttonParams(first = false))
        buttons.addView(use, buttonParams(first = false))
        card.addView(buttons)

        val views = RecommendedCardViews(card, progress, status, primary, cancel, use)
        primary.setOnClickListener { onDownloadClicked(model) }
        cancel.setOnClickListener { ModelDownloadManager.cancel() }
        use.setOnClickListener { onUseRecommendedModel(model) }
        return views
    }

    private fun renderRecommendedCards() {
        val state = lastDownloadState
        val activeId = when (state) {
            is ModelDownloadState.Downloading -> state.modelId
            is ModelDownloadState.Verifying -> state.modelId
            else -> null
        }
        val anyActive = activeId != null
        val secondary = ContextCompat.getColor(this, R.color.glass_text_secondary)
        val success = ContextCompat.getColor(this, R.color.glass_success)
        val error = ContextCompat.getColor(this, R.color.glass_error)

        for (model in RecommendedModels.ALL) {
            val card = recommendedCards[model.id] ?: continue
            // Reset per-card state before applying the current snapshot.
            card.progress.visibility = View.GONE
            card.progress.isIndeterminate = false
            card.progress.progress = 0
            card.status.visibility = View.GONE
            card.primary.visibility = View.VISIBLE
            card.primary.isEnabled = true
            card.primary.alpha = 1f
            card.primary.text = getString(R.string.ai_translate_model_download)
            card.cancel.visibility = View.GONE
            card.use.visibility = View.GONE
            card.use.isEnabled = true
            card.use.alpha = 1f
            card.use.text = getString(R.string.ai_translate_model_use)

            val installedPath = ModelDownloadManager.installedPath(this, model)
            val partBytes = ModelDownloadManager.partialBytes(this, model)
            val isActive = activeId == model.id

            if (installedPath != null) {
                card.primary.visibility = View.GONE
                card.status.visibility = View.VISIBLE
                card.status.text = getString(R.string.ai_translate_model_status_installed)
                card.status.setTextColor(success)
                val selected = installedPath == selectedOnDeviceModelPath.trim()
                card.use.visibility = View.VISIBLE
                card.use.isEnabled = !selected
                card.use.alpha = if (selected) 0.6f else 1f
                card.use.text = getString(
                    if (selected) {
                        R.string.ai_translate_model_selected
                    } else {
                        R.string.ai_translate_model_use
                    }
                )
                continue
            }

            when {
                isActive && state is ModelDownloadState.Downloading -> {
                    card.primary.visibility = View.GONE
                    card.cancel.visibility = View.VISIBLE
                    card.progress.visibility = View.VISIBLE
                    card.progress.progress = fractionToProgress(state.bytes, state.total)
                    card.status.visibility = View.VISIBLE
                    card.status.text = downloadingText(state)
                    card.status.setTextColor(secondary)
                }

                isActive && state is ModelDownloadState.Verifying -> {
                    card.primary.visibility = View.GONE
                    card.progress.visibility = View.VISIBLE
                    card.progress.isIndeterminate = true
                    card.status.visibility = View.VISIBLE
                    card.status.text = getString(R.string.ai_translate_model_status_verifying)
                    card.status.setTextColor(secondary)
                }

                isActive && state is ModelDownloadState.Failed -> {
                    card.primary.text = getString(
                        if (state.resumable) {
                            R.string.ai_translate_model_resume
                        } else {
                            R.string.ai_translate_model_retry
                        }
                    )
                    card.status.visibility = View.VISIBLE
                    card.status.text = downloadFailureText(state)
                    card.status.setTextColor(error)
                    if (state.resumableBytes > 0L && model.sizeBytes > 0L) {
                        card.progress.visibility = View.VISIBLE
                        card.progress.progress = fractionToProgress(
                            state.resumableBytes,
                            model.sizeBytes
                        )
                    }
                }

                isActive && state is ModelDownloadState.Cancelled -> {
                    card.primary.text = getString(R.string.ai_translate_model_resume)
                    card.status.visibility = View.VISIBLE
                    card.status.text = getString(
                        R.string.ai_translate_model_status_partial,
                        OnDeviceModelStore.formatBytes(state.bytes),
                        OnDeviceModelStore.formatBytes(state.total)
                    )
                    card.status.setTextColor(secondary)
                    if (state.total > 0L) {
                        card.progress.visibility = View.VISIBLE
                        card.progress.progress = fractionToProgress(state.bytes, state.total)
                    }
                }

                else -> {
                    if (partBytes > 0L && partBytes < model.sizeBytes) {
                        val percent = ((partBytes * 100L) / model.sizeBytes)
                            .coerceIn(0L, 100L).toInt()
                        card.primary.text = getString(
                            R.string.ai_translate_model_resume_percent,
                            percent
                        )
                        card.progress.visibility = View.VISIBLE
                        card.progress.progress = fractionToProgress(partBytes, model.sizeBytes)
                        card.status.visibility = View.VISIBLE
                        card.status.text = getString(
                            R.string.ai_translate_model_status_partial,
                            OnDeviceModelStore.formatBytes(partBytes),
                            OnDeviceModelStore.formatBytes(model.sizeBytes)
                        )
                        card.status.setTextColor(secondary)
                    }
                    // Only one download can run at a time: other cards are disabled while busy.
                    if (anyActive) {
                        card.primary.isEnabled = false
                        card.primary.alpha = 0.5f
                    }
                }
            }
        }
    }

    private fun refreshInstalledModels() {
        val container = binding.installedModelsContainer
        container.removeAllViews()
        val models = OnDeviceModelStore.listModels(this)
        if (models.isEmpty()) {
            container.addView(
                cardText(
                    getString(R.string.ai_translate_model_installed_empty),
                    12f,
                    R.color.glass_text_secondary
                ).apply { layoutParams = matchWidth(2) }
            )
            return
        }
        val selected = selectedOnDeviceModelPath.trim()
        for (model in models) {
            val catalog = RecommendedModels.findByFileName(model.file.name)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val pad = dp(12)
                setPadding(pad, pad, pad, pad)
                background = ContextCompat.getDrawable(
                    this@SubtitleTranslationSettingsActivity,
                    R.drawable.bg_glass_input
                )
                layoutParams = matchWidth(8)
            }
            val displayName = catalog?.displayName ?: model.file.name
            row.addView(cardText(displayName, 13.5f, R.color.glass_text_primary, bold = true))
            val header = GgufModelFile.describe(model.file).orEmpty()
            val metaText = buildString {
                append(model.file.name)
                append(" · ")
                append(OnDeviceModelStore.formatBytes(model.sizeBytes))
                if (header.isNotEmpty()) {
                    append(" · ")
                    append(header)
                }
                if (catalog != null) {
                    append(" · ")
                    append(catalog.quantization)
                }
            }
            row.addView(
                cardText(metaText, 11.5f, R.color.glass_text_secondary).apply {
                    layoutParams = matchWidth(2)
                }
            )

            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = matchWidth(8)
            }
            val isSelected = model.path == selected
            val use = glassButton(
                if (isSelected) {
                    R.string.ai_translate_model_selected
                } else {
                    R.string.ai_translate_model_use
                },
                primary = !isSelected
            ).apply {
                isEnabled = !isSelected
                alpha = if (isSelected) 0.6f else 1f
                setOnClickListener { selectInstalledModel(model.path, displayName) }
            }
            val delete = glassButton(
                R.string.ai_translate_ondevice_delete,
                primary = false
            ).apply {
                setOnClickListener { confirmDeleteInstalledModel(model.path) }
            }
            buttons.addView(use, buttonParams(first = true))
            buttons.addView(delete, buttonParams(first = false))
            row.addView(buttons)
            container.addView(row)
        }
    }

    private fun confirmDeleteInstalledModel(path: String) {
        val file = OnDeviceModelStore.findModel(this, path)
        if (file == null) {
            refreshInstalledModels()
            renderRecommendedCards()
            return
        }
        AlertDialog.Builder(this, ThemeHelper.getDialogTheme(this))
            .setTitle(R.string.ai_translate_ondevice_delete_title)
            .setMessage(getString(R.string.ai_translate_ondevice_delete_message, file.name))
            .setPositiveButton(R.string.ai_translate_ondevice_delete) { _, _ ->
                deleteImportedModel(path)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshResourceInfo() {
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                val activityManager = getSystemService(ActivityManager::class.java)
                val memoryInfo = ActivityManager.MemoryInfo()
                activityManager?.getMemoryInfo(memoryInfo)
                val availableMemory = memoryInfo.availMem
                val usableStorage =
                    OnDeviceModelStore.modelsDir(this@SubtitleTranslationSettingsActivity)
                        .usableSpace
                availableMemory to usableStorage
            }
            if (isDestroyed) return@launch
            binding.onDeviceResourceInfo.text = getString(
                R.string.ai_translate_model_resource_info,
                OnDeviceModelStore.formatBytes(info.first.coerceAtLeast(0L)),
                OnDeviceModelStore.formatBytes(info.second.coerceAtLeast(0L))
            )
        }
    }

    private fun refreshCacheStats() {
        scope.launch {
            val stats = try {
                withContext(Dispatchers.IO) {
                    SubtitleTranslationRepository.get(this@SubtitleTranslationSettingsActivity)
                        .stats()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            updateCacheStats(stats)
        }
    }

    private fun updateCacheStats(stats: CacheStats?) {
        binding.cacheStatsText.text = if (stats == null) {
            getString(R.string.ai_translate_cache_stats_unavailable)
        } else {
            getString(
                R.string.ai_translate_cache_stats,
                stats.entryCount,
                stats.scopeCount,
                OnDeviceModelStore.formatBytes(stats.textBytes),
                stats.timelineCount
            )
        }
    }

    private fun clearTranslationCache() {
        if (isClearingCache) return
        isClearingCache = true
        binding.clearCacheButton.isEnabled = false
        binding.clearCacheButton.alpha = 0.55f
        showStatus(
            getString(R.string.ai_translate_cache_clearing),
            R.color.glass_text_secondary
        )
        scope.launch {
            val cleared = try {
                withContext(Dispatchers.IO) {
                    // Legacy in-memory cache + the persistent Room cache must both be cleared.
                    SubtitleTranslationService.clearCache()
                    SubtitleTranslationRepository.get(this@SubtitleTranslationSettingsActivity)
                        .clearAll()
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            isClearingCache = false
            binding.clearCacheButton.isEnabled = true
            binding.clearCacheButton.alpha = 1f
            if (cleared) {
                showStatus(
                    getString(R.string.ai_translate_cache_cleared),
                    R.color.glass_success
                )
                refreshCacheStats()
            } else {
                showStatus(
                    getString(R.string.ai_translate_cache_clear_failed),
                    R.color.glass_error
                )
            }
        }
    }

    private fun showBufferModePicker() {
        val modes = PrefetchBufferMode.entries
        val checked = modes.indexOf(selectedBufferMode).coerceAtLeast(0)
        val labels = modes.map { getString(bufferModeLabelRes(it)) }.toTypedArray()
        AlertDialog.Builder(this, ThemeHelper.getDialogTheme(this))
            .setTitle(R.string.ai_translate_prefetch_setting_buffer_dialog)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                selectedBufferMode = modes[which]
                updatePrefetchBufferLabel()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updatePrefetchBufferLabel() {
        binding.prefetchBufferButton.text =
            getString(bufferModeLabelRes(selectedBufferMode)) + "  ▾"
    }

    private fun bufferModeLabelRes(mode: PrefetchBufferMode): Int = when (mode) {
        PrefetchBufferMode.AUTO -> R.string.ai_translate_prefetch_setting_buffer_auto
        PrefetchBufferMode.SEC_30 -> R.string.ai_translate_prefetch_setting_buffer_30
        PrefetchBufferMode.SEC_60 -> R.string.ai_translate_prefetch_setting_buffer_60
        PrefetchBufferMode.SEC_120 -> R.string.ai_translate_prefetch_setting_buffer_120
    }

    private fun updateAppearanceLabels() {
        binding.captionFontScaleButton.text = getString(
            R.string.ai_translate_caption_font_scale_value,
            (captionFontScale * 100f).roundToInt()
        )
        binding.captionBottomOffsetButton.text = getString(
            R.string.ai_translate_caption_bottom_offset_value,
            captionBottomOffsetDp
        )
        binding.captionOpacityButton.text = getString(
            R.string.ai_translate_caption_opacity_value,
            (captionOpacity * 100f).roundToInt()
        )
    }

    private fun cycleFloatPreset(presets: FloatArray, current: Float): Float {
        val index = presets.indexOfFirst { abs(it - current) < 0.001f }
        if (index >= 0) return presets[(index + 1) % presets.size]
        return presets.firstOrNull { it > current } ?: presets.first()
    }

    private fun cycleIntPreset(presets: IntArray, current: Int): Int {
        val index = presets.indexOf(current)
        if (index >= 0) return presets[(index + 1) % presets.size]
        return presets.firstOrNull { it > current } ?: presets.first()
    }

    private fun downloadFailureText(state: ModelDownloadState.Failed): String {
        val res = when (state.failure) {
            ModelDownloadFailure.STORAGE -> R.string.ai_translate_model_error_storage
            ModelDownloadFailure.NETWORK -> R.string.ai_translate_model_error_network
            ModelDownloadFailure.TIMEOUT -> R.string.ai_translate_model_error_timeout
            ModelDownloadFailure.TLS -> R.string.ai_translate_model_error_tls
            ModelDownloadFailure.HTTP -> R.string.ai_translate_model_error_http
            ModelDownloadFailure.SIZE_MISMATCH -> R.string.ai_translate_model_error_size
            ModelDownloadFailure.CHECKSUM_MISMATCH -> R.string.ai_translate_model_error_checksum
            ModelDownloadFailure.INVALID_GGUF -> R.string.ai_translate_model_error_gguf
            ModelDownloadFailure.IO -> R.string.ai_translate_model_error_io
            ModelDownloadFailure.CANCELLED -> R.string.ai_translate_model_error_cancelled
            ModelDownloadFailure.UNKNOWN -> R.string.ai_translate_model_error_unknown
        }
        return if (state.failure == ModelDownloadFailure.HTTP && state.httpCode != null) {
            getString(res, state.httpCode)
        } else {
            getString(res)
        }
    }

    private fun downloadingText(state: ModelDownloadState.Downloading): String = if (state.bytesPerSecond > 0L) {
        getString(
            R.string.ai_translate_model_status_downloading,
            OnDeviceModelStore.formatBytes(state.bytes),
            OnDeviceModelStore.formatBytes(state.total),
            OnDeviceModelStore.formatBytes(state.bytesPerSecond)
        )
    } else {
        getString(
            R.string.ai_translate_model_status_downloading_nospeed,
            OnDeviceModelStore.formatBytes(state.bytes),
            OnDeviceModelStore.formatBytes(state.total)
        )
    }

    private fun fractionToProgress(bytes: Long, total: Long): Int = if (total <= 0L) 0 else ((bytes * 1000L) / total).coerceIn(0L, 1000L).toInt()

    private fun modelDisplayName(modelId: String): String = RecommendedModels.findById(modelId)?.displayName ?: modelId

    private fun modelDescription(modelId: String): String = getString(
        when (modelId) {
            RecommendedModels.HY_MT2_ID -> R.string.ai_translate_model_desc_hy_mt2
            RecommendedModels.QWEN_05B_ID -> R.string.ai_translate_model_desc_qwen_05b
            RecommendedModels.QWEN_15B_ID -> R.string.ai_translate_model_desc_qwen_15b
            else -> R.string.ai_translate_model_desc_generic
        }
    )

    private fun tagLabelRes(tag: ModelTag): Int = when (tag) {
        ModelTag.DEDICATED_TRANSLATION -> R.string.ai_translate_model_tag_dedicated
        ModelTag.GENERAL_PURPOSE -> R.string.ai_translate_model_tag_general
    }

    private fun sourceLabel(model: RecommendedModel): String {
        val labels = ArrayList<String>(3)
        if (model.urls.any { it.contains("modelscope.cn") }) {
            labels += getString(R.string.ai_translate_model_source_modelscope)
        }
        if (model.urls.any { it.contains("huggingface.co") }) {
            labels += getString(R.string.ai_translate_model_source_hf)
        }
        if (model.urls.any { it.contains("hf-mirror.com") }) {
            labels += getString(R.string.ai_translate_model_source_hf_mirror)
        }
        return labels.joinToString(" · ")
    }

    private fun openSource(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            showStatus(
                getString(R.string.ai_translate_model_source_open_failed),
                R.color.glass_text_secondary
            )
        }
    }

    private fun cardText(
        text: CharSequence,
        sizeSp: Float,
        colorRes: Int,
        bold: Boolean = false
    ): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(ContextCompat.getColor(this@SubtitleTranslationSettingsActivity, colorRes))
        if (bold) {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        setLineSpacing(0f, 1.12f)
    }

    private fun glassButton(textRes: Int, primary: Boolean): AppCompatButton = AppCompatButton(this).apply {
        text = getString(textRes)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(
            ContextCompat.getColor(
                this@SubtitleTranslationSettingsActivity,
                if (primary) R.color.glass_button_text else R.color.glass_text_primary
            )
        )
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setBackgroundResource(
            if (primary) {
                R.drawable.bg_glass_button_primary
            } else {
                R.drawable.bg_glass_button_secondary
            }
        )
        backgroundTintList = null
        stateListAnimator = null
        minimumHeight = dp(42)
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun buttonParams(first: Boolean): LinearLayout.LayoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        if (!first) marginStart = dp(6)
    }

    private fun matchWidth(topDp: Int = 0): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(topDp) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private class RecommendedCardViews(
        val root: LinearLayout,
        val progress: ProgressBar,
        val status: TextView,
        val primary: AppCompatButton,
        val cancel: AppCompatButton,
        val use: AppCompatButton
    )

    private fun showFormFailure(config: SubtitleTranslationConfig, failure: TranslationFailure) {
        showStatus(SubtitleTranslationMessages.failureMessage(this, failure), R.color.glass_error)
        when (failure) {
            TranslationFailure.INVALID_API_KEY -> binding.deepSeekApiKey.requestFocus()

            TranslationFailure.INVALID_MODEL -> {
                val field = if (config.provider == TranslationProvider.DEEPSEEK) {
                    binding.deepSeekModel
                } else {
                    binding.localModel
                }
                field.requestFocus()
            }

            TranslationFailure.INVALID_URL -> {
                val field = if (config.provider == TranslationProvider.DEEPSEEK) {
                    binding.deepSeekBaseUrl
                } else {
                    binding.localBaseUrl
                }
                field.requestFocus()
            }

            TranslationFailure.MODEL_MISSING -> {
                binding.providerGroup.check(R.id.providerOnDevice)
                updateProviderUi()
            }

            else -> Unit
        }
    }

    private fun setTesting(testing: Boolean) {
        isTesting = testing
        updateActionButtons()
    }

    private fun showStatus(message: String, colorRes: Int) {
        binding.statusText.visibility = View.VISIBLE
        binding.statusText.text = message
        binding.statusText.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun hideKeyboard() {
        currentFocus?.let { focused ->
            val inputMethodManager =
                getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            inputMethodManager?.hideSoftInputFromWindow(focused.windowToken, 0)
            focused.clearFocus()
        }
    }

    private companion object {
        const val KEY_LANGUAGE = "selected_target_language"
        const val KEY_ON_DEVICE_MODEL = "selected_on_device_model"
        const val KEY_BUFFER_MODE = "selected_prefetch_buffer_mode"
        const val KEY_FONT_SCALE = "caption_font_scale_draft"
        const val KEY_BOTTOM_OFFSET = "caption_bottom_offset_draft"
        const val KEY_OPACITY = "caption_opacity_draft"

        val FONT_SCALE_PRESETS = floatArrayOf(1.0f, 1.2f, 1.4f)
        val BOTTOM_OFFSET_PRESETS = intArrayOf(0, 24, 48)
        val OPACITY_PRESETS = floatArrayOf(1.0f, 0.85f, 0.7f)
    }
}
