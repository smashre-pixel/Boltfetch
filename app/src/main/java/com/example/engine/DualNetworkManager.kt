package com.example.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.data.NetworkLane
import com.example.data.NetworkStatus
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

class DualNetworkManager(context: Context) {

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile private var wifiNetwork: Network? = null
    @Volatile private var cellularNetwork: Network? = null
    @Volatile private var wifiClient: OkHttpClient? = null
    @Volatile private var cellularClient: OkHttpClient? = null

    private val defaultClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 32
            }
        )
        .connectionPool(ConnectionPool(32, 2, TimeUnit.MINUTES))
        .connectTimeout(18, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val _networkStatus = MutableStateFlow(NetworkStatus())
    val networkStatus: StateFlow<NetworkStatus> = _networkStatus.asStateFlow()

    private var registered = false

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wifiNetwork = network
            wifiClient = buildBoundClient(network)
            refreshStatus()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            wifiNetwork = network
            if (wifiClient == null) wifiClient = buildBoundClient(network)
            refreshStatus(wifiCaps = caps)
        }

        override fun onLost(network: Network) {
            if (wifiNetwork == network) {
                wifiNetwork = null
                wifiClient = null
            }
            refreshStatus()
        }
    }

    private val cellularCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            cellularNetwork = network
            cellularClient = buildBoundClient(network)
            refreshStatus()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            cellularNetwork = network
            if (cellularClient == null) cellularClient = buildBoundClient(network)
            refreshStatus(cellCaps = caps)
        }

        override fun onLost(network: Network) {
            if (cellularNetwork == network) {
                cellularNetwork = null
                cellularClient = null
            }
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

    fun rebindNetworks() {
        if (!registered) {
            startMonitoring()
            return
        }
        scanExistingNetworks()
        if (cellularNetwork == null) {
            runCatching { cm.unregisterNetworkCallback(cellularCallback) }
            requestCellularNetwork()
        }
        if (wifiNetwork == null) {
            runCatching { cm.unregisterNetworkCallback(wifiCallback) }
            requestWifiNetwork()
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
        }
    }

    private fun requestCellularNetwork() {
        runCatching {
            // Explicitly request an active cellular interface so Android brings up mobile data alongside Wi-Fi
            val cellReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()
            cm.requestNetwork(cellReq, cellularCallback)
        }
    }

    @Suppress("DEPRECATION")
    private fun scanExistingNetworks() {
        runCatching {
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && wifiNetwork == null) {
                    wifiNetwork = net
                    wifiClient = buildBoundClient(net)
                }
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && cellularNetwork == null) {
                    cellularNetwork = net
                    cellularClient = buildBoundClient(net)
                }
            }
        }
    }

    fun stopMonitoring() {
        if (!registered) return
        registered = false
        runCatching { cm.unregisterNetworkCallback(wifiCallback) }
        runCatching { cm.unregisterNetworkCallback(cellularCallback) }
    }

    fun getDefaultClient(): OkHttpClient = defaultClient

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
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        val isolatedPool = ConnectionPool(32, 2, TimeUnit.MINUTES)
        return OkHttpClient.Builder()
            .dispatcher(isolatedDispatcher)
            .connectionPool(isolatedPool)
            .socketFactory(network.socketFactory)
            .dns(networkDns)
            .connectTimeout(18, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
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
        val dualReady = wifiNetwork != null && cellularNetwork != null

        _networkStatus.update {
            it.copy(
                wifiConnected = hasWifi,
                wifiName = wifiLabel,
                wifiValidated = wifiValid,
                cellularConnected = hasCell,
                cellularLabel = cellLabel,
                cellularMetered = cellCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)?.not() ?: true,
                dualReady = dualReady,
                activeDefaultLane = detectActiveDefaultLane(),
            )
        }
    }
}
