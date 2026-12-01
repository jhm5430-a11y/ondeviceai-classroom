package com.example.ondeviceai_teacher_v2

import android.graphics.*
import java.util.Locale
import kotlin.math.max

/** Local chart drawing: no network, WebView, Python or desktop office dependency. */
object ReportCharts {
    private val colors=intArrayOf(Color.rgb(37,111,181),Color.rgb(40,152,133),Color.rgb(214,153,38),Color.rgb(137,96,176),Color.rgb(170,77,89),Color.rgb(72,128,138))
    private const val W=1400; private const val H=550
    private val ink=Color.rgb(35,51,66)
    private fun paint(color: Int=ink,size: Float=25f)=Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color=color;textSize=size;typeface=Typeface.create("sans-serif",Typeface.NORMAL) }
    private fun base(): Pair<Bitmap,Canvas> { val b=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);return b to Canvas(b).apply { drawColor(Color.WHITE) } }
    private fun frame(c: Canvas,duration: Long,maxY: Double=100.0) {
        val p=paint();for(i in 0..4) {
            val y=450f-i*90f;p.color=Color.LTGRAY;p.strokeWidth=1f;c.drawLine(90f,y,1350f,y,p)
            p.color=ink;c.drawText(String.format(Locale.US,"%.0f",maxY*i/4),15f,y+9,p)
            c.drawText(LessonReport.clock(duration*i/4).substringBefore('.'),90f+i*315f-20,500f,p)
        }
        c.drawText("경과 시간",650f,540f,p)
    }
    private fun x(ms: Long,d: Long)=90f+1260f*(ms.toDouble()/d.coerceAtLeast(1)).toFloat().coerceIn(0f,1f)
    private fun markers(c: Canvas,r: LessonReport,events: List<GroupStore.IvRec>) {
        val p=paint();p.strokeWidth=2.5f
        for(e in events) { p.color=if(e.level=="YELLOW") Color.rgb(221,169,24) else Color.rgb(201,48,49)
            p.pathEffect=if(e.funcKo.contains("소외")) DashPathEffect(floatArrayOf(9f,7f),0f) else null
            val xx=x(e.ms,r.duration);c.drawLine(xx,90f,xx,450f,p)
        }
    }
    private fun lineChart(r: LessonReport,series: List<Pair<String,List<Pair<Long,Double>>>>,maxY: Double,events: List<GroupStore.IvRec>): Bitmap {
        val (b,c)=base();frame(c,r.duration,maxY);markers(c,r,events)
        val p=paint();series.forEachIndexed { i,(label,points) ->
            p.color=colors[i%colors.size];p.strokeWidth=3.5f;p.style=Paint.Style.STROKE
            val path=Path();var active=false
            for((ms,v) in points) {if(!v.isFinite()) {active=false;continue};val xx=x(ms,r.duration);val yy=450f-(v/maxY).toFloat().coerceIn(0f,1f)*360f
                if(active)path.lineTo(xx,yy) else {path.moveTo(xx,yy);active=true}
            };c.drawPath(path,p);p.style=Paint.Style.FILL
            val xx=90f+(i%4)*310f;val yy=27f+(i/4)*31f;c.drawCircle(xx,yy-7,6f,p);c.drawText(label.take(18),xx+15,yy,p)
        }
        if(series.all { it.second.none { p -> p.second.isFinite() } }) c.drawText("저장된 측정값 없음",500f,270f,paint())
        return b
    }
    fun topic(r: LessonReport): Bitmap {
        val a=r.source.optJSONArray("topicSamples")
        val points=if(a!=null && a.length()>0)(0 until a.length()).map { i -> val o=a.getJSONObject(i);o.optLong("ms") to o.optDouble("sumSim",-1.0).let { if(it<0)Double.NaN else it*100 } }
            else r.snapshots.map { it.ms to if(it.topicRatio<0)Double.NaN else it.topicRatio*100.0 }
        return lineChart(r,listOf("수업 중 주제 적합도 (%)" to points),100.0,r.events.filter { r.topicEvent(it) })
    }
    fun talk(r: LessonReport): Bitmap {
        val values=r.chartTimes.map { r.cumulative(it) }
        return lineChart(r,r.roster.mapIndexed { i,n -> n to r.chartTimes.mapIndexed { j,t -> t to values[j][i] } },100.0,r.events.filter { r.talkEvent(it) })
    }
    fun overlap(r: LessonReport): Bitmap {
        if(r.source.optBoolean("overlapAnalysisUnavailable"))return lineChart(r,listOf("중첩발화 · 측정값 없음" to emptyList()),4.0,emptyList())
        val points=r.chartTimes.map { it to r.overlapCount(it) }
        return lineChart(r,listOf("최근 30초 중첩 표시 발언 수" to points),max(4.0,points.maxOfOrNull { it.second } ?: 4.0),r.events.filter { it.funcKo.contains("중첩") })
    }
    fun pie(r: LessonReport): Bitmap {
        val(b,c)=base();val p=paint();val total=r.finalTalk.values.sum();var start=-90f
        if(total<=0) {c.drawText("저장된 발화량 없음",490f,275f,p);return b}
        r.roster.forEachIndexed { i,n ->
            val value=r.finalTalk[n] ?: 0L;val sweep=value.toFloat()/total*360f
            p.color=colors[i%colors.size];c.drawArc(RectF(180f,25f,680f,525f),start,sweep,true,p);start+=sweep
            val yy=80f+i*57f;c.drawRect(800f,yy-22,825f,yy+3,p)
            p.color=ink;c.drawText("$n  ${String.format(Locale.US,"%.1f",value*100.0/total)}%  (${LessonReport.clock(value)})",845f,yy,p)
        };return b
    }
    fun timeline(r: LessonReport): Bitmap {
        val visible=r.events.filterNot { (it.funcKo.contains("소외") || it.funcKo.contains("참여")) && it.level=="YELLOW" }
        val names=visible.map { it.funcKo }.distinct();val h=max(H,150+names.size*55)
        val b=Bitmap.createBitmap(W,h,Bitmap.Config.ARGB_8888);val c=Canvas(b);c.drawColor(Color.WHITE);val p=paint()
        fun xx(ms: Long)=300f+1020f*(ms.toDouble()/r.duration.coerceAtLeast(1)).toFloat()
        c.drawText("● 교사 경고(노랑)    ● 학생 개입(빨강)",300f,35f,p)
        names.forEachIndexed { i,name ->
            val y=90f+i*55f;p.color=ink;c.drawText(name.take(13),15f,y+8,p);p.color=Color.LTGRAY;c.drawLine(290f,y,1330f,y,p)
            visible.filter { it.funcKo==name }.forEach { e ->p.color=when(e.level) {"YELLOW"->Color.rgb(221,169,24);"교사"->Color.rgb(37,111,181);else->Color.rgb(201,48,49)};c.drawCircle(xx(e.ms),y,8f,p)}
        }
        p.color=ink;for(i in 0..4)c.drawText(LessonReport.clock(r.duration*i/4).substringBefore('.'),xx(r.duration*i/4)-20,h-35f,p)
        if(names.isEmpty())c.drawText("저장된 경고·개입 없음",550f,260f,p)
        return b
    }
}
