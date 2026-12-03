package org.novadialer.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.novadialer.phone.NovaDialerApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        runCatching {
            val app = NovaDialerApp.instance
            val hasEnabledSip = app.sipAccountRepository.getAccounts().any { it.enabled }
            val hasEmbeddedTs = app.settingsRepository.current.embeddedTailscaleEnabled
            if (app.settingsRepository.isAutoStartSipOnBoot() && (hasEnabledSip || hasEmbeddedTs)) {
                SipForegroundService.start(context)
            }
        }
    }
}
