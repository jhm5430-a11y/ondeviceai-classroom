package com.example.ondeviceai_v5

import android.app.*
import android.content.*
import android.os.*

/** Keep the final drain and disk upload alive when the student leaves the dashboard. */
class LessonDeliveryService: Service() {
    private val handler=Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock?=null
    private val started=System.currentTimeMillis()
    private val tick=object: Runnable { override fun run() {
        getSystemService(NotificationManager::class.java).notify(807,notification())
        if(!LessonOutbox.hasWork() || System.currentTimeMillis()-started>30*60*1000)stopSelf()
        else handler.postDelayed(this,2000)
    } }
    override fun onBind(intent: Intent?)=null
    override fun onCreate() {
        super.onCreate();LessonOutbox.init(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("lesson_delivery","수업 자료 전달",NotificationManager.IMPORTANCE_LOW))
        startForeground(807,notification())
        wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Student:lesson-delivery").apply { acquire(30*60*1000L) }
        handler.postDelayed(tick,2000)
    }
    private fun notification()=Notification.Builder(this,"lesson_delivery").setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentTitle("선생님께 수업 자료 전달").setContentText(LessonOutbox.status).setOngoing(true).build()
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int)=START_NOT_STICKY
    override fun onDestroy() { handler.removeCallbacks(tick);wake?.let { if(it.isHeld)it.release() };super.onDestroy() }
}
