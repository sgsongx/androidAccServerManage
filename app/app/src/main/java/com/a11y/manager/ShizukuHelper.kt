package com.a11y.manager

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku

/**
 * Shizuku helper - manages permission, binds to privileged shell service,
 * and executes shell commands with elevated privileges.
 */
object ShizukuHelper {

    private var shellService: IShellService? = null
    private var isBound = false

    private val serviceArgs = Shizuku.UserServiceArgs(
        ComponentName(App.instance.packageName, ShellService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("shell")
        .debuggable(true)
        .version(1)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            shellService = IShellService.Stub.asInterface(binder)
            isBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            isBound = false
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        // Rebind the service when Shizuku binder reconnects
        if (hasPermission()) {
            bindService()
        }
    }

    fun init() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
    }

    /** Whether Shizuku is installed and the binder is alive. */
    fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
    }

    /** Whether the app currently holds the Shizuku permission. */
    fun hasPermission(): Boolean {
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    /** Request the Shizuku permission (shows system dialog). */
    fun requestPermission() {
        try {
            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
        } catch (_: Exception) {
            // Shizuku not running
        }
    }

    /** Bind to the privileged shell service. */
    fun bindService() {
        if (!isShizukuAvailable() || !hasPermission()) return
        try {
            Shizuku.bindUserService(serviceArgs, serviceConnection)
        } catch (_: Exception) {
            // Binding failed
        }
    }

    /** Unbind the shell service. */
    fun unbindService() {
        try {
            Shizuku.unbindUserService(serviceArgs, serviceConnection, true)
        } catch (_: Exception) {
            // Ignore
        }
        shellService = null
        isBound = false
    }

    /** Whether the shell service is connected and ready. */
    fun isServiceReady(): Boolean = isBound && shellService != null

    /**
     * Execute a shell command via the privileged service.
     * Returns ShellResult with stdout, stderr, and exit code.
     * Automatically attempts to bind if not connected.
     */
    fun exec(command: String): ShellResult {
        val service = shellService
        if (service == null) {
            // Try to bind
            bindService()
            // Wait briefly for connection
            Thread.sleep(500)
            val retry = shellService
            if (retry == null) {
                return ShellResult("", "Shell service not bound", -1)
            }
            return execWithService(retry, command)
        }
        return execWithService(service, command)
    }

    private fun execWithService(service: IShellService, command: String): ShellResult {
        return try {
            val raw = service.exec(command) ?: ""
            parseResult(raw)
        } catch (e: Exception) {
            ShellResult("", e.message ?: "Remote call failed", -1)
        }
    }

    private fun parseResult(raw: String): ShellResult {
        var stdout = ""
        var stderr = ""
        var exitCode = -1

        val lines = raw.lines()
        val stdoutLines = mutableListOf<String>()
        for (line in lines) {
            when {
                line.startsWith("STDERR:") -> stderr = line.removePrefix("STDERR:")
                line.startsWith("EXIT:") -> exitCode = line.removePrefix("EXIT:").trim().toIntOrNull() ?: -1
                else -> stdoutLines.add(line)
            }
        }
        stdout = stdoutLines.joinToString("\n").trim()
        return ShellResult(stdout, stderr, exitCode)
    }

    data class ShellResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int
    ) {
        val isSuccess: Boolean get() = exitCode == 0
    }

    const val SHIZUKU_REQUEST_CODE = 1001
}
