package com.ethconfig.app.shell

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess

/**
 * Execute shell commands via Shizuku (ADB-level shell, no root needed).
 */
object ShizukuShell {

    private const val TAG = "ShizukuShell"

    fun isAvailable(): Boolean = try { Shizuku.pingBinder() } catch (e: Exception) { false }

    fun hasPermission(): Boolean = try { Shizuku.checkSelfPermission() == 0 } catch (e: Exception) { false }

    fun requestPermission(requestCode: Int) {
        try {
            Shizuku.requestPermission(requestCode)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to request permission", e)
        }
    }

    /**
     * Execute a shell command.
     *
     * Shizuku 13.x keeps `newProcess(String[], String[], String)` private, so we
     * invoke it reflectively. The returned [ShizukuRemoteProcess] is a fully
     * functional [java.lang.Process].
     */
    suspend fun exec(command: String): ShellResult = withContext(Dispatchers.IO) {
        try {
            if (!isAvailable()) return@withContext ShellResult(false, "", "Shizuku not running")

            val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            newProcessMethod.isAccessible = true

            val process = newProcessMethod.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null
            ) as ShizukuRemoteProcess

            val result = coroutineScope {
                val stdout = async { process.inputStream.bufferedReader().use { it.readText() } }
                val stderr = async { process.errorStream.bufferedReader().use { it.readText() } }
                val code = process.waitFor()
                Triple(code, stdout.await(), stderr.await())
            }

            val exitCode = result.first
            val out = result.second
            val err = result.third

            Log.d(TAG, "exec: $command -> $exitCode")

            if (exitCode == 0) {
                ShellResult(true, out.trim(), "")
            } else {
                ShellResult(false, out.trim(), err.trim().ifEmpty { "Exit code: $exitCode" })
            }
        } catch (e: Exception) {
            Log.e(TAG, "exec failed", e)
            ShellResult(false, "", e.message ?: "Unknown error")
        }
    }
}
