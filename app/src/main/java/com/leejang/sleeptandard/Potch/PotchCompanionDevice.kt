package com.leejang.sleeptandard.Potch

import android.app.Activity
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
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
        activity: Activity,
        address: String,
        flow: String,
        onConfirmation: (IntentSender) -> Unit,
        onComplete: (Boolean) -> Unit
    ) {
        val app = activity.applicationContext
        val debug = PotchDebugLog(app)
        // Android 12 ties the legacy association callback to the Activity owning this manager.
        val registrationManager = manager(activity) ?: return onComplete(false)
        if (isAssociated(app, address)) return onComplete(true)
        val started = query(false) {
            val filter = BluetoothLeDeviceFilter.Builder()
                .setScanFilter(ScanFilter.Builder().setDeviceAddress(address).build())
                .build()
            val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
            val callback = object : CompanionDeviceManager.Callback() {
                override fun onDeviceFound(chooserLauncher: IntentSender) = onConfirmation(chooserLauncher)

                @RequiresApi(33)
                override fun onAssociationPending(intentSender: IntentSender) = onConfirmation(intentSender)

                override fun onFailure(error: CharSequence?) {
                    debug.connectionEvent("companion_association_failed", "error=${error ?: "-"}", flow)
                    onComplete(false)
                }

                @RequiresApi(33)
                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    val associatedAddress = associationInfo.deviceMacAddress?.toString()
                    val matches = address.equals(associatedAddress, true)
                    debug.connectionEvent("companion_association_result", "matched=$matches", flow)
                    if (!matches) query(Unit) { manager(app)?.disassociate(associationInfo.id) }
                    onComplete(matches)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registrationManager.associate(request, ContextCompat.getMainExecutor(app), callback)
            } else {
                registrationManager.associate(request, callback, Handler(Looper.getMainLooper()))
            }
            true
        }
        if (!started) {
            debug.connectionEvent("companion_association_failed", "reason=request_failed", flow)
            onComplete(false)
        }
    }

    fun confirmedAssociation(context: Context, address: String, data: Intent?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && data != null) {
            val association = query(null) {
                IntentCompat.getParcelableExtra(data, CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
            }
            if (association != null) return address.equals(association.deviceMacAddress?.toString(), true)
        }
        return isAssociated(context, address)
    }

    @Synchronized
    fun observe(context: Context, address: String?, session: AlarmLogSession? = null) {
        val manager = manager(context) ?: return
        val prefs = preferences(context)
        val saved = prefs.getString(OBSERVED_ADDRESS, null)
        if (saved != null && saved != address) stopObserving(context, manager, saved)
        if (address == null || observingInProcess == address) return
        val debug = PotchDebugLog(context)
        val result = query("failed") {
            if (!isAssociated(manager, address)) return@query "not_associated"
            // Keep the address so a cold cancel can stop an observation registered by the old process.
            prefs.edit(commit = true) { putString(OBSERVED_ADDRESS, address) }
            if (Build.VERSION.SDK_INT >= 36) {
                val id = associationId(manager, address) ?: return@query "not_associated"
                manager.startObservingDevicePresence(presenceRequest(id))
            } else {
                manager.startObservingDevicePresence(address)
            }
            observingInProcess = address
            "started"
        }
        debug.connectionEvent("companion_observation", "result=$result sdk=${Build.VERSION.SDK_INT}", session = session)
    }

    @Synchronized
    fun removeAssociation(context: Context, address: String) {
        val manager = manager(context) ?: return
        if (preferences(context).getString(OBSERVED_ADDRESS, null) == address) {
            stopObserving(context, manager, address)
        }
        val result = query("failed") {
            if (Build.VERSION.SDK_INT >= 33) {
                manager.myAssociations.filter { it.deviceMacAddress?.toString().equals(address, true) }
                    .forEach { manager.disassociate(it.id) }
            } else if (isAssociated(manager, address)) {
                manager.disassociate(address)
            }
            "completed"
        }
        PotchDebugLog(context).connectionEvent("companion_disassociate", "result=$result")
    }

    @RequiresApi(33)
    fun addressForAssociation(context: Context, id: Int): String? = query(null) {
        manager(context)?.myAssociations?.firstOrNull { it.id == id }?.deviceMacAddress?.toString()
    }

    private fun stopObserving(context: Context, manager: CompanionDeviceManager, address: String) {
        val result = query("failed") {
            if (!isAssociated(manager, address)) return@query "not_associated"
            if (Build.VERSION.SDK_INT >= 36) {
                val id = associationId(manager, address) ?: return@query "not_associated"
                manager.stopObservingDevicePresence(presenceRequest(id))
            } else {
                manager.stopObservingDevicePresence(address)
            }
            "stopped"
        }
        preferences(context).edit(commit = true) { remove(OBSERVED_ADDRESS) }
        observingInProcess = null
        PotchDebugLog(context).connectionEvent("companion_observation", "result=$result action=stop")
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
    override fun onCreate() {
        super.onCreate()
        PotchDebugLog(this).connectionEvent("companion_service_created")
    }

    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT < 33) detected(address)
    }

    override fun onDeviceDisappeared(address: String) {
        if (Build.VERSION.SDK_INT < 33) disappeared(address)
    }

    @RequiresApi(33)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        if (Build.VERSION.SDK_INT < 36) associationInfo.deviceMacAddress?.toString()?.let(::detected)
    }

    @RequiresApi(33)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        if (Build.VERSION.SDK_INT < 36) associationInfo.deviceMacAddress?.toString()?.let(::disappeared)
    }

    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) {
            val address = PotchCompanionDevice.addressForAssociation(this, event.associationId)
            if (address != null) detected(address)
            else PotchDebugLog(this).connectionEvent("companion_presence_ignored", "reason=association_address_missing")
        } else if (event.event == DevicePresenceEvent.EVENT_BLE_DISAPPEARED) {
            PotchCompanionDevice.addressForAssociation(this, event.associationId)?.let(::disappeared)
        }
    }

    private fun detected(address: String) =
        PotchBleForegroundService.requestCompanionRecovery(this, address)

    private fun disappeared(address: String) {
        if (address.equals(PotchSleepRecovery.registeredAddress(this), true)) {
            PotchDebugLog(this).connectionEvent("companion_presence", "state=disappeared")
        }
    }
}
