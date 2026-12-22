package com.battery.analysis.ui

import kotlin.math.abs

/**
 * 底部导航栏滚动联动显隐动作枚举。
 */
enum class BottomNavVisibilityAction {
    /** 保持当前底部导航栏显隐状态不变 */
    NONE,

    /** 恢复显示底部导航栏 */
    SHOW,

    /** 平滑隐藏底部导航栏 */
    HIDE
}

/**
 * 底部导航栏滚动联动状态控制器。
 *
 * 综合处理 `AppBarLayout` 折叠偏移、`RecyclerView` 滚动增量以及短列表触底时的竖向主导手势，
 * 解决少量条目页面短距离/慢速上滑时底部导航栏无法隐藏、以及静止重排重复回调误弹底栏的问题。
 *
 * @param scrollThresholdPx 触发底栏显隐所需的累计滚动位移阈值（单位：像素，内部确保至少为 1）
 * @param touchThresholdPx 短列表兜底手势触发底栏显隐所需的竖向位移阈值（单位：像素，内部确保至少为 1）
 * @param verticalDominanceRatio 判定为竖向主导手势时，竖向位移相对横向位移的最小比例系数
 */
class BottomNavScrollVisibilityController(
    scrollThresholdPx: Int,
    touchThresholdPx: Int,
    private val verticalDominanceRatio: Float = 1.2f
) {
    /** 生效的累计滚动位移阈值（像素） */
    private val effectiveScrollThresholdPx: Int = scrollThresholdPx.coerceAtLeast(1)

    /** 生效的触摸兜底竖向位移阈值（像素） */
    private val effectiveTouchThresholdPx: Int = touchThresholdPx.coerceAtLeast(1)

    /** 上一次记录的 AppBarLayout 垂直偏移量 */
    private var lastAppBarOffset: Int = 0

    /** 是否已接收到至少一次 AppBarLayout 垂直偏移回调 */
    private var hasAppBarOffset: Boolean = false

    /** 当前连续同方向的累计滚动增量（正值表示内容上滑查看下方，负值表示下滑回顶） */
    private var accumulatedScrollDelta: Int = 0

    /** 当前是否正在跟踪单指竖向拖动锚点 */
    private var isTrackingTouch: Boolean = false

    /** 当前手势锚点的屏幕绝对 X 坐标 */
    private var touchAnchorX: Float = 0f

    /** 当前手势锚点的屏幕绝对 Y 坐标 */
    private var touchAnchorY: Float = 0f

    /**
     * 重置控制器内部状态，在模式切换或视图销毁时调用。
     *
     * @param initialAppBarOffset 重置时的初始 AppBarLayout 垂直偏移量
     */
    fun reset(initialAppBarOffset: Int = 0) {
        hasAppBarOffset = false
        lastAppBarOffset = initialAppBarOffset
        accumulatedScrollDelta = 0
        isTrackingTouch = false
        touchAnchorX = 0f
        touchAnchorY = 0f
    }

    /**
     * 列表停止滚动时清理未达阈值的残余累计偏移量，防止下一次轻触被历史残值误触发。
     */
    fun onScrollIdle() {
        accumulatedScrollDelta = 0
    }

    /**
     * 处理 AppBarLayout 垂直偏移变化事件，在标题栏折叠/展开阶段同步联动底部导航栏显隐。
     *
     * @param verticalOffset 当前 AppBarLayout 垂直偏移量（0 为完全展开，负值为折叠）
     * @param isInteractiveMode 是否处于允许联动隐藏底栏的交互模式（如耗电统计页）
     * @param canRecyclerScrollUp 内部 RecyclerView 当前是否仍可向上回滚
     * @return 计算得到的底部导航栏显隐动作 [BottomNavVisibilityAction]
     */
    fun onAppBarOffsetChanged(
        verticalOffset: Int,
        isInteractiveMode: Boolean,
        canRecyclerScrollUp: Boolean
    ): BottomNavVisibilityAction {
        if (!isInteractiveMode) {
            lastAppBarOffset = verticalOffset
            hasAppBarOffset = true
            accumulatedScrollDelta = 0
            return BottomNavVisibilityAction.NONE
        }

        if (!hasAppBarOffset) {
            lastAppBarOffset = verticalOffset
            hasAppBarOffset = true
            return BottomNavVisibilityAction.NONE
        }

        val prevOffset = lastAppBarOffset
        val deltaOffset = verticalOffset - prevOffset
        lastAppBarOffset = verticalOffset

        if (deltaOffset == 0) {
            return BottomNavVisibilityAction.NONE
        }

        if (verticalOffset == 0 && prevOffset < 0 && !canRecyclerScrollUp) {
            accumulatedScrollDelta = 0
            return BottomNavVisibilityAction.SHOW
        }

        // AppBar 向上折叠时 deltaOffset 为负，取反后与 RecyclerView 上滑 dy > 0 保持同向
        return accumulateScrollDelta(-deltaOffset)
    }

    /**
     * 处理 RecyclerView 滚动增量事件，采用同向累计阈值兼容高刷新率屏幕的短距离慢速滑动。
     *
     * @param dy 本帧垂直滚动增量（正值表示向上滑动查看下方，负值表示向下滚动回顶）
     * @param isInteractiveMode 是否处于允许联动隐藏底栏的交互模式（如耗电统计页）
     * @param appBarVerticalOffset 当前 AppBarLayout 垂直偏移量
     * @param canRecyclerScrollUp 内部 RecyclerView 当前是否仍可向上回滚
     * @return 计算得到的底部导航栏显隐动作 [BottomNavVisibilityAction]
     */
    fun onRecyclerScrolled(
        dy: Int,
        isInteractiveMode: Boolean,
        appBarVerticalOffset: Int,
        canRecyclerScrollUp: Boolean
    ): BottomNavVisibilityAction {
        if (!isInteractiveMode) {
            accumulatedScrollDelta = 0
            return BottomNavVisibilityAction.NONE
        }

        if (dy == 0) {
            return BottomNavVisibilityAction.NONE
        }

        if (dy < 0 && !canRecyclerScrollUp && appBarVerticalOffset == 0) {
            accumulatedScrollDelta = 0
            return BottomNavVisibilityAction.SHOW
        }

        return accumulateScrollDelta(dy)
    }

    /**
     * 记录单指按下时的触摸起点锚点，多指或非交互模式下关闭手势跟踪。
     *
     * @param rawX 按下点相对屏幕的 X 坐标
     * @param rawY 按下点相对屏幕的 Y 坐标
     * @param pointerCount 当前触点数量
     * @param isInteractiveMode 是否处于允许联动隐藏底栏的交互模式
     */
    fun onTouchDown(
        rawX: Float,
        rawY: Float,
        pointerCount: Int,
        isInteractiveMode: Boolean
    ) {
        if (!isInteractiveMode || pointerCount > 1) {
            isTrackingTouch = false
            return
        }
        isTrackingTouch = true
        touchAnchorX = rawX
        touchAnchorY = rawY
    }

    /**
     * 处理手指移动事件，作为短列表触底无法继续滚动时的竖向主导手势兜底。
     *
     * @param rawX 当前触点相对屏幕的 X 坐标
     * @param rawY 当前触点相对屏幕的 Y 坐标
     * @param pointerCount 当前触点数量
     * @param isInteractiveMode 是否处于允许联动隐藏底栏的交互模式
     * @return 计算得到的底部导航栏显隐动作 [BottomNavVisibilityAction]
     */
    fun onTouchMove(
        rawX: Float,
        rawY: Float,
        pointerCount: Int,
        isInteractiveMode: Boolean
    ): BottomNavVisibilityAction {
        if (!isInteractiveMode || pointerCount > 1) {
            isTrackingTouch = false
            return BottomNavVisibilityAction.NONE
        }

        if (!isTrackingTouch) {
            isTrackingTouch = true
            touchAnchorX = rawX
            touchAnchorY = rawY
            return BottomNavVisibilityAction.NONE
        }

        val dx = rawX - touchAnchorX
        val dy = rawY - touchAnchorY
        val absDx = abs(dx)
        val absDy = abs(dy)

        if (absDy >= effectiveTouchThresholdPx && absDy >= absDx * verticalDominanceRatio) {
            touchAnchorX = rawX
            touchAnchorY = rawY
            accumulatedScrollDelta = 0
            return if (dy < 0f) {
                BottomNavVisibilityAction.HIDE
            } else {
                BottomNavVisibilityAction.SHOW
            }
        }

        return BottomNavVisibilityAction.NONE
    }

    /**
     * 结束当前触摸手势跟踪，在抬手、取消或切换为多指操作时调用。
     */
    fun onTouchEnd() {
        isTrackingTouch = false
    }

    /**
     * 累加同向滚动增量，方向反转时清零重计，达到阈值后输出对应动作并复位累计值。
     *
     * @param delta 带方向的滚动增量（正值上滑隐藏，负值下滑显示）
     * @return 达到阈值时返回 [BottomNavVisibilityAction.HIDE] 或 [BottomNavVisibilityAction.SHOW]，否则返回 [BottomNavVisibilityAction.NONE]
     */
    private fun accumulateScrollDelta(delta: Int): BottomNavVisibilityAction {
        if (delta == 0) return BottomNavVisibilityAction.NONE

        if ((accumulatedScrollDelta > 0 && delta < 0) || (accumulatedScrollDelta < 0 && delta > 0)) {
            accumulatedScrollDelta = 0
        }

        accumulatedScrollDelta += delta
        if (accumulatedScrollDelta >= effectiveScrollThresholdPx) {
            accumulatedScrollDelta = 0
            return BottomNavVisibilityAction.HIDE
        }
        if (accumulatedScrollDelta <= -effectiveScrollThresholdPx) {
            accumulatedScrollDelta = 0
            return BottomNavVisibilityAction.SHOW
        }
        return BottomNavVisibilityAction.NONE
    }
}
