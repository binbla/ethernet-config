package com.ethconfig.app.shell

/**
 * Routes shell commands to the currently selected privilege backend
 * (Shizuku or Root).
 */
object ShellManager {

    @Volatile
    private var backend: ShellBackend = ShellBackend.SHIZUKU

    fun setBackend(value: ShellBackend) {
        backend = value
    }

    fun getBackend(): ShellBackend = backend

    fun isShizukuAvailable(): Boolean = ShizukuShell.isAvailable()

    fun hasShizukuPermission(): Boolean = ShizukuShell.hasPermission()

    fun isRootAvailable(): Boolean = RootShell.hasSuBinary()

    fun isRootAuthorized(): Boolean = RootShell.isAuthorizedCached()

    fun isActiveBackendReady(): Boolean = when (backend) {
        ShellBackend.SHIZUKU -> isShizukuAvailable() && hasShizukuPermission()
        ShellBackend.ROOT -> RootShell.isAuthorizedCached()
    }

    suspend fun exec(command: String): ShellResult = when (backend) {
        ShellBackend.SHIZUKU -> ShizukuShell.exec(command)
        ShellBackend.ROOT -> RootShell.exec(command)
    }

    fun requestShizukuPermission(requestCode: Int) = ShizukuShell.requestPermission(requestCode)

    fun refreshRootAuthorization(): Boolean = RootShell.refreshAuthorization()
}
