package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Flow layout in PDF points, measured before drawing. No floating table anchors. */
class ReportPdf(private val context: Context) {
    private val pdf=PdfDocument()
    private var page: PdfDocument.Page?=null
    private var number=0
    private var y=76f
    private val left=85f;private val width=425f;private val bottom=770f
    private val regular=Typeface.createFromAsset(context.assets,"report_fonts/NanumMyeongjo.ttf")
    private val bold=Typeface.createFromAsset(context.assets,"report_fonts/NanumMyeongjoBold.ttf")
    private val bounds=JSONArray()
    private fun paint(size: Float,strong: Boolean=false)=TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize=size;color=Color.BLACK;typeface=if(strong)bold else regular }
    private fun layout(text: String,w: Float,size: Float,strong: Boolean=false,center: Boolean=false)=StaticLayout.Builder.obtain(text,0,text.length,paint(size,strong),w.toInt().coerceAtLeast(1))
        .setAlignment(if(center)Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
        .setIncludePad(false).setLineSpacing(2.5f,1f).setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY).build()
    private fun next() {
        page?.let { old -> old.canvas.drawText("$number",295f,806f,paint(9f));pdf.finishPage(old) }
        number++;page=pdf.startPage(PdfDocument.PageInfo.Builder(595,842,number).create());y=76f
    }
    private fun draw(l: StaticLayout,x: Float,top: Float,first: Int=0,count: Int=l.lineCount) {
        if(count<=0)return
        val offset=l.getLineTop(first);val height=l.getLineBottom(first+count-1)-offset
        val c=page!!.canvas;c.save();c.clipRect(x,top,x+l.width,top+height);c.translate(x,top-offset);l.draw(c);c.restore()
        val text=l.text.subSequence(l.getLineStart(first),l.getLineEnd(first+count-1)).toString()
        bounds.put(JSONObject().put("page",number).put("x",x).put("y",top).put("w",l.width).put("h",height).put("text",text))
    }
    private fun paragraph(text: String,size: Float=10f,strong: Boolean=false,center: Boolean=false,gap: Float=6f) {
        val l=layout(text,width,size,strong,center);var first=0
        while(first<l.lineCount) {
            var count=0
            while(first+count<l.lineCount && l.getLineBottom(first+count)-l.getLineTop(first)<=bottom-y)count++
            if(count==0) { next();continue }
            draw(l,left,y,first,count);y+=l.getLineBottom(first+count-1)-l.getLineTop(first);first+=count
            if(first<l.lineCount)next()
        };y+=gap
    }
    private fun fractions(n: Int)=when(n) { 1->listOf(1f);3->listOf(.16f,.25f,.59f);4->listOf(.40f,.20f,.20f,.20f);else->List(n){1f/n} }
    private fun table(b: ReportBlock.Table) {
        y+=4f
        val n=b.headers.size
        val fractions=b.widths?.also { require(it.size==n && it.all { w->w>0 } && kotlin.math.abs(it.sum()-1f)<.001f) } ?: fractions(n)
        val widths=fractions.map { it*width }
        fun cells(values: List<String>,header: Boolean,strong: Boolean=header)=widths.mapIndexed { i,w -> layout(values.getOrElse(i){""},w-8f,b.font,strong,header) }
        fun height(ls: List<StaticLayout>)=ls.maxOf { it.height }.toFloat()+16f
        fun render(ls: List<StaticLayout>,starts: IntArray,counts: IntArray,h: Float,header: Boolean) {
            var x=left;val c=page!!.canvas;val p=Paint(Paint.ANTI_ALIAS_FLAG)
            ls.forEachIndexed { i,l ->
                p.style=Paint.Style.FILL;p.color=if(header)Color.rgb(218,238,242) else Color.WHITE
                c.drawRect(x,y,x+widths[i],y+h,p)
                p.style=Paint.Style.STROKE;p.strokeWidth=.45f;p.color=Color.BLACK;c.drawRect(x,y,x+widths[i],y+h,p)
                draw(l,x+4f,y+8f,starts[i],counts[i]);x+=widths[i]
            };y+=h
        }
        val header=cells(b.headers,true);val hh=height(header)
        val firstRow=b.rows.firstOrNull()?.let { height(cells(it,false,0 in b.boldRows)) } ?: 0f
        val whole=hh+b.rows.mapIndexed { i,row -> height(cells(row,false,i in b.boldRows)).toDouble() }.sum().toFloat()
        if(whole<=240f && y+whole>bottom)next()
        else if(y+hh+(if(firstRow<=100f)firstRow else 50f)>bottom)next()
        fun heading()=render(header,IntArray(n),IntArray(n){header[it].lineCount},hh,true)
        heading()
        for((rowIndex,row) in b.rows.withIndex()) {
            val ls=cells(row,false,rowIndex in b.boldRows);val rh=height(ls)
            if(y+rh>bottom && rh<=100f) { next();heading() }
            val starts=IntArray(n)
            while(ls.indices.any { starts[it]<ls[it].lineCount }) {
                val available=bottom-y-16f
                val counts=IntArray(n) { i ->
                    val l=ls[i];var k=0
                    while(starts[i]+k<l.lineCount && l.getLineBottom(starts[i]+k)-l.getLineTop(starts[i])<=available)k++
                    k
                }
                if(counts.all { it==0 } || ls.indices.any { starts[it]<ls[it].lineCount && counts[it]==0 }) { next();heading();continue }
                val h=ls.indices.maxOf { i -> if(counts[i]==0)0 else ls[i].getLineBottom(starts[i]+counts[i]-1)-ls[i].getLineTop(starts[i]) }.toFloat()+16f
                render(ls,starts,counts,h,false)
                starts.indices.forEach { starts[it]+=counts[it] }
                if(ls.indices.any { starts[it]<ls[it].lineCount }) { next();heading() }
            }
        };y+=12f
    }
    fun write(blocks: List<ReportBlock>,file: File): Int {
        next()
        try {
            blocks.forEachIndexed { i,b -> when(b) {
                is ReportBlock.Title -> {
                    val first=i==0;val size=if(first)20f else 14f
                    val h=layout(b.text,width,size,true,first).height
                    val following=blocks.getOrNull(i+1)
                    val keep=when(following) {
                        is ReportBlock.Chart -> width*following.bitmap.height/following.bitmap.width+12f
                        is ReportBlock.Table -> {
                            val widths=(following.widths ?: fractions(following.headers.size)).map { width*it-8f }
                            val hh=following.headers.mapIndexed { j,text -> layout(text,widths[j],following.font,true).height }.max().toFloat()+16f
                            val heights=following.rows.mapIndexed { rowIndex,row -> widths.mapIndexed { j,w -> layout(row.getOrElse(j){""},w,following.font,rowIndex in following.boldRows).height }.max().toFloat()+16f }
                            val total=hh+heights.sum()
                            if(total<=240f)total+12f else hh+(heights.firstOrNull() ?: 25f).let { if(it<=100f)it else 50f }+12f
                        }
                        else -> 65f
                    }
                    if(y+h+keep+13f>bottom)next()
                    if(!first)y+=5f
                    paragraph(b.text,size,true,first,if(first)12f else 8f)
                }
                is ReportBlock.Paragraph -> paragraph(b.text)
                is ReportBlock.Table -> table(b)
                is ReportBlock.Chart -> {
                    val h=width*b.bitmap.height/b.bitmap.width
                    if(y+h>bottom)next()
                    page!!.canvas.drawBitmap(b.bitmap,null,RectF(left,y,left+width,y+h),Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG));y+=h+8f
                    b.bitmap.recycle()
                }
            } }
            page?.let { it.canvas.drawText("$number",295f,806f,paint(9f));pdf.finishPage(it);page=null }
            file.parentFile?.mkdirs();val temp=File(file.parentFile,file.name+".part")
            temp.outputStream().use { pdf.writeTo(it);it.fd.sync() };check(temp.renameTo(file))
            LessonBundleIO.writeJson(File(file.parentFile,file.name+".layout.json"),JSONObject().put("pages",number).put("textBounds",bounds))
            return number
        } finally { pdf.close();blocks.filterIsInstance<ReportBlock.Chart>().forEach { if(!it.bitmap.isRecycled)it.bitmap.recycle() } }
    }
    companion object {
        /** Every PDF page is rasterized individually; memory stays bounded to one 120dpi page. */
        fun previews(file: File,onPage: (Int,Int)->Unit = { _,_-> }): List<File> {
            val folder=File(file.parentFile,file.nameWithoutExtension+"_pages").apply { mkdirs() };val outputs=ArrayList<File>()
            PdfRenderer(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)).use { r ->
                for(i in 0 until r.pageCount)r.openPage(i).use { p ->
                    val b=Bitmap.createBitmap((p.width*1.6667).toInt(),(p.height*1.6667).toInt(),Bitmap.Config.ARGB_8888)
                    try { b.eraseColor(Color.WHITE);p.render(b,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val f=File(folder,"page_%03d.png".format(i+1));f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) };outputs.add(f);onPage(i+1,r.pageCount)
                    } finally { b.recycle() }
                }
            };folder.listFiles()?.filter { it.extension=="png" && it !in outputs }?.forEach { it.delete() };return outputs
        }
    }
}
