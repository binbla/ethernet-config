package com.ethconfig.app.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ethconfig.app.data.ProfileStorage
import com.ethconfig.app.net.EthernetHelper
import com.ethconfig.app.net.SshHelper
import com.ethconfig.app.shell.ShellBackend
import com.ethconfig.app.shell.ShellManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainViewModel(
    private val context: Context,
    private val ethernetHelper: EthernetHelper, 
    private val profileStorage: ProfileStorage
) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var pingJob: Job? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val sshHelper = SshHelper()

    fun getContext(): Context = context

    init {
        val savedBackend = runCatching {
            ShellBackend.valueOf(profileStorage.loadShellBackend())
        }.getOrDefault(ShellBackend.SHIZUKU)
        ShellManager.setBackend(savedBackend)
        refreshStatus()
        _uiState.update { it.copy(
            activeBackend = savedBackend,
            profiles = profileStorage.loadProfiles(),
            quickCommands = profileStorage.loadQuickCommands(),
            savedAccounts = profileStorage.loadSshAccounts(),
            scanPorts = profileStorage.loadScanPorts()
        ) }
    }

    fun refreshStatus() {
        val status = ethernetHelper.getNetworkStatus()
        val shizukuOk = ShellManager.isShizukuAvailable()
        val shizukuPerm = ShellManager.hasShizukuPermission()
        _uiState.update {
            it.copy(
                networkStatus = status,
                shizukuAvailable = shizukuOk,
                shizukuHasPermission = shizukuPerm,
                rootAuthorized = ShellManager.isRootAuthorized(),
                selectedInterface = it.selectedInterface ?: status.interfaceName
            )
        }
        // `su` detection may spawn a short-lived process; keep it off the main thread.
        viewModelScope.launch(Dispatchers.IO) {
            val detected = ShellManager.isRootAvailable()
            _uiState.update { it.copy(rootAvailable = detected) }
        }
        // IPv6 acquisition method needs `ip -6 route show`; only run when a
        // privilege backend is actually authorized (avoids triggering su prompts).
        viewModelScope.launch {
            val acq = ethernetHelper.getIpv6Acquisition(status.interfaceName)
            _uiState.update { state ->
                val ns = state.networkStatus ?: return@update state
                state.copy(networkStatus = ns.copy(ipv6Acquisition = acq))
            }
        }
    }

    fun requestShizukuPermission() {
        ShellManager.requestShizukuPermission(1001)
    }

    fun onShizukuPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(shizukuHasPermission = granted) }
        if (granted && ShellManager.getBackend() == ShellBackend.SHIZUKU) {
            _uiState.update { it.copy(activeBackend = ShellBackend.SHIZUKU) }
        }
    }

    fun setBackend(backend: ShellBackend) {
        ShellManager.setBackend(backend)
        profileStorage.saveShellBackend(backend.name)
        _uiState.update { it.copy(activeBackend = backend) }
    }

    fun requestRootAuthorization() {
        _uiState.update { it.copy(rootChecking = true) }
        viewModelScope.launch {
            val authorized = ShellManager.refreshRootAuthorization()
            _uiState.update {
                it.copy(rootChecking = false, rootAvailable = true, rootAuthorized = authorized)
            }
            if (authorized) {
                ShellManager.setBackend(ShellBackend.ROOT)
                profileStorage.saveShellBackend(ShellBackend.ROOT.name)
                _uiState.update { it.copy(activeBackend = ShellBackend.ROOT) }
            }
        }
    }

    fun setSelectedInterface(iface: String) {
        _uiState.update { it.copy(selectedInterface = iface) }
    }

    fun setStaticIp(ip: String, prefixLength: Int, gateway: String, dns: String) {
        viewModelScope.launch {
            val iface = _uiState.value.selectedInterface
            _uiState.update { it.copy(configuring = true, configResult = null) }
            
            val result = ethernetHelper.setStaticIp(ip, prefixLength, gateway, dns, iface)
            
            if (result.code == "WIFI_REDIRECT") {
                val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                _uiState.update { it.copy(configuring = false, configResult = result) }
            } else {
                _uiState.update {
                    it.copy(
                        configuring = false,
                        configResult = result,
                        lastAction = if (result.success) "IP已配置: $ip" else "配置失败"
                    )
                }
                if (result.success) {
                    profileStorage.saveLastConfig(ProfileStorage.IpProfile("last", ip, prefixLength, gateway, dns))
                    delay(1500)
                    refreshStatus()
                }
            }
        }
    }

    fun resetIp() {
        viewModelScope.launch {
            val iface = _uiState.value.selectedInterface
            _uiState.update { it.copy(configuring = true) }
            val result = ethernetHelper.resetIp(iface)
            if (result.code == "WIFI_REDIRECT") {
                val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                _uiState.update { it.copy(configuring = false, configResult = result) }
            } else {
                _uiState.update { it.copy(configuring = false, configResult = result) }
                delay(1500)
                refreshStatus()
            }
        }
    }

    // --- Toolbox Logic ---

    fun startContinuousPing(host: String) {
        stopContinuousPing()
        pingJob = viewModelScope.launch {
            _uiState.update { it.copy(isContinuousPinging = true, pingLogs = emptyList()) }
            while (true) {
                val result = ethernetHelper.ping(host)
                val time = timeFormat.format(Date())
                val log = if (result.reachable) {
                    "[$time] Reply from $host: time=${formatMs(result.timeMs)}ms"
                } else {
                    "[$time] Request timed out / 请求超时"
                }
                _uiState.update { 
                    val newLogs = (listOf(log) + it.pingLogs).take(100)
                    it.copy(pingLogs = newLogs) 
                }
                delay(1000)
            }
        }
    }

    fun stopContinuousPing() {
        pingJob?.cancel()
        pingJob = null
        _uiState.update { it.copy(isContinuousPinging = false) }
    }

    private fun formatMs(ms: Double): String {
        if (ms % 1.0 == 0.0) return ms.toLong().toString()
        return ms.toString()
    }

    // --- Network Scanner ---

    /**
     * Unified nmap-style scan. If [target] looks like a subnet (contains "/"),
     * it performs host discovery + per-host port scan; otherwise it port-scans
     * a single host.
     */
    fun scan(target: String, mode: EthernetHelper.ScanMode) {
        val customPorts = _uiState.value.scanPorts
        val isSubnet = target.contains("/")
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    scanning = true,
                    scanProgress = 0f,
                    discoveredHosts = emptyList(),
                    scanTarget = target,
                    scanMode = mode
                )
            }
            val discovered = if (isSubnet) {
                ethernetHelper.scanSubnet(
                    subnet = target,
                    onProgress = { p -> _uiState.update { it.copy(scanProgress = p) } },
                    scanMode = mode,
                    customPorts = customPorts
                ).map { h ->
                    DiscoveredHost(
                        ip = h.ip,
                        rttMs = h.rttMs,
                        hostname = h.hostname,
                        services = h.services.map { s -> DiscoveredService(s.port, s.type) }
                    )
                }
            } else {
                val ports = EthernetHelper.resolvePorts(mode, customPorts)
                val services = ethernetHelper.scanPorts(target, ports)
                    .map { s -> DiscoveredService(s.port, s.type) }
                listOf(DiscoveredHost(target, 0L, null, services))
            }
            _uiState.update { it.copy(scanning = false, scanProgress = 1f, discoveredHosts = discovered) }
        }
    }

    fun saveScanPorts(ports: List<Int>) {
        _uiState.update { it.copy(scanPorts = ports) }
        profileStorage.saveScanPorts(ports)
    }

    data class DiscoveredHost(
        val ip: String,
        val rttMs: Long,
        val hostname: String? = null,
        val services: List<DiscoveredService> = emptyList()
    )
    data class DiscoveredService(val port: Int, val type: String)

    fun setManagementIp(ip: String) {
        _uiState.update { it.copy(managementIp = ip) }
        profileStorage.saveLastManagementIp(ip)
    }

    fun setWebViewVisible(visible: Boolean) {
        _uiState.update { it.copy(showWebView = visible) }
    }

    fun setToolsVisible(visible: Boolean) {
        // If entering tools, also stop ping just in case
        if (!visible) stopContinuousPing()
        _uiState.update { it.copy(showTools = visible) }
    }

    fun selectProfile(profile: ProfileStorage.IpProfile) {
        _uiState.update { it.copy(selectedProfile = profile) }
    }

    // --- SSH Terminal ---

    fun connectSsh(host: String, port: Int, username: String, password: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(sshConnecting = true, sshError = null, sshOutput = emptyList()) }
            
            val time = timeFormat.format(Date())
            _uiState.update { 
                it.copy(sshOutput = listOf("[$time] 正在连接 $host:$port ...")) 
            }

            // 第一步：建立连接
            val result = sshHelper.connect(host, port, username, password)
            
            if (result.success) {
                // 连接成功，更新状态
                _uiState.update {
                    it.copy(
                        sshConnected = true,
                        sshConnecting = false,
                        sshHost = host,
                        sshUsername = username,
                        sshOutput = it.sshOutput + listOf("[$time] ✓ 连接成功")
                    )
                }
                
                // 第二步：在新协程中读取输出（阻塞直到断开）
                launch {
                    sshHelper.readOutput(
                        onOutput = { output ->
                            val lines = output.split("\n")
                            _uiState.update { state ->
                                val newLogs = state.sshOutput + lines.filter { it.isNotBlank() }
                                state.copy(sshOutput = newLogs.takeLast(500))
                            }
                        },
                        onError = { error ->
                            _uiState.update { it.copy(sshError = error) }
                        }
                    )
                    // 读取结束 = 连接断开
                    _uiState.update { it.copy(sshConnected = false) }
                }
            } else {
                // 连接失败
                _uiState.update {
                    it.copy(
                        sshConnecting = false,
                        sshConnected = false,
                        sshError = result.error
                    )
                }
            }
        }
    }

    fun sendSshCommand(command: String) {
        val time = timeFormat.format(Date())
        _uiState.update { state ->
            val newLogs = state.sshOutput + listOf("$ $command")
            state.copy(sshOutput = newLogs.takeLast(500))
        }
        viewModelScope.launch { sshHelper.sendCommand(command) }
    }

    fun sendSshKey(code: Byte) {
        viewModelScope.launch { sshHelper.sendKey(code) }
    }

    fun disconnectSsh() {
        sshHelper.disconnect()
        _uiState.update {
            it.copy(
                sshConnected = false,
                sshConnecting = false,
                sshHost = "",
                sshUsername = "",
                sshOutput = emptyList(),
                sshError = null,
                showSsh = false,
                sshTargetHost = ""
            )
        }
    }

    fun setSshVisible(visible: Boolean, host: String = "") {
        // Don't auto-disconnect - keep connection alive in background
        _uiState.update { it.copy(showSsh = visible, sshTargetHost = host) }
    }

    fun saveQuickCommands(commands: List<CommandGroup>) {
        _uiState.update { it.copy(quickCommands = commands) }
        profileStorage.saveQuickCommands(commands)
    }

    fun saveAccounts(accounts: List<SshAccount>) {
        _uiState.update { it.copy(savedAccounts = accounts) }
        profileStorage.saveSshAccounts(accounts)
    }

    data class CommandGroup(val name: String, val commands: List<String>)
    data class SshAccount(val label: String, val username: String, val password: String, val port: Int = 22)

    data class UiState(
        val networkStatus: EthernetHelper.NetworkStatus? = null,
        val shizukuAvailable: Boolean = false,
        val shizukuHasPermission: Boolean = false,
        val rootAvailable: Boolean = false,
        val rootAuthorized: Boolean = false,
        val rootChecking: Boolean = false,
        val activeBackend: ShellBackend = ShellBackend.SHIZUKU,
        val configuring: Boolean = false,
        val configResult: EthernetHelper.ConfigResult? = null,
        val isContinuousPinging: Boolean = false,
        val pingLogs: List<String> = emptyList(),
        val pingResult: EthernetHelper.PingResult? = null,
        val scanning: Boolean = false,
        val profiles: List<ProfileStorage.IpProfile> = emptyList(),
        val selectedProfile: ProfileStorage.IpProfile? = null,
        val managementIp: String = "",
        val showWebView: Boolean = false,
        val showTools: Boolean = false,
        val lastAction: String = "",
        val selectedInterface: String? = null,
        // SSH state
        val showSsh: Boolean = false,
        val sshTargetHost: String = "",
        val sshConnected: Boolean = false,
        val sshConnecting: Boolean = false,
        val sshHost: String = "",
        val sshUsername: String = "",
        val sshOutput: List<String> = emptyList(),
        val sshError: String? = null,
        val quickCommands: List<CommandGroup> = emptyList(),
        val savedAccounts: List<SshAccount> = emptyList(),
        val scanPorts: List<Int> = listOf(22, 80, 443, 8080, 8443, 5000, 8123),
        // Network Scanner state
        val scanTarget: String = "",
        val scanProgress: Float = 0f,
        val discoveredHosts: List<DiscoveredHost> = emptyList(),
        val scanMode: EthernetHelper.ScanMode = EthernetHelper.ScanMode.QUICK
    ) {
        val scanProgressPercent: Int get() = (scanProgress * 100).toInt()

        val shizukuReady: Boolean get() = shizukuAvailable && shizukuHasPermission

        val rootReady: Boolean get() = rootAuthorized

        val activeBackendReady: Boolean get() = when (activeBackend) {
            ShellBackend.SHIZUKU -> shizukuReady
            ShellBackend.ROOT -> rootReady
        }
    }
}
