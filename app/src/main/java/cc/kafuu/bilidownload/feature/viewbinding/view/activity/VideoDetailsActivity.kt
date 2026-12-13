package cc.kafuu.bilidownload.feature.viewbinding.view.activity

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.addCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import cc.kafuu.bilidownload.BR
import cc.kafuu.bilidownload.R
import cc.kafuu.bilidownload.common.download.BatchDownloadResolver
import cc.kafuu.bilidownload.common.CommonLibs
import cc.kafuu.bilidownload.common.adapter.VideoPartRVAdapter
import cc.kafuu.bilidownload.common.core.viewbinding.CoreActivity
import cc.kafuu.bilidownload.common.ext.getSerializableByClass
import cc.kafuu.bilidownload.common.model.ResultWrapper
import cc.kafuu.bilidownload.common.model.action.ViewAction
import cc.kafuu.bilidownload.common.model.action.popmessage.ToastMessageAction
import cc.kafuu.bilidownload.common.model.bili.BiliMediaModel
import cc.kafuu.bilidownload.common.model.bili.BiliVideoModel
import cc.kafuu.bilidownload.common.model.bili.BiliVideoPartModel
import cc.kafuu.bilidownload.common.model.bili.VideoStats
import cc.kafuu.bilidownload.common.network.model.BiliXmlDanmaku
import cc.kafuu.bilidownload.common.network.model.BccSubtitle
import cc.kafuu.bilidownload.common.utils.FileUtils
import cc.kafuu.bilidownload.databinding.ActivityVideoDetailsBinding
import cc.kafuu.bilidownload.feature.viewbinding.view.dialog.BiliPartDialog
import cc.kafuu.bilidownload.feature.viewbinding.view.dialog.ConfirmDialog
import cc.kafuu.bilidownload.feature.viewbinding.viewmodel.activity.VideoDetailsViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

class VideoDetailsActivity : CoreActivity<ActivityVideoDetailsBinding, VideoDetailsViewModel>(
    VideoDetailsViewModel::class.java,
    R.layout.activity_video_details,
    BR.viewModel
) {
    companion object {
        private const val TAG = "VideoDetailsActivity"

        private const val KEY_OBJECT_TYPE = "object_type"
        private const val KEY_OBJECT_INSTANCE = "object_instance"
        private const val KEY_VIDEO_STATS = "video_stats"

        /** 携带列表当前显示的统计快照，详情请求返回前即可展示。 */
        fun buildIntent(video: BiliVideoModel, stats: VideoStats = video.stats) = Intent().apply {
            putExtra(KEY_OBJECT_TYPE, BiliVideoModel::class.simpleName)
            putExtra(KEY_OBJECT_INSTANCE, video)
            putExtra(KEY_VIDEO_STATS, stats)
        }

        fun buildIntent(media: BiliMediaModel) = Intent().apply {
            putExtra(KEY_OBJECT_TYPE, BiliMediaModel::class.simpleName)
            putExtra(KEY_OBJECT_INSTANCE, media)
        }
    }

    // 临时保存弹幕数据，用于在用户选择文件后导出
    private var mPendingDanmakuList: List<BiliXmlDanmaku>? = null

    // 临时保存字幕数据，用于在用户选择文件后导出
    private var mPendingBccSubtitle: BccSubtitle? = null

    private lateinit var mSaveCoverLauncher: ActivityResultLauncher<Intent>
    private lateinit var mSaveDanmakuLauncher: ActivityResultLauncher<Intent>
    private lateinit var mSaveSubtitleLauncher: ActivityResultLauncher<Intent>
    private lateinit var mSaveNotesLauncher: ActivityResultLauncher<Intent>

    private var mBatchDialogJob: Job? = null

    private var mPendingCoverUrl: String? = null
    private var mPendingFileName: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this) {
            if (!mViewModel.onBack()) finish()
        }
        initSaveCoverLauncher()
        initSaveDanmakuLauncher()
        initSaveSubtitleLauncher()
        initSaveNotesLauncher()
    }

    override fun initViews() {
        setImmersionStatusBar()
        if (!doInitData()) {
            mViewModel.finishActivity()
            return
        }
        mViewModel.videoStatsLiveData.observe(this) { stats ->
            mViewDataBinding.videoStats.render(stats ?: VideoStats())
        }
        initList()
        observePartBatch()
        mViewModel.loadingVideoPartLiveData.observe(this) { part ->
            onItemLoadingStatusChanged(
                part ?: mViewModel.selectedVideoPartLiveData.value ?: return@observe
            )
            mViewModel.biliVideoPageListLiveData.value.orEmpty()
                .filter { mViewModel.partSelectionLiveData.value?.isSelected(it) == true }.forEach {
                    onItemLoadingStatusChanged(it)
                }
        }
    }

    /** 根据可重放状态渲染操作栏，并用当前宿主显示规格弹窗。 */
    private fun observePartBatch() {
        mViewModel.partSelectionLiveData.observe(this) { state ->
            mViewDataBinding.tvPartSelectionCount.text = getString(
                R.string.text_part_selection_count, state.selectedIds.size, state.availableIds.size,
            )
            mViewDataBinding.btnPartSelectAll.setText(
                if (state.allSelected) R.string.text_deselect_all else R.string.text_select_all,
            )
        }
        mViewModel.batchProgressLiveData.observe(this) { progress ->
            mViewDataBinding.btnCancelPartSelection.setText(
                if (progress == null) R.string.text_cancel else R.string.text_stop_adding_tasks,
            )
            if (progress != null) {
                mViewDataBinding.tvPartBatchProgress.text = getString(
                    R.string.text_part_batch_progress, progress.processedCount,
                    progress.total, progress.addedCount, progress.skippedCount,
                )
            }
        }
        // 销毁宿主或清除请求时关闭旧弹窗；新宿主仍可重放同一请求。
        mViewModel.batchStreamRequestLiveData.observe(this) { request ->
            mBatchDialogJob?.cancel()
            mBatchDialogJob = request?.let { lifecycleScope.launch { showBatchStreams(it) } }
        }
    }

    /** 弹窗仅归当前 Activity 所有，结果按请求 ID 回传以防旧回调污染新批次。 */
    private suspend fun showBatchStreams(request: VideoDetailsViewModel.BatchStreamRequest) {
        val dialog = BiliPartDialog.buildDialog(
            request.request.partTitle ?: getString(R.string.text_select_the_resource_to_download),
            request.request.dash.video, request.request.dash.getAllAudio(),
        )
        try {
            val result = dialog.showAndWaitResult(
                this, "DetailBatchStreams_${request.id}", waitWhenInvisible = true,
            )
            val streams = (result as? ResultWrapper.Success)?.value?.let {
                BatchDownloadResolver.StreamSelection(it.videoStream, it.audioStream)
            }
            mViewModel.onBatchStreamsSelected(request.id, streams)
        } finally {
            dialog.dismissAllowingStateLoss()
        }
    }

    private fun initSaveCoverLauncher() {
        val contracts = ActivityResultContracts.StartActivityForResult()
        mSaveCoverLauncher = registerForActivityResult(contracts) {
            if (it.resultCode == RESULT_OK && it.data != null) {
                val uri = it.data?.data ?: return@registerForActivityResult
                lifecycleScope.launch { saveCoverToUri(uri) }
            }
        }
    }

    private fun initSaveDanmakuLauncher() {
        val contracts = ActivityResultContracts.StartActivityForResult()
        mSaveDanmakuLauncher = registerForActivityResult(contracts) {
            if (it.resultCode == RESULT_OK && it.data != null) {
                val uri = it.data?.data ?: return@registerForActivityResult
                val danmakuList = mPendingDanmakuList
                if (danmakuList != null) {
                    lifecycleScope.launch {
                        mViewModel.exportDanmakuToUri(uri, danmakuList)
                    }
                }
                // 清理临时数据
                mPendingDanmakuList = null
            }
        }
    }

    private fun initSaveSubtitleLauncher() {
        val contracts = ActivityResultContracts.StartActivityForResult()
        mSaveSubtitleLauncher = registerForActivityResult(contracts) {
            if (it.resultCode == RESULT_OK && it.data != null) {
                val uri = it.data?.data ?: return@registerForActivityResult
                val bccSubtitle = mPendingBccSubtitle
                if (bccSubtitle != null) {
                    lifecycleScope.launch {
                        mViewModel.exportSubtitleToUri(uri, bccSubtitle)
                    }
                }
                // 清理临时数据
                mPendingBccSubtitle = null
            }
        }
    }

    /** 重建时先按原顺序注册启动器，选择器在前台时只接收原请求的结果。 */
    private fun initSaveNotesLauncher() {
        mSaveNotesLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                mViewModel.finishNotesExport(
                    uri = result.data?.data,
                    cancelled = result.resultCode != RESULT_OK
                )
            }
        mViewModel.notesConfirmation.observe(this) { part ->
            if (part == null) return@observe
            lifecycleScope.launch {
                val confirmed =
                    confirmNotes(message = getString(R.string.generate_notes_confirm_message))
                mViewModel.onNotesConfirmed(part = part, confirmed = confirmed)
            }
        }
        mViewModel.pendingNotes.observe(this) { request ->
            if (request == null || request.choosingDestination) return@observe
            lifecycleScope.launch { onExportNotes(request = request) }
        }
    }

    private fun doInitData() = when (intent.getStringExtra(KEY_OBJECT_TYPE)) {
        BiliVideoModel::class.simpleName -> {
            val video = intent.getSerializableByClass<BiliVideoModel>(KEY_OBJECT_INSTANCE)!!
            mViewModel.initData(
                video,
                intent.getSerializableByClass<VideoStats>(KEY_VIDEO_STATS) ?: video.stats,
            )
            true
        }

        BiliMediaModel::class.simpleName -> {
            mViewModel.initData(
                intent.getSerializableByClass<BiliMediaModel>(KEY_OBJECT_INSTANCE)!!
            )
            true
        }

        else -> false
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun initList() {
        mViewDataBinding.rvParts.apply {
            adapter = VideoPartRVAdapter(mViewModel, this@VideoDetailsActivity)
            layoutManager = LinearLayoutManager(this@VideoDetailsActivity)
        }
        mViewModel.latestChangeIndexLiveData.observe(this) {
            if (it < 0) {
                mViewDataBinding.rvParts.adapter?.notifyDataSetChanged()
            } else {
                mViewDataBinding.rvParts.adapter?.notifyItemChanged(it)
            }
        }
    }

    private fun onItemLoadingStatusChanged(part: BiliVideoPartModel) {
        mViewDataBinding.rvParts.adapter?.notifyItemChanged(
            mViewModel.biliVideoPageListLiveData.value?.indexOf(part) ?: return
        )
    }

    override fun onViewAction(action: ViewAction) = when (action) {
        is VideoDetailsViewModel.Companion.ExportDanmakuAction -> {
            onExportDanmaku(action)
        }

        is VideoDetailsViewModel.Companion.SaveCoverAction -> {
            onSaveCover(action)
        }

        is VideoDetailsViewModel.Companion.ShowSaveCoverConfirmAction -> {
            onShowSaveCoverConfirm(action)
        }

        is VideoDetailsViewModel.Companion.ShowDownloadDanmakuConfirmAction -> {
            onShowDownloadDanmakuConfirm(action)
        }

        is VideoDetailsViewModel.Companion.ShowDownloadSubtitleConfirmAction -> {
            onShowDownloadSubtitleConfirm(action)
        }

        is VideoDetailsViewModel.Companion.ExportSubtitleAction -> {
            onExportSubtitle(action)
        }

        else -> super.onViewAction(action)
    }

    private fun onExportDanmaku(action: VideoDetailsViewModel.Companion.ExportDanmakuAction) {
        // 保存弹幕数据
        mPendingDanmakuList = action.danmakuList
        // 创建文件选择Intent
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, "${System.currentTimeMillis()}.csv")
        }
        // 启动文件选择
        mSaveDanmakuLauncher.launch(intent)
    }

    private fun onExportSubtitle(action: VideoDetailsViewModel.Companion.ExportSubtitleAction) {
        // 保存字幕数据
        mPendingBccSubtitle = action.bccSubtitle
        // 创建文件选择Intent
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // SRT subtitle mime type
            type = "application/x-subrip"
            putExtra(Intent.EXTRA_TITLE, "${System.currentTimeMillis()}.srt")
        }
        // 启动文件选择
        mSaveSubtitleLauncher.launch(intent)
    }

    /** 警告在系统选择器之前交付，用户可放弃只有字幕或部分截图缺失的笔记。 */
    private suspend fun onExportNotes(request: VideoDetailsViewModel.PendingNotes) {
        val warnings = buildList {
            if (request.durationMismatch) add(getString(R.string.notes_duration_mismatch_message))
            if (request.imageCount == 0) {
                add(getString(R.string.notes_no_frames))
            } else if (request.failedFrameCount > 0) {
                add(getString(R.string.notes_partial_frames, request.failedFrameCount))
            }
        }
        if (warnings.isNotEmpty() && !confirmNotes(message = warnings.joinToString("\n"))) {
            if (mViewModel.pendingNotes.value == request) {
                mViewModel.finishNotesExport(uri = null, cancelled = true)
            }
            return
        }

        // 先保存选择器在途状态，避免 Activity 重建后再次发出相同的创建请求。
        if (!mViewModel.beginNotesExport(request = request)) return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
            putExtra(Intent.EXTRA_TITLE, request.fileName)
        }
        try {
            mSaveNotesLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            mViewModel.finishNotesExport(uri = null, cancelled = false)
        } catch (_: SecurityException) {
            mViewModel.finishNotesExport(uri = null, cancelled = false)
        }
    }

    private suspend fun confirmNotes(message: String): Boolean {
        val dialog = ConfirmDialog.buildDialog(
            title = getString(R.string.text_generate_notes),
            message = message,
            leftButtonText = getString(R.string.text_cancel),
            rightButtonText = getString(R.string.text_confirm)
        )
        val result = dialog.showAndWaitResult(lifecycleOwner = this, waitWhenInvisible = true)
        return result is ResultWrapper.Success && result.value
    }

    private fun onShowSaveCoverConfirm(action: VideoDetailsViewModel.Companion.ShowSaveCoverConfirmAction) {
        lifecycleScope.launch {
            val result = ConfirmDialog.buildDialog(
                CommonLibs.getString(R.string.text_save_cover),
                CommonLibs.getString(R.string.save_cover_confirm_message),
                CommonLibs.getString(R.string.text_cancel),
                CommonLibs.getString(R.string.text_confirm)
            ).showAndWaitResult(this@VideoDetailsActivity)
            if (result is ResultWrapper.Success && result.value) {
                mViewModel.confirmSaveCover(action.coverUrl, action.bvid)
            }
        }
    }

    private fun onShowDownloadDanmakuConfirm(
        action: VideoDetailsViewModel.Companion.ShowDownloadDanmakuConfirmAction
    ) {
        lifecycleScope.launch {
            val result = ConfirmDialog.buildDialog(
                CommonLibs.getString(R.string.text_download_danmaku),
                CommonLibs.getString(R.string.download_danmaku_confirm_message),
                CommonLibs.getString(R.string.text_cancel),
                CommonLibs.getString(R.string.text_confirm)
            ).showAndWaitResult(this@VideoDetailsActivity)
            if (result is ResultWrapper.Success && result.value) {
                mViewModel.confirmDownloadDanmaku(action.part)
            }
        }
    }

    private fun onShowDownloadSubtitleConfirm(
        action: VideoDetailsViewModel.Companion.ShowDownloadSubtitleConfirmAction
    ) {
        lifecycleScope.launch {
            val result = ConfirmDialog.buildDialog(
                CommonLibs.getString(R.string.text_download_subtitle),
                CommonLibs.getString(R.string.download_subtitle_confirm_message),
                CommonLibs.getString(R.string.text_cancel),
                CommonLibs.getString(R.string.text_confirm)
            ).showAndWaitResult(this@VideoDetailsActivity)
            if (result is ResultWrapper.Success && result.value) {
                mViewModel.confirmDownloadSubtitle(action.part)
            }
        }
    }

    private fun onSaveCover(action: VideoDetailsViewModel.Companion.SaveCoverAction) {
        mPendingCoverUrl = action.coverUrl
        mPendingFileName = action.fileName

        // 从文件名中提取扩展名，确定MIME类型
        val extension = action.fileName.substringAfterLast('.', "jpg")
        val mimeType = when (extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }

        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            putExtra(Intent.EXTRA_TITLE, action.fileName)
        }
        mSaveCoverLauncher.launch(intent)
    }

    private suspend fun saveCoverToUri(uri: Uri) {
        val coverUrl = mPendingCoverUrl ?: return
        val fileName = mPendingFileName ?: return

        // 创建临时文件
        val tempFile =
            File(CommonLibs.requireContext().cacheDir, "cover_${System.currentTimeMillis()}.tmp")

        try {
            // 下载图片到临时文件
            val success = FileUtils.downloadImageToFile(coverUrl, tempFile)
            if (!success) {
                mViewModel.popMessage(
                    ToastMessageAction(CommonLibs.getString(R.string.save_cover_failed_message))
                )
                return
            }

            // 将临时文件写入到用户选择的URI
            val writeSuccess = FileUtils.writeFileToUri(CommonLibs.requireContext(), uri, tempFile)
            if (writeSuccess) {
                mViewModel.popMessage(
                    ToastMessageAction(CommonLibs.getString(R.string.save_cover_success_message))
                )
            } else {
                mViewModel.popMessage(
                    ToastMessageAction(CommonLibs.getString(R.string.save_cover_failed_message))
                )
            }
        } finally {
            // 清理临时文件
            tempFile.delete()
            mPendingCoverUrl = null
            mPendingFileName = null
        }
    }
}
