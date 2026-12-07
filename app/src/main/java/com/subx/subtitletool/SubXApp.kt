package com.subx.subtitletool

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class SubXApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                JOB_CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val JOB_CHANNEL_ID = "subx_job_channel"
    }
}
