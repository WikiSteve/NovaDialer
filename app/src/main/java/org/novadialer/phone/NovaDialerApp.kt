package org.novadialer.phone

import android.app.Application
import android.os.Handler
import android.os.Looper
import org.novadialer.phone.data.SettingsRepository
import org.novadialer.phone.data.SimRepository
import org.novadialer.phone.data.SipAccountRepository
import org.novadialer.phone.data.UnifiedCallLogRepository
import org.novadialer.phone.messaging.VoipMessageRepository
import org.novadialer.phone.network.EmbeddedTailscaleManager
import org.novadialer.phone.network.TailscaleMonitor
import org.novadialer.phone.push.PushConfigHelper
import org.novadialer.phone.push.PushNotificationManager
import org.novadialer.phone.service.NothingGlyphManager
import org.novadialer.phone.service.UnifiedCallCoordinator
import org.novadialer.phone.telecom.CellularCallManager

class NovaDialerApp : Application() {

    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var simRepository: SimRepository
        private set
    lateinit var sipAccountRepository: SipAccountRepository
        private set
    lateinit var callLogRepository: UnifiedCallLogRepository
        private set
    lateinit var voipMessageRepository: VoipMessageRepository
        private set
    lateinit var glyphManager: NothingGlyphManager
        private set
    lateinit var tailscaleMonitor: TailscaleMonitor
        private set
    lateinit var embeddedTailscaleManager: EmbeddedTailscaleManager
        private set
    lateinit var pushNotificationManager: PushNotificationManager
        private set
    lateinit var callCoordinator: UnifiedCallCoordinator
        private set

    val cellularCallManager: CellularCallManager
        get() = callCoordinator.cellularCallManager

    override fun onCreate() {
        super.onCreate()
        instance = this
        settingsRepository = SettingsRepository(this)
        simRepository = SimRepository(this)
        sipAccountRepository = SipAccountRepository(this)
        callLogRepository = UnifiedCallLogRepository(this, simRepository, sipAccountRepository)
        voipMessageRepository = VoipMessageRepository(this)
        sipAccountRepository.getAccounts().forEach { acc ->
            voipMessageRepository.migrateThreadsForAccountDomain(acc.id, acc.domain)
        }
        glyphManager = NothingGlyphManager(this)
        embeddedTailscaleManager = EmbeddedTailscaleManager(
            context = this,
            settingsRepository = settingsRepository,
            sipAccountRepository = sipAccountRepository,
            logSink = { line ->
                if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
            },
            onRunningChanged = { running ->
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onSipLog(
                        if (running) "Embedded Tailscale ready — syncing SIP accounts"
                        else "Embedded Tailscale stopped — updating SIP accounts"
                    )
                    callCoordinator.syncSipAccounts(sipAccountRepository.getAccounts())
                }
            },
            onNetworkRecovered = {
                if (::callCoordinator.isInitialized && sipAccountRepository.getAccounts().any {
                        it.enabled && (it.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(it.domain))
                    }
                ) {
                    callCoordinator.onSipLog("Network switched while Tailscale active — refreshing SIP registrations")
                    callCoordinator.refreshSipRegistrations()
                }
            }
        )
        pushNotificationManager = PushNotificationManager(
            context = this,
            settingsRepository = settingsRepository,
            sipAccountRepository = sipAccountRepository,
            logSink = { line ->
                if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
            },
            onEndpointChanged = {
                if (::callCoordinator.isInitialized && settingsRepository.current.pushRfc8599Enabled) {
                    callCoordinator.syncSipAccounts(sipAccountRepository.getAccounts())
                }
            },
            onWakeSip = { _, _ ->
                if (settingsRepository.current.embeddedTailscaleEnabled) {
                    embeddedTailscaleManager.startIfEnabled()
                    embeddedTailscaleManager.rebindRelays()
                }
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onPushWakeReceived()
                }
            }
        )
        callCoordinator = UnifiedCallCoordinator(
            context = this,
            simRepository = simRepository,
            sipAccountRepository = sipAccountRepository,
            settingsRepository = settingsRepository,
            callLogRepository = callLogRepository,
            glyphManager = glyphManager,
            voipMessageRepository = voipMessageRepository,
            embeddedTailscaleRelayProvider = { host, port, transport ->
                embeddedTailscaleManager.ensureSipRelay(host, port, transport)
            },
            onEmbeddedTailscaleRebind = {
                embeddedTailscaleManager.rebindRelays()
            },
            pushContactParamsProvider = {
                pushNotificationManager.currentRfc8599Endpoint()?.let { ep ->
                    PushConfigHelper.buildRfc8599ContactUriParams(ep)
                }
            }
        )
        val mainHandler = Handler(Looper.getMainLooper())
        tailscaleMonitor = TailscaleMonitor(this) { connected ->
            mainHandler.post {
                callCoordinator.onSipLog(
                    if (connected) "Tailscale VPN connected — refreshing SIP registrations"
                    else "Tailscale VPN disconnected"
                )
                if (sipAccountRepository.getAccounts().any { it.enabled }) {
                    callCoordinator.refreshSipRegistrations()
                }
            }
        }
        callCoordinator.sipTelecomHelper.registerPhoneAccount()
    }

    companion object {
        lateinit var instance: NovaDialerApp
            private set
    }
}
