/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.debug

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.google.android.exoplayer2.text.Cue
import org.schabi.newpipe.R
import org.schabi.newpipe.databinding.ActivitySubtitleGlassPreviewBinding
import org.schabi.newpipe.databinding.PlayerBinding
import org.schabi.newpipe.subtitle.SubtitleTranslationConfig
import org.schabi.newpipe.subtitle.SubtitleTranslationOverlay
import org.schabi.newpipe.subtitle.SubtitleTranslationPreferences
import org.schabi.newpipe.subtitle.TranslationProvider
import org.schabi.newpipe.util.EdgeToEdgeUtils
import org.schabi.newpipe.util.ThemeHelper

/**
 * QA-only harness for capturing the real AI subtitle glass card and player chrome without
 * requiring a live YouTube session or a real model. It is compiled only into debug APKs.
 *
 * The harness points the local-model provider at a stub server on the host forwarded through
 * `adb reverse tcp:18080 tcp:18080`; see docs/LIQUID_GLASS_AI_SUBTITLES.md.
 */
class SubtitleGlassPreviewActivity : AppCompatActivity() {
    private lateinit var overlay: SubtitleTranslationOverlay
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.setTheme(this)
        super.onCreate(savedInstanceState)
        EdgeToEdgeUtils.enableEdgeToEdge(this)

        val preview = ActivitySubtitleGlassPreviewBinding.inflate(layoutInflater)
        setContentView(preview.root)
        val binding: PlayerBinding = preview.previewPlayer
        // MainPlayerUi applies these insets on real playback; the QA harness inflates
        // PlayerBinding directly, so it must apply the same system-bar/cutout padding itself.
        EdgeToEdgeUtils.applySystemBarPadding(binding.playbackControlRoot)

        val baseUrl = intent.getStringExtra(EXTRA_BASE_URL) ?: "http://127.0.0.1:18080/v1"
        val target = intent.getStringExtra(EXTRA_TARGET) ?: "zh-CN"
        val showOriginal = intent.getBooleanExtra(EXTRA_SHOW_ORIGINAL, true)
        SubtitleTranslationPreferences.save(
            this,
            SubtitleTranslationConfig(
                enabled = true,
                provider = TranslationProvider.LOCAL,
                localBaseUrl = baseUrl,
                localModel = "qa-fake-qwen",
                targetLanguage = target,
                showOriginal = showOriginal
            )
        )

        configureFakeVideo(binding)
        overlay = SubtitleTranslationOverlay(this, binding)
        overlay.onTextTracksChanged(true)

        val sampleCue = intent.getStringExtra(EXTRA_CUE)
            ?: "Hello, everyone! Welcome back to the channel."
        handler.postDelayed({
            overlay.onCues(
                listOf(
                    Cue.Builder()
                        .setText(sampleCue)
                        .build()
                )
            )
        }, 350)
    }

    private fun configureFakeVideo(binding: PlayerBinding) {
        binding.loadingPanel.visibility = View.GONE
        binding.surfaceView.visibility = View.GONE
        binding.surfaceForeground.visibility = View.GONE
        binding.root.setBackgroundResource(R.drawable.bg_preview_video)
        binding.playbackControlRoot.visibility = View.VISIBLE
        binding.playbackControlsShadow.visibility = View.GONE
        binding.titleTextView.text = "Liquid Glass · AI Subtitle Translation"
        binding.channelTextView.text = "NewPipe · local model preview"
        binding.qualityTextView.text = "1080p"
        binding.playbackSpeed.text = "1.0x"
        binding.captionTextView.text = "English"
        binding.playbackCurrentTime.text = "01:24"
        binding.playbackEndTime.text = "12:38"
        binding.playbackSeekBar.max = 100
        binding.playbackSeekBar.progress = 22
        binding.queueButton.visibility = View.GONE
        binding.playWithKodi.visibility = View.GONE
        binding.openInBrowser.visibility = View.GONE
        binding.share.visibility = View.GONE
        binding.switchMute.visibility = View.GONE
        binding.segmentsButton.visibility = View.GONE
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        overlay.destroy()
        super.onDestroy()
    }

    private companion object {
        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_TARGET = "target"
        const val EXTRA_SHOW_ORIGINAL = "show_original"
        const val EXTRA_CUE = "cue"
    }
}
