package cc.kafuu.bilidownload.common.notes

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import cc.kafuu.bilidownload.common.download.DownloadFailure
import cc.kafuu.bilidownload.common.download.ResourceDownloadException
import cc.kafuu.bilidownload.common.manager.DownloadManager
import cc.kafuu.bilidownload.common.model.bili.BiliVideoPartModel
import cc.kafuu.bilidownload.common.network.model.BccSubtitle
import cc.kafuu.bilidownload.common.network.model.BiliPlayStreamDash
import cc.kafuu.bilidownload.common.network.model.BiliPlayStreamResource
import cc.kafuu.bilidownload.common.utils.FileUtils
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 每次生成独占一个工作目录和一个可恢复的 PDF。调用方在 IO 线程执行，重建时仅需传回 [id]。
 * 工作文件在生成结束时清理，PDF 保留到系统选择器返回，分集标题只作为导出建议名。
 */
internal class NotesExport(private val context: Context, private val id: UUID) {
    private companion object {
        const val PREFERRED_HEIGHT_PX = 720
        const val CACHE_RETENTION_DAYS = 7L
    }

    private val root = File(context.cacheDir, "notes")
    private val pdf = File(root, "$id.pdf")

    /** 只下载选中的视频流，下载、检查点和抽帧临时文件随本次工作目录一起释放。 */
    suspend fun generate(
        part: BiliVideoPartModel,
        subtitle: BccSubtitle
    ): NotesPdfGenerator.Result {
        val dash = DownloadManager.requestMediaDash(bvid = part.bvid, cid = part.cid)
        val stream = selectNotesVideoStream(dash = dash) ?: throw ResourceDownloadException(
            failure = DownloadFailure(kind = DownloadFailure.Kind.SOURCE_UNAVAILABLE)
        )

        // 进程异常退出后可能遗留大文件，只回收笔记专属目录内过期的缓存。
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(CACHE_RETENTION_DAYS)
        root.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
        val work = File(root, id.toString())
        check(work.mkdirs())
        try {
            val video = File(work, "video.mp4")
            DownloadManager.downloadTemporaryVideo(
                bvid = part.bvid, cid = part.cid, stream = stream, output = video
            )
            return NotesPdfGenerator.generate(
                context = context,
                title = part.name,
                subtitle = subtitle,
                videoFile = video,
                outFile = pdf
            )
        } finally {
            work.deleteRecursively()
        }
    }

    /** 仅接受本次 ACTION_CREATE_DOCUMENT 新建的目标。缓存被回收或写入失败时尝试清理未完成文档。 */
    fun save(uri: Uri): Boolean {
        val saved = pdf.length() > 0 &&
            FileUtils.writeFileToUri(context = context, uri = uri, sourceFile = pdf)
        if (!saved) {
            runCatching {
                if (DocumentsContract.isDocumentUri(context, uri)) {
                    DocumentsContract.deleteDocument(context.contentResolver, uri)
                }
            }
        }
        return saved
    }

    /** 仅清理本次生成的 PDF，不影响其他页面或同名分集。 */
    fun discard() {
        pdf.delete()
    }

    /** 优先选择不低于 720P 的最低档，其次选最高的低清档。同档优先 AVC，再比较码率。 */
    private fun selectNotesVideoStream(dash: BiliPlayStreamDash): BiliPlayStreamResource? {
        val videos = dash.video.orEmpty()
        if (videos.isEmpty()) return null
        fun codecRank(resource: BiliPlayStreamResource): Int = when {
            resource.codecs.startsWith("avc1") || resource.codecId == 7L -> 0
            resource.codecs.startsWith("hev1") || resource.codecs.startsWith("hvc1") ||
                resource.codecId == 12L -> 1

            resource.codecs.startsWith("av01") || resource.codecId == 13L -> 2
            else -> 3
        }

        val comparator = compareBy<BiliPlayStreamResource>(
            { if (it.height >= PREFERRED_HEIGHT_PX) 0 else 1 },
            { if (it.height >= PREFERRED_HEIGHT_PX) it.height else -it.height },
            { codecRank(resource = it) }
        ).thenByDescending { it.bandwidth }
        return videos.minWithOrNull(comparator)
    }
}
