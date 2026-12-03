package com.leejang.sleeptandard.Potch

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.leejang.sleeptandard.Prefs.AlarmPreferences

internal object PotchSleepRecovery {
    private const val BLOCKED = "user_stopped_sleep"

    private fun preferences(context: Context) =
        context.getSharedPreferences("potch_service", Context.MODE_PRIVATE)

    fun registeredAddress(context: Context): String? =
        preferences(context).getString("registered_potch_address", null)?.takeIf { it.isNotBlank() }

    fun currentSession(context: Context): AlarmLogSession? {
        val alarm = AlarmPreferences(context)
        val now = System.currentTimeMillis()
        val target = alarm.getScheduledTriggerTimeMillis().takeIf { alarm.isAlarmSet() }
        val ringing = alarm.isAlarmRinging()
        return AlarmLogSessionStore(context).load().lastOrNull {
            AlarmLogSessionPolicy.canRecover(it, now, target, ringing)
        }
    }

    fun allowsAutomaticRecovery(context: Context, session: AlarmLogSession): Boolean {
        val prefs = preferences(context)
        val key = "${session.id}:${session.revision}"
        if (prefs.getString(BLOCKED, null) == key) return false
        if (!PotchDebugLog(context).previousOwnerWasStoppedByUser(session.id)) return true
        prefs.edit(commit = true) { putString(BLOCKED, key) }
        PotchDebugLog(context).log("PotchRecovery", "event=auto_recovery_blocked session=${session.id} reason=user_stop")
        return false
    }

    fun allowManualRecovery(context: Context) {
        val prefs = preferences(context)
        if (prefs.contains(BLOCKED)) prefs.edit(commit = true) { remove(BLOCKED) }
    }

    fun syncObservation(context: Context) {
        val address = registeredAddress(context)
        val session = currentSession(context)
        PotchCompanionDevice.observe(
            context,
            address.takeIf { session != null && allowsAutomaticRecovery(context, session) },
            session
        )
    }

    fun hasBluetoothPermissions(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(context, Manifest.permission.BLUETOOTH_SCAN) && granted(context, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            granted(context, Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || granted(context, Manifest.permission.POST_NOTIFICATIONS)

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
