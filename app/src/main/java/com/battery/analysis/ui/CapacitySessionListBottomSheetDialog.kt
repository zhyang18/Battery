package com.battery.analysis.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.battery.analysis.R
import com.battery.analysis.db.CapacityCandidateDbHelper
import com.battery.analysis.domain.capacity.model.FullEndpointQuality
import com.battery.analysis.manager.BatteryCapacityManager
import com.battery.analysis.model.CandidateSessionType
import com.battery.analysis.model.CapacityCandidate
import com.battery.analysis.util.DialogWindowHelper
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 充电容量自学习样本明细列表底部抽屉弹窗（CapacitySessionListBottomSheetDialog）。
 * 展示所有历史归档的充电候选样本，支持按门限快速过滤与参数条件切换，
 * 直观呈现起止电量、净充入电量、推算容量、端点质量与模型纳入状态。
 */
class CapacitySessionListBottomSheetDialog : BottomSheetDialogFragment() {

    private var allCandidates: List<CapacityCandidate> = emptyList()
    private var currentThreshold: Int = BatteryCapacityManager.DEFAULT_EFFECTIVE_SOC_THRESHOLD
    private var currentCountLimit: Int = BatteryCapacityManager.DEFAULT_EFFECTIVE_SAMPLE_COUNT_LIMIT
    private var currentDesignCapacityMah: Double? = null
    private var isOnlyMeetsThreshold: Boolean = false
    private lateinit var candidateAdapter: CandidateSessionAdapter
    private var rvSessions: RecyclerView? = null
    private var layoutEmpty: View? = null

    private val dateFormat = SimpleDateFormat("MM-dd", Locale.getDefault())
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    /**
     * 创建并返回底部抽屉弹窗的根视图。
     *
     * @param inflater 布局填充器实例
     * @param container 父容器视图（若有）
     * @param savedInstanceState 状态保存数据包
     * @return 抽屉弹窗的根视图 [View]
     */
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.dialog_capacity_session_list, container, false)
    }

    /**
     * 在抽屉弹窗启动展示时配置窗口属性，消除背景遮罩叠层，并固定统一高度。
     */
    override fun onStart() {
        super.onStart()
        val dialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return

        dialog.window?.let { window ->
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0f)
        }

        bottomSheet.background = null
        bottomSheet.setBackgroundColor(Color.TRANSPARENT)

        val screenHeight = resources.displayMetrics.heightPixels
        val targetHeight = (screenHeight * 0.80).toInt()
        val layoutParams = bottomSheet.layoutParams
        layoutParams.height = targetHeight
        bottomSheet.layoutParams = layoutParams

        val behavior = BottomSheetBehavior.from(bottomSheet)
        behavior.maxHeight = targetHeight
        behavior.peekHeight = targetHeight
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        behavior.isHideable = true

        behavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState == BottomSheetBehavior.STATE_HIDDEN) {
                    dismissAllowingStateLoss()
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) {}
        })

        dialog.setCanceledOnTouchOutside(false)
        dialog.findViewById<View>(com.google.android.material.R.id.touch_outside)?.setOnClickListener {
            dismissWithSlideDownAnimation()
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissWithSlideDownAnimation()
                true
            } else false
        }
    }

    /**
     * 触发抽屉平滑向下滑出收起动效并安全关闭弹窗。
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
     * 视图构建完成后初始化事件监听、充电样本列表与筛选状态。
     *
     * @param view 弹窗根视图 [View]
     * @param savedInstanceState 状态保存数据包
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        isOnlyMeetsThreshold = loadFilterMeetsThresholdPreference()

        view.findViewById<ImageView>(R.id.btn_close_session_list)?.setOnClickListener {
            dismissWithSlideDownAnimation()
        }

        view.findViewById<TextView>(R.id.btn_filter_meets_threshold)?.setOnClickListener {
            toggleThresholdFilter()
        }
        updateThresholdFilterButtonUI()

        view.findViewById<TextView>(R.id.tv_session_list_subtitle)?.setOnClickListener {
            showConditionsMenuDialog()
        }

        val rv = view.findViewById<RecyclerView>(R.id.rv_capacity_sessions)
        val emptyView = view.findViewById<View>(R.id.layout_session_empty)
        rvSessions = rv
        layoutEmpty = emptyView

        candidateAdapter = CandidateSessionAdapter(
            formatTimeRange = { start, end -> formatTimeRange(start, end) },
            onDeleteClicked = { candidate ->
                showDeleteConfirmDialog(candidate)
            }
        )
        rv.layoutManager = LinearLayoutManager(view.context)
        rv.adapter = candidateAdapter

        loadData()
    }

    /**
     * 切换“仅看达标”快速过滤开关，并联动刷新列表数据与胶囊按钮状态。
     */
    private fun toggleThresholdFilter() {
        isOnlyMeetsThreshold = !isOnlyMeetsThreshold
        saveFilterMeetsThresholdPreference(isOnlyMeetsThreshold)
        updateThresholdFilterButtonUI()
        applyDataToList()
    }

    /**
     * 从本地偏好配置中加载“仅看达标”筛选开关历史记录。
     *
     * @return 上次记忆的筛选状态布尔值
     */
    private fun loadFilterMeetsThresholdPreference(): Boolean {
        val ctx = context ?: return false
        val sp = ctx.getSharedPreferences(BatteryCapacityManager.PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getBoolean(PREF_KEY_FILTER_MEETS_THRESHOLD, false)
    }

    /**
     * 将用户当前选择的“仅看达标”筛选状态持久化保存至本地偏好配置。
     *
     * @param meetsThreshold 待持久化保存的筛选状态布尔值
     */
    private fun saveFilterMeetsThresholdPreference(meetsThreshold: Boolean) {
        val ctx = context ?: return
        val sp = ctx.getSharedPreferences(BatteryCapacityManager.PREFS_NAME, Context.MODE_PRIVATE)
        sp.edit().putBoolean(PREF_KEY_FILTER_MEETS_THRESHOLD, meetsThreshold).apply()
    }

    /**
     * 刷新顶部“仅看达标”切换胶囊按钮的高亮背景、文本颜色与粗体样式。
     */
    private fun updateThresholdFilterButtonUI() {
        val btnFilter = view?.findViewById<TextView>(R.id.btn_filter_meets_threshold) ?: return
        if (isOnlyMeetsThreshold) {
            btnFilter.text = getString(R.string.capacity_session_filter_meets_threshold_active)
            btnFilter.setTextColor(Color.parseColor("#10b981"))
            btnFilter.setBackgroundResource(R.drawable.bg_session_filter_chip_selected)
            btnFilter.paint.isFakeBoldText = true
        } else {
            btnFilter.text = getString(R.string.capacity_session_filter_meets_threshold)
            btnFilter.setTextColor(Color.parseColor("#94a3b8"))
            btnFilter.setBackgroundResource(R.drawable.bg_session_filter_chip_unselected)
            btnFilter.paint.isFakeBoldText = false
        }
    }

    /**
     * 异步从本地数据库加载所有充电候选样本数据，并同步有效电量跨度阈值与最新条数时效窗口。
     */
    private fun loadData() {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val dbHelper = CapacityCandidateDbHelper.getInstance(ctx)
            val manager = BatteryCapacityManager.getInstance(ctx)
            currentThreshold = manager.getEffectiveSocSpanThreshold()
            currentCountLimit = manager.getEffectiveSampleCountLimit()
            currentDesignCapacityMah = manager.capacityState.value?.designCapacityMah
                ?: withContext(Dispatchers.IO) {
                    com.battery.analysis.manager.BatterySourceProbe.probeCapability(ctx).designCapacityMah?.toDouble()
                }

            allCandidates = withContext(Dispatchers.IO) {
                dbHelper.getAllCandidates().filter { it.sessionType == CandidateSessionType.CHARGE }
            }
            applyDataToList()

            val correctedCount = withContext(Dispatchers.IO) {
                manager.sanitizeHistoricalCandidates()
            }
            if (correctedCount > 0 && isAdded) {
                allCandidates = withContext(Dispatchers.IO) {
                    dbHelper.getAllCandidates().filter { it.sessionType == CandidateSessionType.CHARGE }
                }
                applyDataToList()
            }
        }
    }

    /**
     * 判断单条充电样本是否满足当前设定的全部自学习准入条件（未排除且满足跨度门限）。
     *
     * @param candidate 待检验的候选容量样本实体 [CapacityCandidate]
     * @return 若样本符合准入条件则返回 true，否则返回 false
     */
    private fun isCandidateEligible(candidate: CapacityCandidate): Boolean {
        if (candidate.sessionType != CandidateSessionType.CHARGE) return false
        if (candidate.isExcluded || candidate.fccObservedMah <= 0.0) return false
        return candidate.socSpanPercent >= currentThreshold
    }

    /**
     * 将充电候选样本列表及当前筛选状态提交至列表适配器，并同步刷新副标题统计。
     */
    private fun applyDataToList() {
        val eligibleCharge = allCandidates.filter { isCandidateEligible(it) }
        val selectedCharge = if (currentCountLimit > 0) eligibleCharge.take(currentCountLimit) else eligibleCharge
        val includedIds = selectedCharge.map { it.id }.toSet()

        val filteredList = if (isOnlyMeetsThreshold) eligibleCharge else allCandidates
        candidateAdapter.submitList(
            list = filteredList,
            currentThreshold = currentThreshold,
            includedIds = includedIds,
            limit = currentCountLimit,
            designCapacity = currentDesignCapacityMah
        )

        if (filteredList.isEmpty()) {
            layoutEmpty?.visibility = View.VISIBLE
            rvSessions?.visibility = View.GONE
        } else {
            layoutEmpty?.visibility = View.GONE
            rvSessions?.visibility = View.VISIBLE
        }

        val totalCount = allCandidates.size
        val validCount = eligibleCharge.size
        val subtitle = view?.findViewById<TextView>(R.id.tv_session_list_subtitle)
        val limitDesc = if (currentCountLimit > 0 && eligibleCharge.size > currentCountLimit) {
            "最新 ${currentCountLimit} 条 · "
        } else ""
        subtitle?.text = "共 $totalCount 次 · $validCount 次达标 (${limitDesc}跨度>${currentThreshold}%) ⚙️"
    }

    /**
     * 将候选样本的起止时间戳格式化为易读的字符串。
     *
     * @param startTimestamp 会话开始绝对时间戳（毫秒）
     * @param endTimestamp 会话结束绝对时间戳（毫秒）
     * @return 格式化后的时间跨度字符串
     */
    private fun formatTimeRange(startTimestamp: Long, endTimestamp: Long): String {
        if (startTimestamp <= 0L && endTimestamp <= 0L) return "--"
        if (startTimestamp <= 0L) return timeFormat.format(Date(endTimestamp))
        if (endTimestamp <= 0L) return timeFormat.format(Date(startTimestamp))

        val startDate = dateFormat.format(Date(startTimestamp))
        val endDate = dateFormat.format(Date(endTimestamp))
        val startTime = timeFormat.format(Date(startTimestamp))
        val endTime = timeFormat.format(Date(endTimestamp))

        return if (startDate == endDate) {
            "$startDate $startTime ~ $endTime"
        } else {
            "$startDate $startTime ~ $endDate $endTime"
        }
    }

    /**
     * 弹出确认删除指定充电容量会话样本的对话框。
     *
     * @param candidate 待删除的候选容量样本数据实体 [CapacityCandidate]
     */
    private fun showDeleteConfirmDialog(candidate: CapacityCandidate) {
        val ctx = context ?: return
        val dialogView = layoutInflater.inflate(R.layout.dialog_custom_delete_confirm, null)

        val tvTitle = dialogView.findViewById<TextView>(R.id.tv_dialog_delete_title)
        val tvDesc = dialogView.findViewById<TextView>(R.id.tv_dialog_delete_desc)
        val tvPreviewCat = dialogView.findViewById<TextView>(R.id.tv_preview_cat)
        val tvPreviewTime = dialogView.findViewById<TextView>(R.id.tv_preview_time)
        val tvPreviewSummary = dialogView.findViewById<TextView>(R.id.tv_preview_summary)
        val btnCancel = dialogView.findViewById<TextView>(R.id.btn_dialog_delete_cancel)
        val btnConfirm = dialogView.findViewById<TextView>(R.id.btn_dialog_delete_confirm)

        tvTitle.text = getString(R.string.dialog_delete_sample_title)
        tvDesc.text = getString(
            R.string.dialog_delete_sample_desc,
            String.format(Locale.getDefault(), "%.0f mAh", candidate.fccObservedMah)
        )

        tvPreviewCat.text = getString(R.string.capacity_session_badge_charge)
        tvPreviewCat.setTextColor(Color.parseColor("#10b981"))
        tvPreviewTime.text = formatTimeRange(candidate.startTimestamp, candidate.endTimestamp)

        val fccStr = String.format(Locale.getDefault(), "%.0f mAh", candidate.fccObservedMah)
        val socStr = getString(
            R.string.capacity_session_soc_span_format,
            candidate.startSoc,
            candidate.endSoc,
            candidate.socSpanPercent
        )
        tvPreviewSummary.text = "🔋 $fccStr   •   $socStr"

        val dialog = AlertDialog.Builder(ctx)
            .setView(dialogView)
            .create()

        btnCancel.setOnClickListener {
            dialog.dismiss()
        }
        btnConfirm.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    CapacityCandidateDbHelper.getInstance(ctx).deleteCandidate(candidate.id)
                }
                BatteryCapacityManager.getInstance(ctx).refreshEstimateAsync()
                loadData()
                dialog.dismiss()
            }
        }

        dialog.show()
        DialogWindowHelper.applyAdaptiveDialogWindowStyle(
            dialog = dialog,
            dialogView = dialogView,
            widthRatio = 0.92,
            maxHeightRatio = 0.90f
        )
    }

    /**
     * 弹出充电自学习准入条件快速设置选择框（仅保留跨度门限与时效条数）。
     */
    private fun showConditionsMenuDialog() {
        val ctx = context ?: return
        val dialogView = layoutInflater.inflate(R.layout.dialog_capacity_conditions_menu, null)

        val countDesc = if (currentCountLimit > 0) "最新 $currentCountLimit 条" else "全部数据"
        val thresholdDesc = if (currentThreshold == 100) "100%" else "> ${currentThreshold}%"

        val tvThresholdVal = dialogView.findViewById<TextView>(R.id.tv_condition_threshold_value)
        val tvCountVal = dialogView.findViewById<TextView>(R.id.tv_condition_count_value)

        tvThresholdVal.text = thresholdDesc
        tvCountVal.text = countDesc

        applyConditionBadgeStyle(tvThresholdVal, Color.parseColor("#10B981"))
        applyConditionBadgeStyle(tvCountVal, Color.parseColor("#3B82F6"))

        val dialog = AlertDialog.Builder(ctx)
            .setView(dialogView)
            .create()

        dialogView.findViewById<View>(R.id.item_condition_threshold).setOnClickListener {
            dialog.dismiss()
            val picker = CapacityThresholdPickerBottomSheetDialog()
            picker.setOnThresholdSelectedListener {
                loadData()
            }
            picker.show(parentFragmentManager, "CapacityThresholdPickerBottomSheetDialog")
        }

        dialogView.findViewById<View>(R.id.item_condition_count).setOnClickListener {
            dialog.dismiss()
            val picker = CapacityCountPickerBottomSheetDialog()
            picker.setOnCountSelectedListener {
                loadData()
            }
            picker.show(parentFragmentManager, "CapacityCountPickerBottomSheetDialog")
        }

        dialogView.findViewById<View>(R.id.btn_conditions_cancel).setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
        DialogWindowHelper.applyAdaptiveDialogWindowStyle(
            dialog = dialog,
            dialogView = dialogView,
            widthRatio = 0.92,
            maxHeightRatio = 0.90f
        )
    }

    /**
     * 为学习条件状态值徽章配置半透明胶囊圆角背景。
     *
     * @param view 目标状态值文本视图 [TextView]
     * @param accentColor 状态主题高亮色值
     */
    private fun applyConditionBadgeStyle(view: TextView, accentColor: Int) {
        val density = view.resources.displayMetrics.density
        val bgAlphaColor = Color.argb(30, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        val drawable = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(bgAlphaColor)
            cornerRadius = 8f * density
        }
        view.background = drawable
    }

    /**
     * 充电候选容量会话 RecyclerView 列表适配器。
     *
     * @property formatTimeRange 时间范围格式化函数
     * @property onDeleteClicked 删除按钮点击回调监听器
     */
    private class CandidateSessionAdapter(
        private val formatTimeRange: (Long, Long) -> String,
        private val onDeleteClicked: (CapacityCandidate) -> Unit
    ) : RecyclerView.Adapter<CandidateSessionViewHolder>() {

        private var items: List<CapacityCandidate> = emptyList()
        private var threshold: Int = BatteryCapacityManager.DEFAULT_EFFECTIVE_SOC_THRESHOLD
        private var includedCandidateIds: Set<Long> = emptySet()
        private var countLimit: Int = 0
        private var designCapacityMah: Double? = null

        /**
         * 提交最新的充电候选样本列表并更新当前电量门限与有效时效名单。
         *
         * @param list 待展示的充电候选样本列表集合
         * @param currentThreshold 当前生效的电量跨度最低门限百分比
         * @param includedIds 当前模型纳入计算的样本 ID 集合
         * @param limit 当前生效的有效条数窗口限制
         * @param designCapacity 电池出厂标称设计容量（单位：mAh，不可用时为 null）
         */
        fun submitList(
            list: List<CapacityCandidate>,
            currentThreshold: Int,
            includedIds: Set<Long> = emptySet(),
            limit: Int = 0,
            designCapacity: Double? = null
        ) {
            items = list
            threshold = currentThreshold
            includedCandidateIds = includedIds
            countLimit = limit
            designCapacityMah = designCapacity
            notifyDataSetChanged()
        }

        /**
         * 创建候选会话列表条目的 ViewHolder 实例。
         *
         * @param parent 列表条目的父级容器 [ViewGroup]
         * @param viewType 视图类型整型标识
         * @return 初始化后的 [CandidateSessionViewHolder] 实例
         */
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CandidateSessionViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_capacity_candidate_session, parent, false)
            return CandidateSessionViewHolder(view)
        }

        /**
         * 将指定索引位置的充电候选样本数据绑定至 ViewHolder 对应视图元素。
         *
         * @param holder 列表条目视图持有者 [CandidateSessionViewHolder]
         * @param position 列表条目索引位置
         */
        override fun onBindViewHolder(holder: CandidateSessionViewHolder, position: Int) {
            val item = items[position]
            val context = holder.itemView.context

            // 1. 类型徽章（纯充电）
            holder.tvTypeBadge.text = context.getString(R.string.capacity_session_badge_charge)
            holder.tvTypeBadge.setTextColor(Color.parseColor("#10b981"))

            // 2. 时间
            holder.tvTime.text = formatTimeRange(item.startTimestamp, item.endTimestamp)

            // 3. 状态标签与排除说明
            val meetsThreshold = item.socSpanPercent >= threshold
            val isWithinWindow = includedCandidateIds.contains(item.id)
            when {
                item.isExcluded -> {
                    holder.tvStatus.text = context.getString(R.string.capacity_session_status_outlier)
                    holder.tvStatus.setTextColor(Color.parseColor("#f59e0b"))
                    holder.tvReason.visibility = View.VISIBLE
                    holder.tvReason.text = if (item.exclusionReason.isNotBlank()) item.exclusionReason else context.getString(R.string.capacity_session_status_outlier)
                }
                !meetsThreshold -> {
                    holder.tvStatus.text = context.getString(R.string.capacity_session_status_below_threshold)
                    holder.tvStatus.setTextColor(Color.parseColor("#64748b"))
                    holder.tvReason.visibility = View.VISIBLE
                    holder.tvReason.text = "${item.socSpanPercent}% < $threshold%"
                }
                countLimit > 0 && !isWithinWindow -> {
                    holder.tvStatus.text = context.getString(R.string.capacity_session_status_exceeded_window)
                    holder.tvStatus.setTextColor(Color.parseColor("#64748b"))
                    holder.tvReason.visibility = View.VISIBLE
                    holder.tvReason.text = context.getString(R.string.capacity_session_reason_exceeded_window, countLimit)
                }
                else -> {
                    holder.tvStatus.text = context.getString(R.string.capacity_session_status_included)
                    holder.tvStatus.setTextColor(Color.parseColor("#10b981"))
                    holder.tvReason.visibility = View.GONE
                }
            }

            // 4. 电量跨度
            holder.tvSoc.text = context.getString(R.string.capacity_session_soc_span_format, item.startSoc, item.endSoc, item.socSpanPercent)

            // 5. 推算 FCC 及对应健康度百分比
            val fccStr = String.format(Locale.getDefault(), "%.0f mAh", item.fccObservedMah)
            val design = designCapacityMah
            if (design != null && design > 0.0 && item.fccObservedMah > 0.0) {
                val sohPercent = (item.fccObservedMah / design) * 100.0
                val sohStr = String.format(Locale.getDefault(), "%.1f%%", sohPercent)
                holder.tvFcc.text = "$fccStr · $sohStr"
            } else {
                holder.tvFcc.text = fccStr
            }

            // 6. 净充入电量及端点质量标识
            val netPrefix = context.getString(R.string.capacity_session_net_charge)
            val endpointTag = when (item.endpointQuality) {
                FullEndpointQuality.EXCELLENT.name -> " · 端点优秀"
                FullEndpointQuality.GOOD.name -> " · 端点良好"
                FullEndpointQuality.FAIR.name -> " · 满充"
                else -> ""
            }
            holder.tvNetCharge.text = "$netPrefix: ${String.format(Locale.getDefault(), "%.0f mAh", item.netBatteryChargeMah)}$endpointTag"

            // 7. 时长
            val durMin = (item.durationMs / 60000L).coerceAtLeast(1L)
            holder.tvDuration.text = if (durMin >= 60) "${durMin / 60}h ${durMin % 60}m" else "${durMin}m"

            // 8. 均温
            holder.tvTemp.text = context.getString(R.string.capacity_session_avg_temp_format, item.avgTemperatureCelsius)

            // 9. 删除按钮
            holder.btnDelete.setOnClickListener {
                onDeleteClicked(item)
            }
        }

        /**
         * 获取当前列表展示的数据项总数量。
         *
         * @return 候选样本条目数量
         */
        override fun getItemCount(): Int = items.size
    }

    /**
     * 单个候选会话条目的视图容器 ViewHolder。
     *
     * @param view 单个条目的根视图 [View]
     */
    private class CandidateSessionViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvTypeBadge: TextView = view.findViewById(R.id.tv_item_session_type_badge)
        val tvTime: TextView = view.findViewById(R.id.tv_item_session_time)
        val tvStatus: TextView = view.findViewById(R.id.tv_item_session_status)
        val btnDelete: ImageView = view.findViewById(R.id.btn_item_session_delete)
        val tvSoc: TextView = view.findViewById(R.id.tv_item_session_soc)
        val tvFcc: TextView = view.findViewById(R.id.tv_item_session_fcc)
        val tvNetCharge: TextView = view.findViewById(R.id.tv_item_session_net_charge)
        val tvDuration: TextView = view.findViewById(R.id.tv_item_session_duration)
        val tvTemp: TextView = view.findViewById(R.id.tv_item_session_temp)
        val tvReason: TextView = view.findViewById(R.id.tv_item_session_reason)
    }

    /**
     * 自学习会话样本明细弹窗伴生对象。
     */
    companion object {
        /**
         * 记忆“仅看达标”筛选开关持久化状态的偏好设置键名。
         */
        const val PREF_KEY_FILTER_MEETS_THRESHOLD = "pref_capacity_session_filter_meets_threshold"
    }
}
