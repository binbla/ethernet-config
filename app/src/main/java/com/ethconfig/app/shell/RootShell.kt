package com.ethconfig.app.shell

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Execute shell commands through a rooted device's `su` binary.
 *
 * Root authorization is delegated to the on-device su manager (e.g. Magisk,
 * KernelSU, APatch). The first `su` invocation normally triggers the manager's
 * grant prompt, which is why availability is only probed on an explicit user
 * action rather than automatically.
 */
object RootShell {

    private const val TAG = "RootShell"

    @Volatile
    private var authorized: Boolean? = null

    /**
     * Cheap detection of a `su` binary without invoking it (no grant prompt).
     */
    fun hasSuBinary(): Boolean {
        val paths = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/adb/magisk/busybox",
            "/data/adb/ksu/bin/busybox"
        )
        if (paths.any { java.io.File(it).exists() }) return true
        return try {
            val p = ProcessBuilder("which", "su").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor() == 0 && out.isNotBlank()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Probes whether `su` is actually authorized by running `id`.
     * This may trigger the su manager prompt on first use.
     */
    fun isAuthorized(): Boolean {
        authorized?.let { return it }
        val ok = try {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            val exit = p.waitFor()
            exit == 0 && out.contains("uid=0")
        } catch (e: Exception) {
            Log.w(TAG, "su probe failed", e)
            false
        }
        authorized = ok
        return ok
    }

    /**
     * Cached authorization result without invoking `su` (does not trigger a prompt).
     */
    fun isAuthorizedCached(): Boolean = authorized == true

    /**
     * Re-probe root authorization (used when the user explicitly requests it).
     */
    fun refreshAuthorization(): Boolean {
        authorized = null
        return isAuthorized()
    }

    /**
     * Execute a shell command via `su -c`.
     */
    suspend fun exec(command: String): ShellResult = withContext(Dispatchers.IO) {
        try {
            val process = ProcessBuilder("su", "-c", command).start()
            val exitCode = coroutineScope {
                val stdout = async { process.inputStream.bufferedReader().use { it.readText() } }
                val stderr = async { process.errorStream.bufferedReader().use { it.readText() } }
                val code = process.waitFor()
                Triple(code, stdout.await(), stderr.await())
            }
            val code = exitCode.first
            val out = exitCode.second
            val err = exitCode.third
            if (code == 0) {
                ShellResult(true, out.trim(), "")
            } else {
                ShellResult(false, out.trim(), err.trim().ifEmpty { "Exit code: $code" })
            }
        } catch (e: Exception) {
            Log.e(TAG, "exec failed", e)
            ShellResult(false, "", e.message ?: "Root error")
        }
    }
}
