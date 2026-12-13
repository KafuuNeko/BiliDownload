package cc.kafuu.bilidownload.download

import cc.kafuu.bilidownload.common.constant.DashType
import cc.kafuu.bilidownload.common.constant.DownloadResourceType
import cc.kafuu.bilidownload.common.room.entity.DownloadResourceEntity
import cc.kafuu.bilidownload.common.storage.ResourcePublishBatchResult
import cc.kafuu.bilidownload.common.storage.ResourcePublishResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** 发布重试以选中的流和已发布成品为准，不能把可选源文件当作合成结果。 */
class ResourcePublishBatchResultTest {
    private val video = DownloadResourceEntity(
        taskId = 1, type = DownloadResourceType.VIDEO, name = "video", mimeType = "video/mp4",
        storageSizeBytes = 10, creationTime = 0, file = "video.mp4"
    )
    private val audio = video.copy(type = DownloadResourceType.AUDIO)
    private val mixed = video.copy(type = DownloadResourceType.MIXED)
    private val dualStream = ResourcePublishBatchResult(
        publishedResources = listOf(mixed),
        failures = emptyList(),
        dashTypes = setOf(DashType.AUDIO, DashType.VIDEO)
    )

    @Test
    fun mergedOutput_requiredEvenWhenSomeSourcesRemain() {
        assertTrue(dualStream.isSuccess)
        assertFalse(dualStream.copy(publishedResources = listOf(video, audio)).isSuccess)
        assertFalse(dualStream.copy(publishedResources = emptyList()).isSuccess)
        val failure =
            ResourcePublishResult.Failure(resourceId = 1, reason = "test", cause = IOException())
        assertFalse(dualStream.copy(failures = listOf(failure)).isSuccess)
    }

    @Test
    fun singleStream_requiresMatchingOutput() {
        val audioOnly =
            dualStream.copy(dashTypes = setOf(DashType.AUDIO), publishedResources = listOf(audio))
        assertTrue(audioOnly.isSuccess)
        assertFalse(audioOnly.copy(publishedResources = listOf(video)).isSuccess)
        val videoOnly =
            dualStream.copy(dashTypes = setOf(DashType.VIDEO), publishedResources = listOf(video))
        assertTrue(videoOnly.isSuccess)
    }

    @Test
    fun legacyTaskWithoutDash_requiresAtLeastOneResource() {
        val legacy = dualStream.copy(dashTypes = emptySet())
        assertTrue(legacy.isSuccess)
        assertFalse(legacy.copy(publishedResources = emptyList()).isSuccess)
    }
}
