package org.novadialer.phone.sip

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.linphone.core.Account
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.ChatMessage
import org.linphone.core.ChatMessageListenerStub
import org.linphone.core.ChatRoom
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.PayloadType
import org.linphone.core.Reason
import org.novadialer.phone.model.AccountStatus
import org.novadialer.phone.model.AudioCodecInfo
import org.novadialer.phone.model.AudioCodecPreference
import org.novadialer.phone.model.AudioRoute
import org.novadialer.phone.model.RegistrationState
import org.novadialer.phone.model.SipAccount
import org.novadialer.phone.model.SipTransport
import org.novadialer.phone.model.VoipMessageStatus
import org.novadialer.phone.network.TailscaleMonitor
import java.util.UUID
import org.linphone.core.RegistrationState as LinRegState

interface VoipEngineListener {
    fun onRegistrationChanged(status: AccountStatus)
    fun onIncomingCall(callKey: String, accountId: String, number: String, name: String)
    fun onCallRinging(callKey: String, earlyMedia: Boolean)
    fun onCallConnected(callKey: String, codecName: String)
    fun onCallEnded(callKey: String, reason: String)
    fun onRemoteHoldChanged(callKey: String, onHold: Boolean)
    fun onAudioDevicesChanged()
    fun onSipLog(line: String)
    fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String
    ) = Unit
    fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String
    ) = Unit
}

/**
 * SIP/RTP engine built on Linphone SDK (liblinphone, GPLv3).
 * Zero GMS, zero Firebase, zero push telemetry.
 * Must be created and used on the main thread.
 */
class LinphoneEngine(
    context: Context,
    private val listener: VoipEngineListener,
    private val embeddedTailscaleRelayProvider: (SipAccount) -> Int? = { null },
    private val onTransportRecovery: (SipAccount) -> Unit = {}
) {

    private val factory: Factory = Factory.instance()
    private val core: Core
    private val mainHandler = Handler(Looper.getMainLooper())

    private val accounts = HashMap<String, Account>()
    private val accountMeta = HashMap<String, SipAccount>()
    private val signatures = HashMap<String, String>()
    private val recoveryRunnables = HashMap<String, Runnable>()
    private val consecutive503Failures = HashMap<String, Int>()

    private val calls = HashMap<String, Call>()
    private val connectedKeys = HashSet<String>()
    private val remoteHeldKeys = HashSet<String>()
    private val endedKeys = HashSet<String>()

    private val coreListener = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: LinRegState,
            message: String
        ) {
            handleRegistration(account, state, message)
        }

        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State,
            message: String
        ) {
            handleCallState(call, state, message)
        }

        override fun onAudioDevicesListUpdated(core: Core) {
            listener.onAudioDevicesChanged()
        }

        override fun onAudioDeviceChanged(core: Core, audioDevice: AudioDevice) {
            listener.onAudioDevicesChanged()
        }

        override fun onMessageReceived(core: Core, chatRoom: ChatRoom, message: ChatMessage) {
            handleIncomingSipMessage(chatRoom, message)
        }
    }

    init {
        factory.setDebugMode(false, "NovaDialer")
        core = factory.createCore(null, null, context.applicationContext)
        core.setUserAgent("NovaDialer", "1.0")
        core.setIpv6Enabled(false)
        core.setVideoCaptureEnabled(false)
        core.setVideoDisplayEnabled(false)
        core.setKeepAliveEnabled(true)
        core.setNativeRingingEnabled(false)
        core.setPushNotificationEnabled(false)
        core.setRegisterOnlyWhenNetworkIsUp(false)
        core.setSipTransportTimeout(10000)
        core.config.setBool("sip", "use_rport", true)
        core.config.setBool("sip", "guess_hostname", true)
        core.config.setInt("sip", "keepalive_period", 15000)
        core.config.setInt("sip", "reg_retry_interval", 15000)
        core.config.setBool("audio", "android_disable_audio_focus_requests", false)

        core.transports?.let { transports ->
            transports.udpPort = -1
            transports.tcpPort = -1
            transports.tlsPort = -1
            core.transports = transports
        }

        core.addListener(coreListener)
        core.start()
        log("Linphone core started")
    }

    // ---------------------------------------------------------------- Audio Codecs

    /**
     * Returns all speech audio codecs exposed by liblinphone in their current SDP priority order
     * (excluding DTMF/comfort-noise utility payloads such as telephone-event and CN).
     */
    fun getAudioCodecs(): List<AudioCodecInfo> {
        return core.audioPayloadTypes
            .filter { !isUtilityPayload(it) }
            .map { pt ->
                AudioCodecInfo(
                    key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels),
                    mimeType = pt.mimeType,
                    clockRate = pt.clockRate,
                    channels = pt.channels,
                    enabled = pt.enabled(),
                    description = pt.description.orEmpty()
                )
            }
    }

    /**
     * Applies user-configured codec priority order and enabled flags to liblinphone.
     * Utility payloads (telephone-event / CN) remain untouched so DTMF always works.
     */
    fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        if (preferences.isEmpty()) return
        val allTypes = core.audioPayloadTypes
        if (allTypes.isEmpty()) return

        val prefMap = preferences.associateBy { it.key.uppercase() }
        val orderMap = preferences.withIndex().associate { it.value.key.uppercase() to it.index }

        val speech = mutableListOf<PayloadType>()
        val utility = mutableListOf<PayloadType>()

        for (pt in allTypes) {
            if (isUtilityPayload(pt)) {
                utility.add(pt)
            } else {
                val isMandatory = pt.mimeType.equals("PCMU", ignoreCase = true) ||
                    pt.mimeType.equals("PCMA", ignoreCase = true)
                val key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels)
                if (isMandatory) {
                    pt.enable(true)
                } else {
                    prefMap[key]?.let { pref ->
                        pt.enable(pref.enabled)
                    }
                }
                speech.add(pt)
            }
        }

        val sortedSpeech = speech.sortedBy { pt ->
            val key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels)
            orderMap[key] ?: Int.MAX_VALUE
        }
        // Keep at least one speech codec enabled as safety guard
        if (sortedSpeech.none { it.enabled() } && sortedSpeech.isNotEmpty()) {
            sortedSpeech.first().enable(true)
        }

        core.setAudioPayloadTypes((sortedSpeech + utility).toTypedArray())
        val activeNames = sortedSpeech.filter { it.enabled() }.joinToString(", ") {
            "${it.mimeType}/${it.clockRate}"
        }
        log("Audio codecs applied: $activeNames")
    }

    private fun isUtilityPayload(pt: PayloadType): Boolean {
        val m = pt.mimeType.lowercase()
        return m == "telephone-event" || m == "cn" || m == "red" || m == "t140"
    }

    // ---------------------------------------------------------------- SIP MESSAGE (Asterisk / VoIP SMS)

    /**
     * Sends an RFC 3428 SIP MESSAGE (SIP SIMPLE) via the requested SIP account.
     * Strictly fail-closed: requires the exact account to be loaded and registered.
     * Compatible with Asterisk res_pjsip_messaging / MessageSend() and SIP-based VoIP SMS gateways.
     * Returns the message ID if dispatched, or null on failure.
     */
    fun sendSipMessage(accountId: String, target: String, body: String): String? {
        val meta = accountMeta[accountId]
        val linAccount = accounts[accountId]
        if (meta == null || linAccount == null) {
            log("SIP MESSAGE blocked: account $accountId not loaded")
            return null
        }
        if (linAccount.state != LinRegState.Ok) {
            log("[${meta.effectiveLabel}] SIP MESSAGE blocked: account not registered (${linAccount.state.name})")
            return null
        }
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) return null

        val peerUri = targetUriOf(target, meta.domain.trim())
        val peerAddr = factory.createAddress(peerUri) ?: return null
        val localAddr = linAccount.params.identityAddress ?: return null

        val params = core.createDefaultChatRoomParams().apply {
            backend = ChatRoom.Backend.Basic
            isGroupEnabled = false
            isEncryptionEnabled = false
        }
        val room = core.searchChatRoom(params, localAddr, peerAddr, emptyArray())
            ?: core.createChatRoom(params, localAddr, peerAddr)
            ?: return null

        val msg = room.createMessageFromUtf8(cleanBody)
        val trackedId = msg.messageId.orEmpty().ifBlank { UUID.randomUUID().toString() }
        val msgListener = object : ChatMessageListenerStub() {
            override fun onMsgStateChanged(message: ChatMessage, state: ChatMessage.State) {
                when (state) {
                    ChatMessage.State.InProgress,
                    ChatMessage.State.PendingDelivery -> {
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.SENDING, "")
                    }
                    ChatMessage.State.Delivered,
                    ChatMessage.State.DeliveredToUser,
                    ChatMessage.State.Displayed -> {
                        log("[${meta.effectiveLabel}] SIP MESSAGE delivered ($trackedId)")
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.DELIVERED, "")
                        runCatching { message.removeListener(this) }
                    }
                    ChatMessage.State.NotDelivered -> {
                        val err = message.errorInfo
                        val code = err?.protocolCode ?: 0
                        val phrase = err?.phrase.orEmpty()
                        val detail = buildString {
                            if (code > 0) append("SIP $code ")
                            append(phrase.ifBlank { "Delivery failed" })
                        }.trim()
                        log("[${meta.effectiveLabel}] SIP MESSAGE failed: $detail")
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.FAILED, detail)
                        runCatching { message.removeListener(this) }
                    }
                    else -> Unit
                }
            }
        }
        msg.addListener(msgListener)
        msg.send()
        log("[${meta.effectiveLabel}] -> SIP MESSAGE to $peerUri")
        return trackedId
    }

    private fun handleIncomingSipMessage(chatRoom: ChatRoom, message: ChatMessage) {
        if (message.isOutgoing) return
        val text = runCatching { message.utf8Text }.getOrNull().orEmpty()
            .ifBlank { runCatching { message.textContent }.getOrNull().orEmpty() }
        if (text.isBlank()) return

        val from = message.fromAddress ?: chatRoom.peerAddress
        val fromUser = from?.username.orEmpty()
        val fromDomain = from?.domain.orEmpty()
        val fromAddr = when {
            fromUser.isNotBlank() && fromDomain.isNotBlank() -> "$fromUser@$fromDomain"
            fromUser.isNotBlank() -> fromUser
            else -> from?.asStringUriOnly().orEmpty()
        }
        val fromName = from?.displayName.orEmpty().ifBlank { fromUser.ifBlank { fromAddr } }

        val local = message.toAddress ?: chatRoom.localAddress
        val localUser = local?.username
        val localDomain = local?.domain
        val accountId = accountMeta.entries.firstOrNull {
            it.value.cleanUser == localUser && it.value.domain.trim().equals(localDomain, ignoreCase = true)
        }?.key
            ?: accountMeta.entries.firstOrNull { it.value.cleanUser == localUser }?.key
            ?: accountMeta.keys.firstOrNull()
            ?: ""

        val msgId = message.messageId.orEmpty().ifBlank { UUID.randomUUID().toString() }
        log("<- SIP MESSAGE from $fromAddr")
        listener.onSipMessageReceived(
            accountId = accountId,
            fromAddress = fromAddr,
            fromName = fromName,
            body = text,
            messageId = msgId
        )
    }

    // ---------------------------------------------------------------- Accounts

    fun syncAccounts(list: List<SipAccount>) {
        val wanted = list.filter { it.enabled }.associateBy { it.id }

        (accounts.keys - wanted.keys).toList().forEach { removeAccount(it) }

        wanted.values.forEach { acc ->
            val relayPort = if (acc.useEmbeddedTailscale) embeddedTailscaleRelayProvider(acc) else null
            if (acc.useEmbeddedTailscale && (relayPort == null || relayPort <= 0)) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(acc.id, RegistrationState.UNREGISTERED, "Built-in Tailscale offline")
                )
                return@forEach
            }
            val sig = signatureOf(acc, relayPort)
            if (signatures[acc.id] == sig && accounts.containsKey(acc.id)) return@forEach
            removeAccount(acc.id)
            addAccount(acc, sig, relayPort)
        }

        wanted.values.firstOrNull()?.let { first ->
            accounts[first.id]?.let { core.setDefaultAccount(it) }
        }
    }

    fun refreshRegistrations() {
        log("Refreshing SIP registrations")
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        core.refreshRegisters()
    }

    /**
     * Called when the app returns to foreground. Wakes liblinphone out of background throttle
     * and recovers any accounts stuck in 503/Failed state without tearing down healthy ones.
     */
    fun onAppForeground() {
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        val failedIds = accounts.entries
            .filter { (_, acc) -> acc.state == LinRegState.Failed || acc.state == LinRegState.Cleared }
            .map { it.key }
        if (failedIds.isNotEmpty()) {
            log("App resumed — recovering ${failedIds.size} failed SIP account(s)")
            failedIds.forEach { id ->
                accountMeta[id]?.let { meta ->
                    if (meta.useEmbeddedTailscale) onTransportRecovery(meta)
                }
            }
            core.refreshRegisters()
        }
    }

    fun removeAll() {
        accounts.keys.toList().forEach { removeAccount(it) }
    }

    private fun addAccount(acc: SipAccount, sig: String, embeddedRelayPort: Int? = null) {
        val domain = acc.domain.trim()
        val user = acc.cleanUser
        val serverUri = if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            val relayTransport = if (acc.transport == SipTransport.TCP) "tcp" else "udp"
            "sip:127.0.0.1:$embeddedRelayPort;transport=$relayTransport"
        } else {
            serverUriOf(acc)
        }
        val identity = factory.createAddress("sip:$user@$domain")
        val server = factory.createAddress(serverUri)
        if (identity == null || server == null) {
            listener.onRegistrationChanged(
                AccountStatus(acc.id, RegistrationState.ERROR, "Invalid SIP address")
            )
            log("[${acc.effectiveLabel}] invalid identity/server address")
            return
        }
        if (acc.displayName.isNotBlank()) {
            identity.setDisplayName(acc.displayName)
        }

        core.findAuthInfo(null, user, domain)?.let { core.removeAuthInfo(it) }
        val authUser = acc.authUsername.trim().ifBlank { null }
        val authInfo = factory.createAuthInfo(user, authUser, acc.password, null, null, domain)
        core.addAuthInfo(authInfo)

        val params = core.createAccountParams()
        params.identityAddress = identity
        params.serverAddress = server
        params.isRegisterEnabled = true
        params.expires = acc.registerExpirySec.coerceIn(60, 120)
        params.setPushNotificationAllowed(false)
        params.isOutboundProxyEnabled = true

        val isTailnet = acc.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(domain)
        if (!isLocalAddress(domain) && !isTailnet) {
            val natPolicy = core.createNatPolicy()
            natPolicy.stunServer = "stun.zadarma.com"
            natPolicy.setStunEnabled(true)
            natPolicy.setIceEnabled(false)
            params.natPolicy = natPolicy
        } else if (isTailnet) {
            log("[${acc.effectiveLabel}] Tailscale mesh active — direct RTP (STUN disabled)")
        }

        val linAccount = core.createAccount(params)
        core.addAccount(linAccount)

        accounts[acc.id] = linAccount
        accountMeta[acc.id] = acc
        signatures[acc.id] = sig

        if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            log("[${acc.effectiveLabel}] REGISTER via tsnet ($serverUri -> $domain:${acc.port})")
        } else {
            log("[${acc.effectiveLabel}] REGISTER -> $serverUri")
        }
        listener.onRegistrationChanged(AccountStatus(acc.id, RegistrationState.REGISTERING))
    }

    private fun removeAccount(id: String) {
        cancelRecovery(id)
        consecutive503Failures.remove(id)
        val linAccount = accounts.remove(id) ?: return
        accountMeta.remove(id)
        signatures.remove(id)
        runCatching { core.removeAccount(linAccount) }
        listener.onRegistrationChanged(AccountStatus(id, RegistrationState.UNREGISTERED))
    }

    private fun cancelRecovery(id: String) {
        recoveryRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun scheduleTransientRecovery(id: String, code: Int) {
        val meta = accountMeta[id] ?: return
        val attempt = (consecutive503Failures[id] ?: 0) + 1
        consecutive503Failures[id] = attempt
        if (attempt > MAX_AUTO_RECOVERY_ATTEMPTS) return

        cancelRecovery(id)
        val delayMs = RECOVERY_BACKOFF_MS[(attempt - 1).coerceAtMost(RECOVERY_BACKOFF_MS.lastIndex)]
        log("[${meta.effectiveLabel}] auto-recovering from SIP $code in ${delayMs / 1000}s (attempt $attempt/$MAX_AUTO_RECOVERY_ATTEMPTS)")

        val task = Runnable {
            recoveryRunnables.remove(id)
            val currentMeta = accountMeta[id] ?: return@Runnable
            val currentAcc = accounts[id] ?: return@Runnable
            if (currentAcc.state == LinRegState.Ok) return@Runnable

            if (core.isInBackground) runCatching { core.enterForeground() }
            if (!core.isNetworkReachable) runCatching { core.isNetworkReachable = true }
            onTransportRecovery(currentMeta)

            if (attempt == 1) {
                runCatching { currentAcc.refreshRegister() }
            } else {
                // Re-create the Linphone Account so Belle-SIP opens a clean transport socket/dialog
                val relayPort = if (currentMeta.useEmbeddedTailscale) embeddedTailscaleRelayProvider(currentMeta) else null
                if (currentMeta.useEmbeddedTailscale && (relayPort == null || relayPort <= 0)) {
                    return@Runnable
                }
                val sig = signatureOf(currentMeta, relayPort)
                val savedAttempts = consecutive503Failures[id] ?: attempt
                removeAccount(id)
                consecutive503Failures[id] = savedAttempts
                addAccount(currentMeta, sig, relayPort)
            }
        }
        recoveryRunnables[id] = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun handleRegistration(account: Account, state: LinRegState, message: String) {
        val id = accountIdOf(account) ?: return
        val label = accountMeta[id]?.effectiveLabel ?: id
        val errInfo = account.errorInfo
        val code = errInfo?.protocolCode ?: 0
        val phrase = errInfo?.phrase.orEmpty()

        val mapped: RegistrationState
        var detail = ""
        when {
            state == LinRegState.Ok -> {
                cancelRecovery(id)
                consecutive503Failures.remove(id)
                mapped = RegistrationState.REGISTERED
                detail = "OK"
            }
            state == LinRegState.Progress -> mapped = RegistrationState.REGISTERING
            state.name == "Refreshing" -> mapped = RegistrationState.REGISTERED
            state == LinRegState.Failed -> {
                mapped = RegistrationState.ERROR
                detail = buildString {
                    if (code > 0) append("SIP $code ")
                    append(phrase.ifBlank { message }.ifBlank { "Registration failed" })
                }.trim()
                val text = "$phrase $message".lowercase()
                val isRecoverable = code == 503 || code == 408 || code == 0 ||
                    text.contains("io error") || text.contains("unavailable") || text.contains("timeout")
                if (isRecoverable) {
                    scheduleTransientRecovery(id, code)
                }
            }
            else -> mapped = RegistrationState.UNREGISTERED
        }

        log("[$label] ${state.name} ${if (code > 0) "$code " else ""}${message.ifBlank { phrase }}".trim())
        listener.onRegistrationChanged(AccountStatus(id, mapped, detail))
    }

    // ---------------------------------------------------------------- Calls

    /** Strictly requires the exact requested accountId to exist in Linphone Core. Never falls back. */
    fun makeCall(accountId: String, target: String): String? {
        val meta = accountMeta[accountId]
        val linAccount = accounts[accountId]
        if (meta == null || linAccount == null) {
            log("Call blocked: SIP account $accountId not registered/loaded in engine")
            return null
        }
        val uri = targetUriOf(target, meta.domain.trim())
        val address = factory.createAddress(uri)
        if (address == null) {
            log("Call failed: invalid address $uri")
            return null
        }
        val params = core.createCallParams(null)
        if (params == null) {
            log("Call failed: cannot create call params")
            return null
        }
        params.setAccount(linAccount)
        params.setVideoEnabled(false)

        val call = core.inviteAddressWithParams(address, params)
        if (call == null) {
            log("Call failed: INVITE could not be sent to $uri")
            return null
        }
        val key = UUID.randomUUID().toString()
        calls[key] = call
        log("[${meta.effectiveLabel}] INVITE $uri")

        val st = call.state
        if (st == Call.State.Error || st == Call.State.End || st == Call.State.Released) {
            mainHandler.post { finishCall(key, call.errorInfo?.phrase ?: "Call failed") }
        }
        return key
    }

    fun answer(key: String) {
        val call = calls[key] ?: run {
            log("Answer failed: call $key not found")
            return
        }
        val st = call.state
        if (st != Call.State.IncomingReceived && st != Call.State.IncomingEarlyMedia) {
            log("Answer skipped: call state is ${st.name}")
            return
        }
        runCatching {
            val params = core.createCallParams(call)
            if (params != null) {
                params.setAudioEnabled(true)
                params.setVideoEnabled(false)
                log("Accepting SIP call (state=${st.name})")
                call.acceptWithParams(params)
            } else {
                call.accept()
            }
        }.onFailure { err ->
            log("Answer error: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    fun decline(key: String, busy: Boolean = false) {
        val call = calls[key] ?: return
        runCatching { call.decline(if (busy) Reason.Busy else Reason.Declined) }
    }

    fun hangup(key: String): Boolean {
        val call = calls[key] ?: return false
        runCatching { call.terminate() }
        return true
    }

    fun hasCall(key: String): Boolean = calls.containsKey(key)

    fun setMute(muted: Boolean) {
        core.setMicEnabled(!muted)
    }

    fun setHold(key: String, hold: Boolean) {
        val call = calls[key] ?: return
        runCatching { if (hold) call.pause() else call.resume() }
    }

    fun sendDtmf(key: String, digit: Char) {
        runCatching { calls[key]?.sendDtmf(digit) }
    }

    fun setAudioRoute(key: String?, route: AudioRoute) {
        val types = typesOf(route)
        val device = core.audioDevices.firstOrNull { it.type in types } ?: return
        val call = key?.let { calls[it] } ?: core.currentCall
        if (call != null) {
            call.outputAudioDevice = device
        } else {
            core.outputAudioDevice = device
        }
    }

    fun availableRoutes(): Set<AudioRoute> {
        val types = core.audioDevices.map { it.type }.toSet()
        return AudioRoute.entries.filter { route -> typesOf(route).any { it in types } }
            .toSet()
            .ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }
    }

    fun currentRoute(key: String?): AudioRoute? {
        val call = key?.let { calls[it] } ?: core.currentCall ?: return null
        val type = call.outputAudioDevice?.type ?: return null
        return AudioRoute.entries.firstOrNull { type in typesOf(it) }
    }

    private fun handleCallState(call: Call, state: Call.State, message: String) {
        log("SIP state: ${state.name} ${message.ifBlank { "" }}".trim())
        when (state) {
            Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> {
                if (keyOf(call) != null) return
                val key = UUID.randomUUID().toString()
                calls[key] = call
                val remote = call.remoteAddress
                val number = remote?.username.orEmpty()
                val name = remote?.displayName.orEmpty().ifBlank { number }
                val accountId = accountIdForIncoming(call)
                log("<- INVITE from $number")
                listener.onIncomingCall(key, accountId, number, name)
            }

            Call.State.OutgoingRinging -> {
                keyOf(call)?.let { listener.onCallRinging(it, earlyMedia = false) }
            }

            Call.State.OutgoingEarlyMedia -> {
                keyOf(call)?.let { listener.onCallRinging(it, earlyMedia = true) }
            }

            Call.State.Connected, Call.State.StreamsRunning -> {
                val key = keyOf(call) ?: return
                if (connectedKeys.add(key)) {
                    val codec = call.currentParams?.usedAudioPayloadType?.mimeType ?: "SIP"
                    log("SIP connected ($codec)")
                    listener.onCallConnected(key, codec)
                } else if (remoteHeldKeys.remove(key)) {
                    listener.onRemoteHoldChanged(key, false)
                }
            }

            Call.State.PausedByRemote -> {
                val key = keyOf(call) ?: return
                remoteHeldKeys.add(key)
                listener.onRemoteHoldChanged(key, true)
            }

            Call.State.End, Call.State.Error -> {
                val key = keyOf(call) ?: return
                val info = call.errorInfo
                val code = info?.protocolCode ?: 0
                val reason = buildString {
                    if (code > 0) append("SIP $code ")
                    append(info?.phrase.orEmpty().ifBlank { message })
                }.trim()
                finishCall(key, reason)
            }

            Call.State.Released -> {
                keyOf(call)?.let { key ->
                    if (!endedKeys.contains(key)) finishCall(key, message)
                    calls.remove(key)
                    endedKeys.remove(key)
                }
            }

            else -> Unit
        }
    }

    private fun finishCall(key: String, reason: String) {
        if (!endedKeys.add(key)) return
        connectedKeys.remove(key)
        remoteHeldKeys.remove(key)
        log("SIP ended ${reason.ifBlank { "" }}".trim())
        listener.onCallEnded(key, reason)
    }

    private fun keyOf(call: Call): String? {
        calls.entries.firstOrNull { it.value === call }?.let { return it.key }
        val cid = runCatching { call.callLog?.callId }.getOrNull()
        if (!cid.isNullOrEmpty()) {
            calls.entries.firstOrNull {
                runCatching { it.value.callLog?.callId }.getOrNull() == cid
            }?.let { return it.key }
        }
        return null
    }

    private fun accountIdOf(account: Account): String? {
        accounts.entries.firstOrNull { it.value === account }?.let { return it.key }
        val identity = account.params.identityAddress ?: return null
        val user = identity.username
        val domain = identity.domain
        return accountMeta.entries.firstOrNull {
            it.value.cleanUser == user && it.value.domain.trim().equals(domain, ignoreCase = true)
        }?.key
    }

    private fun accountIdForIncoming(call: Call): String {
        val to = call.toAddress
        val user = to?.username
        val domain = to?.domain
        return accountMeta.entries.firstOrNull {
            it.value.cleanUser == user && it.value.domain.trim().equals(domain, ignoreCase = true)
        }?.key
            ?: accountMeta.entries.firstOrNull { it.value.cleanUser == user }?.key
            ?: accountMeta.keys.firstOrNull()
            ?: ""
    }

    private fun typesOf(route: AudioRoute): Set<AudioDevice.Type> = when (route) {
        AudioRoute.EARPIECE -> setOf(AudioDevice.Type.Earpiece)
        AudioRoute.SPEAKER -> setOf(AudioDevice.Type.Speaker)
        AudioRoute.BLUETOOTH -> setOf(AudioDevice.Type.Bluetooth)
        AudioRoute.WIRED_HEADSET -> setOf(AudioDevice.Type.Headset, AudioDevice.Type.Headphones)
    }

    private fun serverUriOf(acc: SipAccount): String {
        val host = acc.outboundProxy.trim().ifBlank { acc.domain.trim() }
            .removePrefix("sip:").removePrefix("sips:")
        val defaultPort = if (acc.transport == SipTransport.TLS) 5061 else 5060
        val hostPort = when {
            host.contains(':') -> host
            acc.port != defaultPort -> "$host:${acc.port}"
            else -> host
        }
        val transport = when (acc.transport) {
            SipTransport.UDP -> "udp"
            SipTransport.TCP -> "tcp"
            SipTransport.TLS -> "tls"
        }
        return "sip:$hostPort;transport=$transport"
    }

    private fun targetUriOf(target: String, domain: String): String {
        val t = target.trim()
        if (t.startsWith("sip:", ignoreCase = true) || t.startsWith("sips:", ignoreCase = true)) return t
        if (t.contains('@')) return "sip:$t"
        val clean = if (t.any { it.isLetter() }) {
            t.filter { it.isLetterOrDigit() || it in setOf('.', '-', '_', '+') }
        } else {
            t.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        }
        return "sip:$clean@$domain"
    }

    private fun signatureOf(acc: SipAccount, embeddedRelayPort: Int? = null): String = listOf(
        acc.cleanUser, acc.authUsername.trim(), acc.password, acc.domain.trim(), acc.port,
        acc.outboundProxy.trim(), acc.transport.name, acc.displayName, acc.registerExpirySec,
        acc.useEmbeddedTailscale, embeddedRelayPort ?: 0
    ).joinToString("|")

    private fun isLocalAddress(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "localhost" ||
            h.endsWith(".local") ||
            h.endsWith(".lan") ||
            h.startsWith("10.") ||
            h.startsWith("192.168.") ||
            h.startsWith("127.") ||
            Regex("""^172\.(1[6-9]|2\d|3[01])\.""").containsMatchIn(h)
    }

    private fun log(line: String) {
        listener.onSipLog(line)
    }

    companion object {
        private const val MAX_AUTO_RECOVERY_ATTEMPTS = 5
        private val RECOVERY_BACKOFF_MS = longArrayOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L)
    }
}
