package com.battery.analysis

import com.battery.analysis.ui.BottomNavScrollVisibilityController
import com.battery.analysis.ui.BottomNavVisibilityAction
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [BottomNavScrollVisibilityController] 单元测试套件。
 * 覆盖 AppBar 折叠联动、定时重排防误弹、高刷屏多帧累计滚动、短列表触底手势兜底与充电模式禁用场景。
 */
class BottomNavScrollVisibilityControllerTest {

    /**
     * 验证当列表只有少量 item 且 AppBarLayout 消费了初期短距离上滑位移时，
     * 即使 RecyclerView 未产生滚动增量，也能够累计达到阈值并隐藏底部导航栏。
     */
    @Test
    fun testAppBarCollapseShortScrollUpHidesBottomNav() {
        val controller = BottomNavScrollVisibilityController(
            scrollThresholdPx = 24,
            touchThresholdPx = 30
        )

        // 首次回调仅建立基准偏移，不触发动作
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = 0, isInteractiveMode = true, canRecyclerScrollUp = false)
        )
        // AppBar 向上逐步折叠（-8, -16, -24），累计达到 24px 触发 HIDE
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = -8, isInteractiveMode = true, canRecyclerScrollUp = false)
        )
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = -16, isInteractiveMode = true, canRecyclerScrollUp = false)
        )
        assertEquals(
            BottomNavVisibilityAction.HIDE,
            controller.onAppBarOffsetChanged(verticalOffset = -24, isInteractiveMode = true, canRecyclerScrollUp = false)
        )
    }

    /**
     * 验证 AppBarLayout 在定时刷新或重排时重复回调 verticalOffset = 0 不会误弹回底部导航栏；
     * 仅在真正从负偏移滑回 0 且内部列表也在顶端时才恢复显示底部导航栏。
     */
    @Test
    fun testAppBarStaticZeroCallbackDoesNotForceShow() {
        val controller = BottomNavScrollVisibilityController(
            scrollThresholdPx = 24,
            touchThresholdPx = 30
        )

        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = 0, isInteractiveMode = true, canRecyclerScrollUp = false)
        )
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = 0, isInteractiveMode = true, canRecyclerScrollUp = false)
        )

        // 从折叠态滑回 0 且列表在顶端，触发 SHOW
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = -10, isInteractiveMode = true, canRecyclerScrollUp = false)
        )
        assertEquals(
            BottomNavVisibilityAction.SHOW,
            controller.onAppBarOffsetChanged(verticalOffset = 0, isInteractiveMode = true, canRecyclerScrollUp = false)
        )
    }

    /**
     * 验证高刷屏下多帧微小滚动增量会按同向累计触发隐藏或显示；
     * 滚动方向反转时会自动清零旧累计值，防止微抖动误触发。
     */
    @Test
    fun testSlowMultiFrameRecyclerScrollAccumulatesToHideAndShow() {
        val controller = BottomNavScrollVisibilityController(
            scrollThresholdPx = 24,
            touchThresholdPx = 30
        )

        // 每帧上滑 6px，前 3 帧累计 18px 不触发，第 4 帧达到 24px 触发 HIDE
        assertEquals(BottomNavVisibilityAction.NONE, controller.onRecyclerScrolled(6, true, -60, true))
        assertEquals(BottomNavVisibilityAction.NONE, controller.onRecyclerScrolled(6, true, -60, true))
        assertEquals(BottomNavVisibilityAction.NONE, controller.onRecyclerScrolled(6, true, -60, true))
        assertEquals(BottomNavVisibilityAction.HIDE, controller.onRecyclerScrolled(6, true, -60, true))

        // 上滑中途方向反转为下滑，应清零重新累计，不会直接触发误判
        assertEquals(BottomNavVisibilityAction.NONE, controller.onRecyclerScrolled(12, true, -60, true))
        assertEquals(BottomNavVisibilityAction.NONE, controller.onRecyclerScrolled(-12, true, -60, true))
        assertEquals(BottomNavVisibilityAction.SHOW, controller.onRecyclerScrolled(-12, true, -60, true))
    }

    /**
     * 验证当 AppBarLayout 仍处于折叠状态时，即使 RecyclerView 已位于顶端（canRecyclerScrollUp = false），
     * 收到 dy = 0 或轻微上滑增量也不会错误地恢复显示底部导航栏。
     */
    @Test
    fun testRecyclerAtTopWithCollapsedAppBarDoesNotForceShow() {
        val controller = BottomNavScrollVisibilityController(
            scrollThresholdPx = 24,
            touchThresholdPx = 30
        )

        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onRecyclerScrolled(dy = 0, isInteractiveMode = true, appBarVerticalOffset = -200, canRecyclerScrollUp = false)
        )
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onRecyclerScrolled(dy = 4, isInteractiveMode = true, appBarVerticalOffset = -200, canRecyclerScrollUp = false)
        )
        // 即便有小幅下滑 dy = -4，在 AppBar 未完全展开且未达累计阈值时也不应误弹出底栏
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onRecyclerScrolled(dy = -4, isInteractiveMode = true, appBarVerticalOffset = -200, canRecyclerScrollUp = false)
        )
    }

    /**
     * 验证短列表触底无法继续滚动时的竖向主导手势兜底逻辑：
     * 竖向上拖触发 HIDE、竖向下拖触发 SHOW；横向/斜向拖动与多指触摸不触发动作。
     */
    @Test
    fun testShortListTouchUpAtBottomHidesAndTouchDownShows() {
        val controller = BottomNavScrollVisibilityController(
            scrollThresholdPx = 24,
            touchThresholdPx = 30,
            verticalDominanceRatio = 1.2f
        )

        // 竖向短距离上拖 -> HIDE
        controller.onTouchDown(rawX = 200f, rawY = 800f, pointerCount = 1, isInteractiveMode = true)
        assertEquals(
            BottomNavVisibilityAction.HIDE,
            controller.onTouchMove(rawX = 205f, rawY = 768f, pointerCount = 1, isInteractiveMode = true)
        )

        // 锚点刷新后竖向短距离下拖 -> SHOW
        assertEquals(
            BottomNavVisibilityAction.SHOW,
            controller.onTouchMove(rawX = 208f, rawY = 805f, pointerCount = 1, isInteractiveMode = true)
        )
        controller.onTouchEnd()

        // 横向/斜向拖动 -> NONE
        controller.onTouchDown(rawX = 200f, rawY = 800f, pointerCount = 1, isInteractiveMode = true)
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onTouchMove(rawX = 280f, rawY = 765f, pointerCount = 1, isInteractiveMode = true)
        )
        controller.onTouchEnd()

        // 多指缩放/触摸 -> NONE
        controller.onTouchDown(rawX = 200f, rawY = 800f, pointerCount = 2, isInteractiveMode = true)
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onTouchMove(rawX = 200f, rawY = 700f, pointerCount = 2, isInteractiveMode = true)
        )
    }

    /**
     * 验证非交互模式（如充电统计页）下，无论 AppBar 偏移、列表滚动还是触摸上滑均不会触发底栏显隐切换。
     */
    @Test
    fun testNonInteractiveChargingModeNeverTriggers() {
        val controller = BottomNavScrollVisibilityController(
            scrollThresholdPx = 24,
            touchThresholdPx = 30
        )

        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = 0, isInteractiveMode = false, canRecyclerScrollUp = false)
        )
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onAppBarOffsetChanged(verticalOffset = -120, isInteractiveMode = false, canRecyclerScrollUp = false)
        )
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onRecyclerScrolled(dy = 100, isInteractiveMode = false, appBarVerticalOffset = -120, canRecyclerScrollUp = true)
        )
        controller.onTouchDown(rawX = 200f, rawY = 800f, pointerCount = 1, isInteractiveMode = false)
        assertEquals(
            BottomNavVisibilityAction.NONE,
            controller.onTouchMove(rawX = 200f, rawY = 700f, pointerCount = 1, isInteractiveMode = false)
        )
    }
}
