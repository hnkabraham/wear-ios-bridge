package com.wearosios.companion

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Restarts the bridge after the watch reboots or the app is updated, so the
 * user doesn't have to open the app. The service runs as connectedDevice
 * (plus health), which Android 15 still allows to start from BOOT_COMPLETED.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> Unit
            else -> return
        }
        // Without Bluetooth permission the service can't do anything yet; the
        // user has to open the app once to grant it.
        if (!hasBluetoothPermissions(context)) {
            Log.i(TAG, "Not starting bridge on ${intent.action}: Bluetooth permission not granted")
            return
        }
        try {
            ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
            Log.i(TAG, "Started bridge on ${intent.action}")
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException extends IllegalStateException.
            Log.e(TAG, "Could not start bridge on ${intent.action}", e)
        }
    }

    private fun hasBluetoothPermissions(context: Context): Boolean {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
