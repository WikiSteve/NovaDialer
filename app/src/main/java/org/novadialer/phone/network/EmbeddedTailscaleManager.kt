package org.novadialer.phone.network

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.novadialer.phone.data.SettingsRepository
import org.novadialer.phone.data.SipAccountRepository
import org.novadialer.tsbridge.StatusCallback
import org.novadialer.tsbridge.Tsbridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

enum class EmbeddedTailscaleState {
    STOPPED,
    STARTING,
    NEEDS_LOGIN,
    RUNNING,
    ERROR
}

@Immutable
data class EmbeddedTailscaleStatus(
    val state: EmbeddedTailscaleState = EmbeddedTailscaleState.STOPPED,
    val tailscaleIp: String = "",
    val loginUrl: String = "",
    val detail: String = ""
) {
    val isRunning: Boolean
        get() = state == EmbeddedTailscaleState.RUNNING
}

/**
 * Manages the embedded userspace Tailscale node (tsnet via gomobile) inside NovaDialer.
 * Does NOT use Android's VpnService slot, allowing users to run another VPN app simultaneously.
 */
class EmbeddedTailscaleManager(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val sipAccountRepository: SipAccountRepository,
    private val logSink: (String) -> Unit,
    private val onRunningChanged: (Boolean) -> Unit
) {
    private val appContext = context.applicationContext
    // Single-threaded dispatcher serializes start/stop/logout/restart calls cleanly with zero races
    private val lifecycleDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "NovaDialer-tsnet").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + lifecycleDispatcher)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateDir: File = File(appContext.filesDir, "tsnet-state")
    private val relayPorts = ConcurrentHashMap<String, Int>()

    private val _status = MutableStateFlow(EmbeddedTailscaleStatus())
    val status: StateFlow<EmbeddedTailscaleStatus> = _status.asStateFlow()

    @Volatile
    private var lastRunning = false

    @Volatile
    private var netCallbackRegistered = false

    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            pushInterfacesSnapshot()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            pushInterfacesSnapshot()
        }

        override fun onLost(network: Network) {
            pushInterfacesSnapshot()
        }
    }

    private val bridgeCallback = object : StatusCallback {
        override fun onStateChanged(state: String?, ip: String?, loginURL: String?, detail: String?) {
            val mapped = when (state.orEmpty().uppercase()) {
                "STARTING" -> EmbeddedTailscaleState.STARTING
                "NEEDS_LOGIN" -> EmbeddedTailscaleState.NEEDS_LOGIN
                "RUNNING" -> EmbeddedTailscaleState.RUNNING
                "ERROR" -> EmbeddedTailscaleState.ERROR
                else -> EmbeddedTailscaleState.STOPPED
            }
            val next = EmbeddedTailscaleStatus(
                state = mapped,
                tailscaleIp = ip.orEmpty(),
                loginUrl = loginURL.orEmpty(),
                detail = detail.orEmpty()
            )
            _status.value = next

            val isNowRunning = mapped == EmbeddedTailscaleState.RUNNING
            if (!isNowRunning) {
                relayPorts.clear()
            }
            if (isNowRunning != lastRunning) {
                lastRunning = isNowRunning
                mainHandler.post { onRunningChanged(isNowRunning) }
            }
        }

        override fun onLog(line: String?) {
            if (!line.isNullOrBlank()) {
                mainHandler.post { logSink("[tsnet] $line") }
            }
        }
    }

    private fun ensureNetworkMonitor() {
        if (netCallbackRegistered) return
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            cm.registerDefaultNetworkCallback(defaultNetworkCallback)
            netCallbackRegistered = true
        }
    }

    private fun pushInterfacesSnapshot() {
        val json = collectAndroidInterfacesJson()
        runCatching { Tsbridge.updateInterfaces(json) }
    }

    private fun collectAndroidInterfacesJson(): String {
        val arr = JSONArray()
        val seenNames = HashSet<String>()
        var nextIndex = 1
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching
            val activeNet = cm.activeNetwork
            val networks = buildList {
                if (activeNet != null) add(activeNet)
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { n -> if (n != activeNet) add(n) }
            }
            for (network in networks) {
                val lp = cm.getLinkProperties(network) ?: continue
                val ifName = lp.interfaceName?.trim().orEmpty()
                if (ifName.isEmpty() || !seenNames.add(ifName)) continue
                val addrsArr = JSONArray()
                lp.linkAddresses.forEach { la ->
                    val hostAddr = la.address?.hostAddress?.substringBefore('%') ?: return@forEach
                    addrsArr.put("$hostAddr/${la.prefixLength}")
                }
                val mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && lp.mtu > 0) lp.mtu else 1500
                arr.put(
                    JSONObject().apply {
                        put("name", ifName)
                        put("index", nextIndex++)
                        put("mtu", mtu)
                        put("up", true)
                        put("loopback", ifName == "lo")
                        put("isDefault", network == activeNet)
                        put("addrs", addrsArr)
                    }
                )
            }
        }
        return arr.toString()
    }

    fun startIfEnabled() {
        if (settingsRepository.current.embeddedTailscaleEnabled) {
            start()
        }
    }

    fun start() {
        val cfg = settingsRepository.current
        val authKey = sipAccountRepository.getTailscaleAuthKey()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "novadialer" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()

        scope.launch {
            startBlocking(hostname, authKey, controlUrl)
        }
    }

    private fun startBlocking(hostname: String, authKey: String, controlUrl: String) {
        runCatching {
            if (!stateDir.exists()) stateDir.mkdirs()
            ensureNetworkMonitor()
            pushInterfacesSnapshot()
            Tsbridge.start(
                stateDir.absolutePath,
                hostname,
                authKey,
                controlUrl,
                bridgeCallback
            )
        }.onFailure { err ->
            val msg = err.message ?: err.javaClass.simpleName
            _status.value = EmbeddedTailscaleStatus(
                state = EmbeddedTailscaleState.ERROR,
                detail = msg
            )
            mainHandler.post { logSink("[tsnet] failed to start: $msg") }
        }
    }

    fun stop() {
        relayPorts.clear()
        scope.launch {
            runCatching { Tsbridge.stop() }
        }
    }

    fun logout() {
        relayPorts.clear()
        scope.launch {
            runCatching { Tsbridge.logout() }
            runCatching { stateDir.deleteRecursively() }
        }
    }

    fun restartIfEnabled() {
        val cfg = settingsRepository.current
        val enabled = cfg.embeddedTailscaleEnabled
        val authKey = sipAccountRepository.getTailscaleAuthKey()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "novadialer" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()

        relayPorts.clear()
        scope.launch {
            runCatching { Tsbridge.stop() }
            if (enabled) {
                startBlocking(hostname, authKey, controlUrl)
            }
        }
    }

    /**
     * Ensures a local loopback SIP+RTP relay on 127.0.0.1:<port> forwarding to remoteHost:remotePort
     * over the embedded Tailnet. Returns null if tsnet is not currently RUNNING.
     */
    fun ensureSipRelay(remoteHost: String, remotePort: Int, transport: String): Int? {
        if (_status.value.state != EmbeddedTailscaleState.RUNNING) return null
        val host = remoteHost.trim()
        if (host.isEmpty()) return null
        val normalizedTransport = if (transport.equals("TCP", ignoreCase = true)) "TCP" else "UDP"
        val key = "${host.lowercase()}:$remotePort:$normalizedTransport"
        relayPorts[key]?.let { if (it > 0) return it }

        val port = runCatching {
            Tsbridge.ensureSipRelay(host, remotePort.toLong(), normalizedTransport).toInt()
        }.getOrDefault(-1)

        if (port > 0) {
            relayPorts[key] = port
            return port
        }
        return null
    }

    fun openLoginUrl(context: Context): Boolean {
        val url = _status.value.loginUrl.trim()
        if (url.isEmpty()) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
