package kr.ondevice.classroom

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/** On ChromeOS the file picker can see Downloads even when Android/data is hidden. */
internal enum class ClassroomModel(val title: String, val filename: String) {
    STUDENT("대화 요약 · 주제 재판정", "gemma-4-E2B-it.litertlm"),
    TOPIC("주제 비교", "embedder_gemma.tflite"),
    VOCAB("주제 비교용 어휘", "gemma_spm.vocab"),
    TEACHER("수업 연관어", "gemma3-1b-it-int4.litertlm");

    fun installed(context: Context): Boolean =
        context.getExternalFilesDir("slm")?.let { File(it, filename).isFile } == true

    companion object {
        fun forRole(student: Boolean) = if (student) listOf(STUDENT, TOPIC, VOCAB) else listOf(TEACHER)

        // Only import the documented filenames into a fixed app-private location.
        fun identify(name: String, student: Boolean): ClassroomModel? {
            if (student && name == "embeddinggemma-300M_seq256_mixed-precision.tflite") return TOPIC
            return forRole(student).find { it.filename.equals(name, ignoreCase = true) }
        }

        @Synchronized
        fun importFile(context: Context, uri: Uri, student: Boolean): String {
            require(uri.scheme == "content") { "내 파일에서 모델 파일을 선택해 주세요." }
            val resolver = context.contentResolver
            val source = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) to cursor.getLong(1) else null
            } ?: error("파일 정보를 확인할 수 없습니다.")
            val model = identify(source.first.orEmpty(), student)
                ?: error("선택한 파일의 이름과 용도를 확인해 주세요.")
            val dir = context.getExternalFilesDir("slm") ?: error("앱 저장공간을 열 수 없습니다.")
            val target = File(dir, model.filename)
            check(!target.exists()) { "이미 가져온 파일입니다. 기존 파일을 유지합니다." }
            val reserved = 128L * 1024 * 1024
            val capacity = dir.usableSpace - reserved
            check(capacity > 0 && source.second <= capacity) { "기기 저장공간이 부족합니다." }
            val temp = File.createTempFile("model-", ".part", dir)
            try {
                val input = resolver.openInputStream(uri) ?: error("파일을 읽을 수 없습니다.")
                input.use {
                    temp.outputStream().use { out ->
                        val buffer = ByteArray(256 * 1024)
                        var count = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            count += n
                            check(count <= capacity) { "기기 저장공간이 부족합니다." }
                            out.write(buffer, 0, n)
                        }
                        out.fd.sync()
                    }
                }
                check(source.second <= 0 || temp.length() == source.second) { "파일 복사가 중단되었습니다." }
                val valid = when (model) {
                    VOCAB -> temp.length() > 1024 && temp.bufferedReader().use {
                        it.readLine()?.split('\t')?.getOrNull(1)?.toFloatOrNull() != null
                    }
                    TOPIC -> temp.length() > 1024 && temp.inputStream().use {
                        val header = ByteArray(8)
                        it.read(header) == 8 && String(header, 4, 4, Charsets.US_ASCII) == "TFL3"
                    }
                    else -> temp.length() > 100L * 1024 * 1024
                }
                check(valid) { "파일 크기 또는 형식을 확인해 주세요." }
                check(!target.exists() && temp.renameTo(target)) { "파일을 저장할 수 없습니다." }
                return "${model.title} 파일을 저장했습니다. 사용 전 앱을 다시 열어 주세요."
            } finally {
                temp.delete()
            }
        }
    }
}
