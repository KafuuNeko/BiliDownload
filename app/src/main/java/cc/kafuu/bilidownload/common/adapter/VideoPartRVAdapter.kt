package cc.kafuu.bilidownload.common.adapter

import android.content.Context
import android.view.ViewGroup
import androidx.lifecycle.findViewTreeLifecycleOwner
import cc.kafuu.bilidownload.common.adapter.holder.ItemPartVideoHolder
import cc.kafuu.bilidownload.common.core.viewbinding.CoreRVAdapter
import cc.kafuu.bilidownload.common.core.viewbinding.CoreRVHolder
import cc.kafuu.bilidownload.feature.viewbinding.viewmodel.activity.VideoDetailsViewModel

class VideoPartRVAdapter(viewModel: VideoDetailsViewModel, context: Context) :
    CoreRVAdapter<VideoDetailsViewModel>(viewModel, context) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CoreRVHolder<*> {
        // 分集行需要实时响应笔记生成和取消，不能依赖下一次滚动触发重新绑定。
        return ItemPartVideoHolder(parent = parent).apply {
            binding.lifecycleOwner = parent.findViewTreeLifecycleOwner()
        }
    }
}
