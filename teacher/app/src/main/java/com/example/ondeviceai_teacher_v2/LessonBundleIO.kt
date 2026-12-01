package com.example.ondeviceai_teacher_v2

import org.json.JSONObject
import org.json.JSONArray
import java.io.*
import java.security.MessageDigest
import java.util.zip.*

/** Streaming archive protocol. No audio is expanded into a JSON/base64 or RAM buffer. */
object LessonBundleIO {
    const val MAX_BYTES = 4L * 1024 * 1024 * 1024
    fun sha(f: File): String {
        val md=MessageDigest.getInstance("SHA-256")
        f.inputStream().buffered().use { input -> val b=ByteArray(65536); while(true) { val n=input.read(b);if(n<0)break;md.update(b,0,n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun writeJson(file: File, value: JSONObject) {
        file.parentFile?.mkdirs(); val tmp=File(file.parentFile,file.name+".tmp")
        FileOutputStream(tmp).use { it.write(value.toString().toByteArray(Charsets.UTF_8));it.fd.sync() }
        check(tmp.renameTo(file)) { "파일 저장 실패: ${file.name}" }
    }
    fun pack(destination: File, metadata: JSONObject, files: Map<String,File>) {
        val entries=JSONArray(); files.forEach { (name,f) ->
            require(f.isFile);entries.put(JSONObject().put("name",name).put("bytes",f.length()).put("sha256",sha(f)))
        }
        metadata.put("schema",1).put("files",entries)
        val tmp=File(destination.parentFile,destination.name+".part")
        FileOutputStream(tmp).use { raw ->
            ZipOutputStream(BufferedOutputStream(raw,65536)).use { z ->
                z.setLevel(1)
                z.putNextEntry(ZipEntry("manifest.json"));z.write(metadata.toString().toByteArray(Charsets.UTF_8));z.closeEntry()
                files.forEach { (name,f) -> z.putNextEntry(ZipEntry(name));f.inputStream().use { it.copyTo(z,65536) };z.closeEntry() }
                z.finish();z.flush();raw.fd.sync()
            }
        };check(tmp.renameTo(destination))
    }
    fun unpack(zip: File, destination: File): JSONObject {
        require(!destination.exists());check(destination.mkdirs())
        try {
            var total=0L;var count=0;val names=HashSet<String>()
            ZipInputStream(zip.inputStream().buffered(65536)).use { z ->
                while(true) {
                    val e=z.nextEntry ?: break
                    require(++count<=20000 && !e.isDirectory && names.add(e.name)) { "중복/과다 파일" }
                    require(!e.name.startsWith("/") && !e.name.contains('\\') && e.name.split('/').none { it==".." || it.isBlank() })
                    val out=File(destination,e.name);require(out.canonicalPath.startsWith(destination.canonicalPath+File.separator));out.parentFile?.mkdirs()
                    out.outputStream().buffered().use { stream ->
                        val b=ByteArray(65536);var size=0L
                        while(true) { val n=z.read(b);if(n<0)break;total+=n;size+=n;require(total<=MAX_BYTES);if(e.name=="manifest.json")require(size<=2*1024*1024);stream.write(b,0,n) }
                    };z.closeEntry()
                }
            }
            val manifest=JSONObject(File(destination,"manifest.json").readText());require(manifest.getInt("schema")==1)
            val entries=manifest.getJSONArray("files");require(entries.length()+1==names.size)
            val listed=HashSet<String>()
            for(i in 0 until entries.length()) {
                val item=entries.getJSONObject(i);val name=item.getString("name");require(name!="manifest.json" && name in names && listed.add(name))
                val f=File(destination,name);require(f.length()==item.getLong("bytes") && sha(f)==item.getString("sha256")) { "자료 검증 실패: $name" }
                if(!manifest.optBoolean("recordingEnabled",false)) require(!name.endsWith(".wav",true)) { "녹음 꺼짐 자료에 음성 포함" }
            };return manifest
        } catch(e: Exception) { destination.deleteRecursively();throw e }
    }
}
