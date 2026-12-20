/*
 * SPDX-FileCopyrightText: 2026 NewPipe e.V. <https://newpipe-ev.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.app.platform

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings as AndroidSettings
import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import net.newpipe.app.model.ChannelNotification
import org.koin.core.annotation.Singleton

@Singleton(binds = [NotificationActions::class])
class AndroidNotificationActions(private val context: Context) : NotificationActions {

    private val host: NotificationHost? = loadHost(context, HOST_CLASS)

    override val isPlayerNotificationExempt: Boolean = true

    override val hasSystemMediaControls: Boolean = true

    override fun recreatePlayerNotification() {
        host?.recreatePlayerNotification()
    }

    override fun areNotificationsEnabledOnDevice(): Boolean = host?.areNotificationsEnabledOnDevice() ?: true

    override fun openSystemNotificationSettings() {
        val intent = Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (exception: ActivityNotFoundException) {
            Logger.e(messageString = "No activity found for notification settings", throwable = exception)
        }
    }

    override fun applyNewStreamsNotificationsEnabled() {
        host?.applyNewStreamsNotificationsEnabled()
    }

    override fun applyNewStreamsCheckSchedule() {
        host?.applyNewStreamsCheckSchedule()
    }

    override fun channelNotifications(): Flow<List<ChannelNotification>> = host?.channelNotifications()
        ?: emptyFlow()

    override suspend fun setChannelNotificationsEnabled(channel: ChannelNotification, enabled: Boolean) {
        host?.setChannelNotificationsEnabled(channel, enabled)
    }

    private companion object {
        const val HOST_CLASS = "org.schabi.newpipe.settings.ComposeNotificationHost"
    }
}
