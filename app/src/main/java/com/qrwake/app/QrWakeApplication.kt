package com.qrwake.app

import android.app.Application
import com.qrwake.app.domain.model.AlarmSchedulerContract
import com.qrwake.app.domain.model.AppRepository
import com.qrwake.app.domain.model.QrExporter

class QrWakeApplication : Application() {
    lateinit var repository: AppRepository
        internal set

    lateinit var qrExporter: QrExporter
        internal set

    lateinit var alarmScheduler: AlarmSchedulerContract
        internal set

    override fun onCreate() {
        super.onCreate()
        // Wired during integration step once Data, Alarm, and UI modules are implemented.
    }
}
