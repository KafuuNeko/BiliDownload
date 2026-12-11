package cc.kafuu.bilidownload.feature.viewbinding.view.common

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.viewpager2.widget.ViewPager2
import kotlin.math.abs

/**
 * 为内部的 [ViewPager2] 提供手势方向判定，避免纵向为主的斜划误触发左右翻页。
 *
 * - 横向位移大于纵向位移：保持翻页开启。
 * - 其余情况（含横纵位移相等）：本次手势禁用翻页，交给页面内的纵向列表滚动。
 * - 手指抬起或手势取消后恢复翻页。
 *
 * 容器自身不消费也不拦截事件，只调整 [ViewPager2.isUserInputEnabled]，
 * 因此 [ViewPager2] 必须是它的直接子控件，否则方向锁不会生效。
 */
class DirectionLockLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var decided = false

    private val pager: ViewPager2?
        get() = (0 until childCount).firstNotNullOfOrNull { getChildAt(it) as? ViewPager2 }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                decided = false
                pager?.isUserInputEnabled = true
            }

            MotionEvent.ACTION_MOVE -> if (!decided) {
                val dx = abs(ev.x - downX)
                val dy = abs(ev.y - downY)
                if (maxOf(dx, dy) > touchSlop) {
                    decided = true
                    pager?.isUserInputEnabled = dx > dy
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                decided = false
                pager?.isUserInputEnabled = true
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}
