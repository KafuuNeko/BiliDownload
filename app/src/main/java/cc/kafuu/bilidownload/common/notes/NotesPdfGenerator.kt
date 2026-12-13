package cc.kafuu.bilidownload.common.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.scale
import cc.kafuu.bilidownload.R
import cc.kafuu.bilidownload.common.network.model.BccItem
import cc.kafuu.bilidownload.common.network.model.BccSubtitle
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** 在 IO 线程按字幕中点逐帧抽取、裁顶去重并排版，长视频不保留历史截图。 */
object NotesPdfGenerator {
    /** 缺帧仅统计抽取失败，主动去重的相邻画面不属于缺帧。 */
    data class Result(
        val lineCount: Int,
        val imageCount: Int,
        val failedFrameCount: Int,
        val durationMismatch: Boolean
    )

    private const val CHANGE_THRESHOLD = 0.003f
    private const val SIG_WIDTH = 128
    private const val SIG_HEIGHT = 72
    private const val DURATION_TOLERANCE_SECONDS = 5.0

    /**
     * 从独占工作目录内的视频生成 PDF，调用方负责清理输入及未交付的输出。
     * 无法识别视频流时直接失败，个别时间点缺帧时保留字幕供用户决定是否导出。
     */
    suspend fun generate(
        context: Context,
        title: String,
        subtitle: BccSubtitle,
        videoFile: File,
        outFile: File
    ): Result {
        val items = subtitle.body.orEmpty().filter { it.content.isNotBlank() }
        require(items.isNotEmpty() && videoFile.length() > 0)
        currentCoroutineContext().ensureActive()
        val media =
            requireNotNull(FFprobeKit.getMediaInformation(videoFile.absolutePath).mediaInformation)
        require(media.streams.orEmpty().any { it.type == "video" })
        val duration = media.duration?.toDoubleOrNull()
        val mismatch =
            duration != null && abs(duration - items.last().to) > DURATION_TOLERANCE_SECONDS

        // 复用临时文件，抽取失败时绝不读取上一条字幕的截图。
        val frame = File.createTempFile("frame", ".jpg", videoFile.parentFile)
        try {
            NotesPdfWriter(file = outFile).use { writer ->
                writer.start()
                val layout = NotesLayout(context = context, writer = writer)
                layout.drawTitle(title = title)
                val result = renderItems(
                    items = items, videoFile = videoFile, frame = frame,
                    layout = layout, durationMismatch = mismatch
                )
                currentCoroutineContext().ensureActive()
                writer.finish()
                return result
            }
        } finally {
            frame.delete()
        }
    }

    /** 每条字幕都参与排版，只有成功插图才替换上一张画面的签名。 */
    private suspend fun renderItems(
        items: List<BccItem>,
        videoFile: File,
        frame: File,
        layout: NotesLayout,
        durationMismatch: Boolean
    ): Result {
        var lastSignature: IntArray? = null
        var imageCount = 0
        var failedFrameCount = 0
        for (item in items) {
            currentCoroutineContext().ensureActive()
            val midpointSeconds = (item.from + item.to) / 2.0
            val bitmap =
                extractFrame(videoFile = videoFile, timeSeconds = midpointSeconds, frame = frame)
            if (bitmap == null) {
                failedFrameCount++
                layout.drawSubtitle(content = item.content.trim())
                continue
            }

            // 截图直接绘制到当前页，下一次抽帧前即释放本帧。
            try {
                val signature = signatureOf(bitmap = bitmap)
                val previous = lastSignature
                val duplicate = previous != null &&
                    changedRatio(previous = previous, current = signature) <= CHANGE_THRESHOLD
                if (duplicate) {
                    layout.drawSubtitle(content = item.content.trim())
                    continue
                }
                layout.drawFrame(item = item, bitmap = bitmap)
                lastSignature = signature
                imageCount++
            } finally {
                bitmap.recycle()
            }
        }
        return Result(
            lineCount = items.size, imageCount = imageCount,
            failedFrameCount = failedFrameCount, durationMismatch = durationMismatch
        )
    }

    /** 先裁去顶部四分之一，再约束解码尺寸。取消仅终止当前会话，等原生写入退出后才能清理目录。 */
    private suspend fun extractFrame(videoFile: File, timeSeconds: Double, frame: File): Bitmap? {
        if (!timeSeconds.isFinite() || timeSeconds < 0) return null
        if (frame.exists() && !frame.delete()) throw IOException("Cannot reset frame")
        val args = arrayOf(
            "-loglevel",
            "error",
            "-ss",
            String.format(Locale.US, "%.3f", timeSeconds),
            "-i",
            videoFile.absolutePath,
            "-frames:v",
            "1",
            "-vf",
            "crop=iw:ih*0.75:0:ih*0.25,scale='min(iw,1540)':'min(ih,1080)':force_original_aspect_ratio=decrease",
            "-q:v",
            "3",
            "-y",
            frame.absolutePath
        )
        // 取消等待时也要等回调确认原生线程已放开输出文件。
        val completed = CompletableDeferred<Boolean>()
        val session = FFmpegKit.executeWithArgumentsAsync(args) {
            completed.complete(ReturnCode.isSuccess(it.returnCode))
        }
        try {
            if (!completed.await() || frame.length() == 0L) return null
            return BitmapFactory.decodeFile(frame.absolutePath)
        } finally {
            if (!completed.isCompleted) {
                session.cancel()
                withContext(NonCancellable) { completed.await() }
            }
        }
    }

    /** 把画面缩到 128x72 取像素签名，用于相邻画面变化比对。 */
    private fun signatureOf(bitmap: Bitmap): IntArray {
        val scaled = bitmap.scale(width = SIG_WIDTH, height = SIG_HEIGHT)
        val pixels = IntArray(SIG_WIDTH * SIG_HEIGHT)
        try {
            scaled.getPixels(pixels, 0, SIG_WIDTH, 0, 0, SIG_WIDTH, SIG_HEIGHT)
            return pixels
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /** 两帧之间“明显变化”的像素占比（任一通道差 > 30 计为变化）。 */
    private fun changedRatio(previous: IntArray, current: IntArray): Float {
        if (previous.size != current.size) return 1f
        var changed = 0
        for (i in previous.indices) {
            val pa = previous[i]
            val pb = current[i]
            val dr = abs(Color.red(pa) - Color.red(pb))
            val dg = abs(Color.green(pa) - Color.green(pb))
            val db = abs(Color.blue(pa) - Color.blue(pb))
            if (max(dr, max(dg, db)) > 30) changed++
        }
        return changed.toFloat() / previous.size
    }

}

/** 横版笔记的文本换行和图片布局。坐标使用 PDF 点，由写入器负责页面像素缩放。 */
private class NotesLayout(private val context: Context, private val writer: NotesPdfWriter) {
    private val margin = 36f
    private val contentWidth = NotesPdfWriter.WIDTH - margin * 2
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 17f
        typeface = Typeface.DEFAULT_BOLD
        color = Color.rgb(0x1a, 0x1a, 0x2e)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12.5f
        color = Color.rgb(0x22, 0x22, 0x22)
    }
    private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9f
        color = Color.rgb(0x66, 0x66, 0x66)
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var y = margin

    /** 标题只排在第一页。 */
    fun drawTitle(title: String) =
        drawTextBlock(content = title, paint = titlePaint, gapAfter = 14f)

    /** 去重或缺帧仍应保留完整的字幕行。 */
    fun drawSubtitle(content: String) =
        drawTextBlock(content = content, paint = textPaint, gapAfter = 5f)

    private fun ensureSpace(height: Float) {
        if (y + height <= NotesPdfWriter.HEIGHT - margin) return
        writer.finishPage()
        y = margin
    }

    /** 按系统排版结果逐行分页，长字幕可以跨页，搜索文字与绘制位置一致。 */
    private fun drawTextBlock(
        content: String,
        paint: TextPaint,
        gapAfter: Float,
        frameHeight: Float = 0f
    ) {
        val layout =
            StaticLayout.Builder.obtain(content, 0, content.length, paint, contentWidth.toInt())
                .setLineSpacing(0f, 1.15f)
                .setIncludePad(false)
                .build()
        // 能放进同一页的字幕和插图一起换页，避免字幕留在上一页末尾。
        val blockHeight = layout.height + gapAfter + frameHeight
        if (blockHeight <= NotesPdfWriter.HEIGHT - margin * 2) ensureSpace(height = blockHeight)
        for (line in 0 until layout.lineCount) {
            val height = (layout.getLineBottom(line) - layout.getLineTop(line)).toFloat()
            ensureSpace(height = height)
            val value =
                content.substring(layout.getLineStart(line), layout.getLineEnd(line)).trimEnd()
            val baseline = y + layout.getLineBaseline(line) - layout.getLineTop(line)
            val left = margin + layout.getLineLeft(line)
            writer.canvas.drawText(value, left, baseline, paint)
            writer.addText(content = value, left = left, baseline = baseline, size = paint.textSize)
            y += height
        }
        y += gapAfter
    }

    /** 截图等比居中，时间标注和截图始终位于同一页。 */
    fun drawFrame(item: BccItem, bitmap: Bitmap) {
        val maxHeight = NotesPdfWriter.HEIGHT - margin * 2 - 30f
        val scale = minOf(contentWidth / bitmap.width, maxHeight / bitmap.height)
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        drawTextBlock(
            content = item.content.trim(),
            paint = textPaint,
            gapAfter = 5f,
            frameHeight = height + 27f
        )
        ensureSpace(height = height + 27f)
        val left = margin + (contentWidth - width) / 2
        writer.canvas.drawBitmap(
            bitmap,
            null,
            RectF(left, y, left + width, y + height),
            bitmapPaint
        )
        y += height + 12f

        // 标注字幕时间段及实际请求的截图中点。
        val caption = context.getString(
            R.string.notes_frame_caption,
            formatTime(seconds = item.from),
            formatTime(seconds = item.to),
            formatTime(seconds = (item.from + item.to) / 2.0)
        )
        writer.canvas.drawText(caption, left, y, captionPaint)
        writer.addText(content = caption, left = left, baseline = y, size = captionPaint.textSize)
        y += 15f
    }

    private fun formatTime(seconds: Double): String {
        val total = seconds.toInt()
        return String.format(Locale.US, "%02d:%02d", total / 60, total % 60)
    }
}
