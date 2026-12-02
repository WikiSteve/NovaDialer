package org.novadialer.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.novadialer.phone.NovaDialerApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val app = NovaDialerApp.instance
            if (app.settingsRepository.isAutoStartSipOnBoot() &&
                app.sipAccountRepository.getAccounts().any { it.enabled }
            ) {
                SipForegroundService.start(context)
            }
        }
    }
}
