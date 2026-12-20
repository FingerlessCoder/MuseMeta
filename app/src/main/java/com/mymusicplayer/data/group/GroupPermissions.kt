package com.mymusicplayer.data.group

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Runtime permissions required by Nearby Connections for advertising + discovery.
 */
object GroupPermissions {
    /** Android 17+ runtime permission guarding local-network sockets and mDNS (API 37). */
    const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    fun requiredPermissions(): Array<String> {
        val base = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
            else -> arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
        return if (Build.VERSION.SDK_INT >= 37) base + ACCESS_LOCAL_NETWORK else base
    }

    fun hasAll(context: Context): Boolean = requiredPermissions().all { permission ->
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Nearby Connections no longer enables Bluetooth/Wi-Fi on the user's behalf
     * (Android 17+ / late 2026 Play Services behavior), so check the radios first
     * and return a user-facing error when one is off.
     */
    fun radiosUnavailableMessage(context: Context): String? {
        val bluetoothEnabled = runCatching {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            manager?.adapter?.isEnabled == true
        }.getOrDefault(false)
        val wifiEnabled = runCatching {
            val manager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            manager?.isWifiEnabled == true
        }.getOrDefault(false)
        return when {
            !bluetoothEnabled && !wifiEnabled ->
                "Bluetooth and Wi-Fi are both off. Turn them on to find nearby devices."
            !bluetoothEnabled ->
                "Bluetooth is off. Turn on Bluetooth to find nearby devices."
            !wifiEnabled ->
                "Wi-Fi is off. Turn on Wi-Fi to find nearby devices."
            else -> null
        }
    }

    /** Short human-readable snapshot shown in the in-app group diagnostics card. */
    fun diagnosticSummary(context: Context): List<String> {
        val bluetoothOn = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter?.isEnabled == true
        }.getOrDefault(false)
        val wifiOn = runCatching {
            (context.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.isWifiEnabled == true
        }.getOrDefault(false)
        val playServicesVersion = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo("com.google.android.gms", 0).versionName
        }.getOrNull() ?: "unknown"
        val missing = requiredPermissions().filterNot { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
        return listOf(
            "Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "Play Services: $playServicesVersion",
            "Radios: Bluetooth=$bluetoothOn, Wi-Fi=$wifiOn",
            "Missing permissions: ${if (missing.isEmpty()) "none" else missing.joinToString()}"
        )
    }
}
