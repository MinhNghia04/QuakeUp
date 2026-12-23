package com.qrwake.app

import android.app.Application
import com.qrwake.app.alarm.AlarmNotificationHelper
import com.qrwake.app.alarm.AlarmScheduler
import com.qrwake.app.data.db.AppDatabase
import com.qrwake.app.data.repository.QrWakeRepository
import com.qrwake.app.domain.export.QrCodeExporter
import com.qrwake.app.domain.model.AlarmSchedulerContract
import com.qrwake.app.domain.model.AppRepository
import com.qrwake.app.domain.model.LocationCheckSchedulerContract
import com.qrwake.app.domain.model.LocationReaderContract
import com.qrwake.app.domain.model.QrExporter
import com.qrwake.app.location.LocationCheckScheduler
import com.qrwake.app.location.OnDeviceLocationReader

class QrWakeApplication : Application() {
    lateinit var repository: AppRepository
        internal set

    lateinit var qrExporter: QrExporter
        internal set

    lateinit var alarmScheduler: AlarmSchedulerContract
        internal set

    lateinit var locationReader: LocationReaderContract
        internal set

    lateinit var locationCheckScheduler: LocationCheckSchedulerContract
        internal set

    override fun onCreate() {
        super.onCreate()
        val database = AppDatabase.getInstance(this)
        repository = QrWakeRepository.fromDatabase(database)
        qrExporter = QrCodeExporter()
        alarmScheduler = AlarmScheduler(this)
        locationReader = OnDeviceLocationReader(this)
        locationCheckScheduler = LocationCheckScheduler(this)
        AlarmNotificationHelper.ensureChannel(this)
    }
}
