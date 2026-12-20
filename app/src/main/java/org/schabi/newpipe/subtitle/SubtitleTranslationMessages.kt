/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle

import android.content.Context
import org.schabi.newpipe.R

/**
 * Maps translation state and failure categories to localised, user-facing text.
 */
object SubtitleTranslationMessages {
    fun providerName(context: Context, provider: TranslationProvider): String {
        return when (provider) {
            TranslationProvider.DEEPSEEK -> "DeepSeek"

            TranslationProvider.LOCAL ->
                context.getString(R.string.ai_translate_provider_local_short)

            TranslationProvider.ON_DEVICE ->
                context.getString(R.string.ai_translate_provider_ondevice_short)
        }
    }

    fun loadingStatus(context: Context, provider: TranslationProvider): String {
        return context.getString(R.string.ai_translate_status_loading, providerName(context, provider))
    }

    fun doneStatus(context: Context, provider: TranslationProvider): String {
        return context.getString(R.string.ai_translate_status_done, providerName(context, provider))
    }

    fun failureMessage(context: Context, failure: TranslationFailure?): String {
        val resource = when (failure) {
            TranslationFailure.NOT_CONFIGURED -> R.string.ai_translate_error_not_configured

            TranslationFailure.INVALID_URL -> R.string.ai_translate_error_invalid_url

            TranslationFailure.INVALID_API_KEY -> R.string.ai_translate_error_invalid_api_key

            TranslationFailure.INVALID_MODEL -> R.string.ai_translate_error_invalid_model

            TranslationFailure.AUTHENTICATION -> R.string.ai_translate_error_authentication

            TranslationFailure.QUOTA -> R.string.ai_translate_error_quota

            TranslationFailure.RATE_LIMIT -> R.string.ai_translate_error_rate_limit

            TranslationFailure.TIMEOUT -> R.string.ai_translate_error_timeout

            TranslationFailure.NETWORK -> R.string.ai_translate_error_network

            TranslationFailure.SERVER -> R.string.ai_translate_error_server

            TranslationFailure.REQUEST_REJECTED -> R.string.ai_translate_error_request_rejected

            TranslationFailure.INVALID_RESPONSE -> R.string.ai_translate_error_invalid_response

            TranslationFailure.MODEL_MISSING -> R.string.ai_translate_error_model_missing

            TranslationFailure.MODEL_INVALID -> R.string.ai_translate_error_model_invalid

            TranslationFailure.MODEL_LOAD_FAILED -> R.string.ai_translate_error_model_load_failed

            TranslationFailure.OUT_OF_MEMORY -> R.string.ai_translate_error_out_of_memory

            TranslationFailure.CONTEXT_OVERFLOW -> R.string.ai_translate_error_context_overflow

            TranslationFailure.DEVICE_UNSUPPORTED ->
                R.string.ai_translate_error_device_unsupported

            TranslationFailure.INFERENCE_FAILED -> R.string.ai_translate_error_inference_failed

            TranslationFailure.UNKNOWN, null -> R.string.ai_translate_error_unknown
        }
        return context.getString(resource)
    }
}
