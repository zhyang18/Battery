package com.battery.analysis.util

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 多显示屏与车联投屏（HiCar / CarLife / VirtualDisplay）真实会话探测器。
 *
 * <p>基于 Android 原生 [DisplayManager.DisplayListener] 事件驱动监听非主屏（displayId != DEFAULT_DISPLAY）的真实亮灭状态，
 * 同时兼容接收由 [ShizukuForegroundAppDetector] 探测到的私有虚拟屏（例如未暴露给普通 DisplayManager 的车联虚拟屏）真实状态更新。
 * 严格遵循真实物理状态记录原则，记录并持久化真实的虚拟屏活跃时间区间 [MultiDisplayUsageEngine.ExternalDisplaySessionInterval]。
 */
object DisplaySessionDetector {

    private const val PREF_NAME = "display_session_prefs"
    private const val KEY_SESSIONS_JSON = "external_display_sessions_json"
    private const val KEY_EXTERNAL_APPS_JSON = "external_display_apps_json"

    /** 会话持久化最大保留时间窗口（48 小时），防止历史数据无限膨胀 */
    private const val MAX_HISTORY_RETENTION_MS = 48 * 3600_000L

    /** 持久化最大保存区间条数 */
    private const val MAX_STORED_SESSIONS = 200

    /** 虚拟屏应用采样最大相邻续接间隔（毫秒） */
    private const val MAX_EXTERNAL_APP_GAP_MS = 20_000L

    /**
     * 外接/虚拟屏活跃状态变更监听回调接口。
     */
    fun interface ExternalDisplayStateListener {
        /**
         * 当外接/虚拟显示屏的整体活跃状态发生变化时触发。
         *
         * @param isActive true 表示当前至少存在一块处于 STATE_ON 的外接/车联虚拟显示屏，false 表示所有外接虚拟屏均已关闭或断开
         * @param displayNames 当前处于活跃状态的外接/虚拟屏名称列表
         */
        fun onExternalDisplayStateChanged(isActive: Boolean, displayNames: List<String>)
    }

    /** 当前正在注册监听的 DisplayManager 标志 */
    @Volatile
    private var isRegistered = false

    @Volatile
    private var appContext: Context? = null

    /** 当前处于 STATE_ON 的标准 DisplayManager 虚拟/外接屏映射（displayId -> name） */
    private val activeSystemDisplays = linkedMapOf<Int, String>()

    /** 由 Shizuku 探测上报的私有虚拟屏状态（用于补充对普通 App 隐藏的 PRIVATE VirtualDisplay） */
    @Volatile
    private var shizukuExternalActive: Boolean = false

    @Volatile
    private var shizukuExternalDisplayName: String? = null

    /** 当前尚未闭合的外接屏活跃会话起点时间戳（毫秒），0L 表示无活跃会话 */
    @Volatile
    private var currentSessionStartTs: Long = 0L

    @Volatile
    private var currentSessionDisplayName: String? = null

    /** 已闭合的历史外接/虚拟屏活跃会话区间列表 */
    private val completedSessions = mutableListOf<MultiDisplayUsageEngine.ExternalDisplaySessionInterval>()

    /** 已记录的外接/虚拟屏前台应用活动区间列表（同时覆盖无线放电与有线充电车联场景） */
    private val externalAppIntervals = mutableListOf<MultiDisplayUsageEngine.DisplayAwareAppInterval>()

    @Volatile
    private var currentExternalAppPkg: String? = null

    @Volatile
    private var currentExternalAppStartTs: Long = 0L

    @Volatile
    private var currentExternalAppLastSeenTs: Long = 0L

    @Volatile
    private var isSessionsLoaded = false

    private val listeners = CopyOnWriteArrayList<ExternalDisplayStateListener>()

    private val displayListener = object : DisplayManager.DisplayListener {
        /**
         * 当系统新增显示屏（如车联建立 VirtualDisplay）时回调。
         *
         * @param displayId 新增显示屏 ID
         */
        override fun onDisplayAdded(displayId: Int) {
            refreshSystemDisplays()
        }

        /**
         * 当系统移除显示屏（如车联断开）时回调。
         *
         * @param displayId 被移除的显示屏 ID
         */
        override fun onDisplayRemoved(displayId: Int) {
            refreshSystemDisplays()
        }

        /**
         * 当系统显示屏属性或亮灭状态（STATE_ON / STATE_OFF）变化时回调。
         *
         * @param displayId 发生变化的显示屏 ID
         */
        override fun onDisplayChanged(displayId: Int) {
            refreshSystemDisplays()
        }
    }

    /**
     * 初始化并注册系统 DisplayManager 事件监听，同时恢复持久化的外接屏会话记录。
     * 支持重复安全调用。
     *
     * @param context 应用程序上下文
     */
    fun initialize(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureLoaded(ctx)
        synchronized(this) {
            if (!isRegistered) {
                try {
                    val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    if (dm != null) {
                        dm.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
                        isRegistered = true
                    }
                } catch (_: Throwable) {
                }
            }
        }
        refreshSystemDisplays()
    }

    /**
     * 注册外接/虚拟屏活跃状态变更监听器。
     *
     * @param listener 状态变更回调监听器
     */
    fun addListener(listener: ExternalDisplayStateListener) {
        listeners.addIfAbsent(listener)
    }

    /**
     * 移除外接/虚拟屏活跃状态变更监听器。
     *
     * @param listener 已注册的回调监听器
     */
    fun removeListener(listener: ExternalDisplayStateListener) {
        listeners.remove(listener)
    }

    /**
     * 判断当前是否存在处于活跃点亮状态（STATE_ON）的外接或车联虚拟显示屏。
     *
     * @param context 可选上下文，若尚未初始化则自动同步读取一次系统 DisplayManager
     * @return 若当前存在活跃外接/车联虚拟显示屏返回 true，否则返回 false
     */
    fun isExternalDisplayActive(context: Context? = null): Boolean {
        if (context != null && appContext == null) {
            initialize(context)
        } else if (context != null) {
            refreshSystemDisplays()
        }
        synchronized(this) {
            return activeSystemDisplays.isNotEmpty() || shizukuExternalActive
        }
    }

    /**
     * 获取当前所有处于活跃状态的外接/虚拟显示屏名称列表。
     *
     * @return 活跃显示屏名称列表
     */
    fun getActiveExternalDisplayNames(): List<String> {
        synchronized(this) {
            val names = linkedSetOf<String>()
            names.addAll(activeSystemDisplays.values)
            if (shizukuExternalActive && !shizukuExternalDisplayName.isNullOrBlank()) {
                names.add(shizukuExternalDisplayName!!)
            }
            return names.toList()
        }
    }

    /**
     * 接收由 Shizuku 底层探测到的真实私有虚拟屏（VirtualDisplay）状态同步。
     * 用于补足普通 DisplayManager 无法枚举带 FLAG_PRIVATE 的车联虚拟屏的场景。
     *
     * @param active 底层是否探测到处于 STATE_ON 的车联/投屏虚拟屏
     * @param displayName 探测到的虚拟屏名称（可为 null）
     * @param timestamp 观测时间戳（毫秒）
     */
    fun reportShizukuExternalDisplayState(
        active: Boolean,
        displayName: String? = null,
        timestamp: Long = System.currentTimeMillis()
    ) {
        val stateChanged: Boolean
        val nowActive: Boolean
        val names: List<String>
        synchronized(this) {
            val wasActive = activeSystemDisplays.isNotEmpty() || shizukuExternalActive
            shizukuExternalActive = active
            shizukuExternalDisplayName = if (active) displayName else null
            nowActive = activeSystemDisplays.isNotEmpty() || shizukuExternalActive
            stateChanged = (wasActive != nowActive)
            updateSessionStateLocked(nowActive, resolvePrimaryDisplayNameLocked(), timestamp)
            names = getActiveExternalDisplayNames()
        }
        if (stateChanged) {
            notifyListeners(nowActive, names)
        }
    }

    /**
     * 记录一次真实观测到的外接/车联虚拟副屏前景应用采样。
     * 同时覆盖有线充电车联与无线放电车联，确保无论充放电都能完整回放虚拟屏上的导航地图区间。
     *
     * @param packageName 虚拟副屏上真实观测到的前景应用包名（为 null 表示当前无有效副屏应用或副屏已断开）
     * @param timestamp 观测时间戳（毫秒）
     */
    fun recordExternalAppObservation(
        packageName: String?,
        timestamp: Long = System.currentTimeMillis()
    ) {
        synchronized(this) {
            if (packageName.isNullOrBlank()) {
                closeCurrentExternalAppLocked(timestamp)
                return
            }
            val curPkg = currentExternalAppPkg
            if (curPkg == packageName && (timestamp - currentExternalAppLastSeenTs) <= MAX_EXTERNAL_APP_GAP_MS) {
                currentExternalAppLastSeenTs = timestamp
            } else {
                closeCurrentExternalAppLocked(
                    if (curPkg != null && (timestamp - currentExternalAppLastSeenTs) <= MAX_EXTERNAL_APP_GAP_MS) {
                        timestamp
                    } else {
                        currentExternalAppLastSeenTs
                    }
                )
                currentExternalAppPkg = packageName
                currentExternalAppStartTs = timestamp
                currentExternalAppLastSeenTs = timestamp
            }
        }
    }

    /**
     * 查询指定时间窗口 [startTime, endTime] 内所有真实观测到的外接/虚拟屏前景应用区间。
     *
     * @param context 应用程序上下文
     * @param startTime 查询起始时间戳（毫秒）
     * @param endTime 查询结束时间戳（毫秒）
     * @return 裁剪到查询窗口内的虚拟屏前景应用区间列表
     */
    fun getExternalAppIntervals(
        context: Context,
        startTime: Long,
        endTime: Long
    ): List<MultiDisplayUsageEngine.DisplayAwareAppInterval> {
        if (startTime >= endTime) return emptyList()
        ensureLoaded(context.applicationContext)
        val result = mutableListOf<MultiDisplayUsageEngine.DisplayAwareAppInterval>()
        synchronized(this) {
            for (item in externalAppIntervals) {
                val s = maxOf(item.startTs, startTime)
                val e = minOf(item.endTs, endTime)
                if (e > s) {
                    result.add(
                        MultiDisplayUsageEngine.DisplayAwareAppInterval(
                            packageName = item.packageName,
                            startTs = s,
                            endTs = e,
                            isExternalDisplay = true
                        )
                    )
                }
            }
            val curPkg = currentExternalAppPkg
            if (!curPkg.isNullOrEmpty() && currentExternalAppStartTs > 0L) {
                val s = maxOf(currentExternalAppStartTs, startTime)
                val endCap = if (activeSystemDisplays.isNotEmpty() || shizukuExternalActive) {
                    endTime
                } else {
                    minOf(currentExternalAppLastSeenTs, endTime)
                }
                if (endCap > s) {
                    result.add(
                        MultiDisplayUsageEngine.DisplayAwareAppInterval(
                            packageName = curPkg,
                            startTs = s,
                            endTs = endCap,
                            isExternalDisplay = true
                        )
                    )
                }
            }
        }
        return result.sortedBy { it.startTs }
    }

    /**
     * 查询指定时间窗口 [startTime, endTime] 内所有真实发生过的外接/虚拟屏活跃会话区间。
     *
     * @param context 应用程序上下文
     * @param startTime 查询起始时间戳（毫秒）
     * @param endTime 查询结束时间戳（毫秒）
     * @return 裁剪到查询窗口内的外接/虚拟屏活跃会话区间列表
     */
    fun getExternalDisplaySessions(
        context: Context,
        startTime: Long,
        endTime: Long
    ): List<MultiDisplayUsageEngine.ExternalDisplaySessionInterval> {
        if (startTime >= endTime) return emptyList()
        ensureLoaded(context.applicationContext)
        val result = mutableListOf<MultiDisplayUsageEngine.ExternalDisplaySessionInterval>()
        synchronized(this) {
            for (session in completedSessions) {
                val s = maxOf(session.startTs, startTime)
                val e = minOf(session.endTs, endTime)
                if (e > s) {
                    result.add(MultiDisplayUsageEngine.ExternalDisplaySessionInterval(s, e, session.displayName))
                }
            }
            if (currentSessionStartTs > 0L) {
                val s = maxOf(currentSessionStartTs, startTime)
                val e = endTime
                if (e > s) {
                    result.add(MultiDisplayUsageEngine.ExternalDisplaySessionInterval(s, e, currentSessionDisplayName))
                }
            }
        }
        return result.sortedBy { it.startTs }
    }

    /**
     * 刷新并重新扫描标准 DisplayManager 中的所有非主屏设备状态。
     */
    fun refreshSystemDisplays() {
        val ctx = appContext ?: return
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val now = System.currentTimeMillis()
        val found = linkedMapOf<Int, String>()

        try {
            val displays = dm.displays
            if (displays != null) {
                for (display in displays) {
                    if (display == null || display.displayId == Display.DEFAULT_DISPLAY) continue
                    if (isRelevantActiveExternalDisplay(display)) {
                        found[display.displayId] = display.name ?: "Display#${display.displayId}"
                    }
                }
            }
        } catch (_: Throwable) {
            return
        }

        val stateChanged: Boolean
        val nowActive: Boolean
        val names: List<String>
        synchronized(this) {
            val wasActive = activeSystemDisplays.isNotEmpty() || shizukuExternalActive
            activeSystemDisplays.clear()
            activeSystemDisplays.putAll(found)
            nowActive = activeSystemDisplays.isNotEmpty() || shizukuExternalActive
            stateChanged = (wasActive != nowActive)
            updateSessionStateLocked(nowActive, resolvePrimaryDisplayNameLocked(), now)
            names = getActiveExternalDisplayNames()
        }

        if (stateChanged) {
            notifyListeners(nowActive, names)
        }
    }

    /**
     * 判断一个非主屏 [Display] 对象是否属于当前真实点亮且可用于投屏/车联交互的外接显示屏。
     *
     * @param display Android 显示屏对象
     * @return 若处于 STATE_ON 且属于投屏/演示/车联外接屏返回 true，否则返回 false
     */
    private fun isRelevantActiveExternalDisplay(display: Display): Boolean {
        if (display.displayId == Display.DEFAULT_DISPLAY) return false
        if (display.state != Display.STATE_ON) return false

        val name = display.name
        val flags = display.flags
        val isPresentation = (flags and Display.FLAG_PRESENTATION) != 0
        if (MultiDisplayUsageEngine.isCarOrProjectionDisplayName(name)) {
            return true
        }
        // 标准外接演示屏（HDMI/无线投屏/车机投屏）且不是纯录屏虚拟屏
        if (isPresentation) {
            val lower = name?.lowercase().orEmpty()
            val isRecorder = lower.contains("screenrecorder") ||
                    lower.contains("mediaprojection") ||
                    lower.contains("scrcpy")
            if (!isRecorder) return true
        }
        return false
    }

    /**
     * 在持有锁的条件下更新当前活跃会话的开启与闭合状态，并在会话闭合时落盘持久化。
     *
     * @param isActive 当前整体是否处于外接屏活跃态
     * @param displayName 当前主虚拟屏名称
     * @param now 当前时间戳（毫秒）
     */
    private fun updateSessionStateLocked(isActive: Boolean, displayName: String?, now: Long) {
        if (isActive) {
            if (currentSessionStartTs <= 0L) {
                currentSessionStartTs = now
                currentSessionDisplayName = displayName
                persistSessionsLocked()
            } else if (currentSessionDisplayName.isNullOrBlank() && !displayName.isNullOrBlank()) {
                currentSessionDisplayName = displayName
            }
        } else {
            if (currentSessionStartTs > 0L) {
                if (now > currentSessionStartTs) {
                    completedSessions.add(
                        MultiDisplayUsageEngine.ExternalDisplaySessionInterval(
                            startTs = currentSessionStartTs,
                            endTs = now,
                            displayName = currentSessionDisplayName
                        )
                    )
                    pruneOldSessionsLocked(now)
                }
                currentSessionStartTs = 0L
                currentSessionDisplayName = null
                closeCurrentExternalAppLocked(now)
                persistSessionsLocked()
            }
        }
    }

    /**
     * 闭合当前正在追踪的外接/虚拟屏前景应用区间并写入历史集合。
     *
     * @param endTs 闭合终止时间戳（毫秒）
     */
    private fun closeCurrentExternalAppLocked(endTs: Long) {
        val pkg = currentExternalAppPkg
        if (!pkg.isNullOrEmpty() && currentExternalAppStartTs > 0L) {
            val effectiveEnd = maxOf(endTs, currentExternalAppLastSeenTs)
            if (effectiveEnd > currentExternalAppStartTs) {
                externalAppIntervals.add(
                    MultiDisplayUsageEngine.DisplayAwareAppInterval(
                        packageName = pkg,
                        startTs = currentExternalAppStartTs,
                        endTs = effectiveEnd,
                        isExternalDisplay = true
                    )
                )
                pruneOldSessionsLocked(effectiveEnd)
                persistSessionsLocked()
            }
        }
        currentExternalAppPkg = null
        currentExternalAppStartTs = 0L
        currentExternalAppLastSeenTs = 0L
    }

    /**
     * 获取当前已锁状态下的代表性活跃虚拟屏名称。
     *
     * @return 代表性虚拟屏名称，无活跃屏时返回 null
     */
    private fun resolvePrimaryDisplayNameLocked(): String? {
        return activeSystemDisplays.values.firstOrNull() ?: shizukuExternalDisplayName
    }

    /**
     * 通知所有外部监听器当前外接屏活跃状态变更。
     *
     * @param isActive 是否活跃
     * @param names 当前活跃屏名称列表
     */
    private fun notifyListeners(isActive: Boolean, names: List<String>) {
        for (listener in listeners) {
            try {
                listener.onExternalDisplayStateChanged(isActive, names)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 确保历史外接屏会话数据已从持久化存储加载。
     *
     * @param context 应用程序上下文
     */
    private fun ensureLoaded(context: Context) {
        if (isSessionsLoaded) return
        synchronized(this) {
            if (isSessionsLoaded) return
            try {
                val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                val raw = prefs.getString(KEY_SESSIONS_JSON, null)
                if (!raw.isNullOrEmpty()) {
                    val arr = JSONArray(raw)
                    val now = System.currentTimeMillis()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val st = obj.optLong("s", 0L)
                        val et = obj.optLong("e", 0L)
                        val name = obj.optString("n").takeIf { it.isNotEmpty() }
                        if (st > 0L && et > st && (now - et) <= MAX_HISTORY_RETENTION_MS) {
                            completedSessions.add(
                                MultiDisplayUsageEngine.ExternalDisplaySessionInterval(st, et, name)
                            )
                        }
                    }
                }
                val rawApps = prefs.getString(KEY_EXTERNAL_APPS_JSON, null)
                if (!rawApps.isNullOrEmpty()) {
                    val arr = JSONArray(rawApps)
                    val now = System.currentTimeMillis()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val pkg = obj.optString("p").takeIf { it.isNotEmpty() } ?: continue
                        val st = obj.optLong("s", 0L)
                        val et = obj.optLong("e", 0L)
                        if (st > 0L && et > st && (now - et) <= MAX_HISTORY_RETENTION_MS) {
                            externalAppIntervals.add(
                                MultiDisplayUsageEngine.DisplayAwareAppInterval(pkg, st, et, isExternalDisplay = true)
                            )
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            isSessionsLoaded = true
        }
    }

    /**
     * 清理超出保留时间窗口或数量上限的历史会话记录。
     *
     * @param now 当前时间戳（毫秒）
     */
    private fun pruneOldSessionsLocked(now: Long) {
        val cutoff = now - MAX_HISTORY_RETENTION_MS
        completedSessions.removeAll { it.endTs < cutoff }
        if (completedSessions.size > MAX_STORED_SESSIONS) {
            val dropCount = completedSessions.size - MAX_STORED_SESSIONS
            repeat(dropCount) { completedSessions.removeAt(0) }
        }
        externalAppIntervals.removeAll { it.endTs < cutoff }
        if (externalAppIntervals.size > MAX_STORED_SESSIONS * 2) {
            val dropCount = externalAppIntervals.size - MAX_STORED_SESSIONS * 2
            repeat(dropCount) { externalAppIntervals.removeAt(0) }
        }
    }

    /**
     * 将已闭合的外接屏会话记录持久化到 SharedPreferences，防止进程重建丢失车联会话历史。
     */
    private fun persistSessionsLocked() {
        val ctx = appContext ?: return
        try {
            val arr = JSONArray()
            for (s in completedSessions) {
                val obj = JSONObject()
                obj.put("s", s.startTs)
                obj.put("e", s.endTs)
                if (!s.displayName.isNullOrEmpty()) {
                    obj.put("n", s.displayName)
                }
                arr.put(obj)
            }
            val appArr = JSONArray()
            for (item in externalAppIntervals) {
                val obj = JSONObject()
                obj.put("p", item.packageName)
                obj.put("s", item.startTs)
                obj.put("e", item.endTs)
                appArr.put(obj)
            }
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SESSIONS_JSON, arr.toString())
                .putString(KEY_EXTERNAL_APPS_JSON, appArr.toString())
                .apply()
        } catch (_: Throwable) {
        }
    }
}
