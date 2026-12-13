package cc.kafuu.bilidownload.common.room.repository

import android.database.sqlite.SQLiteConstraintException
import android.util.Log
import androidx.room.withTransaction
import cc.kafuu.bilidownload.common.CommonLibs
import cc.kafuu.bilidownload.common.constant.DashType
import cc.kafuu.bilidownload.common.constant.DownloadResourceType
import cc.kafuu.bilidownload.common.model.AppModel
import cc.kafuu.bilidownload.common.model.DownloadPathMode
import cc.kafuu.bilidownload.common.model.TaskStatus
import cc.kafuu.bilidownload.common.model.bili.BiliDashModel
import cc.kafuu.bilidownload.common.room.entity.DownloadDashEntity
import cc.kafuu.bilidownload.common.room.entity.DownloadResourceEntity
import cc.kafuu.bilidownload.common.room.entity.DownloadTaskEntity
import cc.kafuu.bilidownload.common.storage.ResourceStorage
import cc.kafuu.bilidownload.common.storage.ResourcePublishBatchResult
import cc.kafuu.bilidownload.common.storage.ResourcePublishResult
import cc.kafuu.bilidownload.common.utils.DownloadFileNameUtils
import cc.kafuu.bilidownload.common.utils.MimeTypeUtils
import kotlinx.coroutines.CancellationException
import java.io.File

/** 维护下载任务、DASH 选择和资源记录，协调事务创建与文件发布。 */
object DownloadRepository {
    private const val TAG = "DownloadRepository"

    internal fun getActiveTaskStatusCodes() = intArrayOf(
        TaskStatus.PREPARE.code,
        TaskStatus.DOWNLOADING.code,
        TaskStatus.SYNTHESIS.code,
        TaskStatus.PUBLISHING.code,
    )

    private val mDownloadTaskDao by lazy { CommonLibs.requireAppDatabase().downloadTaskDao() }
    private val mDownloadDashDao by lazy { CommonLibs.requireAppDatabase().downloadDashDao() }
    private val mDownloadResourceDao by lazy {
        CommonLibs.requireAppDatabase().downloadResourceDao()
    }

    suspend fun update(downloadTask: DownloadTaskEntity) {
        mDownloadTaskDao.update(downloadTask)
    }

    /**
     * 在同一事务内按分集和完整音视频组合去重，并创建任务及 DASH 记录。
     *
     * - 组合按资源类型、DASH ID 和编码 ID 比较，忽略顺序、重复项和描述字段。
     * - 不同组合使用独立任务；任务 ID 同时保存为 groupId，排队期间也能识别重复请求。
     *
     * @return 新任务 ID；相同分集和组合已有活动任务时返回 null。
     * @throws IllegalArgumentException 当所选资源为空时抛出。
     */
    @Throws(
        IllegalArgumentException::class,
        IllegalStateException::class,
        SQLiteConstraintException::class
    )
    suspend fun createNewRecordIfAbsent(
        bvid: String,
        cid: Long,
        resources: List<BiliDashModel>
    ): Long? = CommonLibs.requireAppDatabase().withTransaction {
        require(resources.isNotEmpty()) { "Download task must include at least one DASH resource" }

        // 只拦截完整组合相同的活动任务，共用一条音频或视频流不代表重复下载。
        val requestedSelection = resources.map { resource ->
            DashSelectionKey(
                type = resource.type,
                dashId = resource.dashId,
                codecId = resource.codecId
            )
        }.toSet()
        val activeStatuses = getActiveTaskStatusCodes()
        val activeTaskIds = mDownloadTaskDao.queryTaskIdsByVideoPartAndStatuses(
            bvid = bvid,
            cid = cid,
            statuses = activeStatuses,
        )
        val hasSameSelection = activeTaskIds.any { activeTaskId ->
            val activeSelection = mDownloadDashDao.queryDashListByTaskEntityId(id = activeTaskId)
                .map { dash ->
                    DashSelectionKey(type = dash.type, dashId = dash.dashId, codecId = dash.codecId)
                }.toSet()
            activeSelection == requestedSelection
        }
        if (hasSameSelection) return@withTransaction null

        // 查询和整套记录写入共享事务，避免并发请求在检查后各自插入相同组合。
        val task = DownloadTaskEntity.createEntity(bvid = bvid, cid = cid)
        val taskId = mDownloadTaskDao.insert(downloadTask = task)
            .also { if (it == -1L) throw IllegalStateException("Invalid download task id") }
        mDownloadTaskDao.update(downloadTask = task.copy(id = taskId, groupId = taskId))
        resources.map {
            DownloadDashEntity(
                dashId = it.dashId,
                taskId = taskId,
                codecId = it.codecId,
                type = it.type,
                codecs = it.codecs,
                mimeType = it.mimeType
            )
        }.let { mDownloadDashDao.insertOrUpdate(dashList = it.toTypedArray()) }
        taskId
    }

    /** 使用稳定的流身份比较组合，媒体描述字段不参与任务去重。 */
    private data class DashSelectionKey(
        val type: Int,
        val dashId: Long,
        val codecId: Long,
    )

    suspend fun queryDashList(entity: DownloadTaskEntity) =
        mDownloadDashDao.queryDashListByTaskEntityId(entity.id)

    /**
     * @brief 为指定的任务登记资源
     * */
    suspend fun registerResource(
        id: Long = 0L,
        downloadTaskId: Long,
        resourceName: String,
        @DownloadResourceType downloadResourceType: Int,
        resourceFile: File,
        mimeType: String
    ): DownloadResourceEntity {
        val entity = DownloadResourceEntity(
            id = id,
            taskId = downloadTaskId,
            type = downloadResourceType,
            name = resourceName,
            mimeType = mimeType,
            storageSizeBytes = resourceFile.length(),
            creationTime = System.currentTimeMillis(),
            file = resourceFile.path
        )
        val id = mDownloadResourceDao.insert(entity)
        return entity.copy(id = id)
    }

    suspend fun registerResource(
        downloadTaskEntity: DownloadTaskEntity,
        downloadDashEntity: DownloadDashEntity,
    ): DownloadResourceEntity {
        val downloadResourceType = when (downloadDashEntity.type) {
            DashType.AUDIO -> DownloadResourceType.AUDIO
            DashType.VIDEO -> DownloadResourceType.VIDEO
            else -> throw IllegalArgumentException("Unknown download resource type")
        }
        val sourceFile = downloadDashEntity.getOutputFile()
        val resourceFile = prepareDownloadResourceFile(
            downloadTaskEntity = downloadTaskEntity,
            downloadResourceType = downloadResourceType,
            sourceFile = sourceFile,
            mimeType = downloadDashEntity.mimeType
        )
        val resourceName = if (isExternalResourceFileNameEnabled()) {
            resourceFile.nameWithoutExtension
        } else if (downloadDashEntity.type == DashType.AUDIO) {
            "AUDIO"
        } else {
            "VIDEO"
        }
        return registerResource(
            downloadTaskId = downloadTaskEntity.id,
            resourceName = resourceName,
            downloadResourceType = downloadResourceType,
            resourceFile = resourceFile,
            mimeType = downloadDashEntity.mimeType
        )
    }

    suspend fun buildMixedResourceOutputFile(
        downloadTaskEntity: DownloadTaskEntity,
        mimeType: String,
        fallbackBaseName: String
    ): File {
        if (!isExternalResourceFileNameEnabled()) {
            val suffix = MimeTypeUtils.getExtensionFromMimeType(mimeType) ?: "mkv"
            return File(CommonLibs.requireResourceWorkingDir(), "$fallbackBaseName.$suffix")
        }

        return buildExternalResourceFile(
            downloadTaskEntity = downloadTaskEntity,
            downloadResourceType = DownloadResourceType.MIXED,
            mimeType = mimeType,
            fallbackBaseName = fallbackBaseName
        )
    }

    fun getResourceNameForFile(
        @DownloadResourceType downloadResourceType: Int,
        resourceFile: File,
        fallbackName: String
    ): String {
        val isDownloadResourceType = when (downloadResourceType) {
            DownloadResourceType.AUDIO,
            DownloadResourceType.VIDEO,
            DownloadResourceType.MIXED -> true

            else -> false
        }
        return if (isExternalResourceFileNameEnabled() && isDownloadResourceType) {
            resourceFile.nameWithoutExtension
        } else {
            fallbackName
        }
    }

    private suspend fun prepareDownloadResourceFile(
        downloadTaskEntity: DownloadTaskEntity,
        @DownloadResourceType downloadResourceType: Int,
        sourceFile: File,
        mimeType: String
    ): File {
        if (!isExternalResourceFileNameEnabled()) return sourceFile

        val targetFile = buildExternalResourceFile(
            downloadTaskEntity = downloadTaskEntity,
            downloadResourceType = downloadResourceType,
            mimeType = mimeType,
            fallbackBaseName = sourceFile.nameWithoutExtension
        )
        if (sourceFile.absolutePath == targetFile.absolutePath || !sourceFile.exists()) {
            return sourceFile
        }
        moveFile(sourceFile, targetFile)
        return targetFile
    }

    private suspend fun buildExternalResourceFile(
        downloadTaskEntity: DownloadTaskEntity,
        @DownloadResourceType downloadResourceType: Int,
        mimeType: String,
        fallbackBaseName: String
    ): File {
        val fallbackSuffix = if (downloadResourceType == DownloadResourceType.MIXED) {
            "mkv"
        } else {
            "bin"
        }
        val suffix = MimeTypeUtils.getExtensionFromMimeType(mimeType) ?: fallbackSuffix
        return DownloadFileNameUtils.buildUniqueFile(
            directory = CommonLibs.requireResourceWorkingDir(),
            template = getTemplateForResourceType(downloadResourceType),
            context = getFileNameTemplateContext(downloadTaskEntity),
            extension = suffix,
            fallbackBaseName = fallbackBaseName
        )
    }

    private suspend fun getFileNameTemplateContext(
        downloadTaskEntity: DownloadTaskEntity
    ): DownloadFileNameUtils.TemplateContext {
        val details = mDownloadTaskDao.queryDownloadTaskDetailsByTaskId(downloadTaskEntity.id)
        return DownloadFileNameUtils.TemplateContext(
            videoName = details?.title ?: downloadTaskEntity.biliBvid,
            partName = details?.partTitle ?: downloadTaskEntity.biliCid.toString()
        )
    }

    private fun getTemplateForResourceType(
        @DownloadResourceType downloadResourceType: Int
    ) = when (downloadResourceType) {
        DownloadResourceType.AUDIO -> AppModel.audioResourceFileNameTemplate
        DownloadResourceType.VIDEO -> AppModel.videoResourceFileNameTemplate
        DownloadResourceType.MIXED -> AppModel.mixedResourceFileNameTemplate
        else -> DownloadFileNameUtils.DEFAULT_MIXED_TEMPLATE
    }

    private fun isExternalResourceFileNameEnabled(): Boolean {
        return AppModel.downloadPathMode != DownloadPathMode.INTERNAL
    }

    private fun moveFile(source: File, target: File) {
        target.parentFile?.mkdirs()
        if (source.renameTo(target)) return

        source.inputStream().use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        source.delete()
    }

    /**
     * 插入或更新资源实体
     */
    suspend fun updateOrInsertResource(
        entity: DownloadResourceEntity
    ): DownloadResourceEntity {
        val id = mDownloadResourceDao.insert(entity)
        return entity.copy(id = id)
    }

    /**
     * 按当前存储策略发布单个资源，并把每个可恢复检查点写回数据库。
     *
     * 内部存储模式下通常直接返回原记录；公共存储模式下会委托 [ResourceStorage]
     * 完成复制、MediaStore 登记及源文件清理。发布异常会转换为失败结果，便于任务进入
     * 可重试状态，而不是让下载服务因未捕获异常退出。
     *
     * @param entity 待检查或发布的资源记录。
     * @param forcePublish 是否忽略当前内部存储设置，继续恢复已经开始的发布流程。
     */
    suspend fun publishResourceIfNeeded(
        entity: DownloadResourceEntity,
        forcePublish: Boolean = false
    ): ResourcePublishResult {
        return try {
            val published = ResourceStorage.publishIfNeeded(entity, forcePublish) { checkpoint ->
                updateOrInsertResource(checkpoint)
            }
            ResourcePublishResult.Success(published)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Unable to publish resource ${entity.id}", e)
            ResourcePublishResult.Failure(
                resourceId = entity.id,
                reason = e.message ?: "Unknown publishing error",
                cause = e
            )
        }
    }

    /**
     * 发布指定任务下的全部资源，并分别收集成功项与失败项。
     *
     * 单个资源失败不会阻止其余资源继续处理，调用方应根据批量结果决定任务最终状态。
     *
     * @param taskId 下载任务的数据库主键。
     * @param forcePublish 是否强制完成已开始的发布流程。
     */
    suspend fun publishResourcesIfNeeded(
        taskId: Long,
        forcePublish: Boolean = false
    ): ResourcePublishBatchResult {
        val publishedResources = mutableListOf<DownloadResourceEntity>()
        val failures = mutableListOf<ResourcePublishResult.Failure>()
        val dashTypes =
            mDownloadDashDao.queryDashListByTaskEntityId(id = taskId).map { it.type }.toSet()
        queryResourcesByTaskId(taskId = taskId).forEach { resource ->
            when (val result =
                publishResourceIfNeeded(entity = resource, forcePublish = forcePublish)) {
                is ResourcePublishResult.Success -> publishedResources += result.resource
                is ResourcePublishResult.Failure -> failures += result
            }
        }
        return ResourcePublishBatchResult(
            publishedResources = publishedResources,
            failures = failures,
            dashTypes = dashTypes
        )
    }

    /**
     * @brief 删除下载任务及其相关联的记录，同时删除关联的文件和目录
     */
    suspend fun deleteDownloadTask(taskId: Long): Boolean {
        var success = CommonLibs.requireDownloadCacheDir(taskId).deleteRecursively()
        queryResourcesByTaskId(taskId).forEach { resource ->
            if (!ResourceStorage.delete(resource)) success = false
        }
        mDownloadDashDao.queryDashListByTaskEntityId(taskId).forEach { dash ->
            if (!ResourceStorage.deleteFile(dash.getOutputFile(), dash.mimeType)) success = false
            if (!ResourceStorage.deleteFile(dash.getLegacyOutputFile(), dash.mimeType)) {
                success = false
            }
        }
        if (!success) return false

        mDownloadTaskDao.deleteTaskByTaskId(taskId)
        mDownloadDashDao.deleteTaskByTaskId(taskId)
        mDownloadResourceDao.deleteTaskByTaskId(taskId)
        return true
    }

    /**
     * 删除某个任务所有合成类型的资源
     */
    suspend fun deleteDownloadTaskMixedResource(taskId: Long): Boolean {
        var success = true
        mDownloadResourceDao.queryResourceByTaskIdAndResourceType(
            taskId, DownloadResourceType.MIXED
        ).forEach { resource ->
            if (ResourceStorage.delete(resource)) {
                mDownloadResourceDao.deleteById(resource.id)
            } else {
                success = false
            }
        }
        return success
    }

    /**
     * 删除某个任务的音频和视频源文件及其资源记录
     */
    suspend fun deleteDownloadTaskSourceResources(taskId: Long): Boolean {
        var success = true
        listOf(DownloadResourceType.VIDEO, DownloadResourceType.AUDIO).forEach { type ->
            mDownloadResourceDao.queryResourceByTaskIdAndResourceType(taskId, type)
                .forEach { resource ->
                    if (ResourceStorage.delete(resource)) {
                        mDownloadResourceDao.deleteById(resource.id)
                    } else {
                        success = false
                    }
                }
        }
        return success
    }

    /**
     * @brief 查询下载任务详情集LiveData，返回的信息包含此任务信息以及视频等相关信息
     */
    fun queryDownloadTasksDetailsLiveData(status: List<TaskStatus>) = run {
        mDownloadTaskDao.queryDownloadTasksDetailsLiveData(*status.map { it.code }.toIntArray())
    }

    /**
     * @brief 查询下载任务详情集LiveData，返回的信息包含此任务信息以及视频等相关信息
     */
    suspend fun queryDownloadTasksDetails(status: List<TaskStatus>) = run {
        mDownloadTaskDao.queryDownloadTasksDetails(*status.map { it.code }.toIntArray())
    }

    /**
     * @brief 根据下载任务组ID获取下载任务实体实例
     */
    suspend fun getDownloadTaskByGroupId(groupId: Long) = run {
        mDownloadTaskDao.getDownloadTaskByGroupId(groupId)
    }

    /**
     * @brief 根据下载任务实体id获取下载详情信息LiveData, 包含此任务信息以及视频等相关信息
     */
    fun queryDownloadTaskDetailByTaskId(entityId: Long) = run {
        mDownloadTaskDao.queryDownloadTaskDetailByTaskId(entityId)
    }

    /**
     * @brief 根据下载任务实体id查询和此任务有关的资源
     */
    fun queryResourcesLiveDataByTaskId(entityId: Long) = run {
        mDownloadResourceDao.queryResourcesLiveDataByTaskId(entityId)
    }

    /**
     * @brief 根据下载任务实体id查询和此任务有关的资源（LiveData）
     */
    private suspend fun queryResourcesByTaskId(taskId: Long) = run {
        mDownloadResourceDao.queryResourcesByTaskId(taskId)
    }

    /**
     * @brief 根据资源id获取资源记录实例
     */
    fun queryResourceLiveDataById(resourceId: Long) = run {
        mDownloadResourceDao.queryResourceLiveDataById(resourceId)
    }

    /**
     * @brief 根据资源id删除某个资源
     */
    suspend fun deleteResource(resource: DownloadResourceEntity): Boolean {
        if (!ResourceStorage.delete(resource)) return false
        mDownloadResourceDao.deleteById(resource.id)
        return true
    }

    /**
     * @brief 查询相关状态的任务实体集
     */
    suspend fun queryDownloadTaskDetailByTaskId(vararg statuses: TaskStatus) = run {
        mDownloadTaskDao.queryDownloadTask(*(statuses.map { it.code }.toIntArray()))
    }

    /**
     * @brief 根据下载任务的实体id取得此任务的实体实例
     */
    suspend fun getDownloadTaskByTaskId(id: Long) = run {
        mDownloadTaskDao.getDownloadTaskByTaskId(id)
    }

    suspend fun queryResourcesForExport(taskId: Long) = run {
        mDownloadResourceDao.queryResourcesByTaskId(taskId)
    }
}
