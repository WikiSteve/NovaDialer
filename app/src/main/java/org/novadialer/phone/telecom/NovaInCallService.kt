package org.novadialer.phone.telecom

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import org.novadialer.phone.NovaDialerApp

/**
 * Android Telecom InCallService for GSM / VoLTE / VoWiFi / CDMA calls.
 * Delegates strictly to CellularCallManager which filters out self-managed SIP calls.
 */
class NovaInCallService : InCallService() {

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        NovaDialerApp.instance.cellularCallManager.onCallAdded(this, call)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        NovaDialerApp.instance.cellularCallManager.onCallRemoved(call)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        if (audioState != null) {
            NovaDialerApp.instance.cellularCallManager.onAudioStateChanged(audioState)
        }
    }

    override fun onDestroy() {
        NovaDialerApp.instance.cellularCallManager.onServiceDestroyed()
        super.onDestroy()
    }
}
