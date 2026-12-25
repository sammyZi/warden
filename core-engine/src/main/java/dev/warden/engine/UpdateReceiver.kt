package dev.warden.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log

/**
 * Updating Warden kills its process and Android doesn't bring the VPN back (unless it's set as always-on),
 * so protection would stay off without a word. Turns it on again if it was on.
 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED || !WardenVpnService.wanted(context)) return
        if (VpnService.prepare(context) != null) return // consent is gone, e.g. another VPN took over since
        // Android allows this start from the background: an app's own update is one of its exceptions.
        runCatching { WardenVpnService.start(context) }.onFailure { Log.w("WardenVpn", "restart after update", it) }
    }
}
