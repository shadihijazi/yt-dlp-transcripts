package io.github.shadihijazi.transcripts

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class JobsTest {
    // Exactly what yt_dlp_transcripts.core.save_video writes (Python csv module, CRLF rows).
    private val csv = "video_id,title,url,description,transcript,transcript_srt\r\n" +
        "abcdefghijk,\"عنوان: \"\"تجربة\"\"\",https://www.youtube.com/watch?v=abcdefghijk,\"multi\nline, desc\",x," +
        "\"1\n00:00:00,000 --> 00:00:02,500\nمرحبا، \"\"أهلاً\"\" بكم\n\n2\n00:00:02,500 --> 00:00:04,500\nline, two\n\n" +
        "3\n01:02:05,500 --> 01:02:06,500\nend\n\"\r\n" +
        "old0000000,Old,https://www.youtube.com/watch?v=old0000000,,text,\r\n"

    private fun job(): Job {
        val f = File.createTempFile("job", ".csv").apply { writeText(csv); deleteOnExit() }
        return Job("id", "u", "playlist", "ar", 0, f)
    }

    @Test fun readsSrtColumn() {
        val v = job().videos()
        assertEquals(2, v.size)
        assertEquals("multi\nline, desc", v[0].description)
        assertEquals(listOf(0.0, 2.5, 3725.5), v[0].cues().map { it.start })
        assertEquals(listOf("0:00", "0:02", "1:02:05"), v[0].cues().map { it.label })
        assertEquals("مرحبا، \"أهلاً\" بكم", v[0].cues()[0].text)
        assertEquals("", v[1].srt)
        assertEquals("عنوان_ _تجربة_ [abcdefghijk].srt", v[0].srtFileName)
    }

    @Test fun zipHoldsOnlyVideosWithSrt() {
        val bytes = ByteArrayOutputStream().also { assertEquals(1, job().writeSrtZip(it)) }.toByteArray()
        ZipInputStream(bytes.inputStream()).use { zip ->
            val entry = zip.nextEntry!!
            assertEquals("عنوان_ _تجربة_ [abcdefghijk].srt", entry.name)
            assert(zip.readBytes().decodeToString().startsWith("1\n00:00:00,000 --> 00:00:02,500\n"))
        }
    }
}
