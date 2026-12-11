package com.unixshells.devbrowser

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.provider.Settings

/** Whether Loupe holds Android's browser role, and how to ask for it. */
object DefaultBrowser {
    private fun roles(ctx: Context) =
        ctx.getSystemService(RoleManager::class.java)?.takeIf { it.isRoleAvailable(RoleManager.ROLE_BROWSER) }

    fun isDefault(ctx: Context) = roles(ctx)?.isRoleHeld(RoleManager.ROLE_BROWSER) == true

    /**
     * The system "set as default browser" prompt, or the default-apps screen when Loupe already
     * holds the role or the device has no browser role. Must be started for a result: Android
     * ignores a role request whose caller it cannot identify.
     */
    fun intent(ctx: Context): Intent {
        val roles = roles(ctx)
        return if (roles != null && !roles.isRoleHeld(RoleManager.ROLE_BROWSER)) {
            roles.createRequestRoleIntent(RoleManager.ROLE_BROWSER)
        } else {
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        }
    }
}
