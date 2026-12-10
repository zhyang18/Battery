package com.battery.analysis.ui

import android.content.Context
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.battery.analysis.R
import com.battery.analysis.databinding.ActivityChargingHistoryDetailBinding
import com.battery.analysis.db.ChargingHistoryDbHelper
import com.battery.analysis.manager.PowerUsageManager
import com.battery.analysis.model.ChargingHistoryRecord
import com.battery.analysis.model.PowerDisplayUnit
import com.battery.analysis.util.BatteryEnergyCalculator
import com.battery.analysis.util.setUnitText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * 充电历史记录详情展示 Activity。
 * 承载单次完整充电会话的全量物理指标与息屏统计卡片，支持起止时段、充入能量、功率极值与温度监控查看，并提供单条删除能力。
 */
class ChargingHistoryDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChargingHistoryDetailBinding
    private var recordId: Long = -1L
    private var currentRecord: ChargingHistoryRecord? = null

    /**
     * 活动初始化生命周期回调，配置沉浸式状态栏、获取传入参数并触发数据加载。
     *
     * @param savedInstanceState 状态恢复 Bundle
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateSystemBarAppearance()

        binding = ActivityChargingHistoryDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupEdgeToEdgeInsets()

        recordId = intent.getLongExtra(EXTRA_RECORD_ID, -1L)
        setupListeners()
        loadRecordData()
    }

    /**
     * 界面恢复交互时同步系统栏外观，并根据最新的全局电量单位设置刷新趋势图与详情数据。
     */
    override fun onResume() {
        super.onResume()
        updateSystemBarAppearance()
        val prefs = getSharedPreferences(PowerDisplayUnit.PREFS_NAME, Context.MODE_PRIVATE)
        val unit = PowerDisplayUnit.fromId(prefs.getInt(PowerDisplayUnit.PREF_KEY_POWER_DISPLAY_UNIT, PowerDisplayUnit.WH.id))
        binding.chargingChartView.setDisplayUnit(unit)
        currentRecord?.let { renderRecordDetails(it) }
    }

    /**
     * 根据当前日夜间主题适配状态栏明暗图标色彩。
     */
    private fun updateSystemBarAppearance() {
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        val isNight = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        insetsController.isAppearanceLightStatusBars = !isNight
        insetsController.isAppearanceLightNavigationBars = !isNight
    }

    /**
     * 配置全面屏边到边（Edge-to-Edge）沉浸式窗口边距自适应分发。
     * 针对 Android 15+ (API 35/36) 强制开启的 Edge-to-Edge 机制，动态为根布局设置状态栏与导航栏安全边距。
     */
    private fun setupEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
    }

    /**
     * 设置返回导航及删除按钮的点击交互事件。
     */
    private fun setupListeners() {
        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.btnDelete.setOnClickListener {
            showDeleteConfirmDialog()
        }

        // 充电趋势图底部指标多选/反选监听（电量 / 功率 / 温度 / 电压 / 应用）
        binding.chargingMetricSelectorView.setPowerLabelText(getString(R.string.metric_power))
        binding.chargingMetricSelectorView.configurePrefs(
            prefsKey = "saved_charging_timeline_metrics",
            defaultMetrics = setOf(
                com.battery.analysis.timeline.presentation.TimelineMetric.BATTERY,
                com.battery.analysis.timeline.presentation.TimelineMetric.POWER,
                com.battery.analysis.timeline.presentation.TimelineMetric.TEMPERATURE,
                com.battery.analysis.timeline.presentation.TimelineMetric.VOLTAGE,
                com.battery.analysis.timeline.presentation.TimelineMetric.APP
            )
        )
        binding.chargingChartView.setSelectedMetrics(
            binding.chargingMetricSelectorView.getSelectedMetrics()
        )
        binding.chargingMetricSelectorView.setOnMetricsChangedListener { selectedMetrics ->
            binding.chargingChartView.setSelectedMetrics(selectedMetrics)
        }
    }

    /**
     * 从本地 SQLite 数据库中异步加载指定 ID 的充电记录并更新界面渲染。
     */
    private fun loadRecordData() {
        if (recordId <= 0L) {
            finish()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val db = ChargingHistoryDbHelper.getInstance(this@ChargingHistoryDetailActivity)
            val list = db.getAllRecords()
            val record = list.firstOrNull { it.id == recordId }

            withContext(Dispatchers.Main) {
                if (record != null) {
                    currentRecord = record
                    renderRecordDetails(record)
                } else {
                    finish()
                }
            }
        }
    }

    /**
     * 将充电会话详情数据绑定到界面各展示卡片与文字控件中。
     *
     * @param record 充电历史快照数据实体
     */
    private fun renderRecordDetails(record: ChargingHistoryRecord) {
        binding.tvChargeTypeBadge.text = record.getLocalizedChargeType(this)
        binding.tvDetailTimeRange.text = record.getFormattedTimeRange()

        binding.tvTotalDuration.setUnitText(record.getFormattedDuration())
        binding.tvScreenOnDuration.setUnitText(record.getFormattedScreenOnDuration())
        binding.tvScreenOffDuration.setUnitText(record.getFormattedScreenOffDuration())

        val effEnd = record.getEffectiveEndLevel()
        val effGain = record.getEffectiveLevelGain()
        val sign = if (effGain >= 0) "+${effGain}%" else "${effGain}%"
        binding.tvLevelChange.setUnitText("${record.startLevel}% → ${effEnd}% ($sign)")

        val prefs = getSharedPreferences(PowerDisplayUnit.PREFS_NAME, Context.MODE_PRIVATE)
        val unit = PowerDisplayUnit.fromId(prefs.getInt(PowerDisplayUnit.PREF_KEY_POWER_DISPLAY_UNIT, PowerDisplayUnit.WH.id))
        binding.chargingChartView.setDisplayUnit(unit)

        // 真实充入电量（纯物理净电荷，安时微积分），口径与容量自学习系统 100% 统一
        val netChargeMah = record.getNetChargeMah()
        val chargeText = if (netChargeMah != null) {
            String.format(Locale.getDefault(), "+%.0f mAh", netChargeMah)
        } else {
            "--"
        }
        binding.tvChargedCharge.setUnitText(chargeText)

        // 充入能量（电源做功，瓦时微积分）
        val energyText = String.format(Locale.getDefault(), "+%.2f Wh", record.chargedEnergyWh)
        binding.tvChargedEnergy.setUnitText(energyText)

        // 满电电量（基于本次净充入电荷量与电量变化比例推算，沿用容量自学习门限）
        val estimatedFullMah = record.getEstimatedFullChargeMah()
        val fullCapText = if (estimatedFullMah != null) {
            String.format(Locale.getDefault(), "%.0f mAh", estimatedFullMah)
        } else {
            "--"
        }
        binding.tvFullChargeCapacity.setUnitText(fullCapText)

        binding.tvAvgPower.setUnitText(String.format(
            Locale.getDefault(),
            "%.2f W",
            record.avgPowerWatts
        ))

        binding.tvPeakPower.setUnitText(String.format(
            Locale.getDefault(),
            "%.2f W",
            record.maxPowerWatts
        ))

        binding.tvMaxTemp.setUnitText(String.format(
            Locale.getDefault(),
            "%.1f ℃",
            record.maxTemperature
        ))

        val screenOnGain = record.getScreenOnLevelGain()
        val screenOnSign = if (screenOnGain >= 0) "+${screenOnGain}%" else "${screenOnGain}%"
        binding.tvScreenOnLevelGain.setUnitText(screenOnSign)

        if (record.screenOffDurationMs > 0L || record.durationMs > 0L) {
            binding.layoutScreenOffSpecial.visibility = View.VISIBLE
            val screenOffSign = if (record.screenOffLevelGain >= 0) "+${record.screenOffLevelGain}%" else "${record.screenOffLevelGain}%"
            binding.tvScreenOffLevelGain.setUnitText(screenOffSign)
            val screenOffEnergyText = String.format(Locale.getDefault(), "+%.2f Wh", record.screenOffEnergyWh)
            binding.tvScreenOffEnergy.setUnitText(screenOffEnergyText)
        } else {
            binding.layoutScreenOffSpecial.visibility = View.GONE
        }

        // 绑定走势折线图数据（电量、功率、温度、电压），支持手势标尺交互
        val samplePoints = record.getSamplePoints()
        binding.chargingChartView.setData(samplePoints)

        // 异步查询该充电历史时间段内的前台应用事件，在走势图上展示应用小图标
        val effectiveStartTs = when {
            record.startTimestamp > 0L -> record.startTimestamp
            samplePoints.isNotEmpty() && samplePoints.first().timestamp > 0L -> samplePoints.first().timestamp
            record.endTimestamp > 0L && record.durationMs > 0L -> (record.endTimestamp - record.durationMs).coerceAtLeast(0L)
            else -> 0L
        }
        val effectiveEndTs = when {
            record.endTimestamp > effectiveStartTs -> record.endTimestamp
            samplePoints.isNotEmpty() && samplePoints.last().timestamp > effectiveStartTs -> samplePoints.last().timestamp
            record.id > effectiveStartTs -> record.id
            else -> 0L
        }
        if (effectiveStartTs > 0L && effectiveEndTs > effectiveStartTs) {
            lifecycleScope.launch(Dispatchers.IO) {
                val powerManager = PowerUsageManager.getInstance(applicationContext)
                val events = powerManager.queryChargingAppTimelineEvents(effectiveStartTs, effectiveEndTs)
                withContext(Dispatchers.Main) {
                    binding.chargingChartView.setAppEvents(events)
                }
            }
        }
    }

    /**
     * 为自定义对话框应用居中、半透明背景、适屏宽度及系统级平滑弹出与收起动画的窗口样式。
     *
     * @param dialog 待配置样式的 [AlertDialog] 实例
     */
    private fun applyDialogWindowStyle(dialog: AlertDialog) {
        dialog.window?.let { window ->
            window.setWindowAnimations(R.style.Animation_Dialog_CenterPop)
            window.setBackgroundDrawableResource(android.R.color.transparent)
            val width = (resources.displayMetrics.widthPixels * 0.92).toInt()
            window.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            window.setGravity(android.view.Gravity.CENTER)
        }
    }

    /**
     * 弹出删除单条充电历史记录的高颜值二次确认对话框。
     */
    private fun showDeleteConfirmDialog() {
        val record = currentRecord ?: return
        val dialogView = layoutInflater.inflate(R.layout.dialog_custom_delete_confirm, null)
        val tvTitle = dialogView.findViewById<android.widget.TextView>(R.id.tv_dialog_delete_title)
        val tvDesc = dialogView.findViewById<android.widget.TextView>(R.id.tv_dialog_delete_desc)
        val tvPreviewCat = dialogView.findViewById<android.widget.TextView>(R.id.tv_preview_cat)
        val tvPreviewTime = dialogView.findViewById<android.widget.TextView>(R.id.tv_preview_time)
        val tvPreviewSummary = dialogView.findViewById<android.widget.TextView>(R.id.tv_preview_summary)
        val btnCancel = dialogView.findViewById<android.widget.TextView>(R.id.btn_dialog_delete_cancel)
        val btnConfirm = dialogView.findViewById<android.widget.TextView>(R.id.btn_dialog_delete_confirm)

        tvTitle.text = getString(R.string.dialog_delete_charge_title)
        tvDesc.text = getString(R.string.dialog_delete_charge_desc)
        tvPreviewCat.text = record.getLocalizedChargeType(this)
        tvPreviewTime.text = record.recordTime
        val effEnd = record.getEffectiveEndLevel()
        val effGain = record.getEffectiveLevelGain()
        val sign = if (effGain >= 0) "+${effGain}%" else "${effGain}%"
        tvPreviewSummary.setUnitText("⚡ $sign (${record.startLevel}% → ${effEnd}%)   •   ⏱️ ${record.getFormattedDuration()}")

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .create()

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnConfirm.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val db = ChargingHistoryDbHelper.getInstance(this@ChargingHistoryDetailActivity)
                db.deleteRecord(recordId)
                withContext(Dispatchers.Main) {
                    setResult(RESULT_OK)
                    finish()
                }
            }
        }

        dialog.show()
        applyDialogWindowStyle(dialog)
    }

    companion object {
        const val EXTRA_RECORD_ID = "extra_record_id"
    }
}
