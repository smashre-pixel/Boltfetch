package com.example.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.example.data.NetworkLane
import com.example.data.NetworkStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

data class BoundClient(
    val lane: NetworkLane,
    val client: OkHttpClient,
    val label: String,
)

class DualNetworkManager(private val context: Context) {

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val networkLock = Any()
    @Volatile private var wifiNetwork: Network? = null
    @Volatile private var cellularNetwork: Network? = null
    @Volatile private var wifiClient: OkHttpClient? = null
    @Volatile private var cellularClient: OkHttpClient? = null
    @Volatile private var cellularUnavailableReason: String = ""

    private val defaultClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = 128
                maxRequestsPerHost = 64
            }
        )
        .connectionPool(ConnectionPool(48, 2, TimeUnit.MINUTES))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val _networkStatus = MutableStateFlow(NetworkStatus())
    val networkStatus: StateFlow<NetworkStatus> = _networkStatus.asStateFlow()

    private var registered = false

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(networkLock) {
                if (wifiNetwork != network || wifiClient == null) {
                    wifiNetwork = network
                    wifiClient = buildBoundClient(network)
                }
            }
            refreshStatus()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            synchronized(networkLock) {
                if (wifiNetwork != network || wifiClient == null) {
                    wifiNetwork = network
                    wifiClient = buildBoundClient(network)
                }
            }
            refreshStatus(wifiCaps = caps)
        }

        override fun onLost(network: Network) {
            val lostClient = synchronized(networkLock) {
                if (wifiNetwork == network) {
                    val old = wifiClient
                    wifiNetwork = null
                    wifiClient = null
                    old
                } else null
            }
            lostClient?.let { runCatching { it.connectionPool.evictAll() } }
            refreshStatus()
        }
    }

    private val cellularCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(networkLock) {
                if (cellularNetwork != network || cellularClient == null) {
                    cellularNetwork = network
                    cellularClient = buildBoundClient(network)
                }
                cellularUnavailableReason = ""
            }
            refreshStatus()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            synchronized(networkLock) {
                if (cellularNetwork != network || cellularClient == null) {
                    cellularNetwork = network
                    cellularClient = buildBoundClient(network)
                }
                cellularUnavailableReason = ""
            }
            refreshStatus(cellCaps = caps)
        }

        override fun onUnavailable() {
            cellularCallbackActive = false
            cellularUnavailableReason = if (!isMobileDataEnabled()) {
                "Enable Mobile Data in Android settings"
            } else {
                "Cellular unavailable (check signal/SIM)"
            }
            refreshStatus()
        }

        override fun onLost(network: Network) {
            val lostClient = synchronized(networkLock) {
                if (cellularNetwork == network) {
                    val old = cellularClient
                    cellularNetwork = null
                    cellularClient = null
                    old
                } else null
            }
            lostClient?.let { runCatching { it.connectionPool.evictAll() } }
            refreshStatus()
        }
    }

    fun startMonitoring() {
        if (registered) return
        registered = true
        registerRequests()
        scanExistingNetworks()
        refreshStatus()
    }

    @Volatile private var lastRebindMs = 0L
    @Volatile private var cellularRequestSentAtMs = 0L
    @Volatile private var wifiCallbackActive = false
    @Volatile private var cellularCallbackActive = false

    fun rebindNetworks() {
        if (!registered) {
            startMonitoring()
            return
        }
        scanExistingNetworks()
        val now = System.currentTimeMillis()
        if (now - lastRebindMs >= 3000L) {
            lastRebindMs = now
            // Re-request cellular if inactive OR if the user has mobile data ON and a prior request
            // stayed silent for >15s (some OEMs drop pending requests when toggled in Quick Settings).
            val cellStale = cellularNetwork == null &&
                cellularCallbackActive &&
                isMobileDataEnabled() &&
                (now - cellularRequestSentAtMs) > 15_000L
            if (cellularNetwork == null && (!cellularCallbackActive || cellStale)) {
                if (cellStale) {
                    runCatching { cm.unregisterNetworkCallback(cellularCallback) }
                    cellularCallbackActive = false
                }
                requestCellularNetwork()
            }
            if (wifiNetwork == null && !wifiCallbackActive) {
                requestWifiNetwork()
            }
        }
        refreshStatus()
    }

    private fun registerRequests() {
        requestWifiNetwork()
        requestCellularNetwork()
    }

    private fun requestWifiNetwork() {
        runCatching {
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.requestNetwork(wifiReq, wifiCallback)
            wifiCallbackActive = true
        }.onFailure {
            wifiCallbackActive = false
        }
    }

    private fun requestCellularNetwork() {
        cellularUnavailableReason = ""
        cellularRequestSentAtMs = System.currentTimeMillis()
        runCatching {
            // Explicitly request an active cellular interface so Android brings up mobile data alongside Wi-Fi
            val cellReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()
            cm.requestNetwork(cellReq, cellularCallback)
            cellularCallbackActive = true
        }.onFailure {
            runCatching {
                val fallbackReq = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.requestNetwork(fallbackReq, cellularCallback)
                cellularCallbackActive = true
            }.onFailure { err ->
                cellularCallbackActive = false
                cellularUnavailableReason = err.message ?: "Dual radio request denied by OS"
            }
        }
    }

    fun isWifiEnabled(): Boolean {
        return runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.isWifiEnabled ?: true
        }.getOrDefault(true)
    }

    fun isMobileDataEnabled(): Boolean {
        // Official Android API (API 26+) handles dual-SIM / eSIM accurately using default data subscription
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val tm = runCatching { context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }.getOrNull()
            if (tm != null) {
                val dataSubId = runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
                    .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                val dataTm = if (dataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    runCatching { tm.createForSubscriptionId(dataSubId) }.getOrDefault(tm)
                } else {
                    tm
                }
                val byApi = runCatching { dataTm.isDataEnabled }.getOrNull()
                if (byApi != null) return byApi
            }
        }
        val cr = context.contentResolver
        val global = runCatching { Settings.Global.getInt(cr, "mobile_data", -1) }.getOrDefault(-1)
        if (global == 1) return true
        if (global == 0) {
            val sim0 = runCatching { Settings.Global.getInt(cr, "mobile_data0", 0) }.getOrDefault(0)
            val sim1 = runCatching { Settings.Global.getInt(cr, "mobile_data1", 0) }.getOrDefault(0)
            val sim2 = runCatching { Settings.Global.getInt(cr, "mobile_data2", 0) }.getOrDefault(0)
            return sim0 == 1 || sim1 == 1 || sim2 == 1
        }
        return true
    }

    /**
     * Ensures cellular request is active and waits briefly (default 800ms) for instant dual start;
     * if Android takes longer to wake the modem, downloads begin immediately and boosterWatcher
     * attaches Mobile Data mid-download the moment it connects.
     */
    suspend fun prepareActiveClients(
        dualEnabled: Boolean,
        wifiOnly: Boolean,
        waitForDualMs: Long = 800L,
    ): List<BoundClient> {
        if (dualEnabled && !wifiOnly) {
            rebindNetworks()
            val shouldWaitForWifi = wifiClient == null && isWifiEnabled()
            val shouldWaitForCell = cellularClient == null && isMobileDataEnabled()
            if (shouldWaitForWifi || shouldWaitForCell) {
                var elapsed = 0L
                while (elapsed < waitForDualMs) {
                    val stillMissingWifi = wifiClient == null && isWifiEnabled()
                    val stillMissingCell = cellularClient == null && isMobileDataEnabled()
                    if (!stillMissingWifi && !stillMissingCell) break
                    delay(100L)
                    elapsed += 100L
                    scanExistingNetworks()
                }
            }
            refreshStatus()
        }
        return getActiveClients(dualEnabled, wifiOnly)
    }

    @Suppress("DEPRECATION")
    private fun scanExistingNetworks() {
        runCatching {
            val candidates = LinkedHashSet<Network>()
            cm.activeNetwork?.let { candidates.add(it) }
            cm.allNetworks.forEach { candidates.add(it) }
            synchronized(networkLock) {
                for (net in candidates) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && wifiNetwork == null) {
                        wifiNetwork = net
                        wifiClient = buildBoundClient(net)
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && cellularNetwork == null) {
                        cellularNetwork = net
                        cellularClient = buildBoundClient(net)
                        cellularUnavailableReason = ""
                    }
                }
            }
        }
    }

    fun stopMonitoring() {
        if (!registered) return
        registered = false
        wifiCallbackActive = false
        cellularCallbackActive = false
        runCatching { cm.unregisterNetworkCallback(wifiCallback) }
        runCatching { cm.unregisterNetworkCallback(cellularCallback) }
    }

    fun getDefaultClient(): OkHttpClient = defaultClient

    fun getWifiNetwork(): Network? = synchronized(networkLock) { wifiNetwork }

    fun getCellularNetwork(): Network? = synchronized(networkLock) { cellularNetwork }

    fun getWifiClient(): OkHttpClient? = synchronized(networkLock) { wifiClient }

    fun getCellularClient(): OkHttpClient? = synchronized(networkLock) { cellularClient }

    fun getActiveClients(dualEnabled: Boolean, wifiOnly: Boolean): List<BoundClient> {
        // Ensure we pick up any newly available Wi-Fi or Cellular network before starting workers
        if (dualEnabled && (wifiClient == null || cellularClient == null)) {
            scanExistingNetworks()
        }
        val list = mutableListOf<BoundClient>()
        val wClient = wifiClient
        val cClient = cellularClient

        if (wifiOnly) {
            if (wClient != null) {
                list.add(BoundClient(NetworkLane.WIFI, wClient, "Wi-Fi"))
            } else {
                val activeCaps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    list.add(BoundClient(NetworkLane.WIFI, defaultClient, "Wi-Fi"))
                }
            }
            return list
        }

        if (dualEnabled) {
            if (wClient != null) list.add(BoundClient(NetworkLane.WIFI, wClient, "Wi-Fi"))
            if (cClient != null) list.add(BoundClient(NetworkLane.CELLULAR, cClient, "Mobile Data"))
        } else {
            val activeCaps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            when {
                activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && wClient != null ->
                    list.add(BoundClient(NetworkLane.WIFI, wClient, "Wi-Fi"))
                activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true && cClient != null ->
                    list.add(BoundClient(NetworkLane.CELLULAR, cClient, "Mobile Data"))
            }
        }

        if (list.isEmpty()) {
            val lane = detectActiveDefaultLane()
            if (lane != NetworkLane.NONE) {
                list.add(BoundClient(lane, defaultClient, if (lane == NetworkLane.WIFI) "Wi-Fi" else "Network"))
            }
        }
        return list
    }

    fun updateLiveSpeeds(wifiBps: Long, cellularBps: Long) {
        _networkStatus.update {
            it.copy(
                wifiSpeedBps = wifiBps,
                cellularSpeedBps = cellularBps,
            )
        }
    }

    private fun buildBoundClient(network: Network): OkHttpClient {
        val networkDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return try {
                    network.getAllByName(hostname).toList()
                } catch (_: Exception) {
                    try {
                        Dns.SYSTEM.lookup(hostname)
                    } catch (e: UnknownHostException) {
                        throw e
                    }
                }
            }
        }
        // CRITICAL: Each bound network MUST have its own isolated ConnectionPool & Dispatcher
        // so OkHttp never reuses a Wi-Fi socket for a Cellular request or vice versa.
        val isolatedDispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 64
        }
        val isolatedPool = ConnectionPool(48, 2, TimeUnit.MINUTES)
        return OkHttpClient.Builder()
            .dispatcher(isolatedDispatcher)
            .connectionPool(isolatedPool)
            .socketFactory(network.socketFactory)
            .dns(networkDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun detectActiveDefaultLane(): NetworkLane {
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            ?: return NetworkLane.NONE
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkLane.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkLane.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkLane.DEFAULT
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> NetworkLane.DEFAULT
            else -> NetworkLane.NONE
        }
    }

    private fun refreshStatus(
        wifiCaps: NetworkCapabilities? = wifiNetwork?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() },
        cellCaps: NetworkCapabilities? = cellularNetwork?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() },
    ) {
        val activeCaps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val hasWifi = wifiNetwork != null || activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasCell = cellularNetwork != null || activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val wifiValid = wifiCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: hasWifi
        val cellDownKbps = cellCaps?.linkDownstreamBandwidthKbps ?: 0
        val cellLabel = when {
            cellDownKbps >= 50_000 -> "5G Data"
            cellDownKbps >= 10_000 -> "4G LTE"
            hasCell -> "Mobile Data"
            else -> "Offline"
        }
        val wifiDownKbps = wifiCaps?.linkDownstreamBandwidthKbps ?: 0
        val wifiLabel = if (wifiDownKbps > 0) "Wi-Fi ${wifiDownKbps / 1000}M" else "Wi-Fi"
        val cellToggleOn = isMobileDataEnabled()
        val dualReady = wifiNetwork != null && cellularNetwork != null
        val dualHint = when {
            dualReady -> "Wi-Fi + Mobile Data bonded"
            hasWifi && !hasCell && !cellToggleOn -> "Turn on Mobile Data to boost speed"
            hasWifi && !hasCell && cellularUnavailableReason.isNotBlank() -> cellularUnavailableReason
            hasWifi && !hasCell -> "Keep Mobile Data ON to bond both"
            !hasWifi && hasCell -> "Connect Wi-Fi to bond both"
            else -> ""
        }

        _networkStatus.update {
            it.copy(
                wifiConnected = hasWifi,
                wifiName = wifiLabel,
                wifiValidated = wifiValid,
                cellularConnected = hasCell,
                cellularLabel = cellLabel,
                cellularMetered = cellCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)?.not() ?: true,
                cellularToggleEnabled = cellToggleOn,
                dualReady = dualReady,
                dualHint = dualHint,
                activeDefaultLane = detectActiveDefaultLane(),
            )
        }
    }
}
