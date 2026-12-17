package com.battery.analysis.ui.view

import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.battery.analysis.R

/**
 * 为 [SwipeRefreshLayout] 统一应用适配浅色/深色模式的主题样式。
 *
 * 自动根据当前系统的日间/夜间资源限定符设置圆盘背景色与进度指示器色彩，
 * 避免深色模式下默认白色圆盘造成视觉刺眼。
 *
 * @receiver 待配置样式的 [SwipeRefreshLayout] 下拉刷新控件实例
 */
fun SwipeRefreshLayout.applyThemeStyle() {
    setProgressBackgroundColorSchemeResource(R.color.swipe_refresh_bg)
    setColorSchemeResources(R.color.swipe_refresh_indicator)
}
