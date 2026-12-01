package com.example.ondeviceai_v5

import android.content.pm.PackageManager
import android.util.Log

/**
 * Shizuku(adb 권한 위임)로 AiAi(com.google.android.as) 프로세스를 force-stop 하는 helper.
 *
 * 배경(실측): AiAi는 지속 디코드 13~18분에 하드 사망 — 앱측 recognizer 재생성은 무효,
 * 프로세스 킬만 유효. Shizuku force-stop이 앱에서 동작함은 스모크로 검증됨(652deb9, pid 교체·exit=0).
 *
 * Shizuku 미가용(서비스 미실행/권한 미승인)이면 false 반환 + 로그만 — 절대 크래시 금지.
 * Shizuku.newProcess 는 hidden API(non-public, IRemoteProcess 반환) → 리플렉션 호출 (검증된 방식).
 */
object AiaiResetter {
    private const val TAG = "AiaiReset"
    private const val AIAI_PKG = "com.google.android.as"

    /** AiAi force-stop. waitFor()로 블로킹되므로 백그라운드 스레드에서 호출할 것. */
    fun forceStopAiai(): Boolean = runCatching {
        if (!rikka.shizuku.Shizuku.pingBinder()) {
            Log.w(TAG, "Shizuku 바인더 없음 — 서비스 미실행, 리셋 생략")
            return false
        }
        if (rikka.shizuku.Shizuku.isPreV11()) {
            Log.w(TAG, "Shizuku pre-v11 — 미지원, 리셋 생략")
            return false
        }
        if (rikka.shizuku.Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Shizuku 권한 미승인 — 리셋 생략 (Shizuku 앱에서 승인 필요)")
            return false
        }
        // Shizuku.newProcess(String[] cmd, String[] env, String dir) — hidden → 리플렉션
        val m = rikka.shizuku.Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        m.isAccessible = true
        val proc = m.invoke(null, arrayOf("sh", "-c", "am force-stop $AIAI_PKG"), null, null)!!
        val code = proc.javaClass.getMethod("waitFor").invoke(proc) as Int
        Log.i(TAG, "am force-stop $AIAI_PKG 완료 exit=$code")
        code == 0
    }.onFailure { Log.e(TAG, "forceStopAiai 실패", it) }.getOrDefault(false)
}
