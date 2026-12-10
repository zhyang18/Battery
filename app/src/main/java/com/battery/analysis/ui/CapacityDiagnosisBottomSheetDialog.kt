package com.battery.analysis.ui

import android.graphics.Color
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.battery.analysis.R
import com.battery.analysis.domain.capacity.model.FullEndpointQuality
import com.battery.analysis.manager.BatteryCapacityManager
import com.battery.analysis.model.CapacityEstimateResult
import com.battery.analysis.model.MaturityLevel
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.regex.Pattern

/**
 * 电池容量科学诊断与学习档案底部抽屉弹窗控制器（CapacityDiagnosisBottomSheetDialog）。
 * 负责呈现纯充电物理库仑积分模型结果、自学习样本档案统计、满充端点质量、硬件源交叉校验及容量边界声明。
 */
class CapacityDiagnosisBottomSheetDialog : BottomSheetDialogFragment() {

    /**
     * 创建并加载底部弹窗的根视图。
     *
     * @param inflater 布局填充器，用于将 XML 布局实例化为视图对象
     * @param container 包含弹窗视图的父级视图组，可能为 null
     * @param savedInstanceState 保存的状态数据包，用于界面重建恢复
     * @return 填充完成的根视图实例，可能为 null
     */
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.dialog_capacity_scientific_diagnosis, container, false)
    }

    /**
     * 生命周期启动回调，用于配置底部抽屉的高度与行为属性。
     * 1. 彻底清除系统底层容器的默认不透明直角背景，消除下方圆角边缘外露出的深色直角衬底；
     * 2. 将底部弹窗的最大高度约束在屏幕物理高度的 80% 以内，防止内容过多时顶满全屏；
     * 3. 统一点击外部遮罩、按键返回的退出动效为平滑向下滑出。
     */
    override fun onStart() {
        super.onStart()
        val dialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return

        bottomSheet.background = null
        bottomSheet.setBackgroundColor(Color.TRANSPARENT)

        val screenHeight = resources.displayMetrics.heightPixels
        val maxHeight = (screenHeight * 0.80).toInt()
        val behavior = BottomSheetBehavior.from(bottomSheet)
        behavior.maxHeight = maxHeight
        behavior.peekHeight = maxHeight
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        behavior.isHideable = true

        behavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState == BottomSheetBehavior.STATE_HIDDEN) {
                    dismissAllowingStateLoss()
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) {
            }
        })

        dialog.setCanceledOnTouchOutside(false)
        val touchOutside = dialog.findViewById<View>(com.google.android.material.R.id.touch_outside)
        touchOutside?.setOnClickListener {
            dismissWithSlideDownAnimation()
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissWithSlideDownAnimation()
                true
            } else {
                false
            }
        }
    }

    /**
     * 以与手势向下滑动完全一致的平滑下落动画退出底部弹窗。
     */
    private fun dismissWithSlideDownAnimation() {
        val dialog = dialog as? BottomSheetDialog
        val bottomSheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        if (bottomSheet != null && isAdded) {
            val behavior = BottomSheetBehavior.from(bottomSheet)
            behavior.isHideable = true
            behavior.state = BottomSheetBehavior.STATE_HIDDEN
        } else {
            dismissAllowingStateLoss()
        }
    }

    /**
     * 视图构建完成后的回调，用于初始化交互事件与绑定数据流观察。
     *
     * @param view 已创建的根视图实例
     * @param savedInstanceState 保存的状态数据包，可能为 null
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        view.findViewById<ImageView>(R.id.btn_close_diagnosis)?.setOnClickListener {
            dismissWithSlideDownAnimation()
        }
        view.findViewById<MaterialButton>(R.id.btn_diag_confirm)?.setOnClickListener {
            dismissWithSlideDownAnimation()
        }

        view.findViewById<View>(R.id.layout_diag_session_counts)?.setOnClickListener {
            val listDialog = CapacitySessionListBottomSheetDialog()
            listDialog.show(parentFragmentManager, "CapacitySessionListBottomSheetDialog")
        }

        view.findViewById<View>(R.id.tv_diag_threshold_selector)?.setOnClickListener {
            showThresholdPickerDialog(view)
        }

        view.findViewById<View>(R.id.tv_diag_count_selector)?.setOnClickListener {
            showCountPickerDialog(view)
        }

        val context = view.context ?: return
        val manager = BatteryCapacityManager.getInstance(context)
        manager.refreshEstimateAsync()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                manager.capacityState.collect { result ->
                    bindDataToViews(view, result)
                }
            }
        }
    }

    /**
     * 弹出与科学诊断主界面设计风格一致的自学习有效数据门限选择底部抽屉弹窗。
     *
     * @param rootView 触发弹窗的根视图对象，用于定位并局部刷新门限指示器文本
     */
    private fun showThresholdPickerDialog(rootView: View) {
        val pickerDialog = CapacityThresholdPickerBottomSheetDialog()
        pickerDialog.setOnThresholdSelectedListener { selectedPercent ->
            val labelText = if (selectedPercent == 100) "门限: 100% ▾" else "门限: > ${selectedPercent}% ▾"
            rootView.findViewById<TextView>(R.id.tv_diag_threshold_selector)?.text = labelText
        }
        pickerDialog.show(parentFragmentManager, "CapacityThresholdPickerBottomSheetDialog")
    }

    /**
     * 弹出与科学诊断主界面设计风格一致的自学习有效数据条数时效窗口选择底部抽屉弹窗。
     *
     * @param rootView 触发弹窗的根视图对象，用于定位并局部刷新条数指示器文本
     */
    private fun showCountPickerDialog(rootView: View) {
        val pickerDialog = CapacityCountPickerBottomSheetDialog()
        pickerDialog.setOnCountSelectedListener { selectedCount ->
            val labelText = if (selectedCount <= 0) "全部数据 ▾" else "最近 $selectedCount 条 ▾"
            rootView.findViewById<TextView>(R.id.tv_diag_count_selector)?.text = labelText
        }
        pickerDialog.show(parentFragmentManager, "CapacityCountPickerBottomSheetDialog")
    }

    /**
     * 将容量估计全景结果数据绑定渲染至各个子视图。
     * 严格遵守零假数据原则：在数据缺失时如实显示 "--" 或未知，绝不伪造硬编码数据。
     *
     * @param root 弹窗根视图
     * @param result 容量与学习状态结果实体 [CapacityEstimateResult]
     */
    private fun bindDataToViews(root: View, result: CapacityEstimateResult?) {
        val tvRemainingCharge = root.findViewById<TextView>(R.id.tv_diag_remaining_charge)
        val tvRemainingEnergy = root.findViewById<TextView>(R.id.tv_diag_remaining_energy)
        val tvRemainingEnergySubtitle = root.findViewById<TextView>(R.id.tv_diag_remaining_energy_subtitle)
        val tvFcc = root.findViewById<TextView>(R.id.tv_diag_fcc)
        val tvFccSource = root.findViewById<TextView>(R.id.tv_diag_fcc_source)
        val tvDesignCap = root.findViewById<TextView>(R.id.tv_diag_design_capacity)
        val tvSoh = root.findViewById<TextView>(R.id.tv_diag_soh)

        val tvMaturityBadge = root.findViewById<TextView>(R.id.tv_diag_maturity_badge)
        val tvSessionCounts = root.findViewById<TextView>(R.id.tv_diag_session_counts)
        val tvSocSpan = root.findViewById<TextView>(R.id.tv_diag_soc_span)
        val tvDispersion = root.findViewById<TextView>(R.id.tv_diag_dispersion)
        val tvConfidenceInterval = root.findViewById<TextView>(R.id.tv_diag_confidence_interval)
        val tvEndpointQuality = root.findViewById<TextView>(R.id.tv_diag_endpoint_quality)
        val tvHardwareCheck = root.findViewById<TextView>(R.id.tv_diag_hardware_check)

        val manager = BatteryCapacityManager.getInstance(root.context)
        val threshold = manager.getEffectiveSocSpanThreshold()
        val tvThresholdSelector = root.findViewById<TextView>(R.id.tv_diag_threshold_selector)
        tvThresholdSelector?.text = if (threshold == 100) "门限: 100% ▾" else "门限: > ${threshold}% ▾"

        val countLimit = manager.getEffectiveSampleCountLimit()
        val tvCountSelector = root.findViewById<TextView>(R.id.tv_diag_count_selector)
        tvCountSelector?.text = if (countLimit <= 0) "全部数据 ▾" else "最近 $countLimit 条 ▾"

        if (result == null) {
            tvRemainingCharge?.text = "-- mAh"
            tvRemainingEnergy?.text = "-- Wh"
            tvFcc?.text = "-- mAh"
            tvDesignCap?.text = "-- mAh"
            tvSoh?.text = "--%"
            val pendingColor = Color.parseColor("#64748b")
            tvMaturityBadge?.text = getString(R.string.capacity_maturity_pending)
            tvMaturityBadge?.setTextColor(pendingColor)
            tvMaturityBadge?.let { setRoundedBadgeBackground(it, pendingColor, 6f) }
            val zeroText = getString(R.string.capacity_diag_counts_charge_only, 0)
            tvSessionCounts?.text = formatSessionCountsWithColor(zeroText, pendingColor)
            tvSocSpan?.text = "0%"
            tvDispersion?.text = "--"
            tvConfidenceInterval?.text = "--"
            tvEndpointQuality?.text = getString(R.string.capacity_endpoint_quality_unknown)
            tvHardwareCheck?.text = getString(R.string.capacity_diag_accumulating)
            return
        }

        // 1. 板块一：容量与健康度全景
        tvRemainingCharge?.text = result.getFormattedRemainingCharge()
        tvRemainingEnergy?.text = result.getFormattedRemainingEnergy()
        tvRemainingEnergySubtitle?.text = result.getFormattedRemainingEnergySubtitle(requireContext())
        tvFcc?.text = result.getFormattedFcc()
        tvFccSource?.text = getString(R.string.capacity_diag_source_format, result.sourceTier.getDisplayName(requireContext()))
        tvDesignCap?.text = result.designCapacityMah?.let {
            String.format(Locale.getDefault(), "%.0f mAh", it)
        } ?: getString(R.string.capacity_source_unobtained)
        tvSoh?.text = result.getFormattedSoh()

        // 2. 板块二：自学习样本档案
        val badgeColor = when (result.maturityLevel) {
            MaturityLevel.STABLE_TRACKING,
            MaturityLevel.CONVERGED -> Color.parseColor("#10b981")
            MaturityLevel.INITIAL_OBSERVATION -> Color.parseColor("#f59e0b")
            MaturityLevel.PENDING -> Color.parseColor("#64748b")
        }
        tvMaturityBadge?.text = result.maturityLevel.getDisplayName(requireContext())
        tvMaturityBadge?.setTextColor(badgeColor)
        tvMaturityBadge?.let { setRoundedBadgeBackground(it, badgeColor, 6f) }
        val countsText = getString(R.string.capacity_diag_counts_charge_only, result.chargeSessionCount)
        tvSessionCounts?.text = formatSessionCountsWithColor(countsText, badgeColor)
        tvSocSpan?.text = "${result.totalSocSpanCovered}%"
        tvDispersion?.text = result.dispersionCoefficientPercent?.let {
            String.format(Locale.getDefault(), "±%.2f%%", it)
        } ?: "--"
        tvConfidenceInterval?.text = result.confidenceIntervalMah?.let {
            String.format(Locale.getDefault(), "±%.0f mAh", it)
        } ?: "--"

        // 3. 板块三：数据源审计与交叉校验（满充端点质量 + 硬件源交叉校验）
        bindEndpointQualityView(tvEndpointQuality, result.endpointQuality)
        bindHardwareCrossCheckView(tvHardwareCheck, result)
    }

    /**
     * 绑定满充端点质量评级文本及状态颜色。
     *
     * @param tvEndpointQuality 目标文本视图（可空）
     * @param endpointQuality 满充端点质量枚举 [FullEndpointQuality]
     */
    private fun bindEndpointQualityView(tvEndpointQuality: TextView?, endpointQuality: FullEndpointQuality?) {
        if (tvEndpointQuality == null) return
        val (textRes, colorHex) = when (endpointQuality) {
            FullEndpointQuality.EXCELLENT -> R.string.capacity_endpoint_quality_excellent to "#10b981"
            FullEndpointQuality.GOOD -> R.string.capacity_endpoint_quality_good to "#10b981"
            FullEndpointQuality.FAIR -> R.string.capacity_endpoint_quality_fair to "#3b82f6"
            FullEndpointQuality.POOR -> R.string.capacity_endpoint_quality_poor to "#f59e0b"
            FullEndpointQuality.UNKNOWN, null -> R.string.capacity_endpoint_quality_unknown to "#64748b"
        }
        tvEndpointQuality.text = getString(textRes)
        tvEndpointQuality.setTextColor(Color.parseColor(colorHex))
    }

    /**
     * 绑定硬件电量计直读 FCC 与充电自学习容量的交叉校验展示。
     *
     * @param tvHardwareCheck 目标文本视图（可空）
     * @param result 容量估计结果实体 [CapacityEstimateResult]
     */
    private fun bindHardwareCrossCheckView(tvHardwareCheck: TextView?, result: CapacityEstimateResult) {
        if (tvHardwareCheck == null) return
        val devPercent = result.getHardwareDeviationPercent()
        val hwFcc = result.hardwareFccMah
        val learnedFcc = result.learnedChargeFccMah
        when {
            devPercent != null && hwFcc != null -> {
                tvHardwareCheck.text = getString(R.string.capacity_diag_hardware_diff_format, devPercent, hwFcc)
                val color = if (devPercent < 10.0) "#10b981" else "#f59e0b"
                tvHardwareCheck.setTextColor(Color.parseColor(color))
            }
            learnedFcc != null -> {
                tvHardwareCheck.text = getString(R.string.capacity_diag_hardware_single_source)
                tvHardwareCheck.setTextColor(Color.parseColor("#3b82f6"))
            }
            hwFcc != null -> {
                tvHardwareCheck.text = getString(R.string.capacity_diag_hardware_only_format, hwFcc)
                tvHardwareCheck.setTextColor(Color.parseColor("#10b981"))
            }
            else -> {
                tvHardwareCheck.text = getString(R.string.capacity_diag_accumulating)
                tvHardwareCheck.setTextColor(Color.parseColor("#64748b"))
            }
        }
    }

    /**
     * 为文本徽章动态配置带圆角的半透明胶囊背景。
     *
     * @param view 目标徽章文本视图
     * @param textColor 徽章前景主题色
     * @param cornerRadiusDp 圆角半径（单位：dp，默认为 6dp）
     */
    private fun setRoundedBadgeBackground(view: TextView, textColor: Int, cornerRadiusDp: Float = 6f) {
        val density = view.resources.displayMetrics.density
        val alphaColor = Color.argb(32, Color.red(textColor), Color.green(textColor), Color.blue(textColor))
        val drawable = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(alphaColor)
            setCornerRadius(cornerRadiusDp * density)
        }
        view.background = drawable
    }

    /**
     * 将格式化后的会话次数字符串中的数字部分渲染为指定的高亮主题色。
     *
     * @param text 包含会话次数的原始文本（如 "3 次平稳充电会话"）
     * @param highlightColor 用于高亮展示数字的颜色值
     * @return 包含颜色样式区间的 [CharSequence]
     */
    private fun formatSessionCountsWithColor(text: String, highlightColor: Int): CharSequence {
        val spannable = SpannableStringBuilder(text)
        val matcher = Pattern.compile("\\d+").matcher(text)
        while (matcher.find()) {
            spannable.setSpan(
                ForegroundColorSpan(highlightColor),
                matcher.start(),
                matcher.end(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return spannable
    }
}
