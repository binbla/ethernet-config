package com.ethconfig.app.shell

/**
 * Result of a shell command execution.
 */
data class ShellResult(
    val success: Boolean,
    val stdout: String = "",
    val stderr: String = ""
)

/**
 * Privilege backends supported for running shell commands.
 */
enum class ShellBackend { SHIZUKU, ROOT }
