package com.leejang.sleeptandard.Potch

import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.edit

/** The app uses an OS association for the Potch selected during setup. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal object PotchCompanionDevice {
    private fun manager(context: Context): CompanionDeviceManager? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
        ) context.getSystemService(CompanionDeviceManager::class.java) else null

    private fun preferences(context: Context) =
        context.getSharedPreferences("potch_companion", Context.MODE_PRIVATE)

    private var observingInProcess: String? = null

    fun isSupported(context: Context): Boolean = manager(context) != null

    fun isAssociated(context: Context, address: String): Boolean = query(false) {
        val manager = manager(context) ?: return@query false
        isAssociated(manager, address)
    }

    fun associate(
        context: Context,
        address: String,
        onConfirmation: (IntentSender) -> Unit,
        onComplete: (Boolean) -> Unit
    ) {
        val manager = manager(context) ?: return onComplete(false)
        if (isAssociated(context, address)) return onComplete(true)
        val started = query(false) {
            val filter = BluetoothLeDeviceFilter.Builder()
                .setScanFilter(ScanFilter.Builder().setDeviceAddress(address).build())
                .build()
            val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
            val callback = object : CompanionDeviceManager.Callback() {
                override fun onDeviceFound(chooserLauncher: IntentSender) = onConfirmation(chooserLauncher)
                override fun onFailure(error: CharSequence?) = onComplete(false)

                @RequiresApi(33)
                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    val associatedAddress = associationInfo.deviceMacAddress?.toString()
                    val matches = address.equals(associatedAddress, true)
                    if (!matches) query(Unit) { manager.disassociate(associationInfo.id) }
                    if (matches && address.equals(PotchSleepRecovery.registeredAddress(context), true)) {
                        PotchSleepRecovery.syncObservation(context)
                    }
                    onComplete(matches)
                }
            }
            manager.associate(request, callback, Handler(Looper.getMainLooper()))
            true
        }
        if (!started) onComplete(false)
    }

    @Synchronized
    fun observe(context: Context, address: String?) {
        val manager = manager(context) ?: return
        val prefs = preferences(context)
        val saved = prefs.getString(OBSERVED_ADDRESS, null)
        if (saved != null && saved != address) stopObserving(context, manager, saved)
        if (address == null || observingInProcess == address) return
        query(Unit) {
            if (!isAssociated(manager, address)) return@query
            // Keep the address so a cold cancel can stop an observation registered by the old process.
            prefs.edit(commit = true) { putString(OBSERVED_ADDRESS, address) }
            if (Build.VERSION.SDK_INT >= 36) {
                val id = associationId(manager, address) ?: return@query
                manager.startObservingDevicePresence(presenceRequest(id))
            } else {
                manager.startObservingDevicePresence(address)
            }
            observingInProcess = address
            PotchDebugLog(context).log(TAG, "event=companion_observation_started")
        }
    }

    @Synchronized
    fun removeAssociation(context: Context, address: String) {
        val manager = manager(context) ?: return
        if (preferences(context).getString(OBSERVED_ADDRESS, null) == address) {
            stopObserving(context, manager, address)
        }
        query(Unit) {
            if (Build.VERSION.SDK_INT >= 33) {
                manager.myAssociations.filter { it.deviceMacAddress?.toString().equals(address, true) }
                    .forEach { manager.disassociate(it.id) }
            } else if (isAssociated(manager, address)) {
                manager.disassociate(address)
            }
        }
    }

    @RequiresApi(33)
    fun addressForAssociation(context: Context, id: Int): String? = query(null) {
        manager(context)?.myAssociations?.firstOrNull { it.id == id }?.deviceMacAddress?.toString()
    }

    private fun stopObserving(context: Context, manager: CompanionDeviceManager, address: String) {
        query(Unit) {
            if (!isAssociated(manager, address)) return@query
            if (Build.VERSION.SDK_INT >= 36) {
                val id = associationId(manager, address) ?: return@query
                manager.stopObservingDevicePresence(presenceRequest(id))
            } else {
                manager.stopObservingDevicePresence(address)
            }
        }
        preferences(context).edit(commit = true) { remove(OBSERVED_ADDRESS) }
        observingInProcess = null
    }

    private fun isAssociated(manager: CompanionDeviceManager, address: String): Boolean =
        if (Build.VERSION.SDK_INT >= 33) associationId(manager, address) != null
        else manager.associations.any { it.equals(address, ignoreCase = true) }

    @RequiresApi(33)
    private fun associationId(manager: CompanionDeviceManager, address: String): Int? =
        manager.myAssociations.firstOrNull { it.deviceMacAddress?.toString().equals(address, true) }?.id

    @RequiresApi(36)
    private fun presenceRequest(id: Int): ObservingDevicePresenceRequest =
        ObservingDevicePresenceRequest.Builder().setAssociationId(id).build()

    private inline fun <T> query(fallback: T, action: () -> T): T = try {
        action()
    } catch (error: RuntimeException) {
        Log.w(TAG, "Companion device operation failed", error)
        fallback
    }

    private const val OBSERVED_ADDRESS = "observed_address"
    private const val TAG = "PotchCompanion"
}

@RequiresApi(31)
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class PotchCompanionDeviceService : CompanionDeviceService() {
    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT < 33) detected(address)
    }

    @RequiresApi(33)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        if (Build.VERSION.SDK_INT < 36) associationInfo.deviceMacAddress?.toString()?.let(::detected)
    }

    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) {
            PotchCompanionDevice.addressForAssociation(this, event.associationId)?.let(::detected)
        }
    }

    private fun detected(address: String) =
        PotchBleForegroundService.requestCompanionRecovery(this, address)
}
