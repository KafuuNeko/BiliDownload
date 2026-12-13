package cc.kafuu.bilidownload.common.room.dao

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import cc.kafuu.bilidownload.common.room.dto.DownloadTaskWithVideoDetails
import cc.kafuu.bilidownload.common.room.entity.DownloadTaskEntity

// 准备阶段断网时尚无详情行。列表、失败重试和详情页都以原任务为准，联网后自动显示补齐的标题。
private const val TASK_DETAILS = """
    SELECT task.id, task.groupId, task.status, task.biliBvid, task.biliCid, task.createTime,
           COALESCE(video.title, task.biliBvid) AS title,
           COALESCE(video.description, '') AS description, COALESCE(video.cover, '') AS cover,
           COALESCE(part.partTitle, CAST(task.biliCid AS TEXT)) AS partTitle
    FROM DownloadTask task
    LEFT JOIN BiliVideoMain video ON task.biliBvid = video.biliBvid
    LEFT JOIN BiliVideoPart part ON task.biliBvid = part.biliBvid AND task.biliCid = part.biliCid
"""

@Dao
interface DownloadTaskDao {
    @Insert
    suspend fun insert(downloadTask: DownloadTaskEntity): Long

    @Update
    suspend fun update(downloadTask: DownloadTaskEntity)

    @Delete
    suspend fun delete(downloadTask: DownloadTaskEntity)

    @Query("DELETE FROM DownloadTask WHERE id = :taskEntityId")
    suspend fun deleteTaskByTaskId(taskEntityId: Long)

    @Query("SELECT * FROM DownloadTask WHERE status IN (:statuses)")
    suspend fun queryDownloadTask(vararg statuses: Int): List<DownloadTaskEntity>

    @Query(TASK_DETAILS + " WHERE task.status IN (:statuses) ORDER BY task.id DESC")
    fun queryDownloadTasksDetailsLiveData(vararg statuses: Int): LiveData<List<DownloadTaskWithVideoDetails>>

    @Query(TASK_DETAILS + " WHERE task.status IN (:statuses) ORDER BY task.id DESC")
    suspend fun queryDownloadTasksDetails(vararg statuses: Int): List<DownloadTaskWithVideoDetails>

    @Query(TASK_DETAILS + " WHERE task.id = :entityId")
    fun queryDownloadTaskDetailByTaskId(entityId: Long): LiveData<DownloadTaskWithVideoDetails>

    @Query(TASK_DETAILS + " WHERE task.id = :entityId")
    suspend fun queryDownloadTaskDetailsByTaskId(entityId: Long): DownloadTaskWithVideoDetails?

    @Query("SELECT * FROM DownloadTask WHERE id = :id")
    suspend fun getDownloadTaskByTaskId(id: Long): DownloadTaskEntity?

    @Query("SELECT * FROM DownloadTask WHERE groupId = :groupId")
    suspend fun getDownloadTaskByGroupId(groupId: Long): DownloadTaskEntity?

    /** 查询分集的指定状态任务，由 Repository 在同一事务内继续比较完整 DASH 组合。 */
    @Query(
        """
        SELECT id FROM DownloadTask
        WHERE biliBvid = :bvid AND biliCid = :cid AND status IN (:statuses)
        """
    )
    suspend fun queryTaskIdsByVideoPartAndStatuses(
        bvid: String,
        cid: Long,
        vararg statuses: Int
    ): List<Long>

    @Query("DELETE FROM DownloadTask")
    suspend fun deleteAll()
}
