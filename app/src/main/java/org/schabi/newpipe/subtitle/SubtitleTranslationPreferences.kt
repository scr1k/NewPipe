/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import android.app.Activity
import android.content.Context
import android.content.Intent
import java.util.Locale
import org.schabi.newpipe.settings.SubtitleTranslationSettingsActivity

/**
 * Reads and writes the AI subtitle translation settings.
 *
 * Plain text API keys are encrypted through [SubtitleSecretStore] whenever they cross the
 * storage boundary. The rest of the settings are ordinary SharedPreferences values.
 */
object SubtitleTranslationPreferences {
    const val PREFS_NAME = "subtitle_translation_preferences"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_DEEPSEEK_API_KEY = "deepseek_api_key"
    private const val KEY_DEEPSEEK_BASE_URL = "deepseek_base_url"
    private const val KEY_DEEPSEEK_MODEL = "deepseek_model"
    private const val KEY_LOCAL_API_KEY = "local_api_key"
    private const val KEY_LOCAL_BASE_URL = "local_base_url"
    private const val KEY_LOCAL_MODEL = "local_model"
    private const val KEY_ON_DEVICE_MODEL_PATH = "on_device_model_path"
    private const val KEY_ON_DEVICE_CONTEXT_SIZE = "on_device_context_size"
    private const val KEY_ON_DEVICE_THREADS = "on_device_threads"
    private const val KEY_TARGET_LANGUAGE = "target_language"
    private const val KEY_SHOW_ORIGINAL = "show_original"

    @JvmStatic
    fun load(context: Context): SubtitleTranslationConfig {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val secrets = SubtitleSecretStore(appContext)
        val defaultLanguage = TranslationLanguages.defaultCode(Locale.getDefault())
        return SubtitleTranslationConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            provider = TranslationProvider.fromId(prefs.getString(KEY_PROVIDER, null)),
            deepSeekApiKey = secrets.decrypt(prefs.getString(KEY_DEEPSEEK_API_KEY, "") ?: ""),
            deepSeekBaseUrl = prefs.getString(
                KEY_DEEPSEEK_BASE_URL,
                DEFAULT_DEEPSEEK_BASE_URL
            ) ?: DEFAULT_DEEPSEEK_BASE_URL,
            deepSeekModel = prefs.getString(
                KEY_DEEPSEEK_MODEL,
                DEFAULT_DEEPSEEK_MODEL
            ) ?: DEFAULT_DEEPSEEK_MODEL,
            localBaseUrl = prefs.getString(
                KEY_LOCAL_BASE_URL,
                DEFAULT_LOCAL_BASE_URL
            ) ?: DEFAULT_LOCAL_BASE_URL,
            localModel = prefs.getString(
                KEY_LOCAL_MODEL,
                DEFAULT_LOCAL_MODEL
            ) ?: DEFAULT_LOCAL_MODEL,
            localApiKey = secrets.decrypt(prefs.getString(KEY_LOCAL_API_KEY, "") ?: ""),
            onDeviceModelPath = prefs.getString(KEY_ON_DEVICE_MODEL_PATH, "") ?: "",
            onDeviceContextSize = prefs.getInt(
                KEY_ON_DEVICE_CONTEXT_SIZE,
                DEFAULT_ON_DEVICE_CONTEXT_SIZE
            ),
            onDeviceThreads = prefs.getInt(KEY_ON_DEVICE_THREADS, DEFAULT_ON_DEVICE_THREADS),
            targetLanguage = prefs.getString(KEY_TARGET_LANGUAGE, defaultLanguage)
                ?.takeIf { code -> TranslationLanguages.ALL.any { it.code == code } }
                ?: defaultLanguage,
            showOriginal = prefs.getBoolean(KEY_SHOW_ORIGINAL, true)
        )
    }

    @JvmStatic
    fun save(context: Context, config: SubtitleTranslationConfig) {
        val appContext = context.applicationContext
        val secrets = SubtitleSecretStore(appContext)
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_PROVIDER, config.provider.id)
            .putString(KEY_DEEPSEEK_API_KEY, secrets.encrypt(config.deepSeekApiKey.trim()))
            .putString(KEY_DEEPSEEK_BASE_URL, config.deepSeekBaseUrl.trim())
            .putString(KEY_DEEPSEEK_MODEL, config.deepSeekModel.trim())
            .putString(KEY_LOCAL_API_KEY, secrets.encrypt(config.localApiKey.trim()))
            .putString(KEY_LOCAL_BASE_URL, config.localBaseUrl.trim())
            .putString(KEY_LOCAL_MODEL, config.localModel.trim())
            .putString(KEY_ON_DEVICE_MODEL_PATH, config.onDeviceModelPath.trim())
            .putInt(KEY_ON_DEVICE_CONTEXT_SIZE, config.onDeviceContextSize)
            .putInt(KEY_ON_DEVICE_THREADS, config.onDeviceThreads)
            .putString(KEY_TARGET_LANGUAGE, config.targetLanguage)
            .putBoolean(KEY_SHOW_ORIGINAL, config.showOriginal)
            .apply()
    }

    @JvmStatic
    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    @JvmStatic
    fun isUsable(context: Context): Boolean = load(context).isUsable()

    /**
     * Opens the dedicated glass-styled configuration screen from either an Activity or the
     * application context used by the player service.
     */
    @JvmStatic
    fun openSettings(context: Context): Boolean {
        val intent = Intent(context, SubtitleTranslationSettingsActivity::class.java)
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
