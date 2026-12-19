package io.github.shadihijazi.transcripts

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

fun python(context: Context): Python {
    if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
    return Python.getInstance()
}

data class Video(
    val id: String,
    val title: String,
    val url: String,
    val description: String,
    val transcript: String,
    val uploadDate: String,
    val duration: Long,
    val views: Long,
    val channel: String,
    val source: String,
    val srt: String,
) {
    /** Same name the CLI gives with --srt-dir: '<title> [<id>].srt'. */
    val srtFileName: String
        get() {
            val safe = title.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim(' ', '.').take(80)
            return if (safe.isEmpty()) "$id.srt" else "$safe [$id].srt"
        }

    /** Timed cues parsed back from the SRT, for the timed view. */
    fun cues(): List<Cue> = srt.split(Regex("\\r?\\n\\r?\\n")).mapNotNull { block ->
        val lines = block.trim().lines()
        val time = lines.getOrNull(1)?.let { Regex("(\\d+):(\\d+):(\\d+),(\\d+) -->").find(it) } ?: return@mapNotNull null
        val (h, m, sec, ms) = time.destructured
        Cue(h.toLong() * 3600 + m.toLong() * 60 + sec.toLong() + ms.toLong() / 1000.0, lines.drop(2).joinToString(" "))
    }
}

data class Cue(val start: Double, val text: String) {
    val label: String
        get() {
            val t = start.toLong()
            return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t % 3600 / 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
        }
}

/** One URL processed into one CSV. Re-running the same URL resumes into the same file, as the CLI does. */
data class Job(val id: String, val url: String, val type: String, val languages: String, val created: Long, val csv: File) {
    fun videos(): List<Video> = if (!csv.exists()) emptyList() else parseCsv(csv.readText()).map {
        Video(
            id = it["video_id"].orEmpty(),
            title = it["title"].orEmpty(),
            url = it["url"].orEmpty(),
            description = it["description"].orEmpty(),
            transcript = it["transcript"].orEmpty(),
            uploadDate = it["upload_date"].orEmpty(),
            duration = it["duration"]?.toDoubleOrNull()?.toLong() ?: 0,
            views = it["view_count"]?.toDoubleOrNull()?.toLong() ?: 0,
            channel = it["channel"].orEmpty(),
            source = it["playlist_name"].orEmpty(),
            srt = it["transcript_srt"].orEmpty(),
        )
    }

    /** Every video's SRT in one ZIP. Returns how many files went in. */
    fun writeSrtZip(out: OutputStream): Int {
        val used = mutableSetOf<String>()
        var count = 0
        ZipOutputStream(out).use { zip ->
            for (v in videos().filter { it.srt.isNotBlank() }) {
                if (!used.add(v.srtFileName)) continue
                zip.putNextEntry(ZipEntry(v.srtFileName))
                zip.write(v.srt.toByteArray())
                zip.closeEntry()
                count++
            }
        }
        return count
    }
}

data class JobSummary(val job: Job, val title: String, val count: Int, val withTranscript: Int)

object Jobs {
    private fun dir(context: Context) = File(context.filesDir, "jobs").apply { mkdirs() }

    private fun idFor(url: String) = MessageDigest.getInstance("SHA-1")
        .digest(url.trim().toByteArray()).joinToString("") { "%02x".format(it) }.take(12)

    fun create(context: Context, url: String, languages: String): Job {
        val id = idFor(url)
        val meta = File(dir(context), "$id.json")
        val created = load(meta)?.created ?: System.currentTimeMillis()
        meta.writeText(
            JSONObject().put("url", url.trim()).put("type", detectUrlType(url))
                .put("languages", languages).put("created", created).toString()
        )
        return load(meta)!!
    }

    fun get(context: Context, id: String) = load(File(dir(context), "$id.json"))

    fun list(context: Context): List<Job> = dir(context).listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { load(it) }
        .sortedByDescending { maxOf(it.created, it.csv.lastModified()) }

    fun summarise(job: Job): JobSummary {
        val videos = job.videos()
        val title = videos.firstOrNull()?.let { v ->
            when (job.type) {
                "playlist" -> v.source.ifBlank { v.title }
                "channel_videos", "channel_playlists" -> v.channel
                else -> v.title
            }
        }.orEmpty().ifBlank { job.url }
        return JobSummary(job, title, videos.size, videos.count { it.transcript.isNotBlank() })
    }

    fun delete(job: Job) {
        job.csv.delete()
        File(job.csv.parentFile, "${job.id}.json").delete()
    }

    private fun load(meta: File): Job? = runCatching {
        val o = JSONObject(meta.readText())
        val id = meta.nameWithoutExtension
        Job(id, o.getString("url"), o.optString("type"), o.optString("languages"), o.optLong("created"), File(meta.parentFile, "$id.csv"))
    }.getOrNull()
}

/** Same rules as core.detect_url_type, so the app can label a link before Python starts. */
fun detectUrlType(url: String): String {
    if (listOf("youtube.com", "youtu.be", "youtube-nocookie.com").none { it in url }) return "unknown"
    if ("@" in url || "/channel/" in url || "/c/" in url || "/user/" in url) {
        return if ("/playlists" in url) "channel_playlists" else "channel_videos"
    }
    val hasVideoId = "youtu.be/" in url || Regex("(?:v=|/embed/|/v/|/shorts/)[0-9A-Za-z_-]{11}").containsMatchIn(url)
    if (hasVideoId && "playlist" !in url) return "video"
    if ("playlist" in url || "list=" in url) return "playlist"
    return "unknown"
}

/** RFC 4180 reader for the CSV that Python's csv module writes (quoted fields may hold commas and newlines). */
fun parseCsv(text: String): List<Map<String, String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (quoted) {
            if (c == '"') {
                if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ } else quoted = false
            } else field.append(c)
        } else when (c) {
            '"' -> quoted = true
            ',' -> { row.add(field.toString()); field.clear() }
            '\r' -> {}
            '\n' -> { row.add(field.toString()); field.clear(); rows.add(row); row = mutableListOf() }
            else -> field.append(c)
        }
        i++
    }
    if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
    if (rows.isEmpty()) return emptyList()
    val header = rows.first()
    return rows.drop(1).filter { r -> r.size > 1 || r.firstOrNull()?.isNotEmpty() == true }
        .map { r -> header.indices.associate { header[it] to r.getOrElse(it) { "" } } }
}
