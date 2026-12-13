package cc.kafuu.bilidownload

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.kafuu.bilidownload.common.CommonLibs
import cc.kafuu.bilidownload.common.network.model.BccItem
import cc.kafuu.bilidownload.common.network.model.BccSubtitle
import cc.kafuu.bilidownload.common.notes.NotesPdfGenerator
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** 用真实 FFmpeg 和系统 PDF 阅读器验证笔记，所有输入均为本地合成样本。 */
@RunWith(AndroidJUnit4::class)
class NotesPdfGeneratorTest {
    private val context = CommonLibs.requireContext()
    private val work = File(context.cacheDir, UUID.randomUUID().toString()).apply { check(mkdir()) }
    private val video = File(work, "测试 video.mp4")
    private val output = File(work, "notes.pdf")

    @After
    fun cleanUp() {
        work.deleteRecursively()
    }

    /** 传入 notesCount=1200 可复测一小时、每三秒一条字幕的内存峰值。 */
    @Test
    fun changingFrames_renderFirstAndLastPage(): Unit = runBlocking {
        val count = InstrumentationRegistry.getArguments().getString("notesCount")?.toInt() ?: 6
        createVideo(count = count)
        val result = generate(count = count)
        assertEquals(count, result.imageCount)
        assertEquals(0, result.failedFrameCount)
        assertFalse(result.durationMismatch)
        assertTrue(work.listFiles().orEmpty().none { it.extension == "jpg" })

        // 用系统解析器跳到末页，验证分页、交叉引用偏移和可见内容。
        PdfRenderer(
            ParcelFileDescriptor.open(
                output,
                ParcelFileDescriptor.MODE_READ_ONLY
            )
        ).use { pdf ->
            assertEquals(count, pdf.pageCount)
            checkPage(pdf = pdf, index = 0)
            checkPage(pdf = pdf, index = count - 1)
        }
        val peak =
            File("/proc/self/status").useLines { lines -> lines.firstOrNull { it.startsWith("VmHWM") } }
        Log.i("NotesPdfTest", "images=$count bytes=${output.length()} $peak")
    }

    /** 服务器返回非空错误正文时禁止把纯文字文件当作图文笔记。 */
    @Test
    fun invalidMedia_doesNotCreatePdf() {
        video.writeBytes(byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { generate(count = 4) } }
        assertFalse(output.exists())
    }

    /** 时长不同且全部字幕在视频之外时，调用方必须同时收到时长警告和零图结果。 */
    @Test
    fun subtitlesOutsideVideo_reportMissingFramesAndTiming() = runBlocking {
        createVideo(count = 1)
        val result = generate(count = 2, offsetSeconds = 60.0)
        assertEquals(0, result.imageCount)
        assertEquals(2, result.failedFrameCount)
        assertTrue(result.durationMismatch)
        assertTrue(output.length() > 0)
    }

    /** 相同时间点只保留一张图，后续越界时间点不能复用上一帧。 */
    @Test
    fun duplicatesAndFailedFrames_areCountedSeparately() = runBlocking {
        createVideo(count = 2)
        val item = BccItem(from = 0.0, to = 1.0, content = "字幕")
        val items = listOf(item, item, item.copy(from = 30.0, to = 31.0))
        val result = NotesPdfGenerator.generate(
            context = context, title = "笔记", subtitle = BccSubtitle(body = items),
            videoFile = video, outFile = output
        )
        assertEquals(3, result.lineCount)
        assertEquals(1, result.imageCount)
        assertEquals(1, result.failedFrameCount)
    }

    /** 排版过程中取消后原生会话应当结束，临时截图不会在清理后被重新写出。 */
    @Test
    fun cancellation_stopsFrameExtraction() = runBlocking {
        createVideo(count = 30)
        val job = launch(Dispatchers.IO) { generate(count = 30) }
        withTimeout(10_000L) {
            while (output.length() < 4096L && job.isActive) delay(5)
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
        assertTrue(work.listFiles().orEmpty().none { it.extension == "jpg" })
    }

    private fun createVideo(count: Int) {
        val session = FFmpegKit.executeWithArguments(
            arrayOf(
                "-loglevel",
                "error",
                "-y",
                "-f",
                "lavfi",
                "-i",
                "testsrc2=s=1280x720:r=1/3",
                "-frames:v",
                (count + 1).toString(),
                "-g",
                "1",
                "-c:v",
                "mpeg4",
                "-q:v",
                "8",
                video.path
            )
        )
        assertTrue(session.output, ReturnCode.isSuccess(session.returnCode))
    }

    private suspend fun generate(
        count: Int,
        offsetSeconds: Double = 0.0
    ): NotesPdfGenerator.Result {
        val items = List(count) { index ->
            val start = offsetSeconds + index * 3.0
            BccItem(from = start, to = start + 2.7, content = "笔记 (Sample) $index")
        }
        return NotesPdfGenerator.generate(
            context = context, title = "视频笔记", subtitle = BccSubtitle(body = items),
            videoFile = video, outFile = output
        )
    }

    /** 在有文字提取接口的系统上同时检查中英文字幕。 */
    private fun checkPage(pdf: PdfRenderer, index: Int) {
        pdf.openPage(index).use { page ->
            val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
            try {
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                assertEquals(Color.WHITE, bitmap.getPixel(5, 5))
                assertTrue(bitmap.getPixel(200, 200) != Color.WHITE)
                if (Build.VERSION.SDK_INT >= 35) {
                    val text = page.textContents.joinToString { it.text }
                    assertTrue(text, text.contains("笔记 (Sample) $index"))
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
