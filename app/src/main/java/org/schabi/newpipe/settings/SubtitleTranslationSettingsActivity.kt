/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.settings

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.schabi.newpipe.subtitle.ondevice.GgufModelFile
import org.schabi.newpipe.subtitle.ondevice.OnDeviceModelException
import org.schabi.newpipe.subtitle.ondevice.OnDeviceModelStore
import org.schabi.newpipe.subtitle.ondevice.OnDeviceRuntime
import org.schabi.newpipe.subtitle.ondevice.OnDeviceTranslationEngine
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
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LANGUAGE, selectedLanguageCode)
        outState.putString(KEY_ON_DEVICE_MODEL, selectedOnDeviceModelPath)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        selectedLanguageCode = savedInstanceState.getString(KEY_LANGUAGE) ?: selectedLanguageCode
        selectedOnDeviceModelPath = savedInstanceState.getString(KEY_ON_DEVICE_MODEL)
            ?: selectedOnDeviceModelPath
        updateTargetLanguageLabel()
        refreshOnDeviceSummary()
        updateProviderUi()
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
        binding.clearCacheButton.setOnClickListener {
            SubtitleTranslationService.clearCache()
            showStatus(getString(R.string.ai_translate_cache_cleared), R.color.glass_success)
        }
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
        binding.onDeviceModelSummary.text = buildString {
            append(file.name)
            append(" · ")
            append(size)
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
            showOriginal = binding.showOriginalSwitch.isChecked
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
            if (deleted) {
                showStatus(getString(R.string.ai_translate_ondevice_deleted), R.color.glass_success)
            }
        }
    }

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
    }
}
