package com.example.ondeviceai_teacher_v2

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.*
import android.view.Gravity
import android.view.ViewGroup
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Tablet-only model import, report status, page-by-page preview and SAF save. */
class ReportActivity: Activity() {
    private val handler=Handler(Looper.getMainLooper())
    private val io=Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private var selected: File?=null
    private var pendingSave: File?=null
    private var previewBitmap: Bitmap?=null
    private var signature=""
    private var pages=emptyList<File>()
    private var index=0
    private var previewing=false
    private val tick=object: Runnable { override fun run() { if(!previewing)refresh();handler.postDelayed(this,2000) } }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(24,16,24,16);setBackgroundColor(0xffeaf2f7.toInt()) }
        // Android 15+ draws edge-to-edge: keep controls and the entire PDF above system bars.
        root.setOnApplyWindowInsetsListener { v,insets ->
            if(android.os.Build.VERSION.SDK_INT>=30) {
                val b=insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                v.setPadding(24+b.left,16+b.top,24+b.right,16+b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(24+insets.systemWindowInsetLeft,16+insets.systemWindowInsetTop,24+insets.systemWindowInsetRight,16+insets.systemWindowInsetBottom)
            }
            insets
        }
        val bar=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
        bar.addView(button("← 대시보드") { finish() })
        bar.addView(TextView(this).apply { setTextColor(0xff15202b.toInt()); text="수업 보고서";textSize=22f;setTypeface(null,1) },LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(button("설정") {
            android.app.AlertDialog.Builder(this).setTitle("보고서 설정").setItems(arrayOf("E4B 모델 가져오기")) { _,_->
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),1)
            }.setNegativeButton("닫기",null).show()
        })
        root.addView(bar)
        status=TextView(this).apply { setTextColor(0xff15202b.toInt()); textSize=15f;setPadding(4,12,4,12) };root.addView(status)
        content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        root.addView(content,LinearLayout.LayoutParams(-1,0,1f));setContentView(root);root.requestApplyInsets()
        LessonRepository.list(this).filterNot { ReportBatch.contains(this,it) }.forEach { ReportService.enqueue(this,it) }
        if(ReportBatch.shouldResume(this))ReportService.batch(this,false)
        handler.post(tick)
    }
    private fun button(label: String,action: ()->Unit)=Button(this).apply { text=label;isAllCaps=false;setOnClickListener { action() } }
    private fun refresh() {
        val dirs=LessonRepository.list(this)
        val sig=dirs.joinToString { it.name+File(it,"report_status.json").lastModified()+File(it,"revision_status.json").lastModified() }+ReportAnalysis.model(this).length()+ReportBatch.stateFile(this).lastModified()+ReportBatch.planFile(this).lastModified()
        if(sig==signature)return;signature=sig
        status.text=if(ReportAnalysis.model(this).isFile)"E4B 준비됨 · 활동을 끝낸 모둠의 전체 자료를 수신하면 자동으로 분석합니다." else "E4B 모델이 필요합니다. 태블릿의 모델 파일을 한 번 가져오면 인터넷 없이 분석합니다."
        content.removeAllViews()
        ReportBatch.plan(this)?.let { plan ->
            val state=ReportBatch.state(ReportBatch.stateFile(this))
            content.addView(TextView(this).apply { setTextColor(0xff15202b.toInt());textSize=16f;text="중등 ${plan.length()}모둠 · ${state.optString("message","순차 분석 대기")}" })
            val actions=LinearLayout(this)
            actions.addView(button("중등 전체 분석 시작 / 이어하기") { ReportService.batch(this);signature="" })
            actions.addView(button("전체 분석 잠시 멈춤") { ReportBatch.pause(this);signature="" })
            content.addView(actions)
        }
        if(dirs.isEmpty()) { content.addView(TextView(this).apply { setTextColor(0xff15202b.toInt()); text="아직 수신 완료된 수업이 없습니다. 학생 화면에서 ‘모둠활동 끝’을 눌러 주세요.\n교사 연결이 끊겨 있으면 학생 원본을 보관하고 연결 후 다시 전송합니다.";textSize=17f });return }
        val scroll=ScrollView(this);val list=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL };scroll.addView(list);content.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        for(dir in dirs) {
            val source=runCatching { JSONObject(File(dir,"source.json").readText()) }.getOrNull() ?: continue
            val state=runCatching { JSONObject(File(dir,"report_status.json").readText()) }.getOrNull()
            val revision=ReportRevisions.status(dir)
            val latest=ReportRevisions.latest(dir)
            val row=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(16,12,16,16);setBackgroundColor(-1) }
            row.addView(TextView(this).apply { setTextColor(0xff15202b.toInt()); text="${source.optString("sessionId")} · ${source.optString("groupId")}\n${source.optString("topic")}\n${state?.optString("message") ?: "자료 수신 완료 · 분석 대기"}${revision?.let { "\n"+it.optString("message") } ?: ""}";textSize=17f })
            val actions=LinearLayout(this)
            if(File(dir,"report_complete.json").isFile) {
                actions.addView(button("보고서 보기") { showPages(dir,false) })
                actions.addView(button("수정된 보고서 보기") { latest?.let { showPages(it,false,true) } }.apply { isEnabled=latest!=null })
                actions.addView(button("수업보고서 수정하기") { ReportService.revise(this,dir);signature="" }.apply {
                    isEnabled=(if(DeviceRevisionInputs.enabled(this@ReportActivity))DeviceRevisionInputs.unavailable(this@ReportActivity,dir,source) else ReportReanalysis.unavailable(dir,source))==null
                })
                actions.addView(button("원문·저장 요약 보기") { showPages(dir,true) })
                actions.addView(button("PDF 저장") { save(File(dir,"report/수업종료_보고서.pdf"),"application/pdf") })
                actions.addView(button("전체 자료 저장") { exportZip(dir) })
                latest?.let { rev->actions.addView(button("수정본 PDF 저장") { save(File(rev,"report/수정된_수업보고서.pdf"),"application/pdf") }) }
                (if(DeviceRevisionInputs.enabled(this@ReportActivity))DeviceRevisionInputs.unavailable(this@ReportActivity,dir,source) else ReportReanalysis.unavailable(dir,source))?.let { reason->row.addView(TextView(this).apply { setTextColor(0xff15202b.toInt()); text=reason;textSize=14f }) }
            } else actions.addView(button("분석 시작 / 다시 시도") { ReportService.enqueue(this,dir);signature="" })
            row.addView(HorizontalScrollView(this).apply { addView(actions) });list.addView(row,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=12 })
        }
    }
    private fun showPages(dir: File,raw: Boolean,revised: Boolean=false) {
        selected=dir;previewing=true;index=0
        val name=if(revised)"수정된_수업보고서" else if(raw)"STT_원문_수업중요약포함" else "수업종료_보고서"
        pages=File(dir,"report/${name}_pages").listFiles()?.filter { it.extension=="png" }?.sortedBy { it.name } ?: emptyList()
        showPage()
    }
    private fun showPage() {
        content.removeAllViews();previewBitmap?.recycle();previewBitmap=null
        val bar=LinearLayout(this)
        bar.addView(button("목록") { previewing=false;signature="";refresh() })
        bar.addView(button("이전") { if(index>0) { index--;showPage() } })
        bar.addView(TextView(this).apply { setTextColor(0xff15202b.toInt()); text="  ${index+1} / ${pages.size} 쪽  ";textSize=18f;gravity=Gravity.CENTER })
        bar.addView(button("다음") { if(index+1<pages.size) { index++;showPage() } })
        content.addView(bar)
        val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER;adjustViewBounds=true }
        content.addView(image,LinearLayout.LayoutParams(-1,0,1f))
        pages.getOrNull(index)?.let { previewBitmap=BitmapFactory.decodeFile(it.absolutePath);image.setImageBitmap(previewBitmap) }
        status.text="PDF의 실제 ${index+1}쪽입니다. 모든 쪽을 순서대로 확인할 수 있어요."
    }
    private fun save(file: File,type: String) {
        pendingSave=file
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType(type).addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,file.name),2)
    }
    private fun exportZip(dir: File) {
        status.text="자료 묶음 준비 중"
        io.execute {
            runCatching {
                val file=File(cacheDir,"${dir.name}_수업자료.zip")
                ZipOutputStream(file.outputStream().buffered(65536)).use { z ->
                    dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.forEach { f ->
                        z.putNextEntry(ZipEntry(f.relativeTo(dir).invariantSeparatorsPath));f.inputStream().use { it.copyTo(z,65536) };z.closeEntry()
                    }
                };file
            }.onSuccess { runOnUiThread { save(it,"application/zip") } }.onFailure { e -> runOnUiThread { status.text="저장 준비 실패: ${e.message}" } }
        }
    }
    @Deprecated("Activity result compatibility")
    override fun onActivityResult(requestCode: Int,resultCode: Int,data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(resultCode!=RESULT_OK)return;val uri=data?.data ?: return
        status.text=if(requestCode==1)"E4B 모델 복사 중" else "파일 저장 중"
        io.execute {
            runCatching {
                if(requestCode==1) {
                    val target=ReportAnalysis.model(this);target.parentFile?.mkdirs();val temp=File(target.parentFile,"model.importing")
                    contentResolver.openInputStream(uri)!!.use { input -> temp.outputStream().use { input.copyTo(it,65536);it.fd.sync() } }
                    require(temp.length()>100*1024*1024) { "올바른 E4B .litertlm 파일을 선택해 주세요" }
                    check(temp.renameTo(target));LessonRepository.list(this).forEach { ReportService.enqueue(this,it) }
                } else pendingSave?.let { file -> contentResolver.openOutputStream(uri,"wt")!!.use { output -> file.inputStream().use { it.copyTo(output,65536) } } }
            }.onSuccess { runOnUiThread { signature="";status.text="저장 완료";if(!previewing)refresh() } }
             .onFailure { e -> runOnUiThread { status.text="처리 실패: ${e.message}" } }
        }
    }
    override fun onDestroy() { handler.removeCallbacks(tick);io.shutdown();previewBitmap?.recycle();super.onDestroy() }
}
