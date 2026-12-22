package com.battery.analysis.util

/**
 * 多显示屏（含荣耀车联 HiCar / CarLife 虚拟屏投屏）使用事件解析与统计引擎。
 *
 * <p>核心能力（严格基于系统底层真实事件与采样数据，绝不捏造或补齐假数据）：
 * 1. 多实例并发状态机：按 Activity 实例（Android 10+ instanceId 或 packageName + className）追踪并发活跃应用，
 *    支持手机主屏（Display 0）与车机虚拟屏（VirtualDisplay）Multi-Resume 并发运行；
 * 2. 主屏息屏精细结算：收到主屏 SCREEN_NON_INTERACTIVE 时，仅结算主屏应用，不掐断仍在虚拟屏运行的导航地图；
 * 3. 双屏实时采样融合：当 ROM 对虚拟屏漏发或延迟派发 UsageEvents 时，融合真实双屏采样轨迹并按包名取区间并集，绝不重复双算；
 * 4. 多前台服务（FGS）区间并集：按 (packageName, className) 独立追踪每个 FGS 启停并合并重叠区间，
 *    彻底解决荣耀车联并发多个 FGS 时其中一个辅服务停止导致整包计时清零的问题；
 * 5. 时间轴单轨投影：在双屏并发（如车机导航 + 主屏聊微信）时，单轨优先展示主屏交互应用，同时保留完整双屏并发数据。
 */
object MultiDisplayUsageEngine {

    /** Activity 恢复到前台事件（对应 UsageEvents.Event.ACTIVITY_RESUMED） */
    const val EVENT_ACTIVITY_RESUMED = 1

    /** Activity 离开前台暂停事件（对应 UsageEvents.Event.ACTIVITY_PAUSED） */
    const val EVENT_ACTIVITY_PAUSED = 2

    /** 用户交互事件（对应 UsageEvents.Event.USER_INTERACTION） */
    const val EVENT_USER_INTERACTION = 7

    /** 手机主屏点亮可交互事件（对应 UsageEvents.Event.SCREEN_INTERACTIVE） */
    const val EVENT_SCREEN_INTERACTIVE = 15

    /** 手机主屏熄灭不可交互事件（对应 UsageEvents.Event.SCREEN_NON_INTERACTIVE） */
    const val EVENT_SCREEN_NON_INTERACTIVE = 16

    /** 前台服务启动事件（对应 UsageEvents.Event.FOREGROUND_SERVICE_START） */
    const val EVENT_FOREGROUND_SERVICE_START = 19

    /** 前台服务停止事件（对应 UsageEvents.Event.FOREGROUND_SERVICE_STOP） */
    const val EVENT_FOREGROUND_SERVICE_STOP = 20

    /** Activity 完全停止事件（对应 UsageEvents.Event.ACTIVITY_STOPPED） */
    const val EVENT_ACTIVITY_STOPPED = 23

    /** 实时采样连续段允许的最大相邻采样间隔（毫秒） */
    private const val MAX_SAMPLE_SEGMENT_GAP_MS = 15_000L

    /** 判定事件与双屏采样归属匹配的时间容差（毫秒） */
    private const val SAMPLE_DISPLAY_MATCH_WINDOW_MS = 15_000L

    /**
     * 单条系统使用事件记录（与 Android Framework UsageEvents.Event 解耦，便于跨版本兼容与单元测试）。
     *
     * @property timestamp 事件发生时间戳（毫秒）
     * @property eventType 事件类型常量
     * @property packageName 关联应用包名
     * @property className 关联组件类名（Activity 或 Service 类名，可为 null）
     * @property instanceId Android 10+ Activity 实例唯一标识（不支持或无值时为 0）
     */
    data class UsageEventRecord(
        val timestamp: Long,
        val eventType: Int,
        val packageName: String?,
        val className: String? = null,
        val instanceId: Int = 0
    )

    /**
     * 外接显示屏或车联虚拟屏（VirtualDisplay）的真实活跃会话时间区间。
     *
     * @property startTs 虚拟屏进入 STATE_ON 的起始时间戳（毫秒）
     * @property endTs 虚拟屏退出 STATE_ON 或截至查询时刻的终止时间戳（毫秒）
     * @property displayName 虚拟屏名称（如 HiCar / CarLife / CarDisplay，可为 null）
     */
    data class ExternalDisplaySessionInterval(
        val startTs: Long,
        val endTs: Long,
        val displayName: String? = null
    )

    /**
     * 双屏实时采样快照点记录。
     *
     * @property timestamp 采样时间戳（毫秒）
     * @property isMainScreenOn 手机物理主屏是否点亮
     * @property isExternalDisplayActive 是否存在处于活跃点亮状态的虚拟/外接显示屏
     * @property primaryPackage 主屏当前前台包名（可为 null）
     * @property secondaryPackage 虚拟/外接副屏当前前台包名（可为 null）
     */
    data class MultiDisplaySampleRecord(
        val timestamp: Long,
        val isMainScreenOn: Boolean,
        val isExternalDisplayActive: Boolean,
        val primaryPackage: String? = null,
        val secondaryPackage: String? = null
    )

    /**
     * 带显示屏归属属性的应用前台活跃区间。
     *
     * @property packageName 应用包名
     * @property startTs 区间开始时间戳（毫秒）
     * @property endTs 区间结束时间戳（毫秒）
     * @property isExternalDisplay 是否来源于外接/车联虚拟显示屏
     */
    data class DisplayAwareAppInterval(
        val packageName: String,
        val startTs: Long,
        val endTs: Long,
        val isExternalDisplay: Boolean = false
    )

    /**
     * 多显示屏使用事件综合解析结果。
     *
     * @property appIntervals 合并去重后的所有应用活跃区间（包含主屏与虚拟屏并发区间）
     * @property singleTrackTimelineIntervals 面向单轨时间轴投影的应用区间（并发时段主屏优先）
     * @property mainScreenIntervals 手机物理主屏真实亮屏区间列表
     * @property externalDisplayIntervals 外接/虚拟屏真实活跃区间列表
     * @property activeDisplayIntervals 整机活跃显示区间（主屏亮屏与虚拟屏活跃的数学并集）
     * @property foregroundDurationByPackage 按包名汇总的真实前台活跃总时长（毫秒，同包区间取并集、不同包允许双屏独立并发）
     * @property assistantDeductedFromLauncherMs 因负一屏覆盖桌面而从主屏桌面 Launcher 区间中精准扣除的毫秒数
     */
    data class MultiDisplayUsageParseResult(
        val appIntervals: List<DisplayAwareAppInterval>,
        val singleTrackTimelineIntervals: List<DisplayAwareAppInterval>,
        val mainScreenIntervals: List<Pair<Long, Long>>,
        val externalDisplayIntervals: List<Pair<Long, Long>>,
        val activeDisplayIntervals: List<Pair<Long, Long>>,
        val foregroundDurationByPackage: Map<String, Long>,
        val assistantDeductedFromLauncherMs: Long = 0L
    )

    /**
     * 多实例状态机内部维护的活跃 Activity 记录。
     *
     * @property key 实例追踪键
     * @property packageName 应用包名
     * @property className 组件类名
     * @property startTs 活跃起始时间戳（毫秒）
     * @property isExternalDisplay 是否归属外接/虚拟副屏
     */
    private data class ActiveActivityInstance(
        val key: String,
        val packageName: String,
        val className: String?,
        var startTs: Long,
        var isExternalDisplay: Boolean
    )

    /**
     * 判断指定包名是否属于已知的车联/投屏宿主应用（如荣耀车联、华为 HiCar、百度 CarLife、ICCOA Carlink 等）。
     * 用于确保预置且无桌面启动图标的系统车联应用不被用户应用过滤器误杀，并识别车联通道宿主。
     *
     * @param packageName 待判断的应用包名
     * @return 若属于车联/投屏宿主应用返回 true，否则返回 false
     */
    fun isCarProjectionPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val lower = packageName.lowercase()
        return lower == "com.hihonor.carcontrol" ||
                lower == "com.hihonor.carconnect" ||
                lower == "com.hihonor.hicar" ||
                lower == "com.hihonor.carlink" ||
                lower == "com.hihonor.car" ||
                lower == "com.huawei.hicar" ||
                lower == "com.baidu.carlife" ||
                lower == "com.baidu.carlifevehicle" ||
                lower == "com.iccoa.carlink" ||
                lower == "com.miui.carlink" ||
                lower == "com.heytap.carlink" ||
                lower == "com.vivo.car.networking" ||
                lower == "com.vivo.carlauncher" ||
                lower == "com.google.android.projection.gearhead" ||
                lower.contains(".hicar") ||
                lower.contains(".carlife") ||
                lower.contains(".carconnect") ||
                lower.contains(".carcontrol") ||
                lower.contains(".carlink")
    }

    /**
     * 判断指定虚拟/外接显示屏名称是否属于车联或投屏显示设备（排除纯后台截屏/录屏等无交互辅助虚拟屏）。
     *
     * @param displayName 显示屏名称
     * @return 若匹配车联或投屏显示特征返回 true，否则返回 false
     */
    fun isCarOrProjectionDisplayName(displayName: String?): Boolean {
        if (displayName.isNullOrBlank()) return false
        val lower = displayName.lowercase()
        // 严格排除系统录屏、截图、测试或无障碍辅助虚拟屏
        if (lower.contains("screenrecorder") ||
            lower.contains("screen_record") ||
            lower.contains("mediaprojection") ||
            lower.contains("scrcpy") ||
            lower.contains("accessibility")
        ) {
            return false
        }
        return lower.contains("hicar") ||
                lower.contains("carlife") ||
                lower.contains("carlink") ||
                lower.contains("carconnect") ||
                lower.contains("carcontrol") ||
                lower.contains("cardisplay") ||
                lower.contains("car_display") ||
                lower.contains("honorcar") ||
                lower.contains("magiccar") ||
                lower.contains("vehicle") ||
                lower.contains("auto") ||
                lower.contains("projection") ||
                lower.contains("wirelessdisplay") ||
                lower.contains("wfd") ||
                lower.contains("miracast") ||
                lower.contains("hdmi") ||
                lower.contains("cast") ||
                lower.contains("car")
    }

    /**
     * 执行多显示屏（主屏 + 车联虚拟屏）使用事件与双屏实时采样的综合解析。
     *
     * @param events 按时间顺序排列的系统 UsageEvents 事件序列（可包含 startTime 之前的回溯事件）
     * @param startTime 统计窗口起始时间戳（毫秒）
     * @param endTime 统计窗口结束时间戳（毫秒）
     * @param externalDisplaySessions 真实观测到的外接/虚拟屏活跃时间区间列表
     * @param realtimeSamples 真实记录的双屏实时采样点列表
     * @param isIgnoredComponent 判断是否为需忽略的系统底层组件（输入法、权限代理等）的谓词
     * @param isAssistantScreenApp 判断是否为负一屏组件的谓词
     * @param isHomeLauncher 判断是否为桌面启动器的谓词
     * @return 完整的多屏解析结果 [MultiDisplayUsageParseResult]
     */
    fun parseMultiDisplayUsage(
        events: List<UsageEventRecord>,
        startTime: Long,
        endTime: Long,
        externalDisplaySessions: List<ExternalDisplaySessionInterval> = emptyList(),
        realtimeSamples: List<MultiDisplaySampleRecord> = emptyList(),
        isIgnoredComponent: (String) -> Boolean = { false },
        isAssistantScreenApp: (String) -> Boolean = { false },
        isHomeLauncher: (String) -> Boolean = { false }
    ): MultiDisplayUsageParseResult {
        if (startTime >= endTime) {
            return MultiDisplayUsageParseResult(
                appIntervals = emptyList(),
                singleTrackTimelineIntervals = emptyList(),
                mainScreenIntervals = emptyList(),
                externalDisplayIntervals = emptyList(),
                activeDisplayIntervals = emptyList(),
                foregroundDurationByPackage = emptyMap()
            )
        }

        val sortedEvents = events.sortedBy { it.timestamp }
        val sortedSamples = realtimeSamples.sortedBy { it.timestamp }

        // 1. 聚合真实外接/虚拟屏活跃区间（来源于 DisplaySessionDetector 与实时采样点真实标记）
        val rawExternalRanges = mutableListOf<Pair<Long, Long>>()
        for (session in externalDisplaySessions) {
            if (session.endTs > session.startTs) {
                rawExternalRanges.add(Pair(session.startTs, session.endTs))
            }
        }
        val sampledExternalRanges = extractSampledExternalDisplayRanges(sortedSamples)
        rawExternalRanges.addAll(sampledExternalRanges)
        val mergedExternalAll = mergeTimeRanges(rawExternalRanges, maxGapMs = 2_000L)
        val clippedExternalIntervals = clipTimeRanges(mergedExternalAll, startTime, endTime)

        // 2. 基于多实例并发状态机遍历 UsageEvents 事件流
        val rawAppIntervals = mutableListOf<DisplayAwareAppInterval>()
        val mainScreenIntervals = mutableListOf<Pair<Long, Long>>()
        val activeInstances = LinkedHashMap<String, ActiveActivityInstance>()

        var lastActivePrimaryPkgBeforeScreenOff: String? = null
        var mainScreenOnStart: Long? = null
        var isMainScreenCurrentlyOn = false

        fun closeInstance(inst: ActiveActivityInstance, rawEndTs: Long) {
            var effectiveEnd = minOf(rawEndTs, endTime)
            // 若该实例为虚拟屏实例且主屏当时已灭，确保其在所属虚拟屏会话结束时自然截断，杜绝幽灵时长
            if (inst.isExternalDisplay && !isMainScreenCurrentlyOn) {
                val sessionEnd = findExternalSessionEnd(inst.startTs, mergedExternalAll)
                if (sessionEnd != null && sessionEnd < effectiveEnd) {
                    effectiveEnd = sessionEnd
                }
            }
            val effectiveStart = maxOf(inst.startTs, startTime)
            if (effectiveEnd > effectiveStart) {
                rawAppIntervals.add(
                    DisplayAwareAppInterval(
                        packageName = inst.packageName,
                        startTs = effectiveStart,
                        endTs = effectiveEnd,
                        isExternalDisplay = inst.isExternalDisplay
                    )
                )
            }
        }

        for (event in sortedEvents) {
            val ts = event.timestamp
            val pkg = event.packageName
            val inExternalSession = isTimestampInRanges(ts, mergedExternalAll, toleranceMs = 2_000L)

            when (event.eventType) {
                EVENT_ACTIVITY_RESUMED -> {
                    if (pkg.isNullOrEmpty() || isIgnoredComponent(pkg)) continue

                    val inferredExternal = inferEventIsExternalDisplay(
                        pkg = pkg,
                        ts = ts,
                        inExternalSession = inExternalSession,
                        isMainScreenOn = isMainScreenCurrentlyOn,
                        isHomeLauncher = isHomeLauncher,
                        isAssistantScreenApp = isAssistantScreenApp,
                        sortedSamples = sortedSamples
                    )

                    if (!inferredExternal && mainScreenOnStart == null) {
                        mainScreenOnStart = ts
                        isMainScreenCurrentlyOn = true
                    }

                    val instanceKey = buildInstanceKey(pkg, event.className, event.instanceId)

                    if (!inExternalSession) {
                        // 单屏模式：与原单前台严谨语义保持一致，新应用 RESUMED 时结算所有已存在的不同包活跃实例
                        val toClose = activeInstances.values.filter { it.packageName != pkg || it.key == instanceKey }
                        for (old in toClose) {
                            closeInstance(old, ts)
                            activeInstances.remove(old.key)
                        }
                    } else {
                        // 双屏/车联活跃模式：
                        // 1) 同屏幕（同为物理主屏或同为虚拟副屏）的其他包实例被新 Activity 覆盖，应先结算；
                        // 2) 不同屏幕的并发实例（如主屏微信与虚拟屏高德地图）完整保留，实现真正 Multi-Resume 并发！
                        val toClose = activeInstances.values.filter { old ->
                            old.key == instanceKey ||
                                    (old.isExternalDisplay == inferredExternal && old.packageName != pkg)
                        }
                        for (old in toClose) {
                            closeInstance(old, ts)
                            activeInstances.remove(old.key)
                        }
                    }

                    activeInstances[instanceKey] = ActiveActivityInstance(
                        key = instanceKey,
                        packageName = pkg,
                        className = event.className,
                        startTs = ts,
                        isExternalDisplay = inferredExternal
                    )
                    if (!inferredExternal) {
                        lastActivePrimaryPkgBeforeScreenOff = pkg
                    }
                }

                EVENT_ACTIVITY_PAUSED -> {
                    if (pkg.isNullOrEmpty()) continue
                    val exactKey = buildInstanceKey(pkg, event.className, event.instanceId)
                    val matched = activeInstances.remove(exactKey)
                        ?: activeInstances.values.firstOrNull { it.packageName == pkg }?.also {
                            activeInstances.remove(it.key)
                        }
                    if (matched != null) {
                        closeInstance(matched, ts)
                    }
                }

                EVENT_ACTIVITY_STOPPED -> {
                    // 仅针对已明确标记在虚拟屏运行且精准匹配 instanceId 的实例进行收尾，
                    // 绝不因普通应用内多 Activity 切页导致主屏前景误杀置空
                    if (!pkg.isNullOrEmpty() && event.instanceId > 0) {
                        val exactKey = buildInstanceKey(pkg, event.className, event.instanceId)
                        val existing = activeInstances[exactKey]
                        if (existing != null && existing.isExternalDisplay) {
                            activeInstances.remove(exactKey)
                            closeInstance(existing, ts)
                        }
                    }
                }

                EVENT_USER_INTERACTION -> {
                    if (pkg.isNullOrEmpty() || isIgnoredComponent(pkg)) continue
                    val currentPrimary = activeInstances.values.lastOrNull { !it.isExternalDisplay }
                    if (isAssistantScreenApp(pkg) && currentPrimary?.packageName != pkg) {
                        if (currentPrimary != null) {
                            closeInstance(currentPrimary, ts)
                            activeInstances.remove(currentPrimary.key)
                        }
                        val key = buildInstanceKey(pkg, event.className, event.instanceId)
                        activeInstances[key] = ActiveActivityInstance(
                            key = key,
                            packageName = pkg,
                            className = event.className,
                            startTs = ts,
                            isExternalDisplay = false
                        )
                    } else if (currentPrimary != null && isAssistantScreenApp(currentPrimary.packageName) && isHomeLauncher(pkg)) {
                        closeInstance(currentPrimary, ts)
                        activeInstances.remove(currentPrimary.key)
                        val key = buildInstanceKey(pkg, event.className, event.instanceId)
                        activeInstances[key] = ActiveActivityInstance(
                            key = key,
                            packageName = pkg,
                            className = event.className,
                            startTs = ts,
                            isExternalDisplay = false
                        )
                    }
                }

                EVENT_SCREEN_INTERACTIVE -> {
                    mainScreenOnStart = ts
                    isMainScreenCurrentlyOn = true
                    val hasPrimaryActive = activeInstances.values.any { !it.isExternalDisplay }
                    val restoredPkg = lastActivePrimaryPkgBeforeScreenOff
                    if (!hasPrimaryActive && !restoredPkg.isNullOrEmpty()) {
                        // 仅当该包当前未在虚拟屏活跃时，恢复到主屏
                        val alreadyOnExternal = activeInstances.values.any { it.packageName == restoredPkg && it.isExternalDisplay }
                        if (!alreadyOnExternal) {
                            val key = buildInstanceKey(restoredPkg, null, 0)
                            activeInstances[key] = ActiveActivityInstance(
                                key = key,
                                packageName = restoredPkg,
                                className = null,
                                startTs = ts,
                                isExternalDisplay = false
                            )
                        }
                    }
                }

                EVENT_SCREEN_NON_INTERACTIVE -> {
                    val onStart = mainScreenOnStart
                    if (onStart != null) {
                        val activeStart = maxOf(onStart, startTime)
                        val activeEnd = minOf(ts, endTime)
                        if (activeEnd > activeStart) {
                            mainScreenIntervals.add(Pair(activeStart, activeEnd))
                        }
                    }
                    mainScreenOnStart = null
                    isMainScreenCurrentlyOn = false

                    // 核心修复：主屏息屏时，仅结算手机物理主屏上的实例；
                    // 若此时车机虚拟屏仍处于活跃投屏态，绝不掐断虚拟屏上的导航地图实例！
                    val primaryInstances = activeInstances.values.filter { inst ->
                        if (!inExternalSession) {
                            true
                        } else {
                            // 在虚拟屏会话中：明确标记在虚拟屏的，或此刻实时采样确认在虚拟屏上运行的，予以保留
                            val activeOnExternalNow = isPackageOnExternalSampleNear(inst.packageName, ts, sortedSamples)
                            if (activeOnExternalNow) {
                                inst.isExternalDisplay = true
                                false
                            } else {
                                !inst.isExternalDisplay
                            }
                        }
                    }
                    for (inst in primaryInstances) {
                        closeInstance(inst, ts)
                        activeInstances.remove(inst.key)
                        lastActivePrimaryPkgBeforeScreenOff = inst.packageName
                    }
                }
            }
        }

        // 3. 结算在 endTime 时刻依然活跃的实例（虚拟屏实例若其会话已在 endTime 前结束，按会话终点精准截断）
        for (inst in activeInstances.values) {
            closeInstance(inst, endTime)
        }
        if (mainScreenOnStart != null && endTime > mainScreenOnStart) {
            val activeStart = maxOf(mainScreenOnStart, startTime)
            if (endTime > activeStart) {
                mainScreenIntervals.add(Pair(activeStart, endTime))
            }
        }

        // 4. 融合实时采样中明确捕获到的虚拟屏前台应用区间（补齐 ROM 在主屏息屏或 CarLife 离屏渲染下不派发 UsageEvents 的盲区）
        val sampledSecondaryIntervals = extractSampledSecondaryAppIntervals(
            sortedSamples = sortedSamples,
            startTime = startTime,
            endTime = endTime,
            isIgnoredComponent = isIgnoredComponent
        )
        rawAppIntervals.addAll(sampledSecondaryIntervals)

        // 4.5 融合实时采样中明确捕获到的主屏负一屏交互区间（如荣耀 MagicOS 负一屏挂载于桌面 ActivityRecord，
        // 系统 UsageEvents 不会产生负一屏 ACTIVITY_RESUMED，反而全程记录为桌面 Launcher），
        // 并从同期被覆盖的主屏桌面 Launcher 区间中做精确数学差集扣除，保证耗电列表、功耗切片与时间轴严格时间守恒且绝不重复双算
        val sampledPrimaryAssistantIntervals = extractSampledPrimaryAssistantIntervals(
            sortedSamples = sortedSamples,
            startTime = startTime,
            endTime = endTime,
            isAssistantScreenApp = isAssistantScreenApp,
            isIgnoredComponent = isIgnoredComponent
        )
        val allPrimaryAssistantRanges = mergeTimeRanges(
            (rawAppIntervals.filter { !it.isExternalDisplay && isAssistantScreenApp(it.packageName) } +
                sampledPrimaryAssistantIntervals).map { Pair(it.startTs, it.endTs) },
            maxGapMs = 1_000L
        )
        val (adjustedRawIntervals, assistantDeductedFromLauncherMs) = if (allPrimaryAssistantRanges.isNotEmpty()) {
            subtractRangesFromPrimaryLauncherIntervals(
                intervals = rawAppIntervals,
                deductRanges = allPrimaryAssistantRanges,
                isHomeLauncher = isHomeLauncher
            )
        } else {
            Pair(rawAppIntervals.toList(), 0L)
        }
        val combinedRawIntervals = adjustedRawIntervals + sampledPrimaryAssistantIntervals

        // 5. 按包名合并重叠及短转场区间（确保同包绝不重复双算，不同包允许双屏独立并发）
        val mergedByPkgIntervals = mergeDisplayAwareIntervals(combinedRawIntervals, maxGapMs = 2_000L)

        // 6. 汇总每个应用的真实前台总时长（同包时间取并集，上限不超过统计窗口时长）
        val maxWindowMs = (endTime - startTime).coerceAtLeast(0L)
        val durationByPkg = linkedMapOf<String, Long>()
        for ((pkg, pkgIntervals) in mergedByPkgIntervals.groupBy { it.packageName }) {
            val mergedRanges = mergeTimeRanges(
                pkgIntervals.map { Pair(maxOf(it.startTs, startTime), minOf(it.endTs, endTime)) },
                maxGapMs = 0L
            )
            val totalMs = mergedRanges.sumOf { (it.second - it.first).coerceAtLeast(0L) }.coerceAtMost(maxWindowMs)
            if (totalMs > 0L) {
                durationByPkg[pkg] = totalMs
            }
        }

        // 7. 合并整机活跃显示区间（物理主屏亮屏 ∪ 虚拟屏活跃投屏态）
        val mergedMainScreens = mergeTimeRanges(mainScreenIntervals, maxGapMs = 1_000L)
        val activeDisplays = mergeTimeRanges(mergedMainScreens + clippedExternalIntervals, maxGapMs = 1_000L)

        // 8. 构建单轨时间轴投影（双屏并发时主屏交互优先）
        val singleTrackIntervals = buildSingleTrackTimelineIntervals(mergedByPkgIntervals)

        return MultiDisplayUsageParseResult(
            appIntervals = mergedByPkgIntervals,
            singleTrackTimelineIntervals = singleTrackIntervals,
            mainScreenIntervals = mergedMainScreens,
            externalDisplayIntervals = clippedExternalIntervals,
            activeDisplayIntervals = activeDisplays,
            foregroundDurationByPackage = durationByPkg,
            assistantDeductedFromLauncherMs = assistantDeductedFromLauncherMs
        )
    }

    /**
     * 基于 UsageEvents 事件流精准计算指定时间窗口内各应用前台服务（FGS）的真实活跃总时长（毫秒）。
     *
     * <p>彻底修复单 Map 以 packageName 为键导致的“同一 App 并发多个前台服务时，任一辅服务停止即清零整包计时”缺陷：
     * 按 (packageName, className) 分别追踪每个服务实例的启停区间，再对同一包名的所有服务区间求数学并集。
     *
     * @param events 按时间顺序排列的 UsageEvents 事件序列（可包含回溯事件）
     * @param startTime 统计窗口起始时间戳（毫秒）
     * @param endTime 统计窗口结束时间戳（毫秒）
     * @return 包名到真实 FGS 活跃总时长（毫秒）的映射表
     */
    fun parsePreciseForegroundServiceTimes(
        events: List<UsageEventRecord>,
        startTime: Long,
        endTime: Long
    ): Map<String, Long> {
        val resultMap = mutableMapOf<String, Long>()
        if (startTime >= endTime) return resultMap

        val sortedEvents = events.sortedBy { it.timestamp }
        // Key: Pair(packageName, classNameOrDefault) -> 起始时间戳
        val runningServices = mutableMapOf<Pair<String, String>, Long>()
        val intervalsByPkg = mutableMapOf<String, MutableList<Pair<Long, Long>>>()

        for (event in sortedEvents) {
            val pkg = event.packageName
            if (pkg.isNullOrEmpty()) continue
            val cls = event.className.orEmpty()
            val key = Pair(pkg, cls)
            val ts = event.timestamp

            when (event.eventType) {
                EVENT_FOREGROUND_SERVICE_START -> {
                    // 若该服务尚未记录运行中，记录起始时间；已运行中则保留更早的起始时间
                    if (!runningServices.containsKey(key)) {
                        runningServices[key] = ts
                    }
                }
                EVENT_FOREGROUND_SERVICE_STOP -> {
                    val startTs = runningServices.remove(key)
                        ?: if (cls.isEmpty()) {
                            // 若 STOP 事件未携带类名，则安全回退匹配同包下任意一个运行中服务
                            val fallbackKey = runningServices.keys.firstOrNull { it.first == pkg }
                            if (fallbackKey != null) runningServices.remove(fallbackKey) else null
                        } else null

                    if (startTs != null) {
                        val activeStart = maxOf(startTs, startTime)
                        val activeEnd = minOf(ts, endTime)
                        if (activeEnd > activeStart) {
                            intervalsByPkg.getOrPut(pkg) { mutableListOf() }.add(Pair(activeStart, activeEnd))
                        }
                    }
                }
            }
        }

        // 结算在 endTime 时刻依然处于运行中的前台服务
        for ((key, startTs) in runningServices) {
            val activeStart = maxOf(startTs, startTime)
            val activeEnd = endTime
            if (activeEnd > activeStart) {
                intervalsByPkg.getOrPut(key.first) { mutableListOf() }.add(Pair(activeStart, activeEnd))
            }
        }

        // 对同一包名的多服务区间求并集，得到真实 FGS 活跃总时长
        val maxWindowMs = (endTime - startTime).coerceAtLeast(0L)
        for ((pkg, spans) in intervalsByPkg) {
            val merged = mergeTimeRanges(spans, maxGapMs = 0L)
            val totalMs = merged.sumOf { (it.second - it.first).coerceAtLeast(0L) }.coerceAtMost(maxWindowMs)
            if (totalMs > 0L) {
                resultMap[pkg] = totalMs
            }
        }

        return resultMap
    }

    /**
     * 将包含主屏与虚拟屏并发重叠的应用区间列表投影为单轨时间轴区间。
     * 当车机导航（虚拟屏）与手机主屏操作（如微信）发生时间重叠时，重叠段优先展示主屏当前交互应用；
     * 仅车机虚拟屏活跃（主屏熄屏）时段完整展示虚拟屏应用。
     *
     * @param intervals 包含主屏与虚拟屏归属标记的应用活跃区间列表
     * @return 面向单轨时间轴展示的无冲突有序区间列表
     */
    fun buildSingleTrackTimelineIntervals(
        intervals: List<DisplayAwareAppInterval>
    ): List<DisplayAwareAppInterval> {
        if (intervals.isEmpty()) return emptyList()

        val primaryIntervals = intervals.filter { !it.isExternalDisplay }.sortedBy { it.startTs }
        val externalIntervals = intervals.filter { it.isExternalDisplay }.sortedBy { it.startTs }
        if (primaryIntervals.isEmpty()) return externalIntervals
        if (externalIntervals.isEmpty()) return primaryIntervals

        val primarySpans = mergeTimeRanges(primaryIntervals.map { Pair(it.startTs, it.endTs) }, maxGapMs = 0L)
        val result = mutableListOf<DisplayAwareAppInterval>()
        result.addAll(primaryIntervals)

        // 用主屏区间对虚拟屏区间做差集切割，避免单轨时间轴重叠覆盖
        for (ext in externalIntervals) {
            var remaining = listOf(Pair(ext.startTs, ext.endTs))
            for (pSpan in primarySpans) {
                val nextRemaining = mutableListOf<Pair<Long, Long>>()
                for (seg in remaining) {
                    val ovStart = maxOf(seg.first, pSpan.first)
                    val ovEnd = minOf(seg.second, pSpan.second)
                    if (ovStart < ovEnd) {
                        if (seg.first < ovStart) nextRemaining.add(Pair(seg.first, ovStart))
                        if (seg.second > ovEnd) nextRemaining.add(Pair(ovEnd, seg.second))
                    } else {
                        nextRemaining.add(seg)
                    }
                }
                remaining = nextRemaining
                if (remaining.isEmpty()) break
            }
            for (seg in remaining) {
                if (seg.second > seg.first) {
                    result.add(
                        DisplayAwareAppInterval(
                            packageName = ext.packageName,
                            startTs = seg.first,
                            endTs = seg.second,
                            isExternalDisplay = true
                        )
                    )
                }
            }
        }

        return result.sortedBy { it.startTs }
    }

    /**
     * 校准 Shizuku 模式下 `dumpsys batterystats` 与 `UsageEvents` 的前台活跃时长。
     *
     * <p>防止手机主屏熄屏截断导致 `UsageEvents` 仅拿到几秒残值却无条件覆盖 `dumpsys` 真实 `top` 时长的缺陷；
     * 同时针对系统桌面 Launcher，若本次放电周期内存在负一屏覆盖桌面的扣减时长，绝不将已被负一屏占用的时间再次通过 `dumpsys` 恢复，
     * 确保“负一屏 + 桌面”严格时间守恒且杜绝重复双算。
     *
     * @param dumpsysFgMs `dumpsys batterystats` 解析得到的该应用前台耗时（毫秒）
     * @param preciseFgMs 多屏事件与采样引擎计算出的该应用前台耗时（毫秒，无记录时为 null）
     * @param hasExternalDisplaySession 当前放电周期内是否存在真实外接/虚拟屏活跃会话
     * @param dischargeMs 本次放电周期总时长上限（毫秒）
     * @param isHomeLauncher 目标应用是否为系统桌面启动器
     * @param assistantDeductedFromLauncherMs 本周期内从桌面 Launcher 区间精准扣除并归属给负一屏的总毫秒数
     * @return 校准后的有效前台活跃时长（毫秒）
     */
    fun resolveEffectiveForegroundMs(
        dumpsysFgMs: Long,
        preciseFgMs: Long?,
        hasExternalDisplaySession: Boolean,
        dischargeMs: Long,
        isHomeLauncher: Boolean = false,
        assistantDeductedFromLauncherMs: Long = 0L
    ): Long {
        val safeCap = dischargeMs.coerceAtLeast(0L)
        val safeDumpsys = dumpsysFgMs.coerceIn(0L, safeCap)
        val safePrecise = (preciseFgMs ?: 0L).coerceIn(0L, safeCap)

        if (isHomeLauncher && assistantDeductedFromLauncherMs > 0L) {
            val adjustedDumpsys = (safeDumpsys - assistantDeductedFromLauncherMs).coerceAtLeast(0L)
            return if (preciseFgMs != null) {
                safePrecise
            } else {
                adjustedDumpsys
            }
        }

        return when {
            safePrecise <= 0L -> safeDumpsys
            hasExternalDisplaySession -> maxOf(safePrecise, safeDumpsys)
            else -> safePrecise
        }
    }

    /**
     * 合并时间区间列表中的重叠与短间隔段，返回严格按起点升序且互不重叠的区间集合。
     *
     * @param ranges 原始起止时间戳对列表
     * @param maxGapMs 允许平滑合并的最大相邻间隔（毫秒）
     * @return 合并后的有序区间列表
     */
    fun mergeTimeRanges(
        ranges: List<Pair<Long, Long>>,
        maxGapMs: Long = 0L
    ): List<Pair<Long, Long>> {
        val valid = ranges.filter { it.second > it.first }.sortedBy { it.first }
        if (valid.size <= 1) return valid

        val merged = mutableListOf<Pair<Long, Long>>()
        var curStart = valid[0].first
        var curEnd = valid[0].second
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.first <= curEnd + maxGapMs) {
                curEnd = maxOf(curEnd, next.second)
            } else {
                merged.add(Pair(curStart, curEnd))
                curStart = next.first
                curEnd = next.second
            }
        }
        merged.add(Pair(curStart, curEnd))
        return merged
    }

    /**
     * 将时间区间列表严格裁剪到指定统计窗口 [startTime, endTime] 内。
     *
     * @param ranges 原始时间区间列表
     * @param startTime 窗口起始时间戳（毫秒）
     * @param endTime 窗口结束时间戳（毫秒）
     * @return 裁剪后的有效时间区间列表
     */
    fun clipTimeRanges(
        ranges: List<Pair<Long, Long>>,
        startTime: Long,
        endTime: Long
    ): List<Pair<Long, Long>> {
        if (startTime >= endTime || ranges.isEmpty()) return emptyList()
        val result = mutableListOf<Pair<Long, Long>>()
        for (r in ranges) {
            val s = maxOf(r.first, startTime)
            val e = minOf(r.second, endTime)
            if (e > s) {
                result.add(Pair(s, e))
            }
        }
        return result
    }

    /**
     * 生成 Activity 实例的唯一追踪键。
     *
     * @param pkg 应用包名
     * @param className 组件类名
     * @param instanceId Android 10+ Activity 实例 ID
     * @return 实例追踪键字符串
     */
    private fun buildInstanceKey(pkg: String, className: String?, instanceId: Int): String {
        return if (instanceId > 0) {
            "$pkg#$instanceId"
        } else {
            "$pkg#${className.orEmpty()}"
        }
    }

    /**
     * 检查目标时间戳是否落在给定时间区间集合内（支持边界容差）。
     *
     * @param ts 目标时间戳（毫秒）
     * @param ranges 已合并排序的时间区间列表
     * @param toleranceMs 边界容差（毫秒）
     * @return 若命中任一区间返回 true，否则返回 false
     */
    private fun isTimestampInRanges(
        ts: Long,
        ranges: List<Pair<Long, Long>>,
        toleranceMs: Long = 0L
    ): Boolean {
        return ranges.any { ts in (it.first - toleranceMs)..(it.second + toleranceMs) }
    }

    /**
     * 查找覆盖指定起始时间戳的外接/虚拟屏会话终点时间戳。
     *
     * @param startTs 实例起始时间戳（毫秒）
     * @param externalRanges 已合并排序的外接/虚拟屏活跃区间列表
     * @return 对应会话终点时间戳，未命中时返回 null
     */
    private fun findExternalSessionEnd(
        startTs: Long,
        externalRanges: List<Pair<Long, Long>>
    ): Long? {
        return externalRanges.firstOrNull { startTs in (it.first - 2_000L)..(it.second + 2_000L) }?.second
    }

    /**
     * 推断某次 `ACTIVITY_RESUMED` 事件是发生在手机物理主屏还是车联虚拟屏上。
     * 严格依据真实观测线索：实时双屏采样归属、主屏亮灭状态及系统组件属性，绝不臆造。
     *
     * @param pkg 应用包名
     * @param ts 事件时间戳（毫秒）
     * @param inExternalSession 当前时刻是否存在活跃虚拟屏会话
     * @param isMainScreenOn 当前手机物理主屏是否点亮
     * @param isHomeLauncher 判断是否为桌面启动器的谓词
     * @param isAssistantScreenApp 判断是否为负一屏组件的谓词
     * @param sortedSamples 按时间有序排列的实时双屏采样点列表
     * @return 若判定归属外接/虚拟显示屏返回 true，否则返回 false
     */
    private fun inferEventIsExternalDisplay(
        pkg: String,
        ts: Long,
        inExternalSession: Boolean,
        isMainScreenOn: Boolean,
        isHomeLauncher: (String) -> Boolean,
        isAssistantScreenApp: (String) -> Boolean,
        sortedSamples: List<MultiDisplaySampleRecord>
    ): Boolean {
        if (!inExternalSession) return false
        if (isHomeLauncher(pkg) || isAssistantScreenApp(pkg)) return false

        // 1. 优先依据事件附近的真实双屏实时采样判定
        var seenOnPrimary = false
        var seenOnSecondary = false
        for (sample in sortedSamples) {
            val diff = kotlin.math.abs(sample.timestamp - ts)
            if (diff <= SAMPLE_DISPLAY_MATCH_WINDOW_MS) {
                if (sample.secondaryPackage == pkg) seenOnSecondary = true
                if (sample.primaryPackage == pkg) seenOnPrimary = true
            }
        }
        if (seenOnSecondary && !seenOnPrimary) return true
        if (seenOnPrimary && !seenOnSecondary) return false

        // 2. 若手机物理主屏当前明确熄屏但虚拟屏正处于活跃态，此时新 RESUMED 的三方应用归属虚拟屏
        if (!isMainScreenOn) return true

        return false
    }

    /**
     * 判断指定应用在目标时间戳附近是否被真实实时采样确认运行在外接/虚拟屏上。
     *
     * @param pkg 应用包名
     * @param ts 目标时间戳（毫秒）
     * @param sortedSamples 按时间有序排列的双屏实时采样点列表
     * @return 若附近采样中确认为虚拟屏前景应用返回 true，否则返回 false
     */
    private fun isPackageOnExternalSampleNear(
        pkg: String,
        ts: Long,
        sortedSamples: List<MultiDisplaySampleRecord>
    ): Boolean {
        for (sample in sortedSamples) {
            if (kotlin.math.abs(sample.timestamp - ts) <= SAMPLE_DISPLAY_MATCH_WINDOW_MS) {
                if (sample.isExternalDisplayActive && sample.secondaryPackage == pkg) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * 从双屏实时采样序列中提取虚拟/外接屏处于活跃状态的时间区间列表。
     *
     * @param sortedSamples 按时间升序排列的双屏实时采样点
     * @return 外接/虚拟屏活跃时间区间列表
     */
    private fun extractSampledExternalDisplayRanges(
        sortedSamples: List<MultiDisplaySampleRecord>
    ): List<Pair<Long, Long>> {
        val extSamples = sortedSamples.filter { it.isExternalDisplayActive }
        if (extSamples.isEmpty()) return emptyList()

        val ranges = mutableListOf<Pair<Long, Long>>()
        var segStart = extSamples[0].timestamp
        var lastTs = segStart
        for (i in 1 until extSamples.size) {
            val curTs = extSamples[i].timestamp
            if (curTs - lastTs <= MAX_SAMPLE_SEGMENT_GAP_MS) {
                lastTs = curTs
            } else {
                if (lastTs > segStart) {
                    ranges.add(Pair(segStart, lastTs))
                }
                segStart = curTs
                lastTs = curTs
            }
        }
        if (lastTs > segStart) {
            ranges.add(Pair(segStart, lastTs))
        }
        return ranges
    }

    /**
     * 从双屏实时采样序列中提取虚拟屏前景应用的真实运行区间。
     *
     * @param sortedSamples 按时间升序排列的双屏实时采样点
     * @param startTime 统计窗口起点（毫秒）
     * @param endTime 统计窗口终点（毫秒）
     * @param isIgnoredComponent 判断是否为忽略组件的谓词
     * @return 虚拟屏前景应用活跃区间列表
     */
    private fun extractSampledSecondaryAppIntervals(
        sortedSamples: List<MultiDisplaySampleRecord>,
        startTime: Long,
        endTime: Long,
        isIgnoredComponent: (String) -> Boolean
    ): List<DisplayAwareAppInterval> {
        if (sortedSamples.isEmpty()) return emptyList()
        val result = mutableListOf<DisplayAwareAppInterval>()

        var curPkg: String? = null
        var segStart = 0L
        var lastTs = 0L

        fun flush() {
            val p = curPkg
            if (!p.isNullOrEmpty() && lastTs > segStart) {
                val s = maxOf(segStart, startTime)
                val e = minOf(lastTs, endTime)
                if (e > s) {
                    result.add(
                        DisplayAwareAppInterval(
                            packageName = p,
                            startTs = s,
                            endTs = e,
                            isExternalDisplay = true
                        )
                    )
                }
            }
            curPkg = null
            segStart = 0L
            lastTs = 0L
        }

        for (sample in sortedSamples) {
            val pkg = sample.secondaryPackage
            if (sample.isExternalDisplayActive && !pkg.isNullOrEmpty() && !isIgnoredComponent(pkg)) {
                if (curPkg == pkg && (sample.timestamp - lastTs) <= MAX_SAMPLE_SEGMENT_GAP_MS) {
                    lastTs = sample.timestamp
                } else {
                    flush()
                    curPkg = pkg
                    segStart = sample.timestamp
                    lastTs = sample.timestamp
                }
            } else {
                // 若虚拟屏熄灭或切换为另一应用，先闭合上一段（若间隔在单次采样周期内延伸至切换点）
                if (curPkg != null && (sample.timestamp - lastTs) <= MAX_SAMPLE_SEGMENT_GAP_MS) {
                    lastTs = sample.timestamp
                }
                flush()
            }
        }
        flush()
        return result
    }

    /**
     * 从实时采样序列中提取手机物理主屏上真实观测到的负一屏前台活跃区间。
     *
     * <p>严格基于硬件放电实时采样点中的真实主屏前台标签构建，绝不凭空编造或无依据拉伸时长：
     * 仅当连续采样点间隔不超过 [MAX_SAMPLE_SEGMENT_GAP_MS] 时衔接为连续段；切回其他应用或息屏时于切换点闭合。
     *
     * @param sortedSamples 按时间升序排列的双屏实时采样点列表
     * @param startTime 统计窗口起点（毫秒）
     * @param endTime 统计窗口终点（毫秒）
     * @param isAssistantScreenApp 判断是否为负一屏主组件的谓词
     * @param isIgnoredComponent 判断是否为忽略系统组件的谓词
     * @return 主屏负一屏真实活跃区间列表
     */
    private fun extractSampledPrimaryAssistantIntervals(
        sortedSamples: List<MultiDisplaySampleRecord>,
        startTime: Long,
        endTime: Long,
        isAssistantScreenApp: (String) -> Boolean,
        isIgnoredComponent: (String) -> Boolean
    ): List<DisplayAwareAppInterval> {
        if (sortedSamples.isEmpty()) return emptyList()
        val result = mutableListOf<DisplayAwareAppInterval>()

        var curPkg: String? = null
        var segStart = 0L
        var lastTs = 0L

        fun flush(closeTs: Long = lastTs) {
            val p = curPkg
            if (!p.isNullOrEmpty() && closeTs > segStart) {
                val s = maxOf(segStart, startTime)
                val e = minOf(closeTs, endTime)
                if (e > s) {
                    result.add(
                        DisplayAwareAppInterval(
                            packageName = p,
                            startTs = s,
                            endTs = e,
                            isExternalDisplay = false
                        )
                    )
                }
            }
            curPkg = null
            segStart = 0L
            lastTs = 0L
        }

        for (sample in sortedSamples) {
            val rawPkg = sample.primaryPackage
            val pkg = rawPkg?.let { AssistantScreenHelper.normalizeKnownAssistantToken(it) ?: it }
            val isActiveAssistant = sample.isMainScreenOn &&
                !pkg.isNullOrEmpty() &&
                !isIgnoredComponent(pkg) &&
                isAssistantScreenApp(pkg)

            if (isActiveAssistant && pkg != null) {
                if (curPkg == pkg && (sample.timestamp - lastTs) <= MAX_SAMPLE_SEGMENT_GAP_MS) {
                    lastTs = sample.timestamp
                } else {
                    flush()
                    curPkg = pkg
                    segStart = sample.timestamp
                    lastTs = sample.timestamp
                }
            } else {
                // 切回桌面/其他应用或息屏时，若紧邻采样间隔在单段容差内，则精准闭合到切换时刻
                val closeTs = if (curPkg != null && (sample.timestamp - lastTs) <= MAX_SAMPLE_SEGMENT_GAP_MS) {
                    sample.timestamp
                } else {
                    lastTs
                }
                flush(closeTs)
            }
        }

        // 若最后一个采样点本身仍在负一屏且距离查询终点在单段容差内，平滑衔接到查询终点
        val tailCloseTs = if (curPkg != null && endTime > lastTs && (endTime - lastTs) <= MAX_SAMPLE_SEGMENT_GAP_MS) {
            endTime
        } else {
            lastTs
        }
        flush(tailCloseTs)
        return result
    }

    /**
     * 从主屏桌面 Launcher 活跃区间列表中精准扣除被负一屏覆盖的时间段（数学区间差集）。
     *
     * <p>用于处理荣耀/华为等 OEM 负一屏直接挂载于桌面 `ActivityRecord` 导致系统将负一屏全程计入桌面的问题：
     * 仅对主屏桌面区间做差集拆分，普通应用与虚拟副屏区间完全不受影响。
     *
     * @param intervals 原始带屏归属的应用活跃区间列表
     * @param deductRanges 已合并有序的主屏负一屏真实活跃时间范围列表
     * @param isHomeLauncher 判断包名是否为系统桌面启动器的谓词
     * @return Pair(扣除重叠片段后的区间列表, 累计从主屏桌面扣除的总毫秒数)
     */
    private fun subtractRangesFromPrimaryLauncherIntervals(
        intervals: List<DisplayAwareAppInterval>,
        deductRanges: List<Pair<Long, Long>>,
        isHomeLauncher: (String) -> Boolean
    ): Pair<List<DisplayAwareAppInterval>, Long> {
        if (intervals.isEmpty() || deductRanges.isEmpty()) return Pair(intervals, 0L)

        val output = mutableListOf<DisplayAwareAppInterval>()
        val deductedOverlapRanges = mutableListOf<Pair<Long, Long>>()

        for (interval in intervals) {
            if (interval.isExternalDisplay || !isHomeLauncher(interval.packageName)) {
                output.add(interval)
                continue
            }

            var cursor = interval.startTs
            val end = interval.endTs
            for ((dStart, dEnd) in deductRanges) {
                if (dEnd <= cursor) continue
                if (dStart >= end) break

                if (dStart > cursor) {
                    output.add(interval.copy(startTs = cursor, endTs = dStart))
                }
                val overlapStart = maxOf(cursor, dStart)
                val overlapEnd = minOf(end, dEnd)
                if (overlapEnd > overlapStart) {
                    deductedOverlapRanges.add(Pair(overlapStart, overlapEnd))
                }
                cursor = maxOf(cursor, overlapEnd)
                if (cursor >= end) break
            }
            if (cursor < end) {
                output.add(interval.copy(startTs = cursor, endTs = end))
            }
        }

        val mergedDeducted = mergeTimeRanges(deductedOverlapRanges, maxGapMs = 0L)
        val totalDeductedMs = mergedDeducted.sumOf { (it.second - it.first).coerceAtLeast(0L) }
        return Pair(output, totalDeductedMs)
    }

    /**
     * 按应用包名及显示屏属性合并重叠和短间隔区间。
     * 同一应用在同一屏幕上相距不超过 `maxGapMs` 的片段会平滑合并；若同包同时存在主屏与虚拟屏标记且重叠，优先保留并合并时间范围。
     *
     * @param intervals 原始带屏归属的应用活跃区间列表
     * @param maxGapMs 允许合并的最大转场间隔（毫秒）
     * @return 合并并按起点升序排列的应用活跃区间列表
     */
    private fun mergeDisplayAwareIntervals(
        intervals: List<DisplayAwareAppInterval>,
        maxGapMs: Long
    ): List<DisplayAwareAppInterval> {
        if (intervals.size <= 1) return intervals.sortedBy { it.startTs }

        val sorted = intervals.sortedWith(compareBy({ it.packageName }, { it.isExternalDisplay }, { it.startTs }))
        val merged = mutableListOf<DisplayAwareAppInterval>()
        var current: DisplayAwareAppInterval? = null

        for (item in sorted) {
            val cur = current
            if (cur == null) {
                current = item
            } else if (cur.packageName == item.packageName &&
                cur.isExternalDisplay == item.isExternalDisplay &&
                item.startTs <= cur.endTs + maxGapMs
            ) {
                current = cur.copy(endTs = maxOf(cur.endTs, item.endTs))
            } else {
                merged.add(cur)
                current = item
            }
        }
        current?.let { merged.add(it) }
        return merged.sortedBy { it.startTs }
    }
}
