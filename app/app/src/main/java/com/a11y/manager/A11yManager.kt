package com.a11y.manager

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * A11yManager - manages accessibility service definitions and their enabled state.
 * Uses SharedPreferences to persist the service registry and Shizuku for system-level operations.
 */
object A11yManager {

    private const val PREFS_NAME = "a11y_services"
    private const val KEY_SERVICES = "services_json"
    private const val KEY_REMOVED_BUILTINS = "removed_builtins"

    /** Known blocking packages (Xiaomi SecurityCenter, etc.) */
    private val BLOCKING_PACKAGES = listOf(
        "com.miui.securitycenter",
        "com.miui.securitycenter.service"
    )

    // ── Service Registry ──────────────────────────────────────────────

    data class ServiceInfo(
        val id: String,
        val label: String,
        val packageName: String,
        val serviceClass: String,
        val isBuiltin: Boolean = false
    ) {
        /** Full component name used in `enabled_accessibility_services`. */
        val componentName: String
            get() = "$packageName/$serviceClass"
    }

    private val BUILTIN_SERVICES = listOf(
        ServiceInfo(
            id = "rustdesk",
            label = "RustDesk Input",
            packageName = "com.carriez.flutter_hbb",
            serviceClass = "com.carriez.flutter_hbb.InputService",
            isBuiltin = true
        )
    )

    private fun prefs(): SharedPreferences =
        App.instance.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Get all registered services (builtin minus removed + user-added). */
    fun getAllServices(): List<ServiceInfo> {
        val removedIds = getRemovedBuiltinIds()
        val builtins = BUILTIN_SERVICES.filter { it.id !in removedIds }
        val customs = loadCustomServices()
        return builtins + customs
    }

    /** Add a custom service definition. */
    fun addCustomService(label: String, packageName: String, serviceClass: String): ServiceInfo {
        val id = "custom_${System.currentTimeMillis()}"
        val service = ServiceInfo(id, label, packageName, serviceClass, isBuiltin = false)
        val customs = loadCustomServices().toMutableList()
        customs.add(service)
        saveCustomServices(customs)
        return service
    }

    /** Remove any service by id (builtin or custom). */
    fun removeService(service: ServiceInfo): Boolean {
        return if (service.isBuiltin) {
            val removed = getRemovedBuiltinIds().toMutableSet()
            removed.add(service.id)
            prefs().edit().putStringSet(KEY_REMOVED_BUILTINS, removed).apply()
            true
        } else {
            val customs = loadCustomServices().toMutableList()
            val removed = customs.removeAll { it.id == service.id }
            if (removed) saveCustomServices(customs)
            removed
        }
    }

    // ── Accessibility Operations ──────────────────────────────────────

    /** Get currently enabled accessibility services from secure settings. */
    fun getEnabledServices(): Set<String> {
        val result = ShizukuHelper.exec("settings get secure enabled_accessibility_services")
        if (!result.isSuccess || result.stdout == "null") return emptySet()
        return result.stdout.split(":").filter { it.isNotBlank() }.toSet()
    }

    /** Check if a specific service is currently enabled. */
    fun isServiceEnabled(service: ServiceInfo): Boolean {
        return getEnabledServices().contains(service.componentName)
    }

    /** Check if accessibility is globally enabled. */
    fun isAccessibilityEnabled(): Boolean {
        val result = ShizukuHelper.exec("settings get secure accessibility_enabled")
        return result.stdout == "1"
    }

    /**
     * Enable one or more accessibility services.
     * First stops blocking apps (SecurityCenter), then writes secure settings.
     * Returns a detailed result.
     */
    fun enableServices(services: List<ServiceInfo>): OperationResult {
        if (services.isEmpty()) return OperationResult(false, "No services specified")

        val log = StringBuilder()

        // Step 1: Stop blocking apps
        for (pkg in BLOCKING_PACKAGES) {
            val r = ShizukuHelper.exec("am force-stop $pkg")
            if (r.isSuccess) log.appendLine("Stopped: $pkg")
        }

        // Step 2: Build new service list (merge existing + new)
        val current = getEnabledServices().toMutableSet()
        val toAdd = services.map { it.componentName }
        current.addAll(toAdd)
        val newValue = current.joinToString(":")

        // Step 3: Write settings
        val r1 = ShizukuHelper.exec("settings put secure enabled_accessibility_services \"$newValue\"")
        val r2 = ShizukuHelper.exec("settings put secure accessibility_enabled 1")

        if (r1.isSuccess && r2.isSuccess) {
            log.appendLine("Settings written: ${toAdd.size} service(s)")
            return OperationResult(true, log.toString().trim())
        }
        return OperationResult(false, "Failed to write settings: ${r1.stderr} ${r2.stderr}")
    }

    /**
     * Disable specific accessibility services.
     * Returns a detailed result.
     */
    fun disableServices(services: List<ServiceInfo>): OperationResult {
        if (services.isEmpty()) return OperationResult(false, "No services specified")

        val current = getEnabledServices().toMutableSet()
        val toRemove = services.map { it.componentName }.toSet()
        current.removeAll(toRemove)

        val newValue = if (current.isEmpty()) "" else current.joinToString(":")
        val r1 = ShizukuHelper.exec("settings put secure enabled_accessibility_services \"$newValue\"")

        if (!r1.isSuccess) {
            return OperationResult(false, "Failed: ${r1.stderr}")
        }

        if (current.isEmpty()) {
            ShizukuHelper.exec("settings put secure accessibility_enabled 0")
        }

        return OperationResult(true, "Disabled ${toRemove.size} service(s)")
    }

    /** Check if a package is installed on the device. */
    fun isPackageInstalled(packageName: String): Boolean {
        val r = ShizukuHelper.exec("pm list packages $packageName")
        return r.stdout.contains("package:$packageName")
    }

    // ── Import / Export ──────────────────────────────────────────────

    /**
     * Export all registered services as a JSON string.
     * Compatible with the PowerShell a11y-services.json format.
     */
    fun exportToJson(): String {
        val services = getAllServices()
        val arr = JSONArray()
        for (s in services) {
            arr.put(JSONObject().apply {
                put("name", s.label)
                put("package", s.packageName)
                put("service", s.serviceClass)
                put("builtin", s.isBuiltin)
            })
        }
        return JSONObject().apply {
            put("services", arr)
        }.toString(2)
    }

    /**
     * Import services from a JSON Uri. Merges with existing (dedup by packageName/serviceClass).
     * Returns the number of newly added services.
     */
    fun importFromUri(uri: Uri): Int {
        val json = readUriContent(uri)
        return importFromJson(json)
    }

    /**
     * Import services from a JSON string. Merges with existing (dedup by packageName/serviceClass).
     * Returns the number of newly added services.
     */
    fun importFromJson(json: String): Int {
        val obj = JSONObject(json)
        val arr = obj.getJSONArray("services")

        val existing = getAllServices().map { it.componentName }.toSet()
        val customs = loadCustomServices().toMutableList()
        var added = 0

        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val pkg = item.getString("package")
            val svc = item.getString("service")
            val label = item.optString("name", pkg)

            if ("$pkg/$svc" !in existing) {
                customs.add(ServiceInfo(
                    id = "custom_${System.currentTimeMillis()}_$i",
                    label = label,
                    packageName = pkg,
                    serviceClass = svc,
                    isBuiltin = false
                ))
                added++
            }
        }

        if (added > 0) saveCustomServices(customs)
        return added
    }

    private fun readUriContent(uri: Uri): String {
        val resolver = App.instance.contentResolver
        val sb = StringBuilder()
        resolver.openInputStream(uri)?.use { stream ->
            BufferedReader(InputStreamReader(stream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    sb.appendLine(line)
                    line = reader.readLine()
                }
            }
        }
        return sb.toString()
    }

    // ── Persistence ───────────────────────────────────────────────────

    private fun getRemovedBuiltinIds(): Set<String> {
        return prefs().getStringSet(KEY_REMOVED_BUILTINS, emptySet()) ?: emptySet()
    }

    private fun loadCustomServices(): List<ServiceInfo> {
        val json = prefs().getString(KEY_SERVICES, "[]") ?: "[]"
        val arr = JSONArray(json)
        return (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            ServiceInfo(
                id = obj.getString("id"),
                label = obj.getString("label"),
                packageName = obj.getString("packageName"),
                serviceClass = obj.getString("serviceClass"),
                isBuiltin = false
            )
        }
    }

    private fun saveCustomServices(services: List<ServiceInfo>) {
        val arr = JSONArray()
        for (s in services) {
            val obj = JSONObject().apply {
                put("id", s.id)
                put("label", s.label)
                put("packageName", s.packageName)
                put("serviceClass", s.serviceClass)
            }
            arr.put(obj)
        }
        prefs().edit().putString(KEY_SERVICES, arr.toString()).apply()
    }

    data class OperationResult(val success: Boolean, val message: String)
}
