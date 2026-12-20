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
import org.koin.core.annotation.Singleton

@Singleton(binds = [PopupPermissionActions::class])
class AndroidPopupPermissionActions(private val context: Context) : PopupPermissionActions {

    override val needsPermissionGuide: Boolean = true

    override val appLabel: String
        get() = context.applicationInfo.loadLabel(context.packageManager).toString()

    override fun canDrawOverlays(): Boolean = AndroidSettings.canDrawOverlays(context)

    override fun openOverlayPermissionSettings() {
        val intent = Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION)
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (exception: ActivityNotFoundException) {
            Logger.e(messageString = "No activity found for overlay permission settings", throwable = exception)
        }
    }
}
