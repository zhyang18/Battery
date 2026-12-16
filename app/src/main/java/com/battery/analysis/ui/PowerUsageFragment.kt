package com.battery.analysis.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.BatteryManager
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.battery.analysis.manager.BatteryCapacityManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.battery.analysis.MainActivity
import com.battery.analysis.R
import com.battery.analysis.databinding.FragmentPowerUsageBinding
import com.battery.analysis.manager.ChargingStatsManager
import com.battery.analysis.manager.FullPowerDataPackage
import com.battery.analysis.manager.PowerUsageManager
import com.battery.analysis.manager.ShizukuManager
import com.battery.analysis.model.ChargingSamplePoint
import com.battery.analysis.model.ChargingSessionSummary
import com.battery.analysis.model.PowerDisplayUnit
import com.battery.analysis.ui.view.ChargingChartView
import com.battery.analysis.timeline.presentation.AppEnergyDetailBottomSheetDialog
import com.battery.analysis.timeline.presentation.TimelineMetric
import com.battery.analysis.util.BatteryEnergyCalculator
import com.battery.analysis.util.BubbleTooltipHelper
import com.battery.analysis.util.UnitSpanFormatter
import com.battery.analysis.util.setUnitText
import android.os.PowerManager
import com.battery.analysis.provider.NormalApiProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 电池统计顶级页签 Fragment。
 * 智能自动检测耗电与充电状态，自适应展示【耗电统计】与【充电统计】双模界面。
 * 在充电状态下，实时采集并更新功率、电量、温度三合一图表及方块图例标识；
 * 支持在设置中动态调整检测模式，并通过 onResume 自动响应最新配置。
 */
class PowerUsageFragment : Fragment() {

    private var _binding: FragmentPowerUsageBinding? = null
    private val binding get() = _binding!!

    private lateinit var powerManager: PowerUsageManager
    private lateinit var chargingManager: ChargingStatsManager
    private val adapter = AppPowerUsageAdapter()

    // 当前展示界面模式：0 为耗电统计，1 为充电统计
    private var currentDisplayTab: Int = 0

    // 当前电量呈现单位：默认 Wh，支持在 Wh 与 mAh 间自由互相切换
    private var currentDisplayUnit: PowerDisplayUnit = PowerDisplayUnit.WH

    // 充电数据实时采样轮询后台协程
    private var chargingPollingJob: Job? = null

    // 0: 按时长, 1: 按功耗, 2: 按名称
    private var currentSortIndex = 0

    // 当前活跃的工作模式：MODE_SHIZUKU 或 MODE_NORMAL
    private var currentMode: Int = PowerUsageManager.MODE_SHIZUKU

    // 首次引导选择时暂存的模式状态
    private var tempSelectedSetupMode: Int = PowerUsageManager.MODE_SHIZUKU

    // 标记当前是否在初次引导界面点击确认后等待 Shizuku 授权结果
    private var isWaitingForShizukuAuthFromSetup: Boolean = false

    // 历史快照查看模式状态
    private var isViewingSnapshot: Boolean = false
    private var currentLoadedSnapshotTime: String? = null
    private var currentLoadedSnapshotRecord: com.battery.analysis.model.PowerUsageRecord? = null

    // 当前界面呈现的完整耗电数据包缓存
    private var lastRenderedPackage: FullPowerDataPackage? = null

    /** 充电图表上一次渲染的数据点数量缓存，用于增量对比追加以消除全量重绘 */
    private var lastRenderedPointsCount: Int = -1

    /** 充电图表上一次渲染的会话开始时间戳缓存 */
    private var lastRenderedSessionStart: Long = -1L

    // 记录 AppBarLayout 垂直偏移量，供 SwipeRefreshLayout 下拉判断使用
    private var lastAppBarVerticalOffset: Int = 0

    /** 上次计算得到的总内容高度缓存，用于抑制冗余布局参数变更 */
    private var lastTotalContentH: Int = -1

    /** 上次视口容器高度缓存，用于抑制冗余布局参数变更 */
    private var lastCoordinatorH: Int = -1

    /** 上次应用至 CollapsingToolbarLayout 的 scrollFlags 缓存 */
    private var lastAppliedScrollFlags: Int = -1

    /** 当前时间轴前缀和预计算索引缓存，支撑 120Hz 游标探查二分查询 */
    private var currentPrefixData: com.battery.analysis.timeline.util.TimelinePrefixData? = null

    /** 最近一次 7 天放电统计计算的时间戳（毫秒），用于下拉刷新防抖，避免重复扫描 SQLite */
    private var lastSevenDaysCalculateTime: Long = 0L

    /** 最近一次计算缓存的 7 天放电统计对象 */
    private var lastSevenDaysStatsCache: com.battery.analysis.model.SevenDaysDischargeStats? = null


    /** 当前执行中的数据异步加载协程任务，用于保证单任务并发安全 */
    private var loadDataJob: kotlinx.coroutines.Job? = null

    /**
     * 活跃对话框跟踪列表，防止退入后台或界面销毁时遗留悬挂 Window 导致内存泄漏。
     */
    private val activeDialogs = java.util.concurrent.CopyOnWriteArrayList<android.app.Dialog>()

    /**
     * 活跃气泡弹窗跟踪列表，防止退入后台或界面销毁时遗留悬挂 Window 导致内存泄漏。
     */
    private val activePopups = java.util.concurrent.CopyOnWriteArrayList<PopupWindow>()

    /**
     * 统一跟踪并显示对话框，在生命周期结束或退出前台时集中安全关闭以根除 Window 泄漏。
     *
     * @param dialog 待跟踪并显示的 [android.app.Dialog] 对话框实例
     * @return 传入的对话框实例
     */
    private fun <T : android.app.Dialog> showAndTrackDialog(dialog: T): T {
        activeDialogs.add(dialog)
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
        }
        dialog.show()
        return dialog
    }

    /**
     * 统一跟踪气泡弹窗，在生命周期结束或退出前台时集中安全关闭以根除 Window 泄漏。
     *
     * @param popup 待跟踪的 [PopupWindow] 气泡弹窗实例
     * @return 传入的气泡弹窗实例
     */
    private fun trackPopup(popup: PopupWindow): PopupWindow {
        activePopups.add(popup)
        popup.setOnDismissListener {
            activePopups.remove(popup)
        }
        return popup
    }

    /**
     * 强制安全清理所有正在展示的 Dialog 与 PopupWindow，彻底释放 ViewRootImpl 与系统 GraphicBuffer 内存。
     */
    private fun dismissAllActiveWindows() {
        activePopups.forEach { popup ->
            try {
                if (popup.isShowing) {
                    popup.dismiss()
                }
            } catch (_: Exception) {}
        }
        activePopups.clear()

        activeDialogs.forEach { dialog ->
            try {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
            } catch (_: Exception) {}
        }
        activeDialogs.clear()
    }

    private val SHIZUKU_POWER_REQUEST_CODE = 2001

    /**
     * 系统电源连接、断开与电量广播监听器，实现智能自动状态识别与界面切换。
     */
    private val powerStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_POWER_CONNECTED -> {
                    onDevicePowerConnected()
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    onDevicePowerDisconnected()
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    checkAndSyncChargingStatus()
                }
            }
        }
    }

    /**
     * Shizuku 权限请求监听器。
     */
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_POWER_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                // 用户授权成功，立即解除主动停用标记并设定工作模式为 Shizuku 模式
                ShizukuManager.setUserDisabled(requireContext(), false)
                currentMode = PowerUsageManager.MODE_SHIZUKU
                powerManager.setSelectedMode(PowerUsageManager.MODE_SHIZUKU)
                (activity as? MainActivity)?.updateShizukuStatusState()
                Toast.makeText(requireContext(), getString(R.string.toast_shizuku_success), Toast.LENGTH_SHORT).show()
                if (isWaitingForShizukuAuthFromSetup || !powerManager.isPowerModeConfigured()) {
                    isWaitingForShizukuAuthFromSetup = false
                    completeSetupAndEnterMain(PowerUsageManager.MODE_SHIZUKU)
                } else {
                    updateShizukuBannerState()
                    loadData()
                }
            } else {
                Toast.makeText(requireContext(), getString(R.string.toast_shizuku_denied), Toast.LENGTH_SHORT).show()
                isWaitingForShizukuAuthFromSetup = false
                updateShizukuBannerState()
            }
        }
    }

    /**
     * Shizuku 服务绑定状态监听器。
     */
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        updateShizukuBannerState()
        if (isWaitingForShizukuAuthFromSetup && powerManager.isShizukuAuthorized()) {
            isWaitingForShizukuAuthFromSetup = false
            completeSetupAndEnterMain(PowerUsageManager.MODE_SHIZUKU)
        } else if (currentMode == PowerUsageManager.MODE_SHIZUKU && powerManager.isPowerModeConfigured()) {
            loadData()
        }
    }

    companion object {
        /** 充电常亮偏好设置键名 */
        private const val PREF_KEY_KEEP_SCREEN_ON = "pref_charging_keep_screen_on"
        /** 后台应用耗电统计开关偏好设置键名 */
        const val PREF_KEY_ENABLE_BACKGROUND_STATS = "enable_background_stats"
        /** 耗电统计偏好配置文件名称 */
        const val PREFS_POWER_STATS = "power_stats_prefs"

        /** 核心功耗指标卡片行类型：亮屏行 */
        const val ROW_SCREEN_ON = 0
        /** 核心功耗指标卡片行类型：息屏行 */
        const val ROW_SCREEN_OFF = 1
        /** 核心功耗指标卡片行类型：全局行 */
        const val ROW_GLOBAL = 2

        /**
         * 存储从历史快照详情页面待载入至主页展示的快照记录实体对象。
         */
        var pendingSnapshotRecord: com.battery.analysis.model.PowerUsageRecord? = null

        /**
         * 线程安全的日期格式化器（yyyy-MM-dd），采用 ThreadLocal 实现每线程单例复用，消除频繁 GC 压力。
         */
        private val threadLocalDateFormatter = ThreadLocal.withInitial {
            SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        }

        /**
         * 线程安全的时间区间格式化器（HH:mm），采用 ThreadLocal 实现每线程单例复用，消除频繁 GC 压力。
         */
        private val threadLocalTimeRangeFormatter = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm", Locale.getDefault())
        }

        /**
         * 游标滑动时刻格式化器（HH:mm:ss），采用 ThreadLocal 实现每线程单例复用，消除高频滑动 GC 压力。
         */
        private val threadLocalCursorTimeFormatter = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        }


        /**
         * 创建 PowerUsageFragment 实例的工厂方法。
         *
         * @return 新创建的 [PowerUsageFragment] 实例
         */
        fun newInstance(): PowerUsageFragment {
            return PowerUsageFragment()
        }
    }

    /**
     * 创建 Fragment 的视图层级结构。
     *
     * @param inflater 布局填充器
     * @param container 父容器视图
     * @param savedInstanceState 状态保存 Bundle
     * @return 初始化的根视图 [View]
     */
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPowerUsageBinding.inflate(inflater, container, false)
        return binding.root
    }

    /**
     * 视图创建完毕后的生命周期回调，配置控件交互、列表适配器与数据加载。
     *
     * @param view 创建完成的根视图
     * @param savedInstanceState 状态保存 Bundle
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        powerManager = PowerUsageManager.getInstance(requireContext())
        chargingManager = ChargingStatsManager.getInstance(requireContext())
        currentMode = powerManager.getSelectedMode()
        tempSelectedSetupMode = currentMode

        // 注册 Shizuku 监听器
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)

        setupRecyclerView()
        setupSwipeRefresh()
        setupClickListeners()
        setupFirstTimeGuideUI()
        setupCoordinatorScroll()

        // 初始化电量显示单位（Wh / mAh）并应用至适配器与顶部指示胶囊
        val prefs = requireContext().getSharedPreferences(PowerDisplayUnit.PREFS_NAME, Context.MODE_PRIVATE)
        val unitId = prefs.getInt(PowerDisplayUnit.PREF_KEY_POWER_DISPLAY_UNIT, PowerDisplayUnit.WH.id)
        currentDisplayUnit = PowerDisplayUnit.fromId(unitId)
        binding.tvPowerUnitBadge.text = currentDisplayUnit.symbol
        adapter.updateDisplayUnit(currentDisplayUnit)

        // 仅在视口真实物理尺寸（宽高）发生改变时才更新短列表折叠限制（如分屏/横竖屏切换），杜绝在普通内部重排时触发死循环
        binding.coordinatorPower.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val widthChanged = (right - left) != (oldRight - oldLeft)
            val heightChanged = (bottom - top) != (oldBottom - oldTop)
            if (oldBottom != 0 && (widthChanged || heightChanged)) {
                updateScrollLimitForShortList()
            }
        }

        checkFirstTimeConfiguration()

        // 动态注册充放电与电池状态广播
        val powerFilter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        requireContext().registerReceiver(powerStateReceiver, powerFilter)

        // 初始智能感知：检测是否在充电，智能决定初始展示界面并同步底栏页签
        val isCharging = chargingManager.isCharging()
        applySmartChargingMode(isCharging = isCharging, showToast = false)

        // 注册断开电源与连接电源广播事件回调监听，非快照模式下自动更新当前数据
        com.battery.analysis.receiver.BatteryUnplugReceiver.onPowerUsageRecordedListener = { _ ->
            if (!isViewingSnapshot && isResumed) {
                loadData()
            }
        }
        com.battery.analysis.receiver.BatteryUnplugReceiver.onPowerConnectedListener = {
            if (isResumed) {
                onDevicePowerConnected()
            }
        }
        com.battery.analysis.receiver.BatteryUnplugReceiver.onPowerDisconnectedListener = {
            if (isResumed) {
                onDevicePowerDisconnected()
            }
        }

        // 观察电池容量与物理自学习状态流，动态刷新容量卡片与吸顶核心功耗指标
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                BatteryCapacityManager.getInstance(requireContext()).capacityState.collect { estimateResult ->
                    adapter.updateCapacityEstimate(estimateResult)
                    restoreNormalPowerMetrics()
                }
            }
        }
        // 触发一次异步容量估算刷新
        BatteryCapacityManager.getInstance(requireContext()).refreshEstimateAsync()
    }

    /**
     * 配置 CoordinatorLayout、AppBarLayout 与 NestedScrollView 原生联动滑动折叠效果。
     * 监听列表滑动方向联动控制 MainActivity 底部页签栏显隐，
     * 并平滑折叠隐藏顶部标题栏，唯一的核心指标卡片 card_power_metrics 随 AppBarLayout 原生吸顶常驻展示；
     * 充电模式下完全禁用折叠动效并常驻展开标题栏，确保页面交互与展示流畅顺畅。
     */
    private fun setupCoordinatorScroll() {
        // 清除外层 AppBarLayout 默认背景及 Scrim，确保吸顶卡片外围无多余背景色
        binding.appbarPower.background = null
        binding.appbarPower.stateListAnimator = null
        binding.collapsingToolbar.background = null
        binding.collapsingToolbar.setContentScrimColor(android.graphics.Color.TRANSPARENT)
        binding.collapsingToolbar.setStatusBarScrimColor(android.graphics.Color.TRANSPARENT)

        // 1. 顶部 AppBarLayout 偏移联动：标题栏平滑淡出，核心指标卡片随 AppBarLayout 原生吸顶常驻展示
        binding.appbarPower.addOnOffsetChangedListener { appBarLayout, verticalOffset ->
            lastAppBarVerticalOffset = verticalOffset
            if (verticalOffset == 0) {
                // 当顶部标题栏完全展开到最顶端时，恢复展示底部导航栏
                (activity as? MainActivity)?.setBottomNavigationVisibility(true)
            }
            if (currentDisplayTab == 1) {
                // 充电模式下完全禁用联动折叠动效，固定常驻完整展开标题栏，隐藏放电核心指标卡片
                binding.layoutExpandedHeader.alpha = 1f
                binding.layoutExpandedHeader.visibility = View.VISIBLE
                binding.layoutTitleBar.alpha = 1f
                binding.layoutTitleBar.visibility = View.VISIBLE
                binding.cardPowerMetrics.translationY = 0f
                binding.cardPowerMetrics.alpha = 1f
                binding.cardPowerMetrics.visibility = View.GONE
                return@addOnOffsetChangedListener
            }

            val totalRange = appBarLayout.totalScrollRange
            if (totalRange > 0) {
                val fraction = abs(verticalOffset).toFloat() / totalRange.toFloat()

                // 1. 顶部标题栏（耗电统计栏）：在前半程平滑淡出隐藏
                val titleAlpha = (1f - fraction * 2.2f).coerceIn(0f, 1f)
                binding.layoutTitleBar.alpha = titleAlpha
                binding.layoutTitleBar.visibility = if (titleAlpha > 0f) View.VISIBLE else View.INVISIBLE

                // 2. 核心指标卡片：唯一的卡片实例常驻吸顶显示，保持完全不透明可见与原位对齐
                binding.cardPowerMetrics.translationY = 0f
                binding.cardPowerMetrics.alpha = 1f
                binding.cardPowerMetrics.visibility = View.VISIBLE

                // 展开区域容器保持完全可见且不透明
                binding.layoutExpandedHeader.alpha = 1f
                binding.layoutExpandedHeader.visibility = View.VISIBLE
            } else {
                binding.layoutExpandedHeader.alpha = 1f
                binding.layoutExpandedHeader.visibility = View.VISIBLE
                binding.layoutTitleBar.alpha = 1f
                binding.layoutTitleBar.visibility = View.VISIBLE
                binding.cardPowerMetrics.alpha = 1f
                binding.cardPowerMetrics.translationY = 0f
                binding.cardPowerMetrics.visibility = if (currentDisplayTab == 0) View.VISIBLE else View.GONE
            }
        }

        // 2. 列表滚动监听：滑动期冻结图表重绘，并联动隐藏/显示底部导航栏
        binding.recyclerAppUsage.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                super.onScrollStateChanged(recyclerView, newState)
                // 滑动过程中彻底冻结图表重绘、重载与数据刷新
                val isScrolling = (newState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE)
                adapter.setScrolling(isScrolling)
            }

            override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)
                if (dy > 12) {
                    // 手指上滑（查看下方内容），平滑联动隐藏底部导航栏
                    (activity as? MainActivity)?.setBottomNavigationVisibility(false)
                } else if (dy < -12 || !recyclerView.canScrollVertically(-1)) {
                    // 手指下滑或已回滚至最顶端，平滑恢复展示底部导航栏
                    (activity as? MainActivity)?.setBottomNavigationVisibility(true)
                }
            }
        })
    }

    /**
     * 检查用户是否已配置过耗电模式：若为初次进入则展示模式引导，若已配置则展示耗电/充电详情。
     */
    private fun checkFirstTimeConfiguration() {
        if (powerManager.isPowerModeConfigured()) {
            adapter.setFirstTimeSetup(false)
            updateBackgroundStatsSwitchVisibility()
            val isCharging = chargingManager.isCharging()
            applySmartChargingMode(isCharging = isCharging, showToast = false)
        } else {
            val isShizukuInstalled = powerManager.isShizukuInstalled()
            tempSelectedSetupMode = if (isShizukuInstalled) {
                PowerUsageManager.MODE_SHIZUKU
            } else {
                PowerUsageManager.MODE_NORMAL
            }
            adapter.setFirstTimeSetup(true, tempSelectedSetupMode, isShizukuInstalled)
            binding.cardPowerMetrics.visibility = View.GONE
        }
    }

    /**
     * 切换充电时保持屏幕常亮设置，并同步更新窗口标志、视图树常亮状态与提示。
     */
    private fun toggleKeepScreenOn() {
        val prefs = context?.getSharedPreferences("charging_stats_prefs", Context.MODE_PRIVATE) ?: return
        val currentKeepOn = prefs.getBoolean(PREF_KEY_KEEP_SCREEN_ON, false)
        val newKeepOn = !currentKeepOn
        prefs.edit().putBoolean(PREF_KEY_KEEP_SCREEN_ON, newKeepOn).apply()

        val isCharging = chargingManager.isCharging()
        applyKeepScreenOn(isCharging)

        val tip = if (newKeepOn) {
            getString(R.string.toast_keep_screen_on_enabled)
        } else {
            getString(R.string.toast_keep_screen_on_disabled)
        }
        Toast.makeText(requireContext(), tip, Toast.LENGTH_SHORT).show()
    }

    /**
     * 根据用户偏好及当前充电状态动态应用或清除屏幕常亮窗口标志与视图常亮状态。
     *
     * @param isCharging 当前是否处于充电状态
     */
    private fun applyKeepScreenOn(isCharging: Boolean) {
        val prefs = context?.getSharedPreferences("charging_stats_prefs", Context.MODE_PRIVATE) ?: return
        val keepOn = prefs.getBoolean(PREF_KEY_KEEP_SCREEN_ON, false)
        val shouldKeepOn = isCharging && keepOn

        if (shouldKeepOn) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            _binding?.root?.keepScreenOn = true
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            _binding?.root?.keepScreenOn = false
        }
        updateBulbVisual(keepOn)
    }

    /**
     * 根据屏幕常亮配置更新灯泡图标高亮色与说明。
     *
     * @param isKeepOn 当前是否已启用常亮配置
     */
    private fun updateBulbVisual(isKeepOn: Boolean) {
        val bulb = adapter.getChargingBinding()?.ivChargingBulb ?: return
        val activeColor = Color.parseColor("#FFC107")
        val inactiveColor = Color.parseColor("#888888")
        bulb.imageTintList = android.content.res.ColorStateList.valueOf(if (isKeepOn) activeColor else inactiveColor)
    }

    /**
     * 界面恢复可见时的生命周期回调，同步设置页可能修改的最新模式、充电采样及底栏页签状态。
     * 当用户从桌面或其它应用切回本界面时，无条件触发数据重新加载与渲染，确保功耗与时长实时对齐最新状态。
     */
    override fun onResume() {
        super.onResume()

        chargingManager.checkAndReconcileChargingState()
        powerManager.checkAndReconcileDischargeState()

        val pending = pendingSnapshotRecord
        if (pending != null) {
            pendingSnapshotRecord = null
            loadSnapshotRecord(pending)
            return
        }

        // 若处于初次模式配置向导中且正等待 Shizuku 授权（如用户切至 Shizuku 应用启动或授权后返回），检测到授权成功后自动进入主界面
        if (!powerManager.isPowerModeConfigured() && isWaitingForShizukuAuthFromSetup && powerManager.isShizukuAuthorized()) {
            isWaitingForShizukuAuthFromSetup = false
            completeSetupAndEnterMain(PowerUsageManager.MODE_SHIZUKU)
            return
        }

        val isCharging = chargingManager.isCharging()
        applySmartChargingMode(isCharging = isCharging, showToast = false)
        applyKeepScreenOn(isCharging)

        // 若当前处于充电状态或充电页签，从后台启动或切回前台时无条件强制刷新应用小图标
        if (isCharging || currentDisplayTab == 1) {
            refreshChargingAppEvents(force = true)
        }

        if (powerManager.isPowerModeConfigured()) {
            val latestMode = powerManager.getSelectedMode()
            if (latestMode != currentMode) {
                currentMode = latestMode
            }
            updateBackgroundStatsSwitchVisibility()
            if (!isViewingSnapshot && !isCharging && currentDisplayTab == 0) {
                val hasRendered = lastRenderedPackage != null
                val hasCache = powerManager.hasCachedPowerPackage()
                val hasAvailableData = hasRendered || hasCache
                if (com.battery.analysis.manager.AppLifecycleTracker.shouldRefreshPowerStats(hasAvailableData)) {
                    loadData()
                } else if (lastRenderedPackage == null && hasCache) {
                    // 处于防刷新周期内（如冷启动 2 分钟内或视图重建），从本地/内存缓存直接快速还原数据，免除重复解析与闪烁
                    powerManager.getCachedPowerPackage()?.let { cached ->
                        renderFullPowerData(cached, markAsRefreshed = false)
                    }
                } else if (hasRendered) {
                    // 处于防刷新周期内切回前台：绝不追扣后台或熄屏期间流逝时间，重置前台倒计时起点，从当前时刻起继续平滑递减
                    adapter.resetRuntimeTickerTimestamp()
                }
                startDischargeRuntimeTicker()
            }
            updateShizukuBannerState()
            checkNormalPermissionBanner()
            updateScrollLimitForShortList()
        }
    }

    /**
     * 界面退到后台或暂停时的生命周期回调，暂停高频充电采样协程与放电轻量刷新协程以节约系统资源，
     * 重置图表渲染点数缓存，触发充电会话与采样点异步刷盘持久化，并恢复屏幕休眠。
     */
    override fun onPause() {
        super.onPause()
        stopChargingPolling()
        stopDischargePolling()
        stopDischargeRuntimeTicker()
        lastRenderedPointsCount = -1
        chargingManager.flushChargingSessionToPrefsAsync()
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /**
     * 界面不可见生命周期回调。
     * 强制关闭所有前台活跃对话框与气泡弹窗以释放系统 Window 与图形缓冲区；
     * 同时将应用能耗列表自动收起至初始 Top 30 限制，释放超出展示范围的冗余 View 实例。
     */
    override fun onStop() {
        super.onStop()
        dismissAllActiveWindows()
        adapter.collapseToInitial()
    }

    /**
     * 界面销毁生命周期回调，停止采样与刷新轮询、恢复屏幕休眠、注销动态广播及 Shizuku 监听并释放 ViewBinding。
     */
    override fun onDestroyView() {
        dismissAllActiveWindows()
        (activity as? MainActivity)?.unregisterBottomInsetListener(bottomInsetListener)
        super.onDestroyView()
        stopChargingPolling()
        stopDischargePolling()
        loadDataJob?.cancel()
        loadDataJob = null
        lastRenderedPointsCount = -1
        lastRenderedSessionStart = -1L
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            requireContext().unregisterReceiver(powerStateReceiver)
        } catch (_: Exception) {
        }
        com.battery.analysis.receiver.BatteryUnplugReceiver.onPowerUsageRecordedListener = null
        com.battery.analysis.receiver.BatteryUnplugReceiver.onPowerConnectedListener = null
        com.battery.analysis.receiver.BatteryUnplugReceiver.onPowerDisconnectedListener = null
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        } catch (_: Exception) {
        }
        // 主动释放大对象引用，让 GC 能及时回收 FullPowerDataPackage（含应用列表、时序点数组等）
        lastRenderedPackage = null
        // 重置高度缓存与折叠标志位，确保切回或重建视图时重新计算短列表折叠边界
        lastTotalContentH = -1
        lastCoordinatorH = -1
        lastAppliedScrollFlags = -1
        lastAppBarVerticalOffset = 0
        // 清空 RecyclerView Adapter 持有的应用列表，避免 Adapter 阻止列表数据被 GC 回收
        adapter.submitList(emptyList())
        adapter.onOpenCapacityDiagnosisListener = null
        _binding = null
    }

    /**
     * 初始化首次启动模式选择卡片交互与确认逻辑。
     * 若未安装 Shizuku，点击 Shizuku 模式卡片或确认按钮时触发友好提示并阻止选中。
     */
    private fun setupFirstTimeGuideUI() {
        adapter.onSetupModeSelectedListener = { mode ->
            if (mode == PowerUsageManager.MODE_SHIZUKU && !powerManager.isShizukuInstalled()) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.toast_shizuku_not_installed_tip),
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                tempSelectedSetupMode = mode
                updateSetupCardSelection(tempSelectedSetupMode)
            }
        }

        adapter.onSetupConfirmListener = {
            if (tempSelectedSetupMode == PowerUsageManager.MODE_SHIZUKU && !powerManager.isShizukuInstalled()) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.toast_shizuku_not_installed_tip),
                    Toast.LENGTH_SHORT
                ).show()
                tempSelectedSetupMode = PowerUsageManager.MODE_NORMAL
                updateSetupCardSelection(tempSelectedSetupMode)
            } else if (tempSelectedSetupMode == PowerUsageManager.MODE_SHIZUKU) {
                if (powerManager.isShizukuAuthorized()) {
                    isWaitingForShizukuAuthFromSetup = false
                    completeSetupAndEnterMain(PowerUsageManager.MODE_SHIZUKU)
                } else {
                    isWaitingForShizukuAuthFromSetup = true
                    requestShizukuPermission()
                }
            } else {
                isWaitingForShizukuAuthFromSetup = false
                completeSetupAndEnterMain(PowerUsageManager.MODE_NORMAL)
            }
        }
    }

    /**
     * 完成初次耗电检测模式配置并切换呈现主界面。
     * 保存用户选中的工作模式为已配置，隐藏模式选择卡片，校准放电初始基准，并自适应呈现耗电或充电界面。
     *
     * @param mode 最终确认的工作模式（[PowerUsageManager.MODE_SHIZUKU] 或 [PowerUsageManager.MODE_NORMAL]）
     */
    private fun completeSetupAndEnterMain(mode: Int) {
        currentMode = mode
        powerManager.setSelectedMode(currentMode)
        powerManager.setPowerModeConfigured(true)

        adapter.setFirstTimeSetup(false)

        val tip = if (currentMode == PowerUsageManager.MODE_SHIZUKU) {
            getString(R.string.power_mode_tip_shizuku)
        } else {
            getString(R.string.power_mode_tip_normal)
        }
        Toast.makeText(requireContext(), tip, Toast.LENGTH_SHORT).show()

        // 首次配置完成后，校准并对齐当前放电初始基准，根据当前设备实际充放电状态自适应呈现界面
        updateBackgroundStatsSwitchVisibility()
        powerManager.checkAndReconcileDischargeState()
        val isCharging = chargingManager.isCharging()
        applySmartChargingMode(isCharging = isCharging, showToast = false)
    }

    /**
     * 更新初次引导界面中两个模式卡片的选中边框与单选按钮状态。
     *
     * @param selectedMode 选中的模式（[PowerUsageManager.MODE_SHIZUKU] 或 [PowerUsageManager.MODE_NORMAL]）
     */
    private fun updateSetupCardSelection(selectedMode: Int) {
        val isShizukuInstalled = powerManager.isShizukuInstalled()
        adapter.setFirstTimeSetup(true, selectedMode, isShizukuInstalled)
    }

    private val bottomInsetListener: (Int) -> Unit = { bottomInset ->
        updateListBottomPadding(bottomInset)
    }

    /**
     * 动态更新应用耗电列表底部内边距，保障列表末项在滚动到底端时完全展现于系统三键或底部导航栏之上，
     * 杜绝系统虚拟返回键、主页键覆盖列表 item 导致触摸点击事件被系统拦截。
     */
    private fun updateListBottomPadding(bottomInset: Int) {
        if (_binding == null) return
        val density = resources.displayMetrics.density
        // 上滑到底部时底栏自动隐藏，保留精确 20dp 的安全底边距（三键导航下叠加 bottomInset 防按键冲突）
        val totalBottomPadding = bottomInset + (20 * density).toInt()
        binding.recyclerAppUsage.clipToPadding = false
        binding.recyclerAppUsage.setPaddingRelative(
            binding.recyclerAppUsage.paddingStart,
            binding.recyclerAppUsage.paddingTop,
            binding.recyclerAppUsage.paddingEnd,
            totalBottomPadding
        )
    }

    /**
     * 初始化应用耗电 RecyclerView 列表，并注册列表项点击弹出前后台深度能耗详情 BottomSheet 弹窗监听。
     * 点击单个应用条目时，按需异步定向查询该应用在放电时间段内的后台相关数据（流量、硬件开销），并实时刷新呈现。
     * 保持列表底部留白为布局声明的标准 10dp，杜绝底部悬空与过大空白。
     */
    private fun setupRecyclerView() {
        binding.recyclerAppUsage.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerAppUsage.adapter = adapter

        // 注册底部安全内边距监听，动态分配底边距防系统导航键拦截
        (activity as? MainActivity)?.registerBottomInsetListener(bottomInsetListener)

        adapter.onListCountChangedListener = { count ->
            updateUsageListTitle(count)
        }
        updateUsageListTitle(adapter.getDisplayItemCount())
        adapter.onItemClickListener = { item ->
            val isShizuku = currentMode == PowerUsageManager.MODE_SHIZUKU && powerManager.isShizukuAuthorized()
            val timeFormatter = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            val periodRange = lastRenderedPackage?.let { pkg ->
                val points = pkg.trendPoints
                if (points.isNotEmpty()) {
                    val sStr = timeFormatter.format(java.util.Date(points.first().timestamp))
                    val eStr = timeFormatter.format(java.util.Date(points.last().timestamp))
                    val durText = pkg.overviewStats.usedDurationText
                    if (durText.isNotBlank()) "$sStr - $eStr ($durText)" else "$sStr - $eStr"
                } else null
            }
            val dialog = AppUsageDetailBottomSheetDialog(requireContext(), item, isShizuku, periodRange)
            showAndTrackDialog(dialog)

            // 若在 Shizuku 模式下，针对单个 App 定向异步查询放电周期内的后台相关数据（流量、CPU、持锁、GPS、常驻服务）并刷新弹窗
            if (isShizuku) {
                val now = System.currentTimeMillis()
                val durationMs = lastRenderedPackage?.overviewStats?.totalDurationMs ?: 0L
                val startTs = if (durationMs > 0L) (now - durationMs).coerceAtLeast(0L) else 0L
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    val detailedItem = powerManager.loadSingleAppBackgroundDetails(item, startTs, now)
                    withContext(Dispatchers.Main) {
                        if (dialog.isShowing) {
                            dialog.updateAppDetails(detailedItem)
                        }
                    }
                }
            }
        }
        adapter.onBackgroundStatsChangedListener = { isChecked ->
            val statsPrefs = requireContext().getSharedPreferences(PREFS_POWER_STATS, Context.MODE_PRIVATE)
            statsPrefs.edit().putBoolean(PREF_KEY_ENABLE_BACKGROUND_STATS, isChecked).apply()
            updateBackgroundStatsVisibility(isChecked)
            if (currentMode == PowerUsageManager.MODE_SHIZUKU && powerManager.isPowerModeConfigured() && !isViewingSnapshot) {
                loadData()
            }
        }
        adapter.onSortButtonClickedListener = { v ->
            showSortChoiceDialog(v)
        }
        adapter.onHelpButtonClickedListener = {
            showPowerSceneGuideDialog()
        }
        adapter.onPermissionGrantClickedListener = {
            try {
                val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(requireContext(), getString(R.string.toast_request_auth_failed, ""), Toast.LENGTH_SHORT).show()
            }
        }
        adapter.onMetricsChangedListener = { selectedMetrics ->
            adapter.updateCachedMetrics(selectedMetrics)
            adapter.overviewHolder?.binding?.batteryTimelineView?.setSelectedMetrics(selectedMetrics)
        }
        adapter.onEnergyClickListener = { anchorView, touchX, touchY ->
            showEnergyTooltip(anchorView, touchX, touchY)
        }
        adapter.onRestoreRealtimeClickedListener = {
            restoreLivePowerData()
        }

        adapter.onOpenCapacityDiagnosisListener = {
            val dialog = CapacityDiagnosisBottomSheetDialog()
            dialog.show(childFragmentManager, "CapacityDiagnosisBottomSheetDialog")
        }
        adapter.onCursorInspectListener = object : com.battery.analysis.timeline.presentation.BatteryTimelineView.OnCursorInspectListener {
            override fun onCursorMove(
                timestamp: Long,
                sample: com.battery.analysis.timeline.domain.BatterySample?,
                activeApp: com.battery.analysis.timeline.domain.AppTimelineEvent?
            ) {
                val prefix = currentPrefixData ?: return
                val subStats = com.battery.analysis.timeline.util.TimelinePrefixSumCalculator.querySubIntervalStats(prefix, timestamp)
                updateCursorPowerMetrics(subStats)
                adapter.updateCursorInspectionStats(subStats)
            }

            override fun onCursorDismiss() {
                restoreNormalPowerMetrics()
                adapter.restoreOverviewAndSleepStats()
            }
        }
    }

    /**
     * 弹出趋势图上方能量指标的详细信息气泡弹窗提示。
     * 忠实呈现当前剩余能量、电池总能量、拔电时初始能量以及当前放电周期已消耗能量，
     * 缺失时如实显示未知占位符，严禁伪造假数据。
     * 强制在能量指标所在视图上方展示，且不启用自动关闭定时器，仅在点击外部或气泡自身时关闭。
     *
     * @param anchorView 触发气泡弹窗的目标锚点视图
     * @param touchX 相对 anchorView 的点击 X 坐标（可选）
     * @param touchY 相对 anchorView 的点击 Y 坐标（可选）
     */
    private fun showEnergyTooltip(anchorView: View, touchX: Float? = null, touchY: Float? = null) {
        val snapshot = lastRenderedPackage?.batterySnapshot
        val overview = lastRenderedPackage?.overviewStats
        val totalEnergyInfo = snapshot?.totalEnergyInfo ?: powerManager.getTotalEnergyInfo()
        val fallbackCapacityWh = snapshot?.totalEnergyWh
            ?: totalEnergyInfo?.totalWh
            ?: powerManager.getTotalEnergyWh()
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }?.let {
                BatteryEnergyCalculator.calculateTotalEnergyWh(it)
            }
        val fallbackCapacityMah = totalEnergyInfo?.equivalentMah
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }
            ?: fallbackCapacityWh?.takeIf { it > 0f }?.let { (it * 1000f) / BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS }

        val (predictedWh, _) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(fallbackCapacityWh, fallbackCapacityMah)

        val totalWh = predictedWh ?: fallbackCapacityWh
        val currentWh = if (totalWh != null && snapshot != null) {
            val calcWh = (snapshot.levelPercent / 100f) * totalWh
            snapshot.energyWh.takeIf { it > 0f && it <= totalWh } ?: calcWh
        } else {
            snapshot?.energyWh?.takeIf { it > 0f }
        }

        val rawUnplugWh = powerManager.getLastUnplugEnergyWh()
        val unplugWh = if (totalWh != null && rawUnplugWh != null && rawUnplugWh > totalWh) {
            val unplugLevel = powerManager.getLastUnplugLevel()
            if (unplugLevel in 1..100) (unplugLevel / 100f) * totalWh else totalWh
        } else {
            rawUnplugWh
        }
        val consumedWh = overview?.totalEnergyWh?.takeIf { it > 0f }
            ?: (if (unplugWh != null && currentWh != null && unplugWh >= currentWh) {
                (unplugWh - currentWh).toFloat()
            } else null)

        val currentStr = currentWh?.let { BatteryEnergyCalculator.formatDisplayEnergy(it, currentDisplayUnit) } ?: "--"
        val totalStr = totalWh?.let { BatteryEnergyCalculator.formatDisplayEnergy(it, currentDisplayUnit) } ?: "--"
        val unplugStr = unplugWh?.let { BatteryEnergyCalculator.formatDisplayEnergy(it.toFloat(), currentDisplayUnit) } ?: "--"
        val consumedStr = consumedWh?.let { BatteryEnergyCalculator.formatDisplayEnergy(it, currentDisplayUnit) } ?: "--"

        val message = getString(R.string.power_tooltip_energy, currentStr, totalStr, unplugStr, consumedStr)
        showBubbleTooltip(anchorView, message, touchX, touchY ?: 0f, autoDismissMs = 0L, forceAbove = true)
    }

    /**
     * 在目标锚点视图附近弹出气泡提示框并自动纳管生命周期以防内存泄漏。
     *
     * @param anchorView 触发气泡弹窗的目标锚点视图
     * @param message 待呈现的提示内容
     * @param touchX 相对 anchorView 的点击 X 坐标（可选）
     * @param touchY 相对 anchorView 的点击 Y 坐标（可选）
     * @param autoDismissMs 自动关闭倒计时毫秒数（<= 0 时不自动关闭）
     * @param forceAbove 是否强制在锚点视图上方展示
     */
    private fun showBubbleTooltip(
        anchorView: View,
        message: CharSequence,
        touchX: Float? = null,
        touchY: Float? = null,
        autoDismissMs: Long = 2800L,
        forceAbove: Boolean = false
    ) {
        BubbleTooltipHelper.showBubble(
            anchorView = anchorView,
            message = message,
            touchX = touchX,
            touchY = touchY,
            autoDismissMs = autoDismissMs,
            forceAbove = forceAbove
        )?.also {
            trackPopup(it)
        }
    }

    /**
     * 初始化 SwipeRefreshLayout 下拉刷新控件。
     * 配置主题色彩、刷新监听器以及子视图可上滑回调判断，
     * 仅在耗电模式、AppBarLayout 完全展开（offset == 0）且列表处于最顶端时才拦截手势触发刷新，
     * 避免手势抢占并杜绝下拉刷新偶尔失效问题。
     */
    private fun setupSwipeRefresh() {
        binding.swipeRefreshLayout.setColorSchemeColors(Color.parseColor("#1E88E5"))
        binding.swipeRefreshLayout.setOnRefreshListener {
            if (currentDisplayTab == 1) {
                // 充电统计界面下无需下拉刷新，自动停止刷新状态
                binding.swipeRefreshLayout.isRefreshing = false
                return@setOnRefreshListener
            }
            if (isViewingSnapshot) {
                restoreLivePowerData()
                return@setOnRefreshListener
            }
            if (powerManager.isPowerModeConfigured()) {
                loadData()
            } else {
                binding.swipeRefreshLayout.isRefreshing = false
            }
        }

        // 使用官方标准机制精准判断是否允许下拉刷新：
        // 仅在耗电模式下、AppBarLayout 完全展开（lastAppBarVerticalOffset == 0）且列表已滚动至最顶端时才允许下拉刷新
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            if (currentDisplayTab != 0) {
                true
            } else {
                lastAppBarVerticalOffset != 0 || binding.recyclerAppUsage.canScrollVertically(-1)
            }
        }
    }

    /**
     * 根据 Shizuku 运行与授权状态更新顶部专属引导卡片。
     */
    private fun updateShizukuBannerState() {
        if (_binding == null) return

        if (currentMode == PowerUsageManager.MODE_SHIZUKU && powerManager.isPowerModeConfigured()) {
            val isRunning = powerManager.isShizukuRunning()
            val isAuthorized = powerManager.isShizukuAuthorized()

            if (!isRunning) {
                adapter.setShizukuGuide(
                    visible = true,
                    title = getString(R.string.power_shizuku_not_running_title),
                    desc = getString(R.string.power_shizuku_not_running_desc),
                    actionText = getString(R.string.power_shizuku_btn_open)
                )
                adapter.onShizukuActionClickedListener = {
                    openShizukuApp()
                }
            } else if (!isAuthorized) {
                adapter.setShizukuGuide(
                    visible = true,
                    title = getString(R.string.power_shizuku_unauthorized_title),
                    desc = getString(R.string.power_shizuku_unauthorized_desc),
                    actionText = getString(R.string.power_shizuku_btn_auth)
                )
                adapter.onShizukuActionClickedListener = {
                    requestShizukuPermission()
                }
            } else {
                adapter.setShizukuGuide(false)
            }
        } else {
            adapter.setShizukuGuide(false)
        }
    }

    /**
     * 检查普通模式下的使用情况权限并动态显示或隐藏授权横幅。
     */
    private fun checkNormalPermissionBanner() {
        if (_binding == null) return
        if (currentMode == PowerUsageManager.MODE_NORMAL && powerManager.isPowerModeConfigured()) {
            val hasPermission = powerManager.hasUsageStatsPermission()
            adapter.setPermissionBannerVisible(!hasPermission)
        } else {
            adapter.setPermissionBannerVisible(false)
        }
    }

    /**
     * 发起 Shizuku 权限请求。
     * 当用户主动点击授权时清除主动停用标记；若底层服务已赋予权限则立即同步状态并生效，否则拉起授权对话框。
     */
    private fun requestShizukuPermission() {
        try {
            // 用户主动请求授权，立即解除主动停用偏好
            ShizukuManager.setUserDisabled(requireContext(), false)

            if (Shizuku.pingBinder()) {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    // 若 Shizuku 底层已授权，直接使模式生效并刷新界面，引导卡片立即消失
                    currentMode = PowerUsageManager.MODE_SHIZUKU
                    powerManager.setSelectedMode(PowerUsageManager.MODE_SHIZUKU)
                    (activity as? MainActivity)?.updateShizukuStatusState()
                    Toast.makeText(requireContext(), getString(R.string.toast_shizuku_success), Toast.LENGTH_SHORT).show()
                    if (isWaitingForShizukuAuthFromSetup || !powerManager.isPowerModeConfigured()) {
                        isWaitingForShizukuAuthFromSetup = false
                        completeSetupAndEnterMain(PowerUsageManager.MODE_SHIZUKU)
                    } else {
                        updateShizukuBannerState()
                        loadData()
                    }
                    return
                }
                Shizuku.requestPermission(SHIZUKU_POWER_REQUEST_CODE)
            } else {
                Toast.makeText(requireContext(), getString(R.string.toast_shizuku_not_connected), Toast.LENGTH_SHORT).show()
                openShizukuApp()
            }
        } catch (e: Exception) {
            isWaitingForShizukuAuthFromSetup = false
            Toast.makeText(requireContext(), getString(R.string.toast_request_auth_failed, e.message ?: ""), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 尝试拉起外部已安装的 Shizuku 管理器应用。
     */
    private fun openShizukuApp() {
        try {
            val intent = requireContext().packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (intent != null) {
                startActivity(intent)
            } else {
                Toast.makeText(requireContext(), getString(R.string.toast_shizuku_not_found), Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 设置各按钮与交互组件的点击事件监听。
     */
    private fun setupClickListeners() {
        // 顶部电量显示单位切换胶囊按钮（点击切换 Wh <-> mAh，长按查看说明）
        binding.btnPowerUnitToggle.setOnClickListener {
            togglePowerDisplayUnit()
        }
        binding.btnPowerUnitToggle.setOnLongClickListener {
            showPowerUnitExplanationDialog(currentDisplayUnit)
            true
        }

        // 顶部说明文档图标点击（自适应展示耗电说明或充电说明）
        binding.btnPowerGuide.setOnClickListener {
            if (currentDisplayTab == 0) {
                showPowerGuideDialog()
            } else {
                showChargingGuideDialog()
            }
        }

        // 顶部耗电历史记录按钮点击
        binding.btnPowerHistory.setOnClickListener {
            val intent = Intent(requireContext(), PowerHistoryActivity::class.java)
            startActivity(intent)
        }

        // 顶部充电历史记录按钮点击
        binding.btnChargingHistory.setOnClickListener {
            val intent = Intent(requireContext(), ChargingHistoryActivity::class.java)
            startActivity(intent)
        }

        // 顶部清空重置图标点击（自适应重置放电统计或充电图表数据）
        binding.btnPowerClear.setOnClickListener {
            if (currentDisplayTab == 0) {
                showClearConfirmDialog()
            } else {
                showChargingClearConfirmDialog()
            }
        }

        // 核心功耗指标卡片（唯一实例常驻吸顶，三行：亮屏 / 息屏 / 全局）点击弹出气泡弹框
        binding.layoutMetricScreenOnRow.setOnClickListener { showMetricRowDetailBubble(binding.layoutMetricScreenOnRow, ROW_SCREEN_ON) }
        binding.layoutMetricScreenOffRow.setOnClickListener { showMetricRowDetailBubble(binding.layoutMetricScreenOffRow, ROW_SCREEN_OFF) }
        binding.layoutMetricGlobalRow.setOnClickListener { showMetricRowDetailBubble(binding.layoutMetricGlobalRow, ROW_GLOBAL) }

        // 核心功耗指标卡片能量数值点击弹出等效电量（mAh）详细说明气泡弹框
        binding.tvMetricScreenOnEnergy.setOnClickListener { showMetricEnergyDetailBubble(binding.tvMetricScreenOnEnergy, ROW_SCREEN_ON) }
        binding.tvMetricScreenOffEnergy.setOnClickListener { showMetricEnergyDetailBubble(binding.tvMetricScreenOffEnergy, ROW_SCREEN_OFF) }
        binding.tvMetricGlobalEnergy.setOnClickListener { showMetricEnergyDetailBubble(binding.tvMetricGlobalEnergy, ROW_GLOBAL) }

        // 列表内放电速度概览卡片（作为 RecyclerView 子项可滚动）点击弹出详细信息说明气泡弹框（不自动消失）
        adapter.onMetricModuleClickedListener = { anchorView, rowType ->
            showDischargeSpeedDetailBubble(anchorView, rowType)
        }

        // 列表内息屏、唤醒与深度睡眠指标卡片点击弹出详细信息说明气泡弹框
        adapter.onSleepAwakeCardClickedListener = { anchorView, cardType ->
            showSleepAwakeCardDetailBubble(anchorView, cardType)
        }
    }

    /**
     * 配置充电卡片内部的图表指标选择器与常亮手势监听。
     *
     * @param chargingView 充电布局绑定实例
     */
    private fun setupChargingView(chargingView: com.battery.analysis.databinding.LayoutChargingStatsBinding) {
        chargingView.chargingMetricSelectorView.setPowerLabelText(getString(R.string.metric_power))
        chargingView.chargingMetricSelectorView.configurePrefs(
            prefsKey = "saved_charging_timeline_metrics",
            defaultMetrics = setOf(
                com.battery.analysis.timeline.presentation.TimelineMetric.BATTERY,
                com.battery.analysis.timeline.presentation.TimelineMetric.POWER,
                com.battery.analysis.timeline.presentation.TimelineMetric.TEMPERATURE,
                com.battery.analysis.timeline.presentation.TimelineMetric.VOLTAGE,
                com.battery.analysis.timeline.presentation.TimelineMetric.APP
            )
        )
        chargingView.chargingChartView.setSelectedMetrics(
            chargingView.chargingMetricSelectorView.getSelectedMetrics()
        )
        chargingView.chargingChartView.setDisplayUnit(currentDisplayUnit)
        chargingView.chargingMetricSelectorView.setOnMetricsChangedListener { selectedMetrics ->
            chargingView.chargingChartView.setSelectedMetrics(selectedMetrics)
        }

        chargingView.ivChargingBulb.setOnClickListener {
            toggleKeepScreenOn()
        }

        // 配置 9 项充电核心指标条目的点击注解气泡弹框（涵盖图标与文本）
        setupChargingMetricClickListeners(chargingView)
    }

    /**
     * 充电核心指标分类枚举。
     * 用于标识充电全景大卡片矩阵中的 9 项实时物理参数。
     */
    private enum class ChargingMetricType {
        /** 电池端实时功率 */
        BATTERY_POWER,
        /** 充电器 USB 输入端预估总功率 */
        USB_POWER,
        /** 本次充电全程平均功率 */
        AVG_POWER,
        /** 本次充电最高瞬时峰值功率 */
        MAX_POWER,
        /** 电池电芯当前实时温度 */
        CURRENT_TEMP,
        /** 本次充电全程最高温度 */
        MAX_TEMP,
        /** 电池瞬时充放电流 */
        CURRENT,
        /** 电池电芯当前端电压 */
        VOLTAGE,
        /** 电池物理设计容量与额定总能量 */
        CAPACITY_ENERGY
    }

    /**
     * 为充电核心指标矩阵中的各指标项（包含图标与文本整块热区）配置点击事件监听器。
     * 用户点击任一指标时，触发弹出详细的物理含义注解说明气泡弹框。
     *
     * @param chargingView 充电布局视图绑定对象 [com.battery.analysis.databinding.LayoutChargingStatsBinding]
     */
    private fun setupChargingMetricClickListeners(chargingView: com.battery.analysis.databinding.LayoutChargingStatsBinding) {
        val clickMap = mapOf(
            chargingView.layoutMetricBatteryPower to ChargingMetricType.BATTERY_POWER,
            chargingView.tvMetricBatteryPower to ChargingMetricType.BATTERY_POWER,
            chargingView.ivMetricBatteryPower to ChargingMetricType.BATTERY_POWER,

            chargingView.layoutMetricUsbPower to ChargingMetricType.USB_POWER,
            chargingView.tvMetricUsbPower to ChargingMetricType.USB_POWER,
            chargingView.ivMetricUsbPower to ChargingMetricType.USB_POWER,

            chargingView.layoutMetricAvgPower to ChargingMetricType.AVG_POWER,
            chargingView.tvMetricAvgPower to ChargingMetricType.AVG_POWER,
            chargingView.ivMetricAvgPower to ChargingMetricType.AVG_POWER,

            chargingView.layoutMetricMaxPower to ChargingMetricType.MAX_POWER,
            chargingView.tvMetricMaxPower to ChargingMetricType.MAX_POWER,
            chargingView.ivMetricMaxPower to ChargingMetricType.MAX_POWER,

            chargingView.layoutMetricTemp to ChargingMetricType.CURRENT_TEMP,
            chargingView.tvMetricTemp to ChargingMetricType.CURRENT_TEMP,
            chargingView.ivMetricTemp to ChargingMetricType.CURRENT_TEMP,

            chargingView.layoutMetricMaxTemp to ChargingMetricType.MAX_TEMP,
            chargingView.tvMetricMaxTemp to ChargingMetricType.MAX_TEMP,
            chargingView.ivMetricMaxTemp to ChargingMetricType.MAX_TEMP,

            chargingView.layoutMetricCurrent to ChargingMetricType.CURRENT,
            chargingView.tvMetricCurrent to ChargingMetricType.CURRENT,
            chargingView.ivMetricCurrent to ChargingMetricType.CURRENT,

            chargingView.layoutMetricVoltage to ChargingMetricType.VOLTAGE,
            chargingView.tvMetricVoltage to ChargingMetricType.VOLTAGE,
            chargingView.ivMetricVoltage to ChargingMetricType.VOLTAGE,

            chargingView.layoutMetricCapacityEnergy to ChargingMetricType.CAPACITY_ENERGY,
            chargingView.tvMetricCapacityEnergy to ChargingMetricType.CAPACITY_ENERGY,
            chargingView.ivMetricCapacityEnergy to ChargingMetricType.CAPACITY_ENERGY
        )

        for ((view, metricType) in clickMap) {
            view.setOnClickListener { anchor ->
                showChargingMetricAnnotationBubble(anchor, metricType)
            }
        }
    }

    /**
     * 弹出指定充电指标项的注解说明气泡弹框。
     * 呈现该指标项的物理定义、单位、计算依据及硬件采集说明。
     *
     * @param anchorView 触发气泡弹窗的目标锚点视图（图标、文本或其父布局容器）
     * @param metricType 充电核心指标类型枚举 [ChargingMetricType]
     */
    private fun showChargingMetricAnnotationBubble(anchorView: View, metricType: ChargingMetricType) {
        val stringResId = when (metricType) {
            ChargingMetricType.BATTERY_POWER -> R.string.charging_annotation_battery_power
            ChargingMetricType.USB_POWER -> R.string.charging_annotation_usb_power
            ChargingMetricType.AVG_POWER -> R.string.charging_annotation_avg_power
            ChargingMetricType.MAX_POWER -> R.string.charging_annotation_max_power
            ChargingMetricType.CURRENT_TEMP -> R.string.charging_annotation_temp
            ChargingMetricType.MAX_TEMP -> R.string.charging_annotation_max_temp
            ChargingMetricType.CURRENT -> R.string.charging_annotation_current
            ChargingMetricType.VOLTAGE -> R.string.charging_annotation_voltage
            ChargingMetricType.CAPACITY_ENERGY -> R.string.charging_annotation_capacity_energy
        }
        val message = getString(stringResId)
        showBubbleTooltip(anchorView, message, autoDismissMs = 0L)
    }

    /**
     * 弹出核心功耗指标卡片各行（亮屏、息屏、全局）的说明气泡弹框。
     *
     * @param anchorView 触发气泡弹窗的目标锚点视图
     * @param rowType 行分类标识（[ROW_SCREEN_ON] 为亮屏行，[ROW_SCREEN_OFF] 为息屏行，[ROW_GLOBAL] 为全局行）
     */
    private fun showMetricRowDetailBubble(anchorView: View, rowType: Int) {
        val message = when (rowType) {
            ROW_SCREEN_ON -> getString(R.string.power_bubble_screen_on_summary)
            ROW_SCREEN_OFF -> getString(R.string.power_bubble_screen_off_summary)
            ROW_GLOBAL -> getString(R.string.power_bubble_global_summary)
            else -> return
        }
        showBubbleTooltip(anchorView, message)
    }

    /**
     * 弹出核心功耗指标卡片各行（亮屏、息屏、全局）能量数值换算为毫安时（mAh）的详细气泡弹框。
     * 按照锂电池标准标称电压 3.85V 进行等效折算，展示换算公式与物理说明。
     *
     * @param anchorView 触发气泡弹窗的目标锚点视图
     * @param rowType 行分类标识（[ROW_SCREEN_ON] 为亮屏行，[ROW_SCREEN_OFF] 为息屏行，[ROW_GLOBAL] 为全局行）
     */
    private fun showMetricEnergyDetailBubble(anchorView: View, rowType: Int) {
        val pkg = lastRenderedPackage
        val overview = pkg?.overviewStats
        if (overview == null) {
            showBubbleTooltip(anchorView, getString(R.string.power_metric_no_record))
            return
        }

        val totalEnergyInfo = pkg.batterySnapshot.totalEnergyInfo ?: powerManager.getTotalEnergyInfo()
        val fallbackCapacityWh = pkg.batterySnapshot.totalEnergyWh
            ?: totalEnergyInfo?.totalWh
            ?: powerManager.getTotalEnergyWh()
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }?.let {
                BatteryEnergyCalculator.calculateTotalEnergyWh(it)
            }
        val fallbackCapacityMah = totalEnergyInfo?.equivalentMah
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }
            ?: fallbackCapacityWh?.takeIf { it > 0f }?.let { (it * 1000f) / BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS }

        val (predictedWh, predictedMah) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(fallbackCapacityWh, fallbackCapacityMah)
        val baseTotalEnergy = predictedWh?.takeIf { it > 0f } ?: fallbackCapacityWh?.takeIf { it > 0f }
        val (title, energyWh, ratioStr) = when (rowType) {
            ROW_SCREEN_ON -> {
                val ratio = if (baseTotalEnergy != null) {
                    val r = (overview.screenOnEnergyWh / baseTotalEnergy * 100f)
                    String.format(Locale.getDefault(), "%.1f%%", r)
                } else null
                Triple(getString(R.string.power_header_screen_on), overview.screenOnEnergyWh, ratio)
            }
            ROW_SCREEN_OFF -> {
                val ratio = if (baseTotalEnergy != null) {
                    val r = (overview.screenOffEnergyWh / baseTotalEnergy * 100f)
                    String.format(Locale.getDefault(), "%.1f%%", r)
                } else null
                Triple(getString(R.string.power_header_screen_off), overview.screenOffEnergyWh, ratio)
            }
            ROW_GLOBAL -> {
                val ratio = if (baseTotalEnergy != null) {
                    val r = (overview.totalEnergyWh / baseTotalEnergy * 100f)
                    String.format(Locale.getDefault(), "%.1f%%", r)
                } else null
                Triple(getString(R.string.power_header_global), overview.totalEnergyWh, ratio)
            }
            else -> return
        }

        val effectiveTotalEnergyInfo = if (predictedWh != null && predictedMah != null) {
            com.battery.analysis.util.BatteryTotalEnergyInfo(
                totalWh = predictedWh,
                sourceDescription = "预估满电容量",
                equivalentMah = predictedMah
            )
        } else {
            totalEnergyInfo
        }

        val message = BatteryEnergyCalculator.formatEnergyConversionMessage(
            title = title,
            energyWh = energyWh,
            ratioStr = ratioStr,
            totalEnergyInfo = effectiveTotalEnergyInfo
        )
        showBubbleTooltip(anchorView, message, autoDismissMs = 0L)
    }

    /**
     * 弹出息屏、唤醒与深度睡眠各卡片的详细信息说明气泡弹框。
     * 息屏卡片呈现息屏指标及亮屏总耗电数据对比；唤醒卡片呈现唤醒指标及唤醒总次数与频次；深度睡眠卡片呈现深睡指标及深度睡眠率等健康度数据。
     *
     * @param anchorView 触发气泡弹窗的目标锚点卡片视图
     * @param cardType 卡片分类标识（[AppPowerUsageAdapter.CARD_SCREEN_OFF] 为息屏卡片，[AppPowerUsageAdapter.CARD_AWAKE] 为唤醒卡片，[AppPowerUsageAdapter.CARD_DEEP_SLEEP] 为深度睡眠卡片）
     */
    private fun showSleepAwakeCardDetailBubble(anchorView: View, cardType: Int) {
        val pkg = lastRenderedPackage
        val overview = pkg?.overviewStats
        if (overview == null) {
            showBubbleTooltip(anchorView, getString(R.string.power_metric_no_record), autoDismissMs = 0L)
            return
        }

        val totalEnergyInfo = pkg?.batterySnapshot?.totalEnergyInfo ?: powerManager.getTotalEnergyInfo()
        val fallbackCapacityWh = pkg?.batterySnapshot?.totalEnergyWh
            ?: totalEnergyInfo?.totalWh
            ?: powerManager.getTotalEnergyWh()
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }?.let {
                BatteryEnergyCalculator.calculateTotalEnergyWh(it)
            }
        val fallbackCapacityMah = totalEnergyInfo?.equivalentMah
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }
            ?: fallbackCapacityWh?.takeIf { it > 0f }?.let { (it * 1000f) / BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS }

        val (predictedWh, _) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(fallbackCapacityWh, fallbackCapacityMah)
        val nominalTotalWh = predictedWh?.takeIf { it > 0f } ?: fallbackCapacityWh?.takeIf { it > 0f }
        val nominalVoltage = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS

        val message = when (cardType) {
            AppPowerUsageAdapter.CARD_SCREEN_OFF -> {
                BatteryEnergyCalculator.formatScreenOffCardDetailMessage(
                    overview = overview,
                    nominalTotalWh = nominalTotalWh,
                    nominalVoltageVolts = nominalVoltage,
                    context = requireContext()
                )
            }
            AppPowerUsageAdapter.CARD_AWAKE -> {
                BatteryEnergyCalculator.formatAwakeCardDetailMessage(
                    overview = overview,
                    nominalTotalWh = nominalTotalWh,
                    nominalVoltageVolts = nominalVoltage,
                    context = requireContext()
                )
            }
            AppPowerUsageAdapter.CARD_DEEP_SLEEP -> {
                BatteryEnergyCalculator.formatDeepSleepCardDetailMessage(
                    overview = overview,
                    nominalTotalWh = nominalTotalWh,
                    nominalVoltageVolts = nominalVoltage,
                    context = requireContext()
                )
            }
            else -> return
        }

        showBubbleTooltip(anchorView, message, autoDismissMs = 0L)
    }

    /**
     * 弹出放电速度卡片（亮屏、息屏、全局）的详细信息说明气泡弹框。
     * 呈现当前放电速度、最近7天内统计放电速度与有效时长、满电可用时长、当前剩余续航（精确到秒）以及对应原理说明；
     * 并在亮屏、息屏与全局卡片弹框中统一呈现基于预估满电容量的预测基于容量（单位：Wh 与 mAh）。气泡弹窗不自动超时关闭，需用户手动轻触关闭。
     *
     * @param anchorView 触发气泡弹窗的目标锚点卡片视图
     * @param rowType 行分类标识（[ROW_SCREEN_ON] 为亮屏行，[ROW_SCREEN_OFF] 为息屏行，[ROW_GLOBAL] 为全局行）
     */
    private fun showDischargeSpeedDetailBubble(anchorView: View, rowType: Int) {
        val pkg = lastRenderedPackage
        val overview = pkg?.overviewStats

        val totalEnergyInfo = pkg?.batterySnapshot?.totalEnergyInfo ?: powerManager.getTotalEnergyInfo()
        val fallbackCapacityWh = pkg?.batterySnapshot?.totalEnergyWh
            ?: totalEnergyInfo?.totalWh
            ?: powerManager.getTotalEnergyWh()
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }?.let {
                BatteryEnergyCalculator.calculateTotalEnergyWh(it)
            }
        val fallbackCapacityMah = totalEnergyInfo?.equivalentMah
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }
            ?: fallbackCapacityWh?.takeIf { it > 0f }?.let { (it * 1000f) / BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS }

        val (totalCapacityWh, capacityMah) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(fallbackCapacityWh, fallbackCapacityMah)

        val sevenDays = adapter.getCachedSevenDaysStats()
        val currentRate = PowerDischargeMetricsViewBinder.getEffectiveDischargeRate(rowType, totalCapacityWh, overview, sevenDays)
        val (sevenDaysRate, sevenDaysDurationMs, fullDurationMs) = when (rowType) {
            ROW_SCREEN_ON -> Triple(
                sevenDays?.screenOnDischargeRatePercentPerHour,
                sevenDays?.screenOnDurationMs,
                sevenDays?.fullChargeScreenOnDurationMs
            )
            ROW_SCREEN_OFF -> Triple(
                sevenDays?.screenOffDischargeRatePercentPerHour,
                sevenDays?.screenOffDurationMs,
                sevenDays?.fullChargeScreenOffDurationMs
            )
            ROW_GLOBAL -> Triple(
                sevenDays?.globalDischargeRatePercentPerHour,
                sevenDays?.globalDurationMs,
                sevenDays?.fullChargeGlobalDurationMs
            )
            else -> Triple(null, null, null)
        }

        val batteryPercent = pkg?.batterySnapshot?.levelPercent?.toFloat()
        val (predictedWh, _) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(totalCapacityWh)
        val effectiveTotalWh = predictedWh ?: totalCapacityWh
        val remainingEnergyWh = if (effectiveTotalWh != null && effectiveTotalWh > 0f && batteryPercent != null && batteryPercent > 0f) {
            effectiveTotalWh * (batteryPercent.coerceIn(0f, 100f) / 100f)
        } else {
            pkg?.batterySnapshot?.energyWh
        }
        val tripleResult = adapter.getCachedTripleRuntimeResult() ?: BatteryEnergyCalculator.estimateTripleRuntimes(
            overview = overview,
            sevenDaysStats = sevenDays,
            batteryLevelPercent = batteryPercent,
            remainingEnergyWh = remainingEnergyWh,
            totalCapacityWh = effectiveTotalWh,
            tempCelsius = pkg?.batterySnapshot?.temperature,
            currentTrendPoints = pkg?.trendPoints,
            useSmoother = !isViewingSnapshot
        )

        val remEstimate = when (rowType) {
            ROW_SCREEN_ON -> tripleResult.screenOnEstimate
            ROW_SCREEN_OFF -> tripleResult.screenOffEstimate
            ROW_GLOBAL -> tripleResult.globalEstimate
            else -> null
        }
        val remDurationMs = remEstimate?.remainingMs

        val benchmarkRate = PowerDischargeMetricsViewBinder.calculateBenchmarkDischargeRate(
            benchmarkPowerWatts = remEstimate?.benchmarkPowerWatts,
            totalCapacityWh = totalCapacityWh,
            fallbackRate = currentRate
        )
        val rollingDurationMs = PowerDischargeMetricsViewBinder.getRollingDischargeDurationMs(rowType)

        val (sessionRate, sessionDurationMs) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            rowType = rowType,
            totalCapacityWh = totalCapacityWh,
            overview = overview
        )

        val effectiveFullDurationMs = sevenDays?.v2Result?.let {
            when (rowType) {
                ROW_SCREEN_ON -> it.screenOnFullRuntimeMs
                ROW_SCREEN_OFF -> it.screenOffFullRuntimeMs
                ROW_GLOBAL -> it.fullRuntimeMs
                else -> null
            }
        } ?: fullDurationMs
        val message = BatteryEnergyCalculator.formatDischargeSpeedCardDetailMessage(
            rowType = rowType,
            currentRatePercentPerHour = benchmarkRate,
            rollingRatePercentPerHour = currentRate,
            rollingDurationMs = rollingDurationMs,
            sevenDaysRatePercentPerHour = sevenDaysRate,
            sevenDaysDurationMs = sevenDaysDurationMs,
            fullDurationMs = effectiveFullDurationMs,
            predictedCapacityWh = totalCapacityWh,
            predictedCapacityMah = capacityMah,
            sceneScreenOnRatio = if (rowType == ROW_GLOBAL) sevenDays?.sceneScreenOnRatio else null,
            sceneFullDurationMs = if (rowType == ROW_GLOBAL) sevenDays?.fullChargeSceneCompositeDurationMs else null,
            remainingDurationMs = remDurationMs,
            v2Result = sevenDays?.v2Result,
            remainingEstimate = remEstimate,
            displayUnit = currentDisplayUnit,
            nominalVoltageVolts = BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS,
            sessionRatePercentPerHour = sessionRate,
            sessionDurationMs = sessionDurationMs,
            context = requireContext()
        )
        if (message.isNotBlank()) {
            val styledMessage = PowerDischargeMetricsViewBinder.formatDischargeSpeedBubbleMessage(message)
            showBubbleTooltip(anchorView, styledMessage, autoDismissMs = 0L)
        }
    }


    /**
     * 根据设备当前充放电状态智能应用界面模式：
     * 处于充电状态时呈现【充电统计】界面，底部页签动态更新为“充电”，隐藏放电大指标卡片与吸顶卡片容器，并刷新布局对齐贴顶；
     * 处于放电状态时呈现【耗电统计】界面，底部页签动态更新为“耗电”，恢复原生可折叠联动与下拉刷新能力。
     *
     * @param isCharging 系统当前是否处于充电状态
     * @param showToast 是否弹出智能切换提示 Toast
     */
    fun applySmartChargingMode(isCharging: Boolean, showToast: Boolean = false) {
        if (_binding == null) return
        currentDisplayTab = if (isCharging) 1 else 0

        // 智能联动更新 MainActivity 底部导航栏第一个页签的标题（充电 / 耗电）与图标
        (activity as? MainActivity)?.updateBottomNavPowerTab(isCharging)

        if (!powerManager.isPowerModeConfigured()) {
            adapter.setFirstTimeSetup(true, tempSelectedSetupMode, powerManager.isShizukuInstalled())
            binding.cardPowerMetrics.visibility = View.GONE
            return
        }

        adapter.setFirstTimeSetup(false)

        if (isCharging) {
            // 智能呈现【充电统计】界面并根据设置开启屏幕常亮
            currentDisplayTab = 1
            adapter.setDisplayTab(1)
            applyKeepScreenOn(true)
            binding.swipeRefreshLayout.isEnabled = false
            binding.swipeRefreshLayout.isRefreshing = false
            binding.tvPowerTitle.text = getString(R.string.charging_stats_title)
            binding.tvPowerCursorTime.text = ""
            binding.tvPowerCursorTime.visibility = View.GONE
            binding.cardPowerMetrics.visibility = View.GONE

            // 充电状态下完全禁用联动折叠：展开并锁定 AppBarLayout，恢复底部页签栏常驻展示
            binding.appbarPower.setExpanded(true, false)
            (binding.collapsingToolbar.layoutParams as? com.google.android.material.appbar.AppBarLayout.LayoutParams)?.let { params ->
                params.scrollFlags = 0
                binding.collapsingToolbar.layoutParams = params
            }
            binding.layoutExpandedHeader.alpha = 1f
            binding.layoutExpandedHeader.visibility = View.VISIBLE
            (activity as? MainActivity)?.setBottomNavigationVisibility(true)

            // 触发表层与内层容器重新布局
            binding.appbarPower.requestLayout()
            binding.coordinatorPower.requestLayout()

            stopDischargePolling()
            stopDischargeRuntimeTicker()
            renderChargingData()
            startChargingPolling()

            if (showToast) {
//                Toast.makeText(requireContext(), getString(R.string.toast_auto_switch_charging), Toast.LENGTH_SHORT).show()
            }
        } else {
            // 智能呈现【耗电统计】界面并恢复屏幕休眠
            currentDisplayTab = 0
            adapter.setDisplayTab(0)
            applyKeepScreenOn(false)
            binding.swipeRefreshLayout.isEnabled = true
            stopChargingPolling()
            startDischargeRuntimeTicker()
            binding.tvPowerTitle.text = getString(R.string.power_stats_title)
            binding.tvPowerCursorTime.text = ""
            binding.tvPowerCursorTime.visibility = View.GONE
            binding.cardPowerMetrics.visibility = View.VISIBLE
            binding.cardPowerMetrics.alpha = 1f
            binding.cardPowerMetrics.translationY = 0f
            binding.layoutTitleBar.alpha = 1f
            binding.layoutTitleBar.visibility = View.VISIBLE

            // 耗电模式下联动折叠能力交由 updateScrollLimitForShortList 自适应校准（一屏内完全禁用上滑，超出一屏时启用折叠）
            updateScrollLimitForShortList()
            binding.appbarPower.requestLayout()
            binding.coordinatorPower.requestLayout()

            if (showToast) {
//                Toast.makeText(requireContext(), getString(R.string.toast_auto_switch_discharging), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 当监听到连接外部电源（插入充电器）时触发，开启全新充电采样或接续进行中会话，并智能展示充电统计界面。
     */
    private fun onDevicePowerConnected() {
        if (_binding == null) return
        lastSevenDaysStatsCache = null
        lastSevenDaysCalculateTime = 0L
        val currentLevel = powerManager.getCurrentBatteryStatus().levelPercent
        val (_, type) = chargingManager.checkCurrentSystemChargingState()

        val isAlreadyCharging = chargingManager.isCharging() &&
                chargingManager.getCurrentSummary().isCharging &&
                chargingManager.getSamplePoints().isNotEmpty()

        if (!isAlreadyCharging) {
            chargingManager.onPowerConnected(currentLevel, type)
        }

        applySmartChargingMode(isCharging = true, showToast = true)
    }

    /**
     * 当监听到断开外部电源（拔掉充电器）时触发，更新界面展示模式切回耗电统计并重新加载最新放电数据。
     * 底层数据固化与归档已由后台监控服务与广播接收器原子保障，界面仅专注视图渲染切换与新周期数据展示。
     */
    private fun onDevicePowerDisconnected() {
        if (_binding == null) return
        lastSevenDaysStatsCache = null
        lastSevenDaysCalculateTime = 0L
        applySmartChargingMode(isCharging = false, showToast = true)
        loadData()
    }

    /**
     * 响应系统电池广播 ACTION_BATTERY_CHANGED，动态校准当前充电状态与界面展示。
     */
    private fun checkAndSyncChargingStatus() {
        if (_binding == null) return
        val isCharging = chargingManager.isCharging()
        val currentIsChargingTab = (currentDisplayTab == 1)
        if (isCharging != currentIsChargingTab) {
            applySmartChargingMode(isCharging = isCharging, showToast = false)
            if (isCharging) {
                onDevicePowerConnected()
            } else {
                onDevicePowerDisconnected()
            }
        } else {
            (activity as? MainActivity)?.updateBottomNavPowerTab(isCharging)
        }
        // 电池状态或电量变动时，静默刷新当前容量估算显示
        context?.let { ctx ->
            BatteryCapacityManager.getInstance(ctx).refreshEstimateAsync()
        }
    }

    /**
     * 启动充电数据前台实时监控与 UI 渲染协程。
     * 严格遵循亮屏监控刷新间隔配置调度更新：
     * 1. 消除前后台双重并发采样：若后台常驻监控服务 [BatteryMonitorService] 正在运行，直接复用后台服务生成的采样点；
     * 2. 若后台服务未运行，仅在配置允许亮屏采样时执行 [ChargingStatsManager.sampleCurrentPoint]；若配置为不采样(-1L)，则不产生硬件采样；
     * 3. 轮询延时严格对齐用户配置的亮屏刷新间隔（若为不采样则保持 2000L 界面刷新）。
     */
    private fun startChargingPolling() {
        chargingPollingJob?.cancel()
        chargingPollingJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val ctx = context ?: return@launch
            val onInterval = com.battery.analysis.service.BatteryMonitorService.getScreenOnIntervalMs(ctx)
            val shouldSample = onInterval != com.battery.analysis.service.BatteryMonitorService.INTERVAL_NEVER
            val pollInterval = if (onInterval == com.battery.analysis.service.BatteryMonitorService.INTERVAL_NEVER) {
                2000L
            } else {
                onInterval
            }

            while (isActive) {
                val isCharging = chargingManager.isCharging()
                val serviceAlive = com.battery.analysis.service.BatteryMonitorService.isServiceActive()
                val samplePoint = if (!isCharging) {
                    chargingManager.getSamplePoints().lastOrNull()
                } else if (serviceAlive) {
                    chargingManager.getSamplePoints().lastOrNull()
                } else if (shouldSample) {
                    chargingManager.sampleCurrentPoint()
                } else {
                    chargingManager.getSamplePoints().lastOrNull()
                }
                val summary = chargingManager.getCurrentSummary()
                val points = chargingManager.getSamplePoints()

                withContext(Dispatchers.Main) {
                    if (_binding != null && currentDisplayTab == 1) {
                        renderChargingData(summary, points, samplePoint)
                    }
                }
                delay(pollInterval)
            }
        }
    }

    /**
     * 停止正在运行的充电实时采样后台协程。
     */
    private fun stopChargingPolling() {
        chargingPollingJob?.cancel()
        chargingPollingJob = null
    }

    /** 放电数据前台轻量实时刷新协程（默认 2 秒一次） */
    private var dischargePollingJob: Job? = null

    /**
     * 取消放电数据前台自动刷新协程。
     * 耗电统计页面已移除前台定时自动刷新轮询，避免频繁自动刷新打扰用户浏览应用列表与统计指标；
     * 用户可通过顶部下拉手动刷新实时数据，或在重新进入界面时单次加载。
     */
    private fun startDischargePolling() {
        dischargePollingJob?.cancel()
        dischargePollingJob = null
    }

    /**
     * 停止正在运行的放电数据前台轻量实时刷新协程。
     */
    private fun stopDischargePolling() {
        dischargePollingJob?.cancel()
        dischargePollingJob = null
    }

    /** 放电剩余续航前台自然流逝心跳协程（周期性扣减流逝时长，确保分钟级倒计时及时刷新） */
    private var dischargeRuntimeTickerJob: Job? = null

    /**
     * 启动放电剩余续航前台挂钟自然流逝心跳协程。
     * 在用户停留在耗电统计页面期间，每 30 秒依据真实物理挂钟时间流逝，
     * 驱动适配器内的放电剩余续航卡片及时、平滑地单向自然递减，
     * 彻底消除停留在前台界面时剩余续航长时间静止不动的迟滞感。
     */
    private fun startDischargeRuntimeTicker() {
        dischargeRuntimeTickerJob?.cancel()
        dischargeRuntimeTickerJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(30_000L)
                if (!isActive) break
                if (!isViewingSnapshot && !chargingManager.isCharging() && currentDisplayTab == 0) {
                    adapter.tickRemainingRuntimeDecay()
                }
            }
        }
    }

    /**
     * 停止正在运行的放电剩余续航前台挂钟自然流逝心跳协程。
     */
    private fun stopDischargeRuntimeTicker() {
        dischargeRuntimeTickerJob?.cancel()
        dischargeRuntimeTickerJob = null
    }

    /**
     * 将轻量级放电更新数据包增量渲染至界面，更新各应用列表的切片 AVG 功耗与顶部核心瞬时指标。
     *
     * @param fullPackage 包含最新切片微积分应用列表与瞬时指标的完整数据包
     */
    private fun renderDischargeRealtimeIncremental(fullPackage: com.battery.analysis.manager.FullPowerDataPackage) {
        lastRenderedPackage = fullPackage
        val snapshot = fullPackage.batterySnapshot
        val overview = fullPackage.overviewStats

        // 1. 刷新概览卡片瞬时指标与放电速度容量基准
        val totalCapacityWh = snapshot.totalEnergyWh
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }?.let {
                BatteryEnergyCalculator.calculateTotalEnergyWh(it)
            }

        val (predictionCapacityWh, _) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(totalCapacityWh)
        val effectiveDischargeCapacityWh = predictionCapacityWh ?: totalCapacityWh

        val effectiveCurrentWh = if (effectiveDischargeCapacityWh != null && effectiveDischargeCapacityWh > 0f && snapshot.levelPercent in 1..100) {
            (snapshot.levelPercent / 100f) * effectiveDischargeCapacityWh
        } else {
            snapshot.energyWh
        }
        val lastUnplugWh = powerManager.getLastUnplugEnergyWh()
        val effectiveUnplugWh = if (lastUnplugWh != null && effectiveDischargeCapacityWh != null && lastUnplugWh > effectiveDischargeCapacityWh) {
            val unplugLevel = powerManager.getLastUnplugLevel().takeIf { it in 1..100 } ?: snapshot.levelPercent
            (unplugLevel / 100f) * effectiveDischargeCapacityWh
        } else {
            lastUnplugWh
        }

        adapter.updateOverviewMetrics(
            energyWh = effectiveCurrentWh,
            totalEnergyWh = effectiveDischargeCapacityWh,
            lastUnplugWh = effectiveUnplugWh,
            temp = snapshot.temperature,
            volt = snapshot.voltageVolts,
            isCharging = snapshot.isCharging
        )

        val onPowerStr = if (overview.screenOnPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.screenOnPowerWatts)
        } else {
            "--"
        }
        val avgPowerStr = if (overview.avgPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.avgPowerWatts)
        } else {
            "--"
        }
        val offPowerStr = if (overview.screenOffPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.screenOffPowerWatts)
        } else {
            "--"
        }

        binding.tvMetricScreenOnPower.setUnitText(onPowerStr)
        binding.tvMetricGlobalPower.setUnitText(avgPowerStr)
        binding.tvMetricScreenOffPower.setUnitText(offPowerStr)

        val (onSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_SCREEN_ON, effectiveDischargeCapacityWh, overview
        )
        val (offSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_SCREEN_OFF, effectiveDischargeCapacityWh, overview
        )
        val (globalSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_GLOBAL, effectiveDischargeCapacityWh, overview
        )

        binding.tvMetricScreenOnSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(onSessionRate))
        binding.tvMetricScreenOffSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(offSessionRate))
        binding.tvMetricGlobalSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(globalSessionRate))

        val effectiveRemainingWh = if (predictionCapacityWh != null && predictionCapacityWh > 0f && snapshot.levelPercent in 1..100) {
            predictionCapacityWh * (snapshot.levelPercent / 100f)
        } else {
            snapshot.energyWh
        }

        adapter.updateOverviewStats(
            overviewStats = overview,
            totalCapacityWh = predictionCapacityWh,
            batteryLevelPercent = snapshot.levelPercent.toFloat(),
            remainingEnergyWh = effectiveRemainingWh,
            tempCelsius = snapshot.temperature,
            trendPoints = fullPackage.trendPoints,
            forceRecalculateRuntime = false
        )

        // 异步更新过去 7 天加权放电统计速度与充满电使用时间（增量更新不重算剩余续航）
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val stats = com.battery.analysis.util.SevenDaysDischargeCalculator.calculateSevenDaysStats(
                context = appContext,
                currentOverview = overview,
                totalCapacityWh = predictionCapacityWh,
                baseTimestamp = System.currentTimeMillis(),
                currentTrendPoints = fullPackage.trendPoints
            )
            withContext(Dispatchers.Main) {
                if (isAdded && _binding != null) {
                    adapter.updateSevenDaysStats(stats, forceRecalculateRuntime = false)
                }
            }
        }

        // 2. 刷新应用列表（DiffUtil 会自动平滑更新 AVG 和 Duration 变动的条目）
        adapter.submitList(fullPackage.appList)
    }

    /**
     * 将当前或最新的充电统计数据包渲染更新至充电专属界面各卡片与三合一图表中。
     * 忠实同步底层管理器采样数据，确保图表完整呈现自充电起始点以来的全量走势，杜绝截断与时间轴错乱。
     *
     * @param summary 充电会话汇总数据实体 [ChargingSessionSummary]，若为空则由管理器内存获取
     * @param points 采样点历史列表 [List<ChargingSamplePoint>]，若为空则由管理器内存获取
     * @param latestPoint 最近一次采样的物理指标点 [ChargingSamplePoint]，可为空
     */
    private fun renderChargingData(
        summary: ChargingSessionSummary = chargingManager.getCurrentSummary(),
        points: List<ChargingSamplePoint> = chargingManager.getSamplePoints(),
        latestPoint: ChargingSamplePoint? = null
    ) {
        if (_binding == null) return
        val chargingView = adapter.getChargingBinding() ?: return
        setupChargingView(chargingView)
        val liveSnapshot = powerManager.getCurrentBatteryStatus()
        val currentPoint = latestPoint ?: points.lastOrNull() ?: ChargingSamplePoint(
            timestamp = System.currentTimeMillis(),
            powerWatts = summary.maxPowerWatts,
            batteryLevel = if (summary.currentLevel > 0) summary.currentLevel else liveSnapshot.levelPercent,
            temperature = if (summary.maxTemperature > 0f) summary.maxTemperature else liveSnapshot.temperature,
            voltageVolts = if (liveSnapshot.voltageVolts > 0.5f) liveSnapshot.voltageVolts else 3.85f,
            currentMa = if (liveSnapshot.voltageVolts > 0.5f && summary.maxPowerWatts > 0f) (summary.maxPowerWatts * 1000f / liveSnapshot.voltageVolts) else 0f
        )

        // 1. 同步更新三合一走势折线图 (功率: 绿/橙, 电量: 蓝, 温度: 红, 电压: 黄)
        chargingView.chargingChartView.setDisplayUnit(currentDisplayUnit)
        val currentChartPointsCount = chargingView.chargingChartView.getPointsCount()
        val isNewSession = summary.startTimestamp != lastRenderedSessionStart
        if (isNewSession || currentChartPointsCount == 0 || points.size != currentChartPointsCount || lastRenderedPointsCount == -1) {
            chargingView.chargingChartView.setData(points)
            val forceAppRefresh = isNewSession || lastRenderedPointsCount == -1
            lastRenderedPointsCount = points.size
            lastRenderedSessionStart = summary.startTimestamp
            refreshChargingAppEvents(force = forceAppRefresh)
        }
        if (chargingView.chargingChartView.getAppEventsCount() == 0 && lastLoadedChargingAppEvents.isNotEmpty()) {
            chargingView.chargingChartView.setAppEvents(lastLoadedChargingAppEvents)
        }

        // 2. 填充整合版大卡片：环形进度条与中心大字
        chargingView.circleProgressLevel.setProgress(currentPoint.batteryLevel)
        chargingView.tvChargingCurrentPercent.setUnitText("${currentPoint.batteryLevel}%")

        // 4. 充电状态标题与屏幕常亮灯泡控制
        chargingView.tvChargingStateTitle.text = if (summary.isCharging) {
            getString(R.string.power_status_charging)
        } else {
            getString(R.string.power_status_unplugged)
        }
        val prefs = requireContext().getSharedPreferences("charging_stats_prefs", Context.MODE_PRIVATE)
        val isKeepScreenOn = prefs.getBoolean(PREF_KEY_KEEP_SCREEN_ON, false)
        updateBulbVisual(isKeepScreenOn)

        // 5. 核心指标矩阵
        // 行 1：电池实时功率与 USB 充电输入功率
        val pWatts = currentPoint.powerWatts
        val batteryPowerText = if (pWatts < 0f || (!summary.isCharging && pWatts > 0f)) {
            String.format(Locale.getDefault(), "-%.2fW", abs(pWatts))
        } else {
            String.format(Locale.getDefault(), "+%.2fW", pWatts)
        }
        chargingView.tvMetricBatteryPower.setUnitText(batteryPowerText)

        // USB 输入功率：严格遵循方案 B，仅呈现底层真实硬件传感器物理采样，严禁任何人工经验折算（如除以 0.88f）
        val usbRealWatts = com.battery.analysis.util.SysfsBatterySampler.getUsbInputPowerWatts()
        val usbPowerText = if (usbRealWatts != null && usbRealWatts > 0.05f) {
            String.format(Locale.getDefault(), "%.1fW", usbRealWatts)
        } else if (summary.isCharging) {
            "--"
        } else {
            "0.0W"
        }
        chargingView.tvMetricUsbPower.setUnitText(usbPowerText)

        // 行 2（温度上方）：平均充电功率与峰值功率
        chargingView.tvMetricAvgPower.setUnitText(String.format(Locale.getDefault(), "%.2fW", summary.avgPowerWatts))
        chargingView.tvMetricMaxPower.setUnitText(String.format(Locale.getDefault(), "%.2fW", summary.maxPowerWatts))

        // 行 3：当前温度与充电期间最高温度
        chargingView.tvMetricTemp.setUnitText(String.format(Locale.getDefault(), "%.1f℃", currentPoint.temperature))
        chargingView.tvMetricMaxTemp.setUnitText(String.format(Locale.getDefault(), "%.1f℃", summary.maxTemperature))

        // 行 4（温度下方）：充电瞬时电流与电池电压
        chargingView.tvMetricCurrent.setUnitText(String.format(Locale.getDefault(), "%.0fmA", currentPoint.currentMa))
        chargingView.tvMetricVoltage.setUnitText(String.format(Locale.getDefault(), "%.3fv", currentPoint.voltageVolts))

        // 行 5：电池容量与标称等效能量
        val capacityMah = NormalApiProvider.getDesignCapacity(requireContext())
        if (capacityMah != null && capacityMah > 0f) {
            val nominalVoltage = com.battery.analysis.util.BatteryEnergyCalculator.DEFAULT_NOMINAL_VOLTAGE_VOLTS
            val nominalWh = (capacityMah * nominalVoltage) / 1000f
            if (currentDisplayUnit == PowerDisplayUnit.MAH) {
                chargingView.tvMetricCapacityEnergy.setUnitText("${capacityMah.toInt()}mAh (≈${String.format(Locale.getDefault(), "%.1f", nominalWh)}Wh)")
            } else {
                chargingView.tvMetricCapacityEnergy.setUnitText("${String.format(Locale.getDefault(), "%.1f", nominalWh)}Wh (≈${capacityMah.toInt()}mAh)")
            }
        } else {
            chargingView.tvMetricCapacityEnergy.text = "--"
        }

        // 6. 填充下方条形底栏卡片：左侧日期与时间范围换行，右侧亮屏与息屏指标上下严格对齐
        chargingView.tvChargingDate.text = formatChargingDate(summary.startTimestamp)
        chargingView.tvChargingTimeRange.text = formatChargingTimeRangeOnly(summary.startTimestamp, summary.endTimestamp)

        // 亮屏与息屏数据计算
        val screenOnDurationMs = (summary.getDurationMs() - summary.screenOffDurationMs).coerceAtLeast(0L)
        val screenOnLevelGain = (summary.getLevelGain() - summary.screenOffLevelGain).coerceAtLeast(0)
        val screenOnEnergyWh = (summary.chargedEnergyWh - summary.screenOffEnergyWh).coerceAtLeast(0f)

        // 第一行：亮屏数据（时间格式 00:00，百分比与能量）
        chargingView.tvChargingScreenOnDuration.text = formatDurationColon(screenOnDurationMs)
        chargingView.tvChargingScreenOnLevelGain.setUnitText("+$screenOnLevelGain%")
        chargingView.tvChargingScreenOnEnergyGain.setUnitText(BatteryEnergyCalculator.formatChargingGainEnergy(screenOnEnergyWh, currentDisplayUnit))

        // 第二行：息屏数据（时间格式 00:00，百分比与能量，与亮屏行严格列对齐）
        chargingView.tvChargingScreenOffDuration.text = formatDurationColon(summary.screenOffDurationMs)
        chargingView.tvChargingScreenOffLevelGain.setUnitText("+${summary.screenOffLevelGain}%")
        chargingView.tvChargingScreenOffEnergyGain.setUnitText(BatteryEnergyCalculator.formatChargingGainEnergy(summary.screenOffEnergyWh, currentDisplayUnit))
    }

    private var lastQueryAppEventsTime = 0L
    private var lastLoadedChargingAppEvents: List<com.battery.analysis.timeline.domain.AppTimelineEvent> = emptyList()

    /**
     * 异步查询并刷新充电期间的前台活跃应用事件列表到充电趋势图表中。
     * 支持防抖与强制刷新：从后台切回前台或新会话时无条件强制刷新。
     *
     * @param force 是否强制跳过时间防抖检查
     */
    private fun refreshChargingAppEvents(force: Boolean = false) {
        if (_binding == null) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastQueryAppEventsTime) < 5000L) {
            return
        }
        val summary = chargingManager.getCurrentSummary()
        val samplePoints = chargingManager.getSamplePoints()
        val startTs = when {
            summary.startTimestamp > 0L -> summary.startTimestamp
            samplePoints.isNotEmpty() && samplePoints.first().timestamp > 0L -> samplePoints.first().timestamp
            else -> 0L
        }
        if (startTs <= 0L) return
        val endTs = if (summary.endTimestamp > startTs) summary.endTimestamp else now
        lastQueryAppEventsTime = now

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val appEvents = powerManager.queryChargingAppTimelineEvents(startTs, endTs)
            withContext(Dispatchers.Main) {
                if (_binding != null) {
                    lastLoadedChargingAppEvents = appEvents
                    adapter.getChargingBinding()?.chargingChartView?.setAppEvents(appEvents)
                }
            }
        }
    }

    /**
     * 将充电起始时间戳格式化为纯日期字符串（如 "2026-09-07"）。
     *
     * @param startTs 充电开始时间戳（毫秒）
     * @return 格式化后的日期文本
     */
    private fun formatChargingDate(startTs: Long): String {
        val start = if (startTs > 0L) startTs else System.currentTimeMillis()
        return threadLocalDateFormatter.get()!!.format(Date(start))
    }

    /**
     * 将充电起止时间戳格式化为纯时间区间字符串（如 "11:28 ~ 11:39"）。
     *
     * @param startTs 充电开始时间戳（毫秒）
     * @param endTs 充电结束或最新采样时间戳（毫秒）
     * @return 格式化后的时间区间文本
     */
    private fun formatChargingTimeRangeOnly(startTs: Long, endTs: Long): String {
        val start = if (startTs > 0L) startTs else System.currentTimeMillis()
        val end = if (endTs >= start) endTs else System.currentTimeMillis()
        val formatter = threadLocalTimeRangeFormatter.get()!!
        return "${formatter.format(Date(start))}~${formatter.format(Date(end))}"
    }

    /**
     * 将充电持续时长（毫秒）格式化为冒号分隔的 00:00 或 00:00:00 风格字符串。
     *
     * @param durationMs 持续毫秒数
     * @return 格式化后的冒号分隔时长文本
     */
    private fun formatDurationColon(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.getDefault(), "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
        }
    }

    /**
     * 弹出高颜值充电统计全景指南与图表说明对话框。
     */
    private fun showChargingGuideDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_charging_stats_guide, null)
        val btnClose = dialogView.findViewById<TextView>(R.id.btn_dialog_charging_guide_close)

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        showAndTrackDialog(dialog)
        applyLongContentDialogStyle(dialog, dialogView)
    }

    /**
     * 弹出重置充电走势图表与统计数据的二次确认高颜值对话框。
     */
    private fun showChargingClearConfirmDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_charging_reset_confirm, null)

        val tvType = dialogView.findViewById<TextView>(R.id.tv_reset_preview_type)
        val tvTime = dialogView.findViewById<TextView>(R.id.tv_reset_preview_time)
        val tvSummary = dialogView.findViewById<TextView>(R.id.tv_reset_preview_summary)
        val btnCancel = dialogView.findViewById<TextView>(R.id.btn_dialog_reset_cancel)
        val btnConfirm = dialogView.findViewById<TextView>(R.id.btn_dialog_reset_confirm)

        val summary = chargingManager.getCurrentSummary()
        val points = chargingManager.getSamplePoints()

        val chargeType = com.battery.analysis.model.ChargingHistoryRecord.getLocalizedChargeType(requireContext(), summary.chargeType)
        tvType.text = "⚡ $chargeType"

        val durationMs = if (summary.endTimestamp >= summary.startTimestamp && summary.startTimestamp > 0L) {
            summary.endTimestamp - summary.startTimestamp
        } else {
            0L
        }
        val durationStr = formatDurationColon(durationMs)
        tvTime.text = getString(R.string.charging_card_charged_duration_format, durationStr)

        val gain = (summary.currentLevel - summary.startLevel).coerceAtLeast(0)
        val gainSign = if (gain >= 0) "+$gain%" else "$gain%"
        val pointCount = points.size
        tvSummary.setUnitText("🔋 ${summary.startLevel}% → ${summary.currentLevel}% ($gainSign)   •   📊 $pointCount")

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        btnCancel.setOnClickListener {
            dialog.dismiss()
        }

        btnConfirm.setOnClickListener {
            chargingManager.resetChargingStats()
            lastLoadedChargingAppEvents = emptyList()
            adapter.getChargingBinding()?.chargingChartView?.clearData()
            renderChargingData()
            Toast.makeText(requireContext(), getString(R.string.charging_reset_success), Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        showAndTrackDialog(dialog)
        applyDialogWindowStyle(dialog)
    }

    /**
     * 异步加载电池状态、放电曲线与应用使用场景数据（按当前活跃模式读取真实数据）。
     * 在后台 IO 协程中异步完成数据提取与时间轴状态构建，彻底消除主线程阻塞与下拉刷新卡顿。
     */
    fun loadData() {
        binding.swipeRefreshLayout.isRefreshing = true
        updateShizukuBannerState()
        checkNormalPermissionBanner()
        // 同步触发最新电池容量与电荷状态重新核算
        BatteryCapacityManager.getInstance(requireContext()).refreshEstimateAsync()

        val statsPrefs = requireContext().getSharedPreferences(PREFS_POWER_STATS, Context.MODE_PRIVATE)
        val isBgStatsEnabled = statsPrefs.getBoolean(PREF_KEY_ENABLE_BACKGROUND_STATS, false)

        loadDataJob?.cancel()
        loadDataJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            if (currentMode == PowerUsageManager.MODE_SHIZUKU && powerManager.isShizukuAuthorized()) {
                powerManager.grantUsageStatsPermissionViaShizuku()
            }
            val fullPackage = powerManager.loadPowerData(currentMode, enableBackgroundStats = isBgStatsEnabled)
            val timelineState = powerManager.buildTimelineState(fullPackage)

            withContext(Dispatchers.Main) {
                if (_binding == null) return@withContext
                checkNormalPermissionBanner()
                renderFullPowerData(fullPackage, timelineState)
                binding.swipeRefreshLayout.isRefreshing = false
            }
        }
    }

    /**
     * 格式化瓦时能量为人类可读字符串，精确到小数点后三位（如 "2.710Wh"、"3.460Wh"、"0.000Wh" 或 "<0.001Wh"）。
     *
     * @param wh 待格式化的瓦时能量数值
     * @return 格式化后的三位小数能量展示文本
     */
    private fun formatOverviewEnergy(wh: Float): String {
        return if (wh <= 0f) {
            "0.000Wh"
        } else if (wh < 0.001f) {
            "<0.001Wh"
        } else {
            String.format(Locale.getDefault(), "%.3fWh", wh)
        }
    }

    /**
     * 将解析出的完整耗电数据包渲染更新至界面各展示卡片与应用列表中。
     *
     * @param fullPackage 包含电池快照、核心指标、应用列表及走势点的完整数据包
     * @param prebuiltTimelineState 在后台异步线程预先构建的功耗时间轴状态对象，若为 null 则在当前线程回退构建
     * @param markAsRefreshed 是否标记本次为新完成的刷新并记录更新时间戳（从缓存恢复或查看快照时传 false）
     */
    private fun renderFullPowerData(
        fullPackage: com.battery.analysis.manager.FullPowerDataPackage,
        prebuiltTimelineState: com.battery.analysis.timeline.presentation.BatteryTimelineState? = null,
        markAsRefreshed: Boolean = true
    ) {
        lastRenderedPackage = fullPackage
        powerManager.setCachedPowerPackage(fullPackage)
        if (markAsRefreshed && !isViewingSnapshot) {
            com.battery.analysis.manager.AppLifecycleTracker.markDischargeRefreshed()
        }
        val snapshot = fullPackage.batterySnapshot
        val overview = fullPackage.overviewStats

        // 构建并绑定功耗时间轴最新状态（多选模式，优先复用后台异步预构建的 timelineState 避免主线程卡顿）
        val selectedMetrics = adapter.getSelectedMetrics(requireContext())
        val baseState = prebuiltTimelineState ?: powerManager.buildTimelineState(fullPackage, isHistoryRecord = isViewingSnapshot)
        val timelineState = baseState.copy(selectedMetrics = selectedMetrics, displayUnit = currentDisplayUnit)
        val lastUnplugWh = powerManager.getLastUnplugEnergyWh()
        val totalCapacityWh = snapshot.totalEnergyWh
            ?: powerManager.getTotalEnergyWh()
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }?.let {
                BatteryEnergyCalculator.calculateTotalEnergyWh(it)
            }
        val (predictionCapacityWh, _) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(totalCapacityWh)
        val baseTotalEnergy = predictionCapacityWh?.takeIf { it > 0f } ?: totalCapacityWh?.takeIf { it > 0f }
        val effectiveTotalWh = predictionCapacityWh ?: totalCapacityWh

        val effectiveCurrentWh = if (effectiveTotalWh != null && effectiveTotalWh > 0f && snapshot.levelPercent in 1..100) {
            (snapshot.levelPercent / 100f) * effectiveTotalWh
        } else {
            snapshot.energyWh
        }
        val effectiveUnplugWh = if (lastUnplugWh != null && effectiveTotalWh != null && lastUnplugWh > effectiveTotalWh) {
            val unplugLevel = powerManager.getLastUnplugLevel().takeIf { it in 1..100 } ?: snapshot.levelPercent
            (unplugLevel / 100f) * effectiveTotalWh
        } else {
            lastUnplugWh
        }

        adapter.updateOverviewMetrics(
            energyWh = effectiveCurrentWh,
            totalEnergyWh = effectiveTotalWh,
            lastUnplugWh = effectiveUnplugWh,
            temp = snapshot.temperature,
            volt = snapshot.voltageVolts,
            isCharging = snapshot.isCharging,
            timelineState = timelineState
        )

        // 2. 刷新核心功耗指标卡片（按图一三行四列高密结构：亮屏 / 息屏 / 全局，每行呈现：图标 + 时长占比 + 能量占比 + 功率 + 续航）
        val onEnergy = overview.screenOnEnergyWh
        val offEnergy = overview.screenOffEnergyWh
        val totalEnergy = overview.totalEnergyWh

        // 异步预计算时间轴前缀和索引数据，赋能 120Hz 游标探查零延迟无感联动
        val capWh = predictionCapacityWh ?: totalCapacityWh
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val prefix = com.battery.analysis.timeline.util.TimelinePrefixSumCalculator.buildPrefixData(
                timelineState = timelineState,
                overviewStats = overview,
                totalCapacityWh = capWh
            )
            withContext(Dispatchers.Main) {
                if (isAdded && _binding != null) {
                    currentPrefixData = prefix
                }
            }
        }


        val onEnergyRatioStr = if (baseTotalEnergy != null) {
            val ratio = (onEnergy / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val offEnergyRatioStr = if (baseTotalEnergy != null) {
            val ratio = (offEnergy / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val globalEnergyRatioStr = if (baseTotalEnergy != null) {
            val ratio = (totalEnergy / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val onDurationMs = if (overview.screenOnDurationMs > 0L) overview.screenOnDurationMs else parseDurationTextToMs(overview.screenOnDurationText)
        val offDurationMs = if (overview.screenOffDurationMs > 0L) overview.screenOffDurationMs else parseDurationTextToMs(overview.screenOffDurationText)
        val totalDurationMs = if (overview.totalDurationMs > 0L) overview.totalDurationMs else parseDurationTextToMs(overview.totalDurationText)

        val onDurationRatioStr = if (totalDurationMs > 0L) {
            val ratio = (onDurationMs.toDouble() / totalDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "0.0%"
        }

        val offDurationRatioStr = if (totalDurationMs > 0L) {
            val ratio = (offDurationMs.toDouble() / totalDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "0.0%"
        }

        val onDurationStr = formatCardDuration(onDurationMs, overview.screenOnDurationText)
        val offDurationStr = formatCardDuration(offDurationMs, overview.screenOffDurationText)
        val totalDurationStr = formatCardDuration(totalDurationMs, overview.totalDurationText)

        val onPowerStr = if (overview.screenOnPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.screenOnPowerWatts)
        } else {
            "--"
        }
        val avgPowerStr = if (overview.avgPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.avgPowerWatts)
        } else {
            "--"
        }
        val offPowerStr = if (overview.screenOffPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.screenOffPowerWatts)
        } else {
            "--"
        }

        val (onSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_SCREEN_ON, capWh, overview
        )
        val (offSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_SCREEN_OFF, capWh, overview
        )
        val (globalSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_GLOBAL, capWh, overview
        )

        // 第一行：亮屏数据（图标已由 XML 设置）
        val onEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(onEnergy, currentDisplayUnit)
        binding.tvMetricScreenOnTime.setUnitText(formatValueWithSmallPercent(onDurationStr, onDurationRatioStr))
        binding.tvMetricScreenOnEnergy.setUnitText(formatValueWithSmallPercent(onEnergyText, onEnergyRatioStr))
        binding.tvMetricScreenOnPower.setUnitText(onPowerStr)
        binding.tvMetricScreenOnSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(onSessionRate))

        // 第二行：息屏数据
        val offEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(offEnergy, currentDisplayUnit)
        binding.tvMetricScreenOffTime.setUnitText(formatValueWithSmallPercent(offDurationStr, offDurationRatioStr))
        binding.tvMetricScreenOffEnergy.setUnitText(formatValueWithSmallPercent(offEnergyText, offEnergyRatioStr))
        binding.tvMetricScreenOffPower.setUnitText(offPowerStr)
        binding.tvMetricScreenOffSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(offSessionRate))

        // 第三行：全局数据
        val totalEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(totalEnergy, currentDisplayUnit)
        binding.tvMetricGlobalTime.setUnitText(formatValueWithSmallPercent(totalDurationStr, "100%"))
        binding.tvMetricGlobalEnergy.setUnitText(formatValueWithSmallPercent(totalEnergyText, globalEnergyRatioStr))
        binding.tvMetricGlobalPower.setUnitText(avgPowerStr)
        binding.tvMetricGlobalSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(globalSessionRate))
        updateSummaryDurationProgressBars(onDurationMs, offDurationMs, totalDurationMs)

        // 2.1 刷新列表内放电速度概览卡片（包含全局放电速度、亮屏放电速度、息屏放电速度三个主要模块）
        val currentLevel = snapshot.levelPercent.toFloat()
        val currentEnergy = snapshot.energyWh
        val currentTemp = snapshot.temperature
        val isFullDischargeRefresh = markAsRefreshed && !isViewingSnapshot
        val currentCachedSevenDays = adapter.getCachedSevenDaysStats()
            ?: lastSevenDaysStatsCache
            ?: powerManager.getCachedSevenDaysStats()
        val hasSevenDaysStats = currentCachedSevenDays != null

        // 统一单次原子刷新交付：若即将启动后台协程更新 7 天历史统计大盘，
        // 主线程第一阶段仅更新基础指标并复用平滑缓存，不强制重算续航，
        // 将权威重算推迟至后台 7 天统计计算完毕后单次原子交付，彻底杜绝 100~300ms 内旧新统计二次刷新跳变踩踏
        val baseTsNow = System.currentTimeMillis()
        val isWithinSevenDaysDebounce = (lastSevenDaysStatsCache != null && (baseTsNow - lastSevenDaysCalculateTime) in 0..20_000L)
        val willLaunchAsyncSevenDays = isFullDischargeRefresh && !isWithinSevenDaysDebounce
        val shouldForceRecalculateNow = isFullDischargeRefresh && hasSevenDaysStats && !willLaunchAsyncSevenDays

        val effectiveRemainingWh = if (predictionCapacityWh != null && predictionCapacityWh > 0f && currentLevel != null && currentLevel in 1f..100f) {
            predictionCapacityWh * (currentLevel / 100f)
        } else {
            currentEnergy
        }

        adapter.updateOverviewStats(
            overviewStats = overview,
            totalCapacityWh = predictionCapacityWh,
            batteryLevelPercent = currentLevel,
            remainingEnergyWh = effectiveRemainingWh,
            tempCelsius = currentTemp,
            trendPoints = fullPackage.trendPoints,
            sevenDaysStats = currentCachedSevenDays,
            forceRecalculateRuntime = shouldForceRecalculateNow
        )

        // 异步更新过去 7 天加权放电统计速度与充满电使用时间（仅在全量有效刷新时启动异步计算，防抖期内/缓存恢复严格保持已有缓存，杜绝重复计算与续航跳动）
        if (isFullDischargeRefresh) {
            val baseTs = System.currentTimeMillis()
            val fullDataAppContext = requireContext().applicationContext
            // 20 秒内高频连续刷新时复用上次已计算好的 7 天加权统计，避免重复扫描 SQLite 历史数据库造成 CPU 功耗尖峰
            val cachedStats = lastSevenDaysStatsCache
            if (cachedStats != null && (baseTs - lastSevenDaysCalculateTime) in 0..20_000L) {
                adapter.updateSevenDaysStats(cachedStats, forceRecalculateRuntime = false)
            } else {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    val stats = com.battery.analysis.util.SevenDaysDischargeCalculator.calculateSevenDaysStats(
                        context = fullDataAppContext,
                        currentOverview = overview,
                        totalCapacityWh = predictionCapacityWh,
                        baseTimestamp = baseTs,
                        currentTrendPoints = lastRenderedPackage?.trendPoints
                    )
                    lastSevenDaysCalculateTime = baseTs
                    lastSevenDaysStatsCache = stats
                    powerManager.setCachedSevenDaysStats(stats)
                    withContext(Dispatchers.Main) {
                        if (isAdded && _binding != null) {
                            adapter.updateSevenDaysStats(stats, forceRecalculateRuntime = true)
                        }
                    }
                }
            }
        } else if (isViewingSnapshot && currentLoadedSnapshotRecord != null) {
            // 查看历史快照时，仅按快照静态历史点异步检索一次
            val baseTs = currentLoadedSnapshotRecord?.id ?: System.currentTimeMillis()
            val fullDataAppContext = requireContext().applicationContext
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val stats = com.battery.analysis.util.SevenDaysDischargeCalculator.calculateSevenDaysStats(
                    context = fullDataAppContext,
                    currentOverview = null,
                    totalCapacityWh = predictionCapacityWh,
                    baseTimestamp = baseTs,
                    currentTrendPoints = null
                )
                withContext(Dispatchers.Main) {
                    if (isAdded && _binding != null) {
                        adapter.updateSevenDaysStats(stats, forceRecalculateRuntime = false)
                    }
                }
            }
        }

        // 3. 刷新应用场景列表
        adapter.submitList(fullPackage.appList)

        // 4. 根据当前开关状态同步卡片与列表后台指标可见性
        val statsPrefs = requireContext().getSharedPreferences(PREFS_POWER_STATS, Context.MODE_PRIVATE)
        val isBgStats = statsPrefs.getBoolean(PREF_KEY_ENABLE_BACKGROUND_STATS, false)
        updateBackgroundStatsVisibility(isBgStats)

        // 5. 依据列表数据量动态校准上滑边界
        updateScrollLimitForShortList()
    }

    /**
     * 同步刷新顶部核心功耗指标卡片内亮屏与息屏时长下方的 2dp 占比微条进度。
     *
     * @param onDurationMs 亮屏累计物理时长（单位：毫秒）
     * @param offDurationMs 息屏累计物理时长（单位：毫秒）
     * @param totalDurationMs 总统计周期物理时长（单位：毫秒）
     */
    private fun updateSummaryDurationProgressBars(
        onDurationMs: Long,
        offDurationMs: Long,
        totalDurationMs: Long
    ) {
        if (_binding == null) return
        binding.progressMetricScreenOnRatio.progress =
            PowerDischargeMetricsViewBinder.calculateDurationRatioProgress(onDurationMs, totalDurationMs)
        binding.progressMetricScreenOffRatio.progress =
            PowerDischargeMetricsViewBinder.calculateDurationRatioProgress(offDurationMs, totalDurationMs)
    }

    /**
     * 将包含数值和括号百分比的文本（如 "02h27m (69.8%)" 或 "4.391Wh (17.3%)"）转换为富文本，
     * 括号前保留单个空格间隔，并将括号及内部百分比整体按比例缩小、恢复常规字重并应用次要灰阶色调，突出主数值可读性。
     *
     * @param mainText 前置主要数值文本（如 "02h27m" 或 "4.391Wh"）
     * @param percentText 括号内的百分比文本（如 "69.8%" 或 "100%"）
     * @return 格式化后的富文本对象 [CharSequence]
     */
    private fun formatValueWithSmallPercent(mainText: String, percentText: String): CharSequence {
        val percentColor = context?.let { ContextCompat.getColor(it, R.color.power_summary_percent_text) }
        return UnitSpanFormatter.formatValueWithSmallPercent(
            mainText = mainText,
            percentText = percentText,
            percentColor = percentColor
        )
    }

    /**
     * 将毫秒时长按 "00m00s" 规范格式化为紧凑友好文本。
     * 当小于 1 小时时展示为分秒格式（如 "00m00s"、"13m44s"、"49m55s"）；
     * 当大于等于 1 小时且小于 1 天时展示为时分格式（如 "01h03m"）；
     * 当大于等于 1 天时展示为天时格式（如 "01d03h"）。
     *
     * @param ms 物理持续时长毫秒值
     * @param fallbackText 当毫秒值为 0 或无效时的备用文本
     * @return 格式化后的紧凑时长字符串（如 "00m00s"、"13m44s"）
     */
    private fun formatCardDuration(ms: Long, fallbackText: String): String {
        if (ms <= 0L) {
            return if (fallbackText.isNotBlank()) fallbackText else "00m00s"
        }
        val totalSec = ms / 1000L
        val days = totalSec / 86400L
        val hours = (totalSec % 86400L) / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return when {
            days > 0L -> String.format(Locale.getDefault(), "%02dd%02dh", days, hours)
            hours > 0L -> String.format(Locale.getDefault(), "%02dh%02dm", hours, minutes)
            else -> String.format(Locale.getDefault(), "%02dm%02ds", minutes, seconds)
        }
    }

    /**
     * 响应时间轴游标滑动事件，以高能效方式实时联动刷新顶部核心功耗指标卡片。
     * 展示从起始点至当前游标触控时刻的阶段累计数据，并在耗电统计主标题右侧以 12sp 规格动态呈现当前游标时间点。
     *
     * @param subStats 阶段子区间累计统计快照对象
     */
    private fun updateCursorPowerMetrics(subStats: com.battery.analysis.timeline.util.SubIntervalOverviewStats) {
        if (_binding == null) return

        val totalDurationMs = subStats.totalDurationMs
        val onDurationMs = subStats.screenOnDurationMs
        val offDurationMs = subStats.screenOffDurationMs

        val onDurationRatioStr = if (totalDurationMs > 0L) {
            val ratio = (onDurationMs.toDouble() / totalDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "0.0%"
        }

        val offDurationRatioStr = if (totalDurationMs > 0L) {
            val ratio = (offDurationMs.toDouble() / totalDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "0.0%"
        }

        val onDurationStr = formatCardDuration(onDurationMs, "")
        val offDurationStr = formatCardDuration(offDurationMs, "")
        val totalDurationStr = formatCardDuration(totalDurationMs, "")

        val baseTotalEnergy = currentPrefixData?.totalCapacityWh?.takeIf { it > 0f }
            ?: lastRenderedPackage?.batterySnapshot?.totalEnergyWh?.takeIf { it > 0f }

        val onEnergyRatioStr = if (baseTotalEnergy != null && baseTotalEnergy > 0f) {
            val ratio = (subStats.screenOnEnergyWh / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val offEnergyRatioStr = if (baseTotalEnergy != null && baseTotalEnergy > 0f) {
            val ratio = (subStats.screenOffEnergyWh / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val globalEnergyRatioStr = if (baseTotalEnergy != null && baseTotalEnergy > 0f) {
            val ratio = (subStats.totalEnergyWh / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val onPowerStr = if (subStats.screenOnPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", subStats.screenOnPowerWatts)
        } else {
            "--"
        }
        val avgPowerStr = if (subStats.avgPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", subStats.avgPowerWatts)
        } else {
            "--"
        }
        val offPowerStr = if (subStats.screenOffPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", subStats.screenOffPowerWatts)
        } else {
            "--"
        }

        // 第一行：亮屏数据
        val onEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(subStats.screenOnEnergyWh, currentDisplayUnit)
        binding.tvMetricScreenOnTime.setUnitText(formatValueWithSmallPercent(onDurationStr, onDurationRatioStr))
        binding.tvMetricScreenOnEnergy.setUnitText(formatValueWithSmallPercent(onEnergyText, onEnergyRatioStr))
        binding.tvMetricScreenOnPower.setUnitText(onPowerStr)
        binding.tvMetricScreenOnSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(subStats.screenOnDischargeRate))

        // 第二行：息屏数据
        val offEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(subStats.screenOffEnergyWh, currentDisplayUnit)
        binding.tvMetricScreenOffTime.setUnitText(formatValueWithSmallPercent(offDurationStr, offDurationRatioStr))
        binding.tvMetricScreenOffEnergy.setUnitText(formatValueWithSmallPercent(offEnergyText, offEnergyRatioStr))
        binding.tvMetricScreenOffPower.setUnitText(offPowerStr)
        binding.tvMetricScreenOffSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(subStats.screenOffDischargeRate))

        // 第三行：全局数据
        val totalEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(subStats.totalEnergyWh, currentDisplayUnit)
        binding.tvMetricGlobalTime.setUnitText(formatValueWithSmallPercent(totalDurationStr, "100%"))
        binding.tvMetricGlobalEnergy.setUnitText(formatValueWithSmallPercent(totalEnergyText, globalEnergyRatioStr))
        binding.tvMetricGlobalPower.setUnitText(avgPowerStr)
        binding.tvMetricGlobalSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(subStats.globalDischargeRate))
        updateSummaryDurationProgressBars(onDurationMs, offDurationMs, totalDurationMs)

        // 动态指示当前查看阶段的时间点，在主标题右侧以 12sp 规格呈现
        val timeStr = threadLocalCursorTimeFormatter.get()?.format(Date(subStats.targetTimestamp)) ?: ""
        binding.tvPowerTitle.text = getString(R.string.power_stats_title)
        if (timeStr.isNotEmpty()) {
            binding.tvPowerCursorTime.text = "($timeStr)"
            binding.tvPowerCursorTime.visibility = View.VISIBLE
        } else {
            binding.tvPowerCursorTime.text = ""
            binding.tvPowerCursorTime.visibility = View.GONE
        }
    }

    /**
     * 还原顶部核心功耗指标卡片至全周期静态统计数据，并重置标题文本与清空隐藏游标时刻。
     */
    private fun restoreNormalPowerMetrics() {
        if (_binding == null) return
        val pkg = lastRenderedPackage ?: return
        val overview = pkg.overviewStats
        val snapshot = pkg.batterySnapshot

        val onEnergy = overview.screenOnEnergyWh
        val offEnergy = overview.screenOffEnergyWh
        val totalEnergy = overview.totalEnergyWh
        val totalCapacityWh = snapshot.totalEnergyWh
            ?: powerManager.getTotalEnergyWh()
            ?: powerManager.getEffectiveDeviceCapacityMah().takeIf { it > 0f }?.let {
                BatteryEnergyCalculator.calculateTotalEnergyWh(it)
            }
        val (predictionCapacityWh, _) = BatteryCapacityManager.getInstance(requireContext())
            .getPredictedFullCapacityWithFallback(totalCapacityWh)
        val baseTotalEnergy = predictionCapacityWh?.takeIf { it > 0f } ?: totalCapacityWh?.takeIf { it > 0f }

        val onEnergyRatioStr = if (baseTotalEnergy != null) {
            val ratio = (onEnergy / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val offEnergyRatioStr = if (baseTotalEnergy != null) {
            val ratio = (offEnergy / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val globalEnergyRatioStr = if (baseTotalEnergy != null) {
            val ratio = (totalEnergy / baseTotalEnergy * 100f)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "--%"
        }

        val onDurationMs = if (overview.screenOnDurationMs > 0L) overview.screenOnDurationMs else parseDurationTextToMs(overview.screenOnDurationText)
        val offDurationMs = if (overview.screenOffDurationMs > 0L) overview.screenOffDurationMs else parseDurationTextToMs(overview.screenOffDurationText)
        val totalDurationMs = if (overview.totalDurationMs > 0L) overview.totalDurationMs else parseDurationTextToMs(overview.totalDurationText)

        val onDurationRatioStr = if (totalDurationMs > 0L) {
            val ratio = (onDurationMs.toDouble() / totalDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "0.0%"
        }

        val offDurationRatioStr = if (totalDurationMs > 0L) {
            val ratio = (offDurationMs.toDouble() / totalDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
            String.format(Locale.getDefault(), "%.1f%%", ratio)
        } else {
            "0.0%"
        }

        val onDurationStr = formatCardDuration(onDurationMs, overview.screenOnDurationText)
        val offDurationStr = formatCardDuration(offDurationMs, overview.screenOffDurationText)
        val totalDurationStr = formatCardDuration(totalDurationMs, overview.totalDurationText)

        val onPowerStr = if (overview.screenOnPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.screenOnPowerWatts)
        } else {
            "--"
        }
        val avgPowerStr = if (overview.avgPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.avgPowerWatts)
        } else {
            "--"
        }
        val offPowerStr = if (overview.screenOffPowerWatts >= 0.05f) {
            String.format(Locale.getDefault(), "%.2fW", overview.screenOffPowerWatts)
        } else {
            "--"
        }

        val capWh = predictionCapacityWh ?: totalCapacityWh
        val (onSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_SCREEN_ON, capWh, overview
        )
        val (offSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_SCREEN_OFF, capWh, overview
        )
        val (globalSessionRate, _) = PowerDischargeMetricsViewBinder.calculateSessionDischargeRate(
            BatteryEnergyCalculator.ROW_GLOBAL, capWh, overview
        )

        val onEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(onEnergy, currentDisplayUnit)
        binding.tvMetricScreenOnTime.setUnitText(formatValueWithSmallPercent(onDurationStr, onDurationRatioStr))
        binding.tvMetricScreenOnEnergy.setUnitText(formatValueWithSmallPercent(onEnergyText, onEnergyRatioStr))
        binding.tvMetricScreenOnPower.setUnitText(onPowerStr)
        binding.tvMetricScreenOnSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(onSessionRate))

        val offEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(offEnergy, currentDisplayUnit)
        binding.tvMetricScreenOffTime.setUnitText(formatValueWithSmallPercent(offDurationStr, offDurationRatioStr))
        binding.tvMetricScreenOffEnergy.setUnitText(formatValueWithSmallPercent(offEnergyText, offEnergyRatioStr))
        binding.tvMetricScreenOffPower.setUnitText(offPowerStr)
        binding.tvMetricScreenOffSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(offSessionRate))

        val totalEnergyText = BatteryEnergyCalculator.formatDisplayEnergy(totalEnergy, currentDisplayUnit)
        binding.tvMetricGlobalTime.setUnitText(formatValueWithSmallPercent(totalDurationStr, "100%"))
        binding.tvMetricGlobalEnergy.setUnitText(formatValueWithSmallPercent(totalEnergyText, globalEnergyRatioStr))
        binding.tvMetricGlobalPower.setUnitText(avgPowerStr)
        binding.tvMetricGlobalSpeed.setUnitText(PowerDischargeMetricsViewBinder.formatDischargeRateSpannable(globalSessionRate))
        updateSummaryDurationProgressBars(onDurationMs, offDurationMs, totalDurationMs)

        binding.tvPowerTitle.text = getString(R.string.power_stats_title)
        binding.tvPowerCursorTime.text = ""
        binding.tvPowerCursorTime.visibility = View.GONE
    }


    /**
     * 从历史快照等字符串中解析时长文本为物理毫秒值。
     * 支持形如 "1d03h"、"1h03m"、"13m44s" 或 "13:44" 等格式。
     *
     * @param text 格式化时长字符串
     * @return 解析出的物理毫秒数，无法解析时返回 0L
     */
    private fun parseDurationTextToMs(text: String): Long {
        if (text.isBlank() || text == "--") return 0L
        var totalMs = 0L
        val dayMatch = Regex("(\\d+)d").find(text)
        val hourMatch = Regex("(\\d+)h").find(text)
        val minMatch = Regex("(\\d+)m").find(text)
        val secMatch = Regex("(\\d+)s").find(text)
        val colonMatch = Regex("(\\d+):(\\d+)(?::(\\d+))?").find(text)

        if (colonMatch != null) {
            val parts = colonMatch.destructured
            if (parts.component3().isNotEmpty()) {
                val h = parts.component1().toLongOrNull() ?: 0L
                val m = parts.component2().toLongOrNull() ?: 0L
                val s = parts.component3().toLongOrNull() ?: 0L
                return (h * 3600L + m * 60L + s) * 1000L
            } else {
                val m = parts.component1().toLongOrNull() ?: 0L
                val s = parts.component2().toLongOrNull() ?: 0L
                return (m * 60L + s) * 1000L
            }
        }

        dayMatch?.groupValues?.get(1)?.toLongOrNull()?.let { totalMs += it * 86400000L }
        hourMatch?.groupValues?.get(1)?.toLongOrNull()?.let { totalMs += it * 3600000L }
        minMatch?.groupValues?.get(1)?.toLongOrNull()?.let { totalMs += it * 60000L }
        secMatch?.groupValues?.get(1)?.toLongOrNull()?.let { totalMs += it * 1000L }
        return totalMs
    }

    /**
     * 根据当前工作模式更新后台统计开关容器的可见性：
     * 耗电统计页的后台统计开关仅在 Shizuku 模式下显示，标准模式下直接隐藏该容器。
     */
    private fun updateBackgroundStatsSwitchVisibility() {
        if (_binding == null) return
        val isShizuku = currentMode == PowerUsageManager.MODE_SHIZUKU
        adapter.sceneHeaderHolder?.binding?.layoutBackgroundStatsContainer?.visibility = if (isShizuku) View.VISIBLE else View.GONE
    }

    /**
     * 更新应用使用场景列表中后台统计数据的显示与隐藏状态。
     * 顶部核心指标卡片与折叠吸顶 Mini 卡片始终聚焦于【亮屏】、【息屏】与【全局】物理三态，
     * 此开关专门控制列表适配器切换展示纯前台或前后台组合数据，以及是否在列表中展示仅在后台运行的应用。
     *
     * @param show 是否在应用列表中展示后台运行应用及各应用后台工时与能耗
     */
    private fun updateBackgroundStatsVisibility(show: Boolean) {
        adapter.setShowBackgroundStats(show)
        updateScrollLimitForShortList()
    }

    /**
     * 更新应用使用列表卡片标题，展示当前实际呈现的应用数量（如“使用列表(12)”）。
     *
     * @param count 当前列表展示的应用条目总数
     */
    private fun updateUsageListTitle(count: Int) {
        if (_binding == null) return
        adapter.sceneHeaderHolder?.binding?.tvSceneTitle?.text = getString(R.string.power_usage_list_format, count)
    }

    /**
     * 依据当前应用列表数据行数与实际内容总高度，自适应校准上滑最大滚动边界。
     * 耗电统计模式下确保 CollapsingToolbarLayout 具有原生联动折叠能力，
     * 允许用户上滑折叠标题栏以扩大可视区域，并灵敏联动收缩底部页签栏，杜绝误锁定展开导致无法滚动或底部内容被遮挡。
     * 具备严格的标志位双重幂等校验，状态未变时绝不修改 LayoutParams，粉碎布局死循环。
     */
    private fun updateScrollLimitForShortList() {
        if (_binding == null || currentDisplayTab != 0) return
        binding.recyclerAppUsage.post {
            if (_binding == null || currentDisplayTab != 0) return@post
            val coordinatorH = binding.coordinatorPower.height
            if (coordinatorH <= 0) return@post

            val collapsingToolbarParams = binding.collapsingToolbar.layoutParams as? com.google.android.material.appbar.AppBarLayout.LayoutParams ?: return@post
            // 耗电模式下始终保证标题栏支持原生折叠与上滑收拢，确保即使只有单个或少量应用，用户也能向上滑动收缩底部页签并完全呈现应用能耗详情
            val targetFlags = com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED

            // 仅在目标标志位与当前生效标志位不一致时才重新赋值 LayoutParams，杜绝无谓的 requestLayout 导致 120Hz 刷新死循环
            if (collapsingToolbarParams.scrollFlags != targetFlags || lastAppliedScrollFlags != targetFlags) {
                collapsingToolbarParams.scrollFlags = targetFlags
                lastAppliedScrollFlags = targetFlags
                binding.collapsingToolbar.layoutParams = collapsingToolbarParams
            }
        }
    }

    /**
     * 弹出耗电历史快照列表弹窗，供用户浏览与选择加载历史快照或删除历史记录。
     */
    private fun showPowerHistoryDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_power_history, null)
        val tvDialogTitle = dialogView.findViewById<TextView>(R.id.tv_dialog_title)
        val rvHistory = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_power_history)
        val layoutEmpty = dialogView.findViewById<View>(R.id.layout_empty_history)
        val btnClose = dialogView.findViewById<ImageView>(R.id.btn_dialog_close)
        val btnClearAll = dialogView.findViewById<ImageView>(R.id.btn_dialog_clear_all)

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        val historyDb = com.battery.analysis.db.PowerUsageDbHelper.getInstance(requireContext())
        lateinit var historyAdapter: PowerHistoryAdapter

        fun reloadHistoryList() {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                // 若当前处于放电中，主动持久化当前最新的放电进度草稿，确保短时间刚拔电也能立即可见且数据最新
                try {
                    val powerManager = com.battery.analysis.manager.PowerUsageManager.getInstance(requireContext())
                    val status = powerManager.getCurrentBatteryStatus()
                    if (!status.isCharging && powerManager.getLastUnplugTime() > 0L) {
                        powerManager.checkpointDischargeSession(isFinal = false)
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                val list = historyDb.getAllRecords()
                withContext(Dispatchers.Main) {
                    tvDialogTitle?.text = "${getString(R.string.power_history_title)}(${list.size})"
                    if (list.isEmpty()) {
                        rvHistory.visibility = View.GONE
                        layoutEmpty.visibility = View.VISIBLE
                    } else {
                        rvHistory.visibility = View.VISIBLE
                        layoutEmpty.visibility = View.GONE
                        historyAdapter.submitList(list)
                    }
                }
            }
        }

        historyAdapter = PowerHistoryAdapter(
            onItemClick = { record ->
                dialog.dismiss()
                loadSnapshotRecord(record)
            },
            onDeleteClick = { record ->
                val deleteView = layoutInflater.inflate(R.layout.dialog_custom_delete_confirm, null)
                val tvTitle = deleteView.findViewById<TextView>(R.id.tv_dialog_delete_title)
                val tvDesc = deleteView.findViewById<TextView>(R.id.tv_dialog_delete_desc)
                val tvCat = deleteView.findViewById<TextView>(R.id.tv_preview_cat)
                val tvTime = deleteView.findViewById<TextView>(R.id.tv_preview_time)
                val tvSummary = deleteView.findViewById<TextView>(R.id.tv_preview_summary)
                val btnCancel = deleteView.findViewById<TextView>(R.id.btn_dialog_delete_cancel)
                val btnConfirm = deleteView.findViewById<TextView>(R.id.btn_dialog_delete_confirm)

                tvTitle.text = getString(R.string.dialog_delete_snapshot_title)
                tvDesc.text = getString(R.string.dialog_delete_snapshot_desc)
                tvCat.text = if (record.isShizukuRealData) "Shizuku" else getString(R.string.power_mode_system)
                tvTime.text = record.recordTime
                tvSummary.setUnitText("🔋 ${record.levelPercent}%   •   ⏱️ ${record.totalDurationText}")

                val delDialog = AlertDialog.Builder(requireContext())
                    .setView(deleteView)
                    .create()

                btnCancel.setOnClickListener { delDialog.dismiss() }
                btnConfirm.setOnClickListener {
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        historyDb.deleteRecord(record.id)
                        withContext(Dispatchers.Main) {
                            reloadHistoryList()
                            delDialog.dismiss()
                        }
                    }
                }
                showAndTrackDialog(delDialog)
                applyDialogWindowStyle(delDialog)
            }
        )

        rvHistory.layoutManager = LinearLayoutManager(requireContext())
        rvHistory.adapter = historyAdapter

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        btnClearAll.setOnClickListener {
            val clearView = layoutInflater.inflate(R.layout.dialog_custom_delete_confirm, null)
            val tvTitle = clearView.findViewById<TextView>(R.id.tv_dialog_delete_title)
            val tvDesc = clearView.findViewById<TextView>(R.id.tv_dialog_delete_desc)
            val layoutPreview = clearView.findViewById<View>(R.id.layout_delete_item_preview)
            val btnCancel = clearView.findViewById<TextView>(R.id.btn_dialog_delete_cancel)
            val btnConfirm = clearView.findViewById<TextView>(R.id.btn_dialog_delete_confirm)

            tvTitle.text = getString(R.string.power_history_clear_title)
            tvDesc.text = getString(R.string.power_history_clear_message)
            layoutPreview.visibility = View.GONE

            val clearDialog = AlertDialog.Builder(requireContext())
                .setView(clearView)
                .create()

            btnCancel.setOnClickListener { clearDialog.dismiss() }
            btnConfirm.setOnClickListener {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    historyDb.clearAll()
                    withContext(Dispatchers.Main) {
                        reloadHistoryList()
                        clearDialog.dismiss()
                    }
                }
            }
            showAndTrackDialog(clearDialog)
            applyDialogWindowStyle(clearDialog)
        }

        reloadHistoryList()
        showAndTrackDialog(dialog)
        applyLongContentDialogStyle(dialog, dialogView)
    }

    /**
     * 弹出充电历史记录列表弹窗，支持浏览历史充电会话、查看详情、单条删除与全量清空。
     */
    private fun showChargingHistoryDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_charging_history, null)
        val rvHistory = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rv_charging_history)
        val layoutEmpty = dialogView.findViewById<View>(R.id.layout_empty_history)
        val btnClose = dialogView.findViewById<ImageView>(R.id.btn_dialog_close)
        val btnClearAll = dialogView.findViewById<ImageView>(R.id.btn_dialog_clear_all)

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        val chargingDb = com.battery.analysis.db.ChargingHistoryDbHelper.getInstance(requireContext())
        lateinit var chargingHistoryAdapter: ChargingHistoryAdapter

        fun reloadChargingHistory() {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val list = chargingDb.getAllRecords()
                withContext(Dispatchers.Main) {
                    if (list.isEmpty()) {
                        rvHistory.visibility = View.GONE
                        layoutEmpty.visibility = View.VISIBLE
                    } else {
                        rvHistory.visibility = View.VISIBLE
                        layoutEmpty.visibility = View.GONE
                        chargingHistoryAdapter.submitList(list)
                    }
                }
            }
        }

        chargingHistoryAdapter = ChargingHistoryAdapter(
            onItemClick = { record ->
                val effEnd = record.getEffectiveEndLevel()
                val effGain = record.getEffectiveLevelGain()
                val detailDialog = AlertDialog.Builder(requireContext())
                    .setTitle(getString(R.string.charging_detail_dialog_title_format, record.recordTime))
                    .setMessage(
                        getString(R.string.charging_detail_port_format, record.chargeType) +
                        getString(R.string.charging_detail_total_dur_format, record.getFormattedDuration()) +
                        getString(R.string.charging_detail_screen_on_dur_format, record.getFormattedScreenOnDuration()) +
                        getString(R.string.charging_detail_screen_off_dur_format, record.getFormattedScreenOffDuration()) +
                        getString(R.string.charging_detail_level_change_format, record.startLevel, effEnd, effGain) +
                        getString(R.string.charging_detail_charged_energy_format, record.chargedEnergyWh) +
                        getString(R.string.charging_detail_avg_power_format, record.avgPowerWatts) +
                        getString(R.string.charging_detail_max_power_format, record.maxPowerWatts) +
                        getString(R.string.charging_detail_max_temp_format, record.maxTemperature)
                    )
                    .setPositiveButton(getString(R.string.understood), null)
                    .create()
                showAndTrackDialog(detailDialog)
                applyDialogWindowStyle(detailDialog)
            },
            onDeleteClick = { record ->
                val deleteView = layoutInflater.inflate(R.layout.dialog_custom_delete_confirm, null)
                val tvTitle = deleteView.findViewById<TextView>(R.id.tv_dialog_delete_title)
                val tvDesc = deleteView.findViewById<TextView>(R.id.tv_dialog_delete_desc)
                val tvCat = deleteView.findViewById<TextView>(R.id.tv_preview_cat)
                val tvTime = deleteView.findViewById<TextView>(R.id.tv_preview_time)
                val tvSummary = deleteView.findViewById<TextView>(R.id.tv_preview_summary)
                val btnCancel = deleteView.findViewById<TextView>(R.id.btn_dialog_delete_cancel)
                val btnConfirm = deleteView.findViewById<TextView>(R.id.btn_dialog_delete_confirm)

                tvTitle.text = getString(R.string.dialog_delete_charge_title)
                tvDesc.text = getString(R.string.dialog_delete_charge_desc)
                tvCat.text = record.getLocalizedChargeType(requireContext())
                tvTime.text = record.recordTime
                val effEnd = record.getEffectiveEndLevel()
                val effGain = record.getEffectiveLevelGain()
                val sign = if (effGain >= 0) "+${effGain}%" else "${effGain}%"
                tvSummary.setUnitText("⚡ $sign (${record.startLevel}% → ${effEnd}%)   •   ⏱️ ${record.getFormattedDuration()}")

                val delDialog = AlertDialog.Builder(requireContext())
                    .setView(deleteView)
                    .create()

                btnCancel.setOnClickListener { delDialog.dismiss() }
                btnConfirm.setOnClickListener {
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        chargingDb.deleteRecord(record.id)
                        withContext(Dispatchers.Main) {
                            reloadChargingHistory()
                            delDialog.dismiss()
                        }
                    }
                }
                showAndTrackDialog(delDialog)
                applyDialogWindowStyle(delDialog)
            }
        )

        rvHistory.layoutManager = LinearLayoutManager(requireContext())
        rvHistory.adapter = chargingHistoryAdapter

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        btnClearAll.setOnClickListener {
            val clearView = layoutInflater.inflate(R.layout.dialog_custom_delete_confirm, null)
            val tvTitle = clearView.findViewById<TextView>(R.id.tv_dialog_delete_title)
            val tvDesc = clearView.findViewById<TextView>(R.id.tv_dialog_delete_desc)
            val layoutPreview = clearView.findViewById<View>(R.id.layout_delete_item_preview)
            val btnCancel = clearView.findViewById<TextView>(R.id.btn_dialog_delete_cancel)
            val btnConfirm = clearView.findViewById<TextView>(R.id.btn_dialog_delete_confirm)

            tvTitle.text = getString(R.string.charging_history_clear_title)
            tvDesc.text = getString(R.string.charging_history_clear_message)
            layoutPreview.visibility = View.GONE

            val clearDialog = AlertDialog.Builder(requireContext())
                .setView(clearView)
                .create()

            btnCancel.setOnClickListener { clearDialog.dismiss() }
            btnConfirm.setOnClickListener {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    chargingDb.clearAll()
                    withContext(Dispatchers.Main) {
                        reloadChargingHistory()
                        clearDialog.dismiss()
                    }
                }
            }
            showAndTrackDialog(clearDialog)
            applyDialogWindowStyle(clearDialog)
        }

        reloadChargingHistory()
        showAndTrackDialog(dialog)
        applyLongContentDialogStyle(dialog, dialogView)
    }

    /**
     * 将选中的耗电历史记录转换为数据包并全量渲染加载至界面中。
     *
     * @param record 选中的耗电历史快照对象
     */
    private fun loadSnapshotRecord(record: com.battery.analysis.model.PowerUsageRecord) {
        stopDischargePolling()
        isViewingSnapshot = true
        currentLoadedSnapshotTime = record.recordTime
        currentLoadedSnapshotRecord = record

        // 确保切换至耗电模式并使核心放电容器与卡片呈现为可见状态
        applySmartChargingMode(isCharging = false, showToast = false)

        val hint = getString(R.string.power_history_banner_format, record.recordTime)
        adapter.setSnapshotBanner(visible = true, hint = hint)
        binding.cardPowerMetrics.visibility = View.VISIBLE
        binding.cardPowerMetrics.alpha = 1f
        binding.cardPowerMetrics.translationY = 0f

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val fullPackage = record.toFullPowerPackage(requireContext())
            val timelineState = powerManager.buildTimelineState(fullPackage, isHistoryRecord = true)
            withContext(Dispatchers.Main) {
                if (_binding != null) {
                    renderFullPowerData(fullPackage, timelineState)
                    Toast.makeText(requireContext(), getString(R.string.power_history_loaded_toast), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * 退出耗电历史快照查看模式，恢复实时数据刷新。
     */
    private fun restoreLivePowerData() {
        isViewingSnapshot = false
        currentLoadedSnapshotTime = null
        currentLoadedSnapshotRecord = null
        adapter.setSnapshotBanner(visible = false)
        loadData()
        Toast.makeText(requireContext(), getString(R.string.toast_restored_realtime), Toast.LENGTH_SHORT).show()
    }

    /**
     * 为自定义对话框应用统一的居中、宽度、半透明背景及系统级平滑弹出与取消动画窗口样式，支持指定弹窗高度屏幕占比。
     *
     * @param dialog 待配置样式的 [AlertDialog] 实例
     * @param heightRatio 弹窗高度占屏幕高度比例（若为空则使用 WRAP_CONTENT）
     */
    private fun applyDialogWindowStyle(dialog: AlertDialog, heightRatio: Float? = null) {
        dialog.window?.let { window ->
            window.setWindowAnimations(R.style.Animation_Dialog_CenterPop)
            window.setBackgroundDrawableResource(android.R.color.transparent)
            val displayMetrics = resources.displayMetrics
            val width = (displayMetrics.widthPixels * 0.92).toInt()
            val height = if (heightRatio != null && heightRatio > 0f) {
                (displayMetrics.heightPixels * heightRatio).toInt()
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            window.setLayout(width, height)
            window.setGravity(Gravity.CENTER)
        }
    }

    /**
     * 为弹窗统一配置窗口样式，智能适配内容自适应包裹（未超 90%）与最大 90% 高度限制（超出时内部平滑滚动）。
     *
     * @param dialog 待配置样式的 [AlertDialog] 实例
     * @param dialogView 弹窗的根视图 [View]
     * @param widthRatio 弹窗宽度相对屏幕可用物理宽度的比例（默认为 0.92）
     */
    private fun applyLongContentDialogStyle(
        dialog: AlertDialog,
        dialogView: View,
        widthRatio: Double = 0.92
    ) {
        com.battery.analysis.util.DialogWindowHelper.applyAdaptiveDialogWindowStyle(
            dialog = dialog,
            dialogView = dialogView,
            widthRatio = widthRatio,
            maxHeightRatio = 0.90f
        )
    }

    /**
     * 响应用户点击顶部电量显示单位切换胶囊按钮，在瓦时（Wh，能量）与毫安时（mAh，电量）之间互相切换。
     * 持久化当前单位偏好，刷新顶部胶囊文字、应用列表、核心放电卡片及充电卡片，并弹出美观科学原理说明弹窗。
     */
    private fun togglePowerDisplayUnit() {
        val newUnit = currentDisplayUnit.toggle()
        currentDisplayUnit = newUnit

        // 1. 持久化存储用户选定的电量显示单位偏好
        val prefs = requireContext().getSharedPreferences(PowerDisplayUnit.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(PowerDisplayUnit.PREF_KEY_POWER_DISPLAY_UNIT, newUnit.id).apply()

        // 2. 更新顶部胶囊徽标的文字显示
        binding.tvPowerUnitBadge.text = newUnit.symbol

        // 3. 通知列表适配器以最新单位重新绑定应用列表能耗数据
        adapter.updateDisplayUnit(newUnit)

        // 4. 若当前缓存了整机概览数据包，重新渲染吸顶核心放电卡片与指标视图
        lastRenderedPackage?.let { pkg ->
            renderFullPowerData(pkg, markAsRefreshed = false)
        }

        // 4.1 若当前处于充电视图，重新渲染充电指标数据卡片
        if (currentDisplayTab == 1) {
            renderChargingData()
        }

        // 5. 判断是否需要弹出科学原理说明对话框
        val donotShow = prefs.getBoolean(PowerDisplayUnit.PREF_KEY_POWER_UNIT_DIALOG_DONOT_SHOW, false)
        if (!donotShow) {
            showPowerUnitExplanationDialog(newUnit)
        } else {
            Toast.makeText(requireContext(), getString(R.string.power_toast_unit_switched, newUnit.getLabel(requireContext())), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 弹出电量显示单位（Wh / mAh）科学原理说明与物理换算依据对话框。
     * 采用精心设计的层次化卡片弹窗，呈现核心换算公式、物理定义及物理守恒依据，并支持用户勾选“不再弹出”。
     *
     * @param targetUnit 当前或目标电量显示单位 [PowerDisplayUnit]
     */
    private fun showPowerUnitExplanationDialog(targetUnit: PowerDisplayUnit) {
        val content = BatteryEnergyCalculator.getUnitSwitchDialogContent(targetUnit)
        val dialogView = layoutInflater.inflate(R.layout.dialog_power_unit_switch_explanation, null)

        val tvTitle = dialogView.findViewById<TextView>(R.id.tv_unit_dialog_title)
        val tvSubtitle = dialogView.findViewById<TextView>(R.id.tv_unit_dialog_subtitle)
        val tvFormula = dialogView.findViewById<TextView>(R.id.tv_unit_dialog_formula)
        val tvExample = dialogView.findViewById<TextView>(R.id.tv_unit_dialog_example)
        val tvDefinition = dialogView.findViewById<TextView>(R.id.tv_unit_dialog_definition)
        val tvScience = dialogView.findViewById<TextView>(R.id.tv_unit_dialog_science)
        val cbDonotShow = dialogView.findViewById<CheckBox>(R.id.cb_unit_dialog_donot_show)
        val btnConfirm = dialogView.findViewById<TextView>(R.id.btn_unit_dialog_confirm)

        tvTitle.text = content.title
        tvSubtitle.text = content.subtitle
        tvFormula.text = content.formula
        tvExample.text = content.example
        tvDefinition.text = content.definition
        tvScience.text = content.science

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        btnConfirm.setOnClickListener {
            if (cbDonotShow.isChecked) {
                val prefs = requireContext().getSharedPreferences(PowerDisplayUnit.PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().putBoolean(PowerDisplayUnit.PREF_KEY_POWER_UNIT_DIALOG_DONOT_SHOW, true).apply()
                Toast.makeText(requireContext(), getString(R.string.power_toast_unit_guide_hint), Toast.LENGTH_LONG).show()
            }
            dialog.dismiss()
        }

        showAndTrackDialog(dialog)
        applyLongContentDialogStyle(dialog, dialogView)
    }

    /**
     * 弹出综合“耗电统计与指标说明”全景指南对话框。
     * 全面解读放电走势曲线、三大核心放电指标、应用场景画像及统计周期机制。
     */
    private fun showPowerGuideDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_power_stats_guide, null)
        val btnClose = dialogView.findViewById<TextView>(R.id.btn_dialog_stats_guide_close)

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        showAndTrackDialog(dialog)
        applyLongContentDialogStyle(dialog, dialogView)
    }

    /**
     * 弹出“使用过程”卡片专属的高颜值使用说明与指标解析对话框。
     */
    private fun showPowerProcessGuideDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_power_process_guide, null)
        val btnClose = dialogView.findViewById<TextView>(R.id.btn_dialog_process_guide_close)

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        showAndTrackDialog(dialog)
        applyLongContentDialogStyle(dialog, dialogView)
    }

    /**
     * 弹出“使用场景”应用排行卡片专属的高颜值使用说明与能耗分析对话框。
     */
    private fun showPowerSceneGuideDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_power_scene_guide, null)
        val btnClose = dialogView.findViewById<TextView>(R.id.btn_dialog_scene_guide_close)

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        showAndTrackDialog(dialog)
        applyLongContentDialogStyle(dialog, dialogView)
    }

    /**
     * 弹出重置当前放电周期耗电统计与采样记录的高颜值警告确认对话框。
     * 动态展示当前电池电量、当前工作模式及已记录的时长和采样点数，并在确认后执行清空重置。
     */
    private fun showClearConfirmDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_power_reset_confirm, null)

        val tvMode = dialogView.findViewById<TextView>(R.id.tv_reset_preview_mode)
        val tvTime = dialogView.findViewById<TextView>(R.id.tv_reset_preview_time)
        val tvSummary = dialogView.findViewById<TextView>(R.id.tv_reset_preview_summary)
        val btnCancel = dialogView.findViewById<TextView>(R.id.btn_dialog_reset_cancel)
        val btnConfirm = dialogView.findViewById<TextView>(R.id.btn_dialog_reset_confirm)

        // 填充当前工作模式
        val modeText = if (currentMode == PowerUsageManager.MODE_SHIZUKU) {
            getString(R.string.power_mode_shizuku)
        } else {
            getString(R.string.power_mode_normal)
        }
        tvMode.text = modeText

        // 填充放电时长与电量信息
        val durationText = lastRenderedPackage?.overviewStats?.totalDurationText ?: "--"
        tvTime.text = "${getString(R.string.dialog_power_reset_recorded_time)}: $durationText"

        val currentLevel = lastRenderedPackage?.batterySnapshot?.levelPercent
            ?: powerManager.getCurrentBatteryStatus().levelPercent
        val pointCount = lastRenderedPackage?.trendPoints?.size ?: 0
        tvSummary.setUnitText("🔋 ${getString(R.string.dialog_power_reset_current_level)} $currentLevel%   •   📊 $pointCount")

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        btnCancel.setOnClickListener {
            dialog.dismiss()
        }

        btnConfirm.setOnClickListener {
            val status = powerManager.getCurrentBatteryStatus()
            val isCharging = status.isCharging || chargingManager.isCharging()
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                if (!isCharging) {
                    powerManager.onPowerDisconnected(status.levelPercent, force = true)
                } else {
                    powerManager.resetPowerStats(explicitIsCharging = true)
                }
                withContext(Dispatchers.Main) {
                    if (_binding != null) {
                        Toast.makeText(requireContext(), getString(R.string.power_toast_cleared), Toast.LENGTH_SHORT).show()
                        loadData()
                        dialog.dismiss()
                    }
                }
            }
        }

        showAndTrackDialog(dialog)
        applyDialogWindowStyle(dialog)
    }

    /**
     * 弹出选择排序方式下拉气泡菜单。
     * 展开与刷新时间间隔样式一致的气泡菜单，支持按使用时长、按功耗、按消耗电量或按名称进行排序切换。
     *
     * @param anchor 触发下拉菜单的目标锚点视图，为空时使用头部排序按钮或根视图兜底
     */
    private fun showSortChoiceDialog(anchor: View? = null) {
        val popupView = layoutInflater.inflate(R.layout.popup_power_sort_picker, null)
        val density = resources.displayMetrics.density
        val popupWidth = (170 * density).toInt()

        val popupWindow = trackPopup(
            PopupWindow(
                popupView,
                popupWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true
            )
        )

        popupWindow.isOutsideTouchable = true
        popupWindow.isFocusable = true
        popupWindow.animationStyle = R.style.Animation_PopupTopRight

        val tvEnergySort = popupView.findViewById<TextView>(R.id.tv_sort_energy)
        tvEnergySort.text = getString(if (currentDisplayUnit == PowerDisplayUnit.MAH) R.string.power_sort_mah else R.string.power_sort_wh)

        val sortViews = listOf(
            popupView.findViewById<TextView>(R.id.tv_sort_duration),
            popupView.findViewById<TextView>(R.id.tv_sort_power),
            tvEnergySort,
            popupView.findViewById<TextView>(R.id.tv_sort_name)
        )

        val normalColor = ContextCompat.getColor(requireContext(), R.color.popup_item_text)
        val activeColor = Color.parseColor("#2196F3")

        sortViews.forEachIndexed { index, textView ->
            textView.setTextColor(if (index == currentSortIndex) activeColor else normalColor)
            textView.setOnClickListener {
                currentSortIndex = index
                adapter.setSortMode(index)
                popupWindow.dismiss()
            }
        }

        val targetAnchor = anchor ?: adapter.sceneHeaderHolder?.binding?.btnSceneSort ?: binding.root
        popupWindow.showAsDropDown(
            targetAnchor,
            0,
            (4 * density).toInt(),
            android.view.Gravity.END
        )
    }

    /**
     * 弹出通用纯文本说明对话框。
     *
     * @param title 对话框标题
     * @param message 对话框正文说明
     */
    private fun showSimpleDialog(title: String, message: String) {
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(getString(R.string.understood), null)
            .create()
        showAndTrackDialog(dialog)
        applyDialogWindowStyle(dialog)
    }
}

