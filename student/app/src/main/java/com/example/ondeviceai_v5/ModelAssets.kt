package com.example.ondeviceai_v5

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Moonshine 모델은 파일 경로 기반 로딩이 필요 → 첫 실행 시 assets → internal filesDir 복사 (§5-5).
 * VAD/ECAPA는 assetManager 직접 로딩이므로 복사 불필요.
 */
object ModelAssets {

    private const val TAG = "ModelAssets"
    private const val MODEL_DIR = "moonshine_ko"

    fun ensureMoonshineModel(context: Context): File {
        val targetDir = File(context.filesDir, MODEL_DIR)
        if (!targetDir.exists()) targetDir.mkdirs()

        val names = context.assets.list(MODEL_DIR) ?: emptyArray()
        for (name in names) {
            val outFile = File(targetDir, name)
            if (outFile.exists() && outFile.length() > 0) continue
            context.assets.open("$MODEL_DIR/$name").use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            Log.d(TAG, "복사 완료: $name (${outFile.length()} bytes)")
        }
        return targetDir
    }
}
