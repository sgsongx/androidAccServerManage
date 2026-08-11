package com.a11y.manager

import android.os.Parcel

/**
 * Privileged shell service that runs with Shizuku's elevated privileges.
 * Implements the AIDL interface for IPC.
 */
class ShellService : IShellService.Stub() {

    override fun exec(command: String): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val stdout = process.inputStream.bufferedReader().readText().trim()
            val stderr = process.errorStream.bufferedReader().readText().trim()
            val exitCode = process.waitFor()
            val result = StringBuilder()
            if (stdout.isNotEmpty()) result.appendLine(stdout)
            if (stderr.isNotEmpty()) result.appendLine("STDERR:$stderr")
            result.appendLine("EXIT:$exitCode")
            result.toString().trim()
        } catch (e: Exception) {
            "EXIT:-1\nSTDERR:${e.message}"
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return super.onTransact(code, data, reply, flags)
    }
}
