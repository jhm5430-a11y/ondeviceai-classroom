package com.example.ondeviceai_teacher_v2

import android.app.*
import android.content.*
import android.os.*

object DashboardHub {
    private var server: DashboardServer?=null
    @Synchronized fun get(c: Context): DashboardServer = server ?: DashboardServer(c.applicationContext).also { server=it;it.start() }
    @Synchronized fun stop() { server?.stop();server=null }
}

/** Receiving survives report navigation and a sleeping screen; originals are acknowledged on disk. */
class DashboardReceiverService: Service() {
    private var wake: PowerManager.WakeLock?=null
    override fun onBind(intent: Intent?)=null
    override fun onCreate() {
        super.onCreate()
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("lesson_receive","학생 태블릿 연결",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,1,Intent(this,DashboardReceiverService::class.java).setAction("stop"),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        startForeground(805,Notification.Builder(this,"lesson_receive").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("학생 수업 자료 수신 중").setContentText("활동 종료 자료를 받아 태블릿에 보관합니다").setContentIntent(open)
            .addAction(Notification.Action.Builder(null,"수신 중지",stop).build()).setOngoing(true).build())
        wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Teacher:lesson-receive").apply { acquire() }
        DashboardHub.get(this)
    }
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        if(intent?.action=="stop") { stopSelf();return START_NOT_STICKY }
        return START_STICKY
    }
    override fun onDestroy() { DashboardHub.stop();LessonLocalNetwork.stop();wake?.let { if(it.isHeld)it.release() };super.onDestroy() }
}
