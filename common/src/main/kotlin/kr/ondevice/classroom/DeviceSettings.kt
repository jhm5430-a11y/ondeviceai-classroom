package kr.ondevice.classroom

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.roundToInt

object DeviceSettings {
    private const val KEY = "device_choice"
    private fun prefs(context: Context) =
        context.getSharedPreferences("device_settings", Context.MODE_PRIVATE)

    fun read(context: Context): DevicePolicy {
        val stored = prefs(context).getString(KEY, null)
        val manager = context.packageManager
        val chrome = manager.hasSystemFeature("org.chromium.arc") ||
            manager.hasSystemFeature("org.chromium.arc.device_management")
        val speech = Build.VERSION.SDK_INT >= 33 && runCatching {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }.getOrDefault(false)
        return DevicePolicy(
            choice = DeviceChoice.entries.firstOrNull { it.name == stored } ?: DeviceChoice.AUTO,
            detected = DeviceChoice.detect(Build.MODEL, chrome),
            arm64 = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a",
            lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice,
            systemSpeechAvailable = speech
        )
    }

    fun bind(
        activity: AppCompatActivity,
        button: Button,
        student: Boolean,
        canChange: () -> Boolean = { true },
        onApply: (DevicePolicy) -> Unit
    ) {
        val context = button.context
        fun update(policy: DevicePolicy) {
            val mode = if (policy.choice == DeviceChoice.AUTO) "자동 · " else ""
            button.text = "기기 선택   ${mode}${policy.profile.title}  ▾"
            onApply(policy)
        }
        fun editable(): Boolean {
            if (canChange()) return true
            Toast.makeText(context, "등록과 수업을 마친 뒤 기기를 변경해 주세요.", Toast.LENGTH_SHORT).show()
            return false
        }
        val pickModel = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || !editable()) return@registerForActivityResult
            val progress = AlertDialog.Builder(context)
                .setMessage("모델을 저장하고 있습니다. 완료할 때까지 앱을 열어 두세요.")
                .setCancelable(false).show()
            val app = activity.applicationContext
            thread(name = "model-import") {
                val result = try {
                    ClassroomModel.importFile(app, uri, student)
                } catch (e: IllegalStateException) {
                    e.message ?: "모델을 가져올 수 없습니다."
                } catch (e: Exception) {
                    "파일 접근 권한과 저장공간을 확인해 주세요."
                }
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        progress.dismiss()
                        AlertDialog.Builder(context).setMessage(result).setPositiveButton("확인", null).show()
                    }
                }
            }
        }
        fun models() {
            val message = buildString {
                appendLine("다운로드한 파일을 한 번에 하나씩 선택하세요.")
                ClassroomModel.forRole(student).forEach {
                    val state = if (it.installed(context)) "저장됨" else "미설치"
                    append("\n${it.title} · $state\n${it.filename}\n")
                }
                if (!student) append("\n보고서용 E4B는 수업 보고서 설정에서 가져오세요.")
            }
            AlertDialog.Builder(context).setTitle("선택 기능용 모델").setMessage(message)
                .setNegativeButton("닫기", null).setPositiveButton("파일 선택") { _, _ ->
                    try {
                        pickModel.launch(arrayOf("*/*"))
                    } catch (e: android.content.ActivityNotFoundException) {
                        Toast.makeText(context, "파일 선택 앱을 사용할 수 없습니다.", Toast.LENGTH_LONG).show()
                    }
                }.show()
        }
        update(read(context))
        button.setOnClickListener {
            if (!editable()) return@setOnClickListener
            val current = read(context)
            val inset = (22 * context.resources.displayMetrics.density).roundToInt()
            val stack = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(inset, inset / 2, inset, 0)
            }
            val info = TextView(context).apply {
                text = "${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE}  ·  ${Build.SUPPORTED_ABIS.first()}"
                textSize = 14f
            }
            stack.addView(info)
            val options = RadioGroup(context)
            stack.addView(options)
            val detail = TextView(context).apply {
                textSize = 15f
                setPadding(0, inset / 2, 0, inset / 2)
                setLineSpacing(0f, 1.18f)
            }
            stack.addView(detail)
            var draft = current
            fun preview(choice: DeviceChoice) {
                draft = current.copy(choice = choice)
                val backend = if (draft.tryGpu) "GPU 우선 · 초기화 실패 시 CPU" else "CPU"
                detail.text = buildString {
                    if (student) {
                        val stt = if (draft.useSystemSpeech) "Google 기기 내 인식 우선" else "내장 Moonshine"
                        appendLine("음성 인식  $stt")
                        append("대화 요약  $backend")
                    } else {
                        appendLine("수업 보고서  $backend")
                        append("창 너비에 따라 모둠 카드를 한 줄에 1개 또는 2개 표시합니다.")
                    }
                    if (draft.desktop) append("\n창 크기를 자유롭게 조절할 수 있습니다.")
                    if (draft.profile == DeviceChoice.TAB_S11) append("\nS11 FE+는 실기기 검증 전입니다.")
                }
            }
            DeviceChoice.entries.forEach { choice ->
                val option = RadioButton(context).apply {
                    id = View.generateViewId()
                    text = if (choice == DeviceChoice.AUTO) "자동 감지  ·  ${current.detected.title}" else choice.title
                    textSize = 16f
                    minHeight = (48 * resources.displayMetrics.density).roundToInt()
                    isChecked = choice == current.choice
                    setOnCheckedChangeListener { _, checked -> if (checked) preview(choice) }
                }
                options.addView(option)
            }
            preview(current.choice)
            val content = ScrollView(context).apply { addView(stack) }
            AlertDialog.Builder(context)
                .setTitle("기기 선택")
                .setView(content)
                .setNeutralButton("모델 파일") { _, _ -> models() }
                .setNegativeButton("취소", null)
                .setPositiveButton("적용") { _, _ ->
                    if (editable()) {
                        prefs(context).edit().putString(KEY, draft.choice.name).apply()
                        update(draft)
                    }
                }.show()
        }
    }

    /** Keep window captions and system navigation away from classroom controls. */
    fun fitWindow(activity: Activity) {
        val root = activity.findViewById<View>(android.R.id.content)
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val bars = WindowInsetsCompat.Type.systemBars()
        val left = root.paddingLeft
        val top = root.paddingTop
        val right = root.paddingRight
        val bottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(bars or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(left + safe.left, top + safe.top, right + safe.right, bottom + safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    fun showDashboard(activity: Activity, desktop: Boolean) {
        val window = activity.window
        val bars = WindowInsetsCompat.Type.systemBars()
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (!desktop) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
        } else {
            controller.show(bars)
        }
    }
}
