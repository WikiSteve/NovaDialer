package org.novadialer.phone

import android.app.Application
import org.novadialer.phone.data.SettingsRepository
import org.novadialer.phone.data.SimRepository
import org.novadialer.phone.data.SipAccountRepository
import org.novadialer.phone.data.UnifiedCallLogRepository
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
    lateinit var glyphManager: NothingGlyphManager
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
        glyphManager = NothingGlyphManager(this)
        callCoordinator = UnifiedCallCoordinator(
            context = this,
            simRepository = simRepository,
            sipAccountRepository = sipAccountRepository,
            settingsRepository = settingsRepository,
            callLogRepository = callLogRepository,
            glyphManager = glyphManager
        )
        callCoordinator.sipTelecomHelper.registerPhoneAccount()
    }

    companion object {
        lateinit var instance: NovaDialerApp
            private set
    }
}
