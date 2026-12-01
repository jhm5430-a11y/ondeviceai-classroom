package com.example.ondeviceai_v5

import android.content.Context

/** Off by default; enabling midway applies only to the next complete session. */
object RecordingPolicy {
    @Volatile private var enabled=false
    @Volatile private var sessionAllows=false
    @Volatile private var active=false
    fun init(c: Context) { enabled=c.getSharedPreferences("lesson_recording",0).getBoolean("enabled",false) }
    fun set(c: Context, value: Boolean) {
        enabled=value
        if(!value) sessionAllows=false
        c.getSharedPreferences("lesson_recording",0).edit().putBoolean("enabled",value).apply()
    }
    fun begin() { sessionAllows=enabled;active=true }
    fun end() { active=false }
    fun allowed(): Boolean = enabled && (!active || sessionAllows)
}
