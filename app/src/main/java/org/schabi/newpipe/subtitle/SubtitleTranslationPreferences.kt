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
import org.schabi.newpipe.subtitle.prefetch.PrefetchBufferMode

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
    private const val KEY_PREFETCH_ENABLED = "prefetch_enabled"
    private const val KEY_PREFETCH_BUFFER_MODE = "prefetch_buffer_mode"
    private const val KEY_PREFETCH_CONTINUE_WHEN_PAUSED = "prefetch_continue_when_paused"
    private const val KEY_PREFETCH_FALLBACK_REALTIME = "prefetch_fallback_realtime"
    private const val KEY_GLOSSARY = "glossary"
    private const val KEY_CAPTION_FONT_SCALE = "caption_font_scale"
    private const val KEY_CAPTION_BOTTOM_OFFSET_DP = "caption_bottom_offset_dp"
    private const val KEY_CAPTION_OPACITY = "caption_opacity"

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
            showOriginal = prefs.getBoolean(KEY_SHOW_ORIGINAL, true),
            prefetchEnabled = prefs.getBoolean(KEY_PREFETCH_ENABLED, true),
            prefetchBufferMode = PrefetchBufferMode.fromKey(
                prefs.getString(KEY_PREFETCH_BUFFER_MODE, null)
            ),
            prefetchContinueWhenPaused = prefs.getBoolean(
                KEY_PREFETCH_CONTINUE_WHEN_PAUSED,
                true
            ),
            prefetchFallbackRealtime = prefs.getBoolean(
                KEY_PREFETCH_FALLBACK_REALTIME,
                true
            ),
            glossary = prefs.getString(KEY_GLOSSARY, "") ?: "",
            captionFontScale = prefs.getFloat(KEY_CAPTION_FONT_SCALE, 1.0f)
                .coerceIn(MIN_CAPTION_FONT_SCALE, MAX_CAPTION_FONT_SCALE),
            captionBottomOffsetDp = prefs.getInt(KEY_CAPTION_BOTTOM_OFFSET_DP, 0)
                .coerceIn(MIN_CAPTION_BOTTOM_OFFSET_DP, MAX_CAPTION_BOTTOM_OFFSET_DP),
            captionOpacity = prefs.getFloat(KEY_CAPTION_OPACITY, 1.0f)
                .coerceIn(MIN_CAPTION_OPACITY, 1.0f)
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
            .putBoolean(KEY_PREFETCH_ENABLED, config.prefetchEnabled)
            .putString(KEY_PREFETCH_BUFFER_MODE, config.prefetchBufferMode.key)
            .putBoolean(KEY_PREFETCH_CONTINUE_WHEN_PAUSED, config.prefetchContinueWhenPaused)
            .putBoolean(KEY_PREFETCH_FALLBACK_REALTIME, config.prefetchFallbackRealtime)
            .putString(KEY_GLOSSARY, config.glossary.take(MAX_GLOSSARY_SETTING_CHARS))
            .putFloat(
                KEY_CAPTION_FONT_SCALE,
                config.captionFontScale.coerceIn(MIN_CAPTION_FONT_SCALE, MAX_CAPTION_FONT_SCALE)
            )
            .putInt(
                KEY_CAPTION_BOTTOM_OFFSET_DP,
                config.captionBottomOffsetDp.coerceIn(
                    MIN_CAPTION_BOTTOM_OFFSET_DP,
                    MAX_CAPTION_BOTTOM_OFFSET_DP
                )
            )
            .putFloat(
                KEY_CAPTION_OPACITY,
                config.captionOpacity.coerceIn(MIN_CAPTION_OPACITY, 1.0f)
            )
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

    const val MIN_CAPTION_FONT_SCALE = 0.8f
    const val MAX_CAPTION_FONT_SCALE = 1.6f
    const val MIN_CAPTION_BOTTOM_OFFSET_DP = -32
    const val MAX_CAPTION_BOTTOM_OFFSET_DP = 160
    const val MIN_CAPTION_OPACITY = 0.4f
    const val MAX_CAPTION_OPACITY = 1.0f
    const val MAX_GLOSSARY_SETTING_CHARS = 8000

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
