package cc.kafuu.bilidownload

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import cc.kafuu.bilidownload.common.CommonLibs
import cc.kafuu.bilidownload.common.constant.DownloadResourceType
import cc.kafuu.bilidownload.common.room.entity.DownloadResourceEntity
import cc.kafuu.bilidownload.common.storage.ResourceStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

/** 通过测试自己创建的 MediaStore 文档验证发布检查点，不依赖用户已有媒体。 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
class PublicationRecoveryTest {
    /** 原路径失效时恢复可读 URI，内容被截断后不能沿用成功状态或覆盖原大小。 */
    @Test
    fun storedUri_mustMatchRecordedLength() {
        val context = CommonLibs.requireContext()
        val resolver = context.contentResolver
        val name = "${UUID.randomUUID()}.mp4"
        val metadata = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri =
            requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, metadata))
        try {
            val bytes = "complete".toByteArray()
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            val source = DownloadResourceEntity(
                taskId = 1L, type = DownloadResourceType.VIDEO, name = name, mimeType = "video/mp4",
                storageSizeBytes = bytes.size.toLong(), creationTime = System.currentTimeMillis(),
                file = File(context.cacheDir, name).path, contentUri = uri.toString()
            )
            assertUnavailable(resource = source)

            // 条目提交后允许丢失原路径的任务复用内容，不重复创建副本。
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, ready, null, null)
            val restored = runBlocking {
                ResourceStorage.publishIfNeeded(resource = source, forcePublish = true) {}
            }
            assertEquals(uri.toString(), restored.contentUri)
            assertEquals(bytes.size.toLong(), restored.storageSizeBytes)

            // 模拟用户在失败重试前通过文件管理器截断公共文件。
            requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(1) }
            assertUnavailable(resource = source)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private fun assertUnavailable(resource: DownloadResourceEntity) {
        assertThrows(IOException::class.java) {
            runBlocking {
                ResourceStorage.publishIfNeeded(resource = resource, forcePublish = true) {
                    error("未完成的公共资源不能持久化为成品")
                }
            }
        }
    }
}
