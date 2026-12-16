package com.leejang.sleeptandard

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import com.leejang.sleeptandard.Potch.AlarmLogSessionStore
import com.leejang.sleeptandard.Potch.PotchLogExporter
import com.leejang.sleeptandard.Potch.PotchSessionBundles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SleeptandardApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (AlarmLogSessionStore(this).discardInterruptedRecordings()) {
            getSharedPreferences("potch_service", Context.MODE_PRIVATE).edit(commit = true) {
                putBoolean("session_running", false)
                remove("stability_session_id")
            }
        }
        CoroutineScope(Dispatchers.IO).launch {
            val application = this@SleeptandardApplication
            PotchSessionBundles.recoverInterrupted(application)
            PotchSessionBundles.list(application).forEach { bundle ->
                if (!PotchLogExporter.isClosed(application, bundle.name)) {
                    PotchLogExporter.enqueue(application, bundle.name)
                }
            }
            PotchLogExporter.retryPending(application)
        }
    }
}
