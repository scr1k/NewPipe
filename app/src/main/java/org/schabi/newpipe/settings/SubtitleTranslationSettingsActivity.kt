/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.settings

import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.schabi.newpipe.R
import org.schabi.newpipe.databinding.ActivitySubtitleTranslationSettingsBinding
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.SubtitleTranslationMessages
import org.schabi.newpipe.subtitle.SubtitleTranslationPreferences
import org.schabi.newpipe.subtitle.SubtitleTranslationService
import org.schabi.newpipe.subtitle.TranslationFailure
import org.schabi.newpipe.subtitle.TranslationLanguages
import org.schabi.newpipe.subtitle.TranslationProvider
import org.schabi.newpipe.util.ThemeHelper

/**
 * Dedicated liquid-glass configuration screen for AI subtitle translation.
 *
 * It deliberately does not use a generic PreferenceScreen: the hero card, engine selector, live
 * connection test and form validation are part of the visual identity of this fork.
 */
class SubtitleTranslationSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySubtitleTranslationSettingsBinding
    private val service = SubtitleTranslationService()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var selectedLanguageCode: String = "en"
    private var isTesting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(ThemeHelper.getSettingsThemeStyle(this))
        super.onCreate(savedInstanceState)
        binding = ActivitySubtitleTranslationSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val config = SubtitleTranslationPreferences.load(this)
        selectedLanguageCode = config.targetLanguage
        populateForm(config)
        setupListeners()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LANGUAGE, selectedLanguageCode)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        selectedLanguageCode = savedInstanceState.getString(KEY_LANGUAGE) ?: selectedLanguageCode
        updateTargetLanguageLabel()
        updateProviderUi()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun populateForm(config: SubtitleTranslationConfig) {
        binding.providerGroup.check(
            if (config.provider == TranslationProvider.DEEPSEEK) {
                R.id.providerDeepSeek
            } else {
                R.id.providerLocal
            }
        )
        binding.deepSeekApiKey.setText(config.deepSeekApiKey)
        binding.deepSeekModel.setText(config.deepSeekModel)
        binding.deepSeekBaseUrl.setText(config.deepSeekBaseUrl)
        binding.localBaseUrl.setText(config.localBaseUrl)
        binding.localModel.setText(config.localModel)
        binding.localApiKey.setText(config.localApiKey)
        binding.enabledSwitch.isChecked = config.enabled
        binding.showOriginalSwitch.isChecked = config.showOriginal
        updateTargetLanguageLabel()
        updateProviderUi()
    }

    private fun setupListeners() {
        binding.backButton.setOnClickListener { finish() }
        binding.providerGroup.setOnCheckedChangeListener { _, _ -> updateProviderUi() }
        binding.targetLanguageButton.setOnClickListener { showLanguagePicker() }
        binding.saveButton.setOnClickListener { saveSettings() }
        binding.testButton.setOnClickListener { testConnection() }
        binding.clearCacheButton.setOnClickListener {
            SubtitleTranslationService.clearCache()
            showStatus(getString(R.string.ai_translate_cache_cleared), R.color.glass_success)
        }
    }

    private fun updateProviderUi() {
        val isDeepSeek = binding.providerGroup.checkedRadioButtonId == R.id.providerDeepSeek
        binding.deepSeekFields.visibility = if (isDeepSeek) View.VISIBLE else View.GONE
        binding.localFields.visibility = if (isDeepSeek) View.GONE else View.VISIBLE
        binding.providerHint.setText(
            if (isDeepSeek) {
                R.string.ai_translate_provider_deepseek_hint
            } else {
                R.string.ai_translate_provider_local_hint
            }
        )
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
        val provider = if (binding.providerGroup.checkedRadioButtonId == R.id.providerLocal) {
            TranslationProvider.LOCAL
        } else {
            TranslationProvider.DEEPSEEK
        }
        return SubtitleTranslationConfig(
            enabled = binding.enabledSwitch.isChecked,
            provider = provider,
            deepSeekApiKey = binding.deepSeekApiKey.text.toString().trim(),
            deepSeekBaseUrl = binding.deepSeekBaseUrl.text.toString().trim(),
            deepSeekModel = binding.deepSeekModel.text.toString().trim(),
            localBaseUrl = binding.localBaseUrl.text.toString().trim(),
            localModel = binding.localModel.text.toString().trim(),
            localApiKey = binding.localApiKey.text.toString().trim(),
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
        hideKeyboard()
        showStatus(getString(R.string.ai_translate_settings_saved), R.color.glass_success)
    }

    private fun testConnection() {
        if (isTesting) {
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

            else -> Unit
        }
    }

    private fun setTesting(testing: Boolean) {
        isTesting = testing
        binding.testButton.isEnabled = !testing
        binding.saveButton.isEnabled = !testing
        binding.testButton.alpha = if (testing) 0.55f else 1f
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
    }
}
