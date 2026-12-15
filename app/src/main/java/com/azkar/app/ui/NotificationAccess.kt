package com.azkar.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.azkar.app.R

/**
 * Asks for permission to show notifications, for any screen that needs it. Create it as a property of the fragment:
 * Android only lets a fragment register for permission results before it is started.
 */
class NotificationAccess(private val fragment: Fragment) {
    private var onResult: ((Boolean) -> Unit)? = null

    private val permission = fragment.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val callback = onResult
        onResult = null
        if (!granted) showDenied()
        callback?.invoke(granted)
    }

    fun granted(): Boolean = granted(fragment.requireContext())

    private fun canAsk() = Build.VERSION.SDK_INT >= 33 && !hasPermission(fragment.requireContext())

    private fun rationale() = Build.VERSION.SDK_INT >= 33 &&
        fragment.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)

    private fun ask(callback: (Boolean) -> Unit) {
        onResult = callback
        if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Calls [callback] with whether notifications can be shown, asking the user first when Android allows it. */
    fun request(callback: (Boolean) -> Unit) {
        when {
            granted() -> callback(true)
            // Granted, but switched off in system settings (any Android version): only Settings can turn it back on.
            !canAsk() -> { showBlocked(); callback(false) }
            // Denied once before: explain why, then ask again.
            rationale() -> AlertDialog.Builder(fragment.requireContext())
                .setTitle(R.string.notif_rationale_title)
                .setMessage(R.string.notif_rationale_message)
                .setPositiveButton(R.string.allow) { _, _ -> ask(callback) }
                .setNegativeButton(R.string.not_now) { _, _ -> callback(false) }
                .setOnCancelListener { callback(false) }
                .show()
            else -> ask(callback)
        }
    }

    /**
     * After a refusal: a first "no" gets a short note; once Android stops showing the prompt ("don't ask again"),
     * the only way back is the app's notification settings, so offer to open them.
     */
    private fun showDenied() {
        if (Build.VERSION.SDK_INT >= 33 && !rationale()) showBlocked()
        else Toast.makeText(fragment.requireContext(), R.string.notif_denied_toast, Toast.LENGTH_SHORT).show()
    }

    private fun showBlocked() {
        val ctx = fragment.requireContext()
        AlertDialog.Builder(ctx)
            .setTitle(R.string.notif_denied_title)
            .setMessage(R.string.notif_denied_message)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                val settings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                try {
                    fragment.startActivity(settings)
                } catch (e: ActivityNotFoundException) {
                    fragment.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)))
                }
            }
            .setNegativeButton(R.string.not_now, null)
            .show()
    }

    companion object {
        private fun hasPermission(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        /** The runtime permission (Android 13+) and the app's notification switch in system settings. */
        fun granted(ctx: Context): Boolean = hasPermission(ctx) && NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    }
}
