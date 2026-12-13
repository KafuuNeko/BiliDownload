package cc.kafuu.bilidownload.common.storage

import cc.kafuu.bilidownload.common.constant.DashType
import cc.kafuu.bilidownload.common.constant.DownloadResourceType
import cc.kafuu.bilidownload.common.room.entity.DownloadResourceEntity

/** 单个下载资源的发布结果；失败会被值化，调用方无需依赖异常控制任务状态。 */
sealed interface ResourcePublishResult {
    /** 资源无需发布或已经成功发布，[resource] 是应继续使用和展示的最新记录。 */
    data class Success(val resource: DownloadResourceEntity) : ResourcePublishResult

    /**
     * 资源发布失败。
     *
     * [resourceId] 用于定位失败项，[reason] 用于日志和通知，[cause] 保留原始异常供诊断。
     */
    data class Failure(
        val resourceId: Long,
        val reason: String,
        val cause: Throwable
    ) : ResourcePublishResult
}

/** 按原 DASH 选择核对成品。双流的源文件可能已按偏好清理，只有合成输出是必需的。 */
data class ResourcePublishBatchResult(
    val publishedResources: List<DownloadResourceEntity>,
    val failures: List<ResourcePublishResult.Failure>,
    val dashTypes: Set<Int>
) {
    /** 旧任务缺少 DASH 信息时至少需要一个实际发布的资源。 */
    val hasOutput: Boolean
        get() {
            val expectedType = when {
                DashType.VIDEO in dashTypes && DashType.AUDIO in dashTypes -> DownloadResourceType.MIXED
                DashType.VIDEO in dashTypes -> DownloadResourceType.VIDEO
                DashType.AUDIO in dashTypes -> DownloadResourceType.AUDIO
                else -> return publishedResources.isNotEmpty()
            }
            return publishedResources.any { it.type == expectedType }
        }

    /** 导出后删除源文件可能清空资源列表，空批次不能把发布失败的任务推进到已完成。 */
    val isSuccess: Boolean
        get() = failures.isEmpty() && hasOutput
}
