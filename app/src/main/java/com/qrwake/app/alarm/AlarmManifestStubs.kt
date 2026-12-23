package com.qrwake.app.alarm

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder

// Temporary manifest stubs — Worker 2 replaces these with full implementations in separate files.
class AlarmRingingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
