package com.example.ondeviceai_teacher_v2

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Optional local-only Wi-Fi: tablets can exchange files without a router or Internet. */
object LessonLocalNetwork {
    private var reservation: WifiManager.LocalOnlyHotspotReservation?=null
    fun start(c: Context,callback: (String,String)->Unit,failed: (String)->Unit) {
        val wifi=c.applicationContext.getSystemService(WifiManager::class.java)
        val existing=reservation
        fun credentials(r: WifiManager.LocalOnlyHotspotReservation) {
            if(Build.VERSION.SDK_INT>=30)callback(r.softApConfiguration.ssid ?: "",r.softApConfiguration.passphrase ?: "")
            else callback(r.wifiConfiguration?.SSID ?: "",r.wifiConfiguration?.preSharedKey ?: "")
        }
        if(existing!=null) { credentials(existing);return }
        try { wifi.startLocalOnlyHotspot(object: WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) { reservation=r;credentials(r) }
            override fun onStopped() { reservation=null }
            override fun onFailed(reason: Int) { failed("로컬 Wi-Fi를 만들지 못했습니다 ($reason). 같은 공유기 Wi-Fi로 연결할 수도 있어요.") }
        },Handler(Looper.getMainLooper())) } catch(e: Exception) { failed(e.message ?: "로컬 Wi-Fi 시작 실패") }
    }
    fun stop() { reservation?.close();reservation=null }
    fun show(a: Activity) {
        val permission=if(Build.VERSION.SDK_INT>=33)Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if(a.checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(arrayOf(permission),807)
            android.widget.Toast.makeText(a,"권한 허용 후 ‘로컬 Wi-Fi’를 다시 눌러 주세요",android.widget.Toast.LENGTH_LONG).show();return
        }
        start(a,{ ssid,password ->
            AlertDialog.Builder(a).setTitle("태블릿끼리 연결할 Wi-Fi")
                .setMessage("학생 태블릿의 Wi-Fi 설정에서 아래 네트워크에 접속한 뒤 학생 앱의 교사 연결을 눌러 주세요. 인터넷 연결 없음 표시는 정상입니다.\n\n네트워크: $ssid\n비밀번호: $password")
                .setPositiveButton("확인",null).setNegativeButton("로컬 Wi-Fi 끄기") { _,_->stop() }.show()
        },{ message -> AlertDialog.Builder(a).setMessage(message).setPositiveButton("확인",null).show() })
    }
}
