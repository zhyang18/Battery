package com.battery.analysis.ui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import com.battery.analysis.R
import com.battery.analysis.model.AppPowerUsageItem
import com.battery.analysis.model.PowerDisplayUnit
import com.battery.analysis.util.BatteryEnergyCalculator
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.imageview.ShapeableImageView
import com.battery.analysis.timeline.util.DrawableBitmapCache
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 应用程序全周期使用场景与前后台深度能耗详情底部弹窗组件（BottomSheetDialog）。
 * 当用户在“使用场景”应用列表中点击任意特定 App 项时弹出，展示该应用在当前放电周期内的：
 * 1. 核心能量、平均功耗（前后台解耦）与运行温度指标（前后台独立分行换行展示，移除冗余分隔符）；
 * 2. 工况运行时长（前台亮屏 vs 后台运行 vs 总时长）；
 * 3. 电量消耗分配及占比（精确到小数点三位数）；
 * 4. 真实硬件开销（CPU 算力、网络数据流量、唤醒锁与 GPS 定位）；
 * 5. 统计时间区间、最近活跃时序与底层数据来源。
 *
 * @param context Android 上下文环境
 * @param item 选中的应用程序综合功耗与使用实体
 * @param isShizuku 当前统计数据源是否来自于 Shizuku 提权深度采集
 * @param periodRangeText 统计时间区间文本（如 "10:20:00 - 12:21:23 (20s)"），可选
 */
class AppUsageDetailBottomSheetDialog(
    context: Context,
    private var item: AppPowerUsageItem,
    private val isShizuku: Boolean = true,
    private val periodRangeText: String? = null
) : BottomSheetDialog(context) {

    private val currentDisplayUnit: PowerDisplayUnit by lazy {
        val prefs = context.getSharedPreferences(PowerDisplayUnit.PREFS_NAME, Context.MODE_PRIVATE)
        PowerDisplayUnit.fromId(prefs.getInt(PowerDisplayUnit.PREF_KEY_POWER_DISPLAY_UNIT, PowerDisplayUnit.WH.id))
    }

    private val dateTimeFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val timeOnlyFormatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private var rootView: View? = null

    /**
     * 对话框初始化生命周期回调。
     *
     * @param savedInstanceState 保存的状态 Bundle
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_app_usage_detail, null)
        rootView = view
        setContentView(view)
        bindData(view)
    }

    /**
     * 异步更新弹窗中单应用的后台硬件消耗与网络流量等详细数据。
     * 当后台协程定向查询到该单个应用的深度后台指标后，在主线程调用此方法刷新对应控件。
     *
     * @param detailedItem 包含了完整后台硬件开销与网络流量的应用实体 [AppPowerUsageItem]
     */
    fun updateAppDetails(detailedItem: AppPowerUsageItem) {
        this.item = detailedItem
        val root = rootView ?: return
        bindData(root)
    }

    /**
     * 将应用使用与能耗数据绑定至弹窗界面的各个控件。
     *
     * @param root 弹窗根视图 View
     */
    private fun bindData(root: View) {
        val ivIcon = root.findViewById<ShapeableImageView>(R.id.iv_detail_icon)
        val tvName = root.findViewById<TextView>(R.id.tv_detail_name)
        val tvPackage = root.findViewById<TextView>(R.id.tv_detail_package)
        val tvStatusBadge = root.findViewById<TextView>(R.id.tv_detail_status_badge)

        val tvEnergyPrimary = root.findViewById<TextView>(R.id.tv_detail_energy_primary)
        val tvEnergyFg = root.findViewById<TextView>(R.id.tv_detail_energy_fg)
        val tvEnergyBg = root.findViewById<TextView>(R.id.tv_detail_energy_bg)

        val tvPowerPrimary = root.findViewById<TextView>(R.id.tv_detail_power_primary)
        val tvPowerFg = root.findViewById<TextView>(R.id.tv_detail_power_fg)
        val tvPowerBg = root.findViewById<TextView>(R.id.tv_detail_power_bg)

        val tvTempPrimary = root.findViewById<TextView>(R.id.tv_detail_temp_primary)
        val tvTempAvg = root.findViewById<TextView>(R.id.tv_detail_temp_avg)
        val tvTempMax = root.findViewById<TextView>(R.id.tv_detail_temp_max)

        val tvFgDuration = root.findViewById<TextView>(R.id.tv_detail_fg_duration)
        val tvBgDuration = root.findViewById<TextView>(R.id.tv_detail_bg_duration)
        val tvTotalDuration = root.findViewById<TextView>(R.id.tv_detail_total_duration)

        val tvFgEnergy = root.findViewById<TextView>(R.id.tv_detail_fg_energy)
        val tvBgEnergy = root.findViewById<TextView>(R.id.tv_detail_bg_energy)
        val tvTotalEnergy = root.findViewById<TextView>(R.id.tv_detail_total_energy)

        val tvCpuTime = root.findViewById<TextView>(R.id.tv_detail_cpu_time)
        val tvNetwork = root.findViewById<TextView>(R.id.tv_detail_network)
        val tvWakelockGps = root.findViewById<TextView>(R.id.tv_detail_wakelock_gps)

        val tvPeriodRange = root.findViewById<TextView>(R.id.tv_detail_period_range)
        val tvLastUsed = root.findViewById<TextView>(R.id.tv_detail_last_used)
        val tvSource = root.findViewById<TextView>(R.id.tv_detail_source)

        // 1. 图标圆角与基础信息
        val shapeModel = ShapeAppearanceModel.builder()
            .setAllCorners(CornerFamily.ROUNDED, 24f)
            .build()
        ivIcon.shapeAppearanceModel = shapeModel
        val targetIconPx = (context.resources.displayMetrics.density * 48f).toInt()
        val bmp = DrawableBitmapCache.getOrLoadBitmap(context, item.packageName, targetIconPx, item.icon)
        if (bmp != null && !bmp.isRecycled) {
            ivIcon.setImageBitmap(bmp)
        } else if (item.isUninstalledApp()) {
            ivIcon.setImageResource(R.drawable.ic_uninstalled_app)
        } else {
            // 未命中真实应用图标时，展示专属极简默认应用矢量图标，杜绝误展示为桌面启动图标
            ivIcon.setImageResource(R.drawable.ic_default_app)
        }

        tvName.text = if (AppPowerUsageItem.isSystemUiStandbyPackage(item.packageName)) {
            context.getString(R.string.power_system_ui_other_screen_on)
        } else {
            item.appName
        }
        val uid = getAppUid(item.packageName)
        val uidStr = if (uid > 0) " (UID: $uid)" else ""
        tvPackage.text = "${item.packageName}$uidStr"

        // 2. 状态标签（根据真实前后台活动时长设定）
        val hasFg = item.foregroundTimeMs > 0L
        val hasBg = item.backgroundTimeMs > 0L
        val hasFgs = item.fgsDurationMs > 0L
        when {
            hasFg && hasFgs -> {
                tvStatusBadge.text = context.getString(R.string.app_status_fg_resident)
                tvStatusBadge.setTextColor(Color.parseColor("#2196F3"))
            }
            hasFg && hasBg -> {
                tvStatusBadge.text = context.getString(R.string.app_status_fg_bg)
                tvStatusBadge.setTextColor(Color.parseColor("#2196F3"))
            }
            hasFg -> {
                tvStatusBadge.text = context.getString(R.string.app_status_foreground)
                tvStatusBadge.setTextColor(Color.parseColor("#34C759"))
            }
            hasFgs -> {
                tvStatusBadge.text = context.getString(R.string.app_status_resident)
                tvStatusBadge.setTextColor(Color.parseColor("#2196F3"))
            }
            hasBg -> {
                tvStatusBadge.text = context.getString(R.string.app_status_background)
                tvStatusBadge.setTextColor(Color.parseColor("#2196F3"))
            }
            else -> {
                tvStatusBadge.text = context.getString(R.string.app_status_bg_standby)
                tvStatusBadge.setTextColor(Color.parseColor("#888888"))
            }
        }

        // 3. 核心指标矩阵（ 规范：仅基于前台物理切片统计功耗与能量，后台只统计工时）
        // 能量列
        val fgEnergyVal = item.foregroundEnergyWh
        tvEnergyPrimary.text = formatEnergyValue(fgEnergyVal)
        tvEnergyFg.text = context.getString(R.string.app_metric_fg_prefix, formatEnergyValue(fgEnergyVal))
        tvEnergyBg.text = context.getString(R.string.app_metric_bg_empty)

        // 功率列
        val fgPwrStr = if (item.foregroundPowerWatts >= 0.005f) {
            formatWattsValue(item.foregroundPowerWatts)
        } else if (item.foregroundTimeMs > 0L && item.avgPowerWatts >= 0.005f) {
            formatWattsValue(item.avgPowerWatts)
        } else {
            "--"
        }
        tvPowerPrimary.text = fgPwrStr
        tvPowerFg.text = context.getString(R.string.app_metric_fg_prefix, fgPwrStr)
        tvPowerBg.text = context.getString(R.string.app_metric_bg_empty)

        // 温度列
        if (item.avgTemperature > 0f) {
            tvTempPrimary.text = String.format(Locale.getDefault(), "%.1f ℃", item.avgTemperature)
            tvTempAvg.text = context.getString(R.string.app_metric_avg_temp_format, item.avgTemperature)
        } else {
            tvTempPrimary.text = "--"
            tvTempAvg.text = context.getString(R.string.app_metric_avg_temp_empty)
        }
        if (item.maxTemperature > 0f) {
            tvTempMax.text = context.getString(R.string.app_metric_max_temp_format, item.maxTemperature)
        } else {
            tvTempMax.text = context.getString(R.string.app_metric_max_temp_empty)
        }

        // 4. 工况运行时长（明确区分前台、后台实际工作与常驻挂载总时长）
        tvFgDuration.text = formatDurationMs(item.foregroundTimeMs)
        tvBgDuration.text = if (hasFgs) {
            "${formatDurationMs(item.backgroundTimeMs)}${context.getString(R.string.app_usage_resident_format, formatDurationMs(item.fgsDurationMs))}"
        } else {
            formatDurationMs(item.backgroundTimeMs)
        }
        tvTotalDuration.text = formatDurationMs(item.foregroundTimeMs + item.backgroundTimeMs)

        // 5. 电量消耗分配
        tvFgEnergy.text = formatEnergyValue(fgEnergyVal)
        tvBgEnergy.text = context.getString(R.string.app_bg_energy_unified_notice)
        tvTotalEnergy.text = formatEnergyValue(fgEnergyVal)

        // 6. 硬件系统开销
        tvCpuTime.text = formatDurationMs(item.cpuTimeMs)
        tvNetwork.text = formatNetworkBytes(item.networkBytes)
        tvWakelockGps.text = formatWakelockAndGps(item.wakelockTimeMs, item.gpsTimeMs)

        // 7. 统计时间区间、最近活跃与数据来源
        tvPeriodRange.text = periodRangeText ?: formatDefaultPeriodRange()
        tvLastUsed.text = if (item.lastUsedTimeMs > 0L) dateTimeFormatter.format(Date(item.lastUsedTimeMs)) else "--"
        tvSource.text = if (item.isUninstalledApp()) {
            if (isShizuku) context.getString(R.string.app_source_batterystats_uninstalled) else context.getString(R.string.app_source_usagestats_uninstalled)
        } else if (isShizuku) {
            context.getString(R.string.app_source_batterystats_system)
        } else {
            context.getString(R.string.app_source_usagestats_system)
        }
    }

    /**
     * 当外部未明确传入统计区间文本时，依据应用最近使用时间戳及累计运行时长客观推算区间。
     *
     * @return 格式化后的统计时间区间文本
     */
    private fun formatDefaultPeriodRange(): String {
        val lastUsed = item.lastUsedTimeMs
        val totalMs = item.foregroundTimeMs + item.backgroundTimeMs
        if (lastUsed <= 0L) return "--"
        return if (totalMs > 0L) {
            val startTs = (lastUsed - totalMs).coerceAtLeast(0L)
            val sStr = timeOnlyFormatter.format(Date(startTs))
            val eStr = timeOnlyFormatter.format(Date(lastUsed))
            "$sStr - $eStr (${formatDurationMs(totalMs)})"
        } else {
            dateTimeFormatter.format(Date(lastUsed))
        }
    }

    /**
     * 查询指定包名在当前系统中的 UID 标识。
     *
     * @param pkgName 应用程序包名
     * @return 应用程序数值 UID，查询失败返回 -1
     */
    private fun getAppUid(pkgName: String): Int {
        if (pkgName.startsWith(AppPowerUsageItem.PACKAGE_UNINSTALLED_PREFIX)) {
            return pkgName.removePrefix(AppPowerUsageItem.PACKAGE_UNINSTALLED_PREFIX).toIntOrNull() ?: -1
        }
        if (pkgName.startsWith("uninstalled_uid_")) {
            return pkgName.removePrefix("uninstalled_uid_").toIntOrNull() ?: -1
        }
        return try {
            context.packageManager.getApplicationInfo(pkgName, 0).uid
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * 格式化能量/电量为自适应单位文本。
     * 根据当前选定的单位模式适配：
     * - MAH 模式下自适应呈现为精确电量（如 "25.3 mAh" 或 "0.0 mAh"）；
     * - WH 模式下自适应呈现为精确能量（如 "6.400 mWh"、"0.250 Wh" 或 "0.000 mWh"）。
     *
     * @param wh 能量数值（单位：Wh）
     * @return 格式化后的精确能量/电量文本
     */
    private fun formatEnergyValue(wh: Float): String {
        return if (currentDisplayUnit == PowerDisplayUnit.MAH) {
            val mah = BatteryEnergyCalculator.convertWhToMah(wh)
            if (mah <= 0f) {
                "0.0 mAh"
            } else if (mah < 0.1f) {
                "<0.1 mAh"
            } else if (mah < 10f) {
                String.format(Locale.getDefault(), "%.2f mAh", mah)
            } else {
                String.format(Locale.getDefault(), "%.1f mAh", mah)
            }
        } else {
            if (wh <= 0f) return "0.000 mWh"
            val mwh = wh * 1000f
            if (mwh >= 1000f) {
                String.format(Locale.getDefault(), "%.3f Wh", wh)
            } else {
                String.format(Locale.getDefault(), "%.3f mWh", mwh)
            }
        }
    }

    /**
     * 格式化瓦时能量并附带占总能耗的百分比，能量部分精确到小数点后三位（如 "0.250 Wh (75.8%)" 或 "0.000 mWh (0.0%)"）。
     *
     * @param partWh 部分能耗（单位：Wh）
     * @param totalWh 总体能耗（单位：Wh）
     * @return 格式化后的带占比精确能量文本
     */
    private fun formatEnergyWithRatio(partWh: Float, totalWh: Float): String {
        val energyStr = formatEnergyValue(partWh)
        if (partWh <= 0f || totalWh <= 0f) {
            return "$energyStr (0.0%)"
        }
        val ratio = (partWh / totalWh) * 100f
        return String.format(Locale.getDefault(), "%s (%.1f%%)", energyStr, ratio.coerceIn(0f, 100f))
    }

    /**
     * 格式化功率为文本（如 "1.44 W"、"0.01 W" 或 "--"）。
     * 当功率低于有效统计门槛（0.005W，即保留两位小数无法达到 0.01W）时显示为 "--"，杜绝微小底噪误报与伪零显示。
     *
     * @param watts 功率数值（单位：W）
     * @return 格式化后的功率文本
     */
    private fun formatWattsValue(watts: Float): String {
        return if (watts >= 0.005f) {
            String.format(Locale.getDefault(), "%.2f W", watts)
        } else {
            "--"
        }
    }

    /**
     * 格式化毫秒耗时为紧凑可读字符串（如 "1h 20m"、"15m 32s"、"20s"、"450ms" 或 "--"）。
     *
     * @param ms 待格式化的时间毫秒数
     * @return 格式化后的时间文本
     */
    private fun formatDurationMs(ms: Long): String {
        if (ms <= 0L) return "--"
        if (ms < 1000L) return "${ms}ms"

        val totalSeconds = ms / 1000
        if (totalSeconds < 60) return String.format(Locale.getDefault(), "%02ds", totalSeconds)

        val minutes = totalSeconds / 60
        val remainingSeconds = totalSeconds % 60
        if (minutes < 60) {
            return if (remainingSeconds > 0) String.format(Locale.getDefault(), "%02dm%02ds", minutes, remainingSeconds)
            else String.format(Locale.getDefault(), "%02dm", minutes)
        }

        val hours = minutes / 60
        val remainingMinutes = minutes % 60
        return if (remainingMinutes > 0) String.format(Locale.getDefault(), "%02dh%02dm", hours, remainingMinutes)
        else String.format(Locale.getDefault(), "%02dh", hours)
    }

    /**
     * 格式化网络字节数为自适应单位的人类可读文本（如 "1.2 MB"、"340.5 KB"、"512 B" 或 "--"）。
     *
     * @param bytes 传输的网络字节总数
     * @return 格式化后的网络流量文本
     */
    private fun formatNetworkBytes(bytes: Long): String {
        if (bytes <= 0L) return "--"
        val dBytes = bytes.toDouble()
        val gb = dBytes / (1024 * 1024 * 1024)
        val mb = dBytes / (1024 * 1024)
        val kb = dBytes / 1024
        return when {
            gb >= 1.0 -> String.format(Locale.getDefault(), "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.getDefault(), "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.getDefault(), "%.1f KB", kb)
            else -> "${bytes} B"
        }
    }

    /**
     * 格式化唤醒锁（Wakelock）与 GPS 定位复合耗时文本。
     *
     * @param wakeMs 唤醒锁持有时长（毫秒）
     * @param gpsMs GPS 定位使用时长（毫秒）
     * @return 组合展示的文本（如 "锁: 12s | GPS: 00s" 或 "--"）
     */
    private fun formatWakelockAndGps(wakeMs: Long, gpsMs: Long): String {
        if (wakeMs <= 0L && gpsMs <= 0L) return "--"
        val wakeStr = if (wakeMs > 0L) formatDurationMs(wakeMs) else "00s"
        val gpsStr = if (gpsMs > 0L) formatDurationMs(gpsMs) else "00s"
        return context.getString(R.string.app_lock_gps_format, wakeStr, gpsStr)
    }
}
