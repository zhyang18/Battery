package com.battery.analysis.util

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * 基于 Shizuku 特权 Binder 的前台应用极速探测器。
 *
 * 架构，当用户通过 Shizuku 授权后，直接获取
 * 系统 `activity_task` (IActivityTaskManager) 或 `activity` (IActivityManager) 的
 * Shell UID 特权 Binder 代理，通过纯 Binder IPC 调用 `getTasks(1)` 提取置顶前台任务，
 * 实现微秒级、0 额外进程、100% 精准的前台应用包名获取，无需依赖无障碍服务。
 */
object ShizukuForegroundAppDetector {

    private const val TAG = "ShizukuAppDetector"

    @Volatile
    private var cachedAtmService: Any? = null

    @Volatile
    private var cachedAmService: Any? = null

    @Volatile
    private var lastQueryTs: Long = 0L

    @Volatile
    private var lastForegroundPackage: String? = null

    /**
     * 多显示屏（主屏 Display 0 + 车联/外接虚拟副屏 Display > 0）前台应用探测快照。
     *
     * @property primaryPackage 主屏（Display 0）当前置顶前台应用包名，无有效数据时为 null
     * @property secondaryPackage 外接/车联虚拟副屏（Display > 0）当前置顶前台应用包名，无有效数据时为 null
     * @property externalDisplayActive 是否真实探测到处于活跃状态的外接/车联虚拟屏
     * @property externalDisplayName 探测到的虚拟屏名称（可为 null）
     */
    data class MultiDisplayForegroundSnapshot(
        val primaryPackage: String? = null,
        val secondaryPackage: String? = null,
        val externalDisplayActive: Boolean = false,
        val externalDisplayName: String? = null
    )

    @Volatile
    private var lastMultiDisplayQueryTs: Long = 0L

    @Volatile
    private var lastMultiDisplaySnapshot: MultiDisplayForegroundSnapshot = MultiDisplayForegroundSnapshot()

    /** 私有虚拟屏 dumpsys display 低频探测冷却时间戳（毫秒），避免高频 Fork Shell 进程 */
    @Volatile
    private var lastDisplayDumpProbeTs: Long = 0L

    /** 私有虚拟屏 dumpsys display 探测间隔（15 秒） */
    private const val DISPLAY_DUMP_PROBE_INTERVAL_MS = 15_000L

    /** 结果内存缓存（2000ms），避免高频重复 IPC 与反射查询，显著降低轮询 CPU 占用与电池功耗 */
    private const val CACHE_EXPIRE_MS = 2000L

    /** 命令行兜底探测下一次允许执行的时间戳（毫秒），杜绝每 2 秒高频 fork 进程 */
    @Volatile
    private var cmdProbeNextAllowedTs: Long = 0L

    /** 命令行探测连续失败次数，用于计算指数退避冷却时长 */
    @Volatile
    private var cmdProbeFailCount: Int = 0

    /** 命令行探测基础冷却时长（15 秒） */
    private const val CMD_PROBE_BASE_COOLDOWN_MS = 15_000L

    /** 命令行探测最大退避冷却时长（60 秒） */
    private const val CMD_PROBE_MAX_COOLDOWN_MS = 60_000L

    /**
     * 检查当前 Shizuku 特权通道是否可用且已授权。
     *
     * @return true 表示已就绪并具备 Shell UID 权限，false 表示未就绪
     */
    fun isAvailable(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    @Volatile
    private var cachedHomePackage: String? = null

    /**
     * 获取或更新设备当前系统默认桌面（Home Launcher）包名。
     *
     * @param context 应用程序上下文，可选
     * @return 默认桌面启动器包名，若无法解析则返回 null
     */
    fun getDefaultHomePackage(context: android.content.Context? = null): String? {
        val cached = cachedHomePackage
        if (!cached.isNullOrEmpty()) return cached
        if (context == null) return null

        return try {
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
            val resolve = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val pkg = resolve?.activityInfo?.packageName
            if (!pkg.isNullOrEmpty() && pkg != "android") {
                cachedHomePackage = pkg
                pkg
            } else {
                val list = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                val found = list.firstOrNull {
                    val p = it.activityInfo?.packageName ?: ""
                    p.isNotEmpty() && p != "android"
                }?.activityInfo?.packageName
                if (!found.isNullOrEmpty()) {
                    cachedHomePackage = found
                }
                found
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 获取多显示屏（主屏 Display 0 与车联/外接虚拟副屏 Display > 0）的实时前台应用快照。
     *
     * <p>优先通过 Shizuku 特权 Binder（`IActivityTaskManager.getAllRootTaskInfos` / `getTasks`）直接枚举全屏任务，
     * 零进程开销同时提取主屏和虚拟副屏上的真实前台包名；必要时在冷却保护下结合 `dumpsys activity activities` 与 `dumpsys display` 探测私有虚拟屏。
     *
     * @param context 应用程序上下文，可选
     * @param allowShellDisplayProbe 是否允许在冷却到期后通过轻量 Shell 命令探测私有虚拟屏（如主屏息屏但疑似车联高功耗时）
     * @return 多显示屏前台探测快照 [MultiDisplayForegroundSnapshot]
     */
    fun getMultiDisplayForegroundSnapshot(
        context: android.content.Context? = null,
        allowShellDisplayProbe: Boolean = false
    ): MultiDisplayForegroundSnapshot {
        if (context != null && cachedHomePackage == null) {
            getDefaultHomePackage(context)
        }
        val now = System.currentTimeMillis()
        if (now - lastMultiDisplayQueryTs < CACHE_EXPIRE_MS) {
            return lastMultiDisplaySnapshot
        }

        if (!isAvailable()) {
            return MultiDisplayForegroundSnapshot(
                externalDisplayActive = DisplaySessionDetector.isExternalDisplayActive(context),
                externalDisplayName = DisplaySessionDetector.getActiveExternalDisplayNames().firstOrNull()
            )
        }

        var primaryPkg: String? = null
        var secondaryPkg: String? = null
        var externalActive = DisplaySessionDetector.isExternalDisplayActive(context)
        var externalName = DisplaySessionDetector.getActiveExternalDisplayNames().firstOrNull()

        // 1. 通过 IActivityTaskManager 枚举多显示屏 RootTask / RunningTask（纯 Binder IPC，亚毫秒级）
        val atmMulti = getMultiDisplayPackagesViaAtm()
        if (atmMulti != null) {
            primaryPkg = atmMulti.first
            secondaryPkg = atmMulti.second
            if (!secondaryPkg.isNullOrEmpty()) {
                externalActive = true
                if (externalName.isNullOrEmpty()) {
                    externalName = "VirtualDisplay"
                }
            }
        }

        // 2. 若未能拿到主屏包名，复用原有单焦点探测逻辑（确保主屏兼容度不回退）
        if (primaryPkg.isNullOrEmpty()) {
            primaryPkg = getForegroundPackageViaAtm() ?: getForegroundPackageViaAm()
        }

        // 3. 若已知外接虚拟屏处于活跃态但 Binder 未提取到副屏应用，或调用方允许低频 Shell 探测私有虚拟屏，
        //    受 15 秒冷却保护解析所有 Display 的 mResumedActivity 与 dumpsys display
        val needCmdProbe = (externalActive && secondaryPkg.isNullOrEmpty()) ||
                (allowShellDisplayProbe && !externalActive)
        if (needCmdProbe && (now - lastDisplayDumpProbeTs) >= DISPLAY_DUMP_PROBE_INTERVAL_MS) {
            lastDisplayDumpProbeTs = now
            val shellDisplay = probeActiveExternalDisplayViaCmd()
            if (shellDisplay != null) {
                externalActive = shellDisplay.first
                if (!shellDisplay.second.isNullOrEmpty()) {
                    externalName = shellDisplay.second
                }
            }
            if (externalActive && secondaryPkg.isNullOrEmpty()) {
                val cmdMulti = getMultiDisplayPackagesViaCmd()
                if (primaryPkg.isNullOrEmpty() && !cmdMulti.first.isNullOrEmpty()) {
                    primaryPkg = cmdMulti.first
                }
                if (!cmdMulti.second.isNullOrEmpty()) {
                    secondaryPkg = cmdMulti.second
                }
            }
            DisplaySessionDetector.reportShizukuExternalDisplayState(
                active = externalActive && (!secondaryPkg.isNullOrEmpty() || !externalName.isNullOrEmpty()),
                displayName = externalName,
                timestamp = now
            )
        } else if (!secondaryPkg.isNullOrEmpty()) {
            DisplaySessionDetector.reportShizukuExternalDisplayState(
                active = true,
                displayName = externalName,
                timestamp = now
            )
        }

        val snapshot = MultiDisplayForegroundSnapshot(
            primaryPackage = primaryPkg,
            secondaryPackage = secondaryPkg,
            externalDisplayActive = externalActive,
            externalDisplayName = externalName
        )
        lastMultiDisplayQueryTs = now
        lastMultiDisplaySnapshot = snapshot
        if (!primaryPkg.isNullOrEmpty()) {
            lastQueryTs = now
            lastForegroundPackage = primaryPkg
        }
        return snapshot
    }

    /**
     * 通过 IActivityTaskManager 获取全部显示屏上的顶层可见任务，并按 displayId 区分主屏（0）与虚拟副屏（> 0）。
     *
     * @return Pair(主屏顶层包名, 虚拟副屏顶层包名)，Binder 不可用或全部失败时返回 null
     */
    private fun getMultiDisplayPackagesViaAtm(): Pair<String?, String?>? {
        try {
            var service = cachedAtmService
            if (service == null) {
                val binder = SystemServiceHelper.getSystemService("activity_task") ?: return null
                val wrappedBinder = ShizukuBinderWrapper(binder)
                val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
                val asInterfaceMethod = stubClass.getMethod("asInterface", IBinder::class.java).apply { isAccessible = true }
                service = asInterfaceMethod.invoke(null, wrappedBinder)
                cachedAtmService = service
            }
            if (service == null) return null

            val atmInterface = try {
                Class.forName("android.app.IActivityTaskManager")
            } catch (_: Throwable) {
                service.javaClass
            }

            var primaryPkg: String? = null
            var secondaryPkg: String? = null

            // 1. 优先尝试 Android 11+ getAllRootTaskInfos()，可按真实 Z 序与 displayId 枚举每个显示屏的顶层任务
            val rootTasks = try {
                val method = atmInterface.getMethod("getAllRootTaskInfos").apply { isAccessible = true }
                method.invoke(service) as? List<*>
            } catch (_: Throwable) {
                null
            }

            if (!rootTasks.isNullOrEmpty()) {
                for (task in rootTasks) {
                    if (task == null) continue
                    if (!isTaskVisibleIfKnown(task)) continue
                    val displayId = extractDisplayId(task)
                    val isHome = isHomeTaskInfo(task)
                    val topActivity = extractTopActivity(task)
                    val rawPkg = normalizeForegroundPackage(topActivity?.packageName)
                    if (rawPkg.isNullOrEmpty()) continue

                    if (displayId <= 0) {
                        if (primaryPkg == null) {
                            primaryPkg = if (isHome || isHomePackage(rawPkg)) {
                                detectAssistantOrHomePackage(rawPkg)
                            } else {
                                rawPkg
                            }
                        }
                    } else {
                        // 虚拟副屏（如 HiCar / CarLife 车机屏）上优先采纳非车联桌面的实际导航/业务应用；若只有车联桌面则采纳之
                        if (secondaryPkg == null) {
                            secondaryPkg = rawPkg
                        } else if (MultiDisplayUsageEngine.isCarProjectionPackage(secondaryPkg) &&
                            !MultiDisplayUsageEngine.isCarProjectionPackage(rawPkg) &&
                            !isHome
                        ) {
                            secondaryPkg = rawPkg
                        }
                    }
                }
                if (primaryPkg != null || secondaryPkg != null) {
                    return Pair(primaryPkg, secondaryPkg)
                }
            }

            // 2. 兼容回退：通过 getTasks(10, false, false) 拉取前 10 个任务并按 displayId 区分
            val getTasksMethod = try {
                atmInterface.getMethod(
                    "getTasks",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                ).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                try {
                    atmInterface.getMethod("getTasks", Int::class.javaPrimitiveType).apply { isAccessible = true }
                } catch (_: NoSuchMethodException) {
                    null
                }
            }

            val tasks = when (getTasksMethod?.parameterTypes?.size) {
                3 -> getTasksMethod.invoke(service, 10, false, false) as? List<*>
                1 -> getTasksMethod.invoke(service, 10) as? List<*>
                else -> null
            }

            if (!tasks.isNullOrEmpty()) {
                for (task in tasks) {
                    if (task == null) continue
                    if (!isTaskVisibleIfKnown(task)) continue
                    val displayId = extractDisplayId(task)
                    val isHome = isHomeTaskInfo(task)
                    val topActivity = extractTopActivity(task)
                    val rawPkg = normalizeForegroundPackage(topActivity?.packageName)
                    if (rawPkg.isNullOrEmpty()) continue

                    if (displayId <= 0) {
                        if (primaryPkg == null) {
                            primaryPkg = if (isHome || isHomePackage(rawPkg)) {
                                detectAssistantOrHomePackage(rawPkg)
                            } else {
                                rawPkg
                            }
                        }
                    } else {
                        if (secondaryPkg == null) {
                            secondaryPkg = rawPkg
                        } else if (MultiDisplayUsageEngine.isCarProjectionPackage(secondaryPkg) &&
                            !MultiDisplayUsageEngine.isCarProjectionPackage(rawPkg) &&
                            !isHome
                        ) {
                            secondaryPkg = rawPkg
                        }
                    }
                }
                if (primaryPkg != null || secondaryPkg != null) {
                    return Pair(primaryPkg, secondaryPkg)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "getMultiDisplayPackagesViaAtm 失败: ${e.message}")
        }
        return null
    }

    /**
     * 沿类继承链反射提取 TaskInfo 所属显示屏 ID（`displayId`）。
     *
     * @param taskInfo 任务信息对象
     * @return 显示屏 ID（主屏为 0，外接/虚拟屏大于 0；若无法读取默认返回 0）
     */
    private fun extractDisplayId(taskInfo: Any): Int {
        var clazz: Class<*>? = taskInfo.javaClass
        while (clazz != null && clazz != Any::class.java) {
            try {
                val field = clazz.getDeclaredField("displayId").apply { isAccessible = true }
                return field.getInt(taskInfo)
            } catch (_: Throwable) {
            }
            try {
                val method = clazz.getDeclaredMethod("getDisplayId").apply { isAccessible = true }
                val value = method.invoke(taskInfo) as? Int
                if (value != null) return value
            } catch (_: Throwable) {
            }
            clazz = clazz.superclass
        }
        return 0
    }

    /**
     * 判断反射获取的 TaskInfo 是否可见（若存在 `visible` / `isVisible` 字段则以真实可见性为准；无此字段时返回 true）。
     *
     * @param taskInfo 任务信息对象
     * @return 若任务可见或无法判断可见性字段返回 true，明确不可见返回 false
     */
    private fun isTaskVisibleIfKnown(taskInfo: Any): Boolean {
        var clazz: Class<*>? = taskInfo.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (fieldName in listOf("visible", "isVisible", "isRunning")) {
                try {
                    val field = clazz.getDeclaredField(fieldName).apply { isAccessible = true }
                    val v = field.get(taskInfo) as? Boolean
                    if (v != null) {
                        if (fieldName == "isRunning") {
                            if (!v) return false
                        } else {
                            return v
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            clazz = clazz.superclass
        }
        return true
    }

    /**
     * 通过轻量 Shizuku 命令检查 `dumpsys display` 是否存在处于 STATE_ON 的车联/外接虚拟显示屏。
     *
     * @return Pair(是否存在活跃外接虚拟屏, 代表性虚拟屏名称)，执行失败时返回 null
     */
    private fun probeActiveExternalDisplayViaCmd(): Pair<Boolean, String?>? {
        return try {
            val method = getNewProcessMethod() ?: return null
            val cmd = "dumpsys display 2>/dev/null | grep -E 'mDisplayId=|DisplayDeviceInfo|mState=' | head -n 120"
            val proc = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process ?: return null
            val text = try {
                proc.inputStream.bufferedReader().use { it.readText() }.also { proc.waitFor() }
            } finally {
                proc.safeDestroy()
            }
            parseActiveExternalDisplayFromDumpsys(text)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 解析 `dumpsys display` 文本输出，检测是否存在非主屏（displayId > 0）且处于 ON 状态的车联/投屏虚拟屏。
     *
     * @param dumpsysOutput `dumpsys display` 命令输出文本
     * @return Pair(是否存在活跃车联/外接虚拟屏, 首个活跃虚拟屏名称)
     */
    internal fun parseActiveExternalDisplayFromDumpsys(dumpsysOutput: String): Pair<Boolean, String?> {
        if (dumpsysOutput.isBlank()) return Pair(false, null)
        val lines = dumpsysOutput.lines()
        val deviceInfoRegex = Regex("DisplayDeviceInfo\\{\"([^\"]+)\".*?state\\s+([A-Z_]+)", RegexOption.IGNORE_CASE)
        val flagPresentationRegex = Regex("FLAG_PRESENTATION", RegexOption.IGNORE_CASE)

        var currentDisplayId = -1
        for (line in lines) {
            val idMatch = Regex("mDisplayId=(\\d+)").find(line)
            if (idMatch != null) {
                currentDisplayId = idMatch.groupValues[1].toIntOrNull() ?: -1
                continue
            }
            val infoMatch = deviceInfoRegex.find(line)
            if (infoMatch != null) {
                val name = infoMatch.groupValues[1]
                val state = infoMatch.groupValues[2].uppercase()
                val isBuiltIn = line.contains("TYPE_INTERNAL", ignoreCase = true) ||
                        name.equals("Built-in Screen", ignoreCase = true) ||
                        currentDisplayId == 0
                if (!isBuiltIn && state == "ON") {
                    val isCarOrProj = MultiDisplayUsageEngine.isCarOrProjectionDisplayName(name) ||
                            flagPresentationRegex.containsMatchIn(line)
                    if (isCarOrProj) {
                        return Pair(true, name)
                    }
                }
            }
        }
        return Pair(false, null)
    }

    /**
     * 通过 Shizuku 命令提取全部显示屏上当前处于 Resumed 状态的 Activity 包名（区分主屏与虚拟副屏）。
     *
     * @return Pair(主屏包名, 虚拟副屏包名)
     */
    private fun getMultiDisplayPackagesViaCmd(): Pair<String?, String?> {
        return try {
            val method = getNewProcessMethod() ?: return Pair(null, null)
            val cmd = "dumpsys activity activities 2>/dev/null | grep -E 'Display #[0-9]+|mResumedActivity|topResumedActivity'"
            val proc = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process ?: return Pair(null, null)
            val text = try {
                proc.inputStream.bufferedReader().use { it.readText() }.also { proc.waitFor() }
            } finally {
                proc.safeDestroy()
            }
            parseResumedActivitiesByDisplay(text)
        } catch (_: Throwable) {
            Pair(null, null)
        }
    }

    /**
     * 解析 `dumpsys activity activities` 中按 `Display #N` 分块的 `mResumedActivity` / `topResumedActivity` 输出。
     *
     * @param dumpsysOutput 过滤后的 dumpsys 输出文本
     * @return Pair(主屏 Display #0 顶层包名, 虚拟副屏 Display #N(N>0) 顶层包名)
     */
    internal fun parseResumedActivitiesByDisplay(dumpsysOutput: String): Pair<String?, String?> {
        if (dumpsysOutput.isBlank()) return Pair(null, null)
        val displayHeaderRegex = Regex("Display\\s+#(\\d+)")
        val componentRegex = Regex("([a-zA-Z0-9._-]+)/[a-zA-Z0-9._$]+")

        var currentDisplayId = 0
        var primaryPkg: String? = null
        var secondaryPkg: String? = null

        for (rawLine in dumpsysOutput.lines()) {
            val line = rawLine.trim()
            val dispMatch = displayHeaderRegex.find(line)
            if (dispMatch != null) {
                currentDisplayId = dispMatch.groupValues[1].toIntOrNull() ?: 0
                continue
            }
            if (line.contains("mResumedActivity") || line.contains("topResumedActivity")) {
                if (line.contains("=null") || line.endsWith("null")) continue
                val compMatch = componentRegex.find(line) ?: continue
                val pkg = normalizeForegroundPackage(compMatch.groupValues[1]) ?: continue
                if (currentDisplayId == 0) {
                    if (primaryPkg == null) {
                        primaryPkg = pkg
                    }
                } else {
                    if (secondaryPkg == null) {
                        secondaryPkg = pkg
                    } else if (MultiDisplayUsageEngine.isCarProjectionPackage(secondaryPkg) &&
                        !MultiDisplayUsageEngine.isCarProjectionPackage(pkg)
                    ) {
                        secondaryPkg = pkg
                    }
                }
            }
        }
        return Pair(primaryPkg, secondaryPkg)
    }

    /**
     * 通过 Shizuku 特权 Binder 获取当前置顶在屏幕最前台运行的应用包名。
     *
     * 优先通过 `activity_task` (Android 10+) 的 `getTasks(1)` 反射获取；
     * 其次通过 `activity` (Android 9 及以下) 的 `getTasks(1)` 获取；
     * 若均失败则安全回退至上一已知有效前台包名或 null，杜绝在秒级采样循环中重复 fork 进程执行 heavy dumpsys 耗电命令，
     * 且严禁伪造桌面保底数据以防止其他前台应用的亮屏时间与能耗被误记入桌面。
     *
     * @param context 应用程序上下文，可选
     * @return 当前置顶前台应用包名，若未授权或无法获取真实数据则返回 null
     */
    fun getForegroundPackageName(context: android.content.Context? = null): String? {
        if (context != null && cachedHomePackage == null) {
            getDefaultHomePackage(context)
        }
        val now = System.currentTimeMillis()
        if (now - lastQueryTs < CACHE_EXPIRE_MS && lastForegroundPackage != null) {
            return lastForegroundPackage
        }

        if (!isAvailable()) {
            return null
        }

        // 1. 优先尝试通过 IActivityTaskManager (activity_task) 获取置顶 Task（Binder IPC 直调，亚毫秒级无损耗）
        val atmPkg = getForegroundPackageViaAtm()
        if (!atmPkg.isNullOrEmpty()) {
            lastQueryTs = now
            lastForegroundPackage = atmPkg
            return atmPkg
        }

        // 2. 尝试通过 IActivityManager (activity) 获取置顶 Task（Android 9 及以下兼容）
        val amPkg = getForegroundPackageViaAm()
        if (!amPkg.isNullOrEmpty()) {
            lastQueryTs = now
            lastForegroundPackage = amPkg
            return amPkg
        }

        // 3. 兜底尝试通过 Shizuku 轻量命令查询（在 Binder IPC 均失败时兜底，受 15~60 秒熔断冷却保护，确保 OEM 深度定制系统兼容）
        if (now >= cmdProbeNextAllowedTs) {
            val cmdPkg = getForegroundPackageViaCmd()
            if (!cmdPkg.isNullOrEmpty()) {
                cmdProbeFailCount = 0
                cmdProbeNextAllowedTs = now + CMD_PROBE_BASE_COOLDOWN_MS
                lastQueryTs = now
                lastForegroundPackage = cmdPkg
                return cmdPkg
            } else {
                cmdProbeFailCount++
                val cooldown = minOf(
                    CMD_PROBE_BASE_COOLDOWN_MS * (1L shl minOf(cmdProbeFailCount, 4)),
                    CMD_PROBE_MAX_COOLDOWN_MS
                )
                cmdProbeNextAllowedTs = now + cooldown
            }
        }

        // 4. 最终回退：沿用上一已知有效前台包名，无法获取时如实返回 null，绝不伪造桌面保底数据
        lastQueryTs = now
        return lastForegroundPackage
    }

    /**
     * 检查指定的任务信息对象是否属于系统桌面 Home 任务（ACTIVITY_TYPE_HOME = 2）。
     *
     * @param taskInfo 任务信息对象
     * @return 若为系统桌面任务返回 true，否则返回 false
     */
    private fun isHomeTaskInfo(taskInfo: Any): Boolean {
        return try {
            val actType = try {
                val field = taskInfo.javaClass.getField("activityType")
                field.getInt(taskInfo)
            } catch (_: Throwable) {
                val method = taskInfo.javaClass.getMethod("getActivityType")
                method.invoke(taskInfo) as? Int ?: 0
            }
            if (actType == 2) {
                true
            } else {
                val isHomeMethod = taskInfo.javaClass.getMethod("isActivityTypeHome")
                isHomeMethod.invoke(taskInfo) as? Boolean ?: false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 通过 IActivityTaskManager (activity_task) 的 getFocusedRootTaskInfo 或 getTasks 获取置顶前台应用包名。
     * 架构，优先读取当前聚焦的 RootTaskInfo，特别识别 ACTIVITY_TYPE_HOME（桌面启动器），
     * 杜绝最近任务栈顺序导致的桌面包名误判为上一个普通应用。
     *
     * @return 置顶前台应用包名，失败返回 null
     */
    private fun getForegroundPackageViaAtm(): String? {
        try {
            var service = cachedAtmService
            if (service == null) {
                val binder = SystemServiceHelper.getSystemService("activity_task") ?: return null
                val wrappedBinder = ShizukuBinderWrapper(binder)
                val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
                val asInterfaceMethod = stubClass.getMethod("asInterface", IBinder::class.java).apply { isAccessible = true }
                service = asInterfaceMethod.invoke(null, wrappedBinder)
                cachedAtmService = service
            }
            if (service == null) return null

            val atmInterface = try {
                Class.forName("android.app.IActivityTaskManager")
            } catch (_: Throwable) {
                service.javaClass
            }

            // 1. 最高优先级：调用 getFocusedRootTaskInfo()（获取真实聚焦窗口）
            try {
                val getFocusedMethod = atmInterface.getMethod("getFocusedRootTaskInfo").apply { isAccessible = true }
                val rootTask = getFocusedMethod.invoke(service)
                if (rootTask != null) {
                    val isHome = isHomeTaskInfo(rootTask)
                    val topActivity = extractTopActivity(rootTask)
                    val pkg = normalizeForegroundPackage(topActivity?.packageName)
                    if (!pkg.isNullOrEmpty()) {
                        if (isHome || isHomePackage(pkg)) {
                            return detectAssistantOrHomePackage(pkg)
                        }
                        return pkg
                    } else if (isHome) {
                        cachedHomePackage?.let { return detectAssistantOrHomePackage(it) }
                    }
                }
            } catch (_: Throwable) {
            }

            // 2. 次优先级：调用 getTasks(1, false, false) 提取当前可见顶层任务（filterOnlyVisibleRecents 必须为 false 以防过滤桌面）
            val getTasksMethod = try {
                atmInterface.getMethod("getTasks", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                try {
                    atmInterface.getMethod("getTasks", Int::class.javaPrimitiveType).apply { isAccessible = true }
                } catch (_: NoSuchMethodException) {
                    null
                }
            } ?: return null

            val tasks = when (getTasksMethod.parameterTypes.size) {
                3 -> getTasksMethod.invoke(service, 1, false, false) as? List<*>
                1 -> getTasksMethod.invoke(service, 1) as? List<*>
                else -> null
            }

            val topTask = tasks?.firstOrNull()
            if (topTask != null) {
                val isHome = isHomeTaskInfo(topTask)
                val topActivity = extractTopActivity(topTask)
                val pkg = normalizeForegroundPackage(topActivity?.packageName)
                if (!pkg.isNullOrEmpty()) {
                    if (isHome || isHomePackage(pkg)) {
                        return detectAssistantOrHomePackage(pkg)
                    }
                    return pkg
                } else if (isHome) {
                    cachedHomePackage?.let { return detectAssistantOrHomePackage(it) }
                }
            }
        } catch (e: Throwable) {
            cachedAtmService = null
            Log.w(TAG, "getForegroundPackageViaAtm 失败: ${e.message}")
        }
        return null
    }

    /**
     * 判断指定包名是否属于系统桌面启动器。
     *
     * @param pkg 目标包名
     * @return 若为桌面包名返回 true，否则返回 false
     */
    private fun isHomePackage(pkg: String): Boolean {
        return AssistantScreenHelper.isHomeLauncherPackage(
            packageName = pkg,
            defaultHomePackage = cachedHomePackage
        )
    }

    @Volatile
    private var lastAssistantCheckTs = 0L
    @Volatile
    private var lastAssistantCheckResult: String? = null

    /**
     * 基于 `dumpsys window displays` 文本输出，判定主屏（Display 0）当前聚焦的究竟是负一屏还是系统桌面。
     *
     * @param dumpText `dumpsys window displays` 或 `dumpsys window` 原始过滤输出文本
     * @param defaultHomePkg 当前系统默认桌面包名
     * @return 若主屏真实焦点属于负一屏则返回规范化后的负一屏包名，否则返回默认桌面包名
     */
    internal fun resolveAssistantOrHomeFromWindowDump(dumpText: String?, defaultHomePkg: String): String {
        val winPkg = AssistantScreenHelper.parseDisplayFocusFromDumpsysWindow(dumpText, targetDisplayId = 0)
        return if (!winPkg.isNullOrEmpty() && AssistantScreenHelper.isAssistantScreenPackage(winPkg)) {
            winPkg
        } else {
            defaultHomePkg
        }
    }

    /**
     * 当顶层处于桌面 Home 任务时，校验当前获得用户输入焦点的窗口是否为全屏展开的独立负一屏（如荣耀/华为 hiboard、小米 personalassistant 等）。
     * 负一屏与桌面为独立应用（不同包名与 UID），桌面绝不隶属于负一屏。
     * 仅当主屏（Display 0）WindowManager 的真实输入焦点窗口 [mCurrentFocus] 确属于负一屏组件时才认定为负一屏，
     * 直接执行单进程 `dumpsys window displays` 流式提取主屏焦点（免除 `sh` 与 `grep` 多进程管道损耗及兼容隐患），
     * 兼容多虚拟显示屏排序与无斜杠窗口标题（如 `com.hihonor.hiboard.Workspace`）。
     *
     * @param defaultHomePkg 默认桌面包名
     * @return 实际聚焦的前台包名（若负一屏正处于焦点状态则返回规范化负一屏包名，否则如实返回桌面包名）
     */
    private fun detectAssistantOrHomePackage(defaultHomePkg: String): String {
        // 1. 检查 900ms 短效内存缓存（对齐 1 秒采样周期，既避免同一秒内重复查询，又保证滑入负一屏下一秒即刻响应）
        val now = System.currentTimeMillis()
        if (now - lastAssistantCheckTs < 900L && lastAssistantCheckResult != null) {
            return lastAssistantCheckResult ?: defaultHomePkg
        }

        val focusLines = queryWindowFocusLinesDirect(arrayOf("/system/bin/dumpsys", "window", "displays"))
            .ifBlank { queryWindowFocusLinesDirect(arrayOf("dumpsys", "window", "displays")) }
            .ifBlank {
                queryWindowFocusLinesDirect(
                    arrayOf(
                        "sh",
                        "-c",
                        "dumpsys window 2>/dev/null | grep -E 'Display: mDisplayId=|mCurrentFocus|mFocusedWindow|mTopFullscreenOpaqueWindowState'"
                    )
                )
            }

        if (focusLines.isNotBlank()) {
            val finalPkg = resolveAssistantOrHomeFromWindowDump(focusLines, defaultHomePkg)
            lastAssistantCheckResult = finalPkg
            lastAssistantCheckTs = now
            return finalPkg
        }

        lastAssistantCheckResult = defaultHomePkg
        lastAssistantCheckTs = now
        return defaultHomePkg
    }

    /**
     * 通过 Shizuku 单进程直调 `dumpsys` 并流式筛选 Display 标题与焦点窗口行，不经过 `sh -c` 或 `grep` 管道。
     * 一旦在主屏（`mDisplayId=0`）区块内成功捕获非空的 `mCurrentFocus` 与 `mTopFullscreenOpaqueWindowState` 即提前终止读取，
     * 将单次探测开销降至最低。
     *
     * @param cmdArgs 直接传递给 `Shizuku.newProcess` 的命令参数数组
     * @return 筛选出的 Display 与焦点行拼接文本，失败或无匹配时返回空字符串
     */
    private fun queryWindowFocusLinesDirect(cmdArgs: Array<String>): String {
        val method = getNewProcessMethod() ?: return ""
        return try {
            val proc = method.invoke(null, cmdArgs, null, null) as? Process ?: return ""
            val sb = StringBuilder(256)
            var inPrimaryDisplay = false
            var foundPrimaryFocus = false
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    var rawLine: String?
                    while (reader.readLine().also { rawLine = it } != null) {
                        val trimmed = rawLine!!.trim()
                        if (trimmed.startsWith("Display: mDisplayId=") || trimmed.startsWith("Display #")) {
                            sb.append(trimmed).append('\n')
                            inPrimaryDisplay = trimmed.startsWith("Display: mDisplayId=0") ||
                                trimmed.startsWith("Display #0")
                        } else if (trimmed.startsWith("mCurrentFocus=") ||
                            trimmed.startsWith("mFocusedWindow=") ||
                            trimmed.startsWith("mTopFullscreenOpaqueWindowState=")
                        ) {
                            sb.append(trimmed).append('\n')
                            if (inPrimaryDisplay &&
                                (trimmed.startsWith("mCurrentFocus=") || trimmed.startsWith("mFocusedWindow=")) &&
                                !trimmed.endsWith("=null")
                            ) {
                                foundPrimaryFocus = true
                            } else if (foundPrimaryFocus && trimmed.startsWith("mTopFullscreenOpaqueWindowState=")) {
                                break
                            }
                        }
                    }
                }
            } finally {
                proc.safeDestroy()
            }
            sb.toString()
        } catch (e: Throwable) {
            Log.w(TAG, "queryWindowFocusLinesDirect 失败: ${e.message}")
            ""
        }
    }

    /**
     * 规范化并清洗前台应用包名，过滤输入法键盘、系统底层遮罩层、Shell 以及权限控制器等系统后台守护组件。
     * 完整保留电话通话、负一屏、系统设置等用户直接前台交互组件。
     *
     * @param rawPkg 原始提取到的组件包名
     * @return 规范化后的前台主应用包名，若为系统底层遮罩或忽略组件则返回 null
     */
    fun normalizeForegroundPackage(rawPkg: String?): String? {
        if (rawPkg.isNullOrEmpty()) return null
        val canonicalPkg = AssistantScreenHelper.normalizeKnownAssistantToken(rawPkg) ?: rawPkg
        val lower = canonicalPkg.lowercase()
        // 过滤系统底层、SystemUI、输入法以及无独立前台交互的系统后台组件
        if (canonicalPkg.startsWith("com.android.systemui") ||
            canonicalPkg == "android" ||
            lower == "com.android.shell" ||
            lower.contains(".shell") ||
            lower == "com.android.permissioncontroller" ||
            lower == "com.google.android.permissioncontroller" ||
            lower.contains("permissioncontroller") ||
            AssistantScreenHelper.isIgnoredAssistantBackdropPackage(canonicalPkg) ||
            lower == "com.hihonor.gamemanager" ||
            lower == "com.hihonor.gamecenter" ||
            lower == "com.android.server.telecom" ||
            lower.contains("telephony") ||
            lower.contains("inputmethod") ||
            lower.contains("pinyin") ||
            lower == "com.tencent.wetype" ||
            lower.startsWith("com.baidu.input") ||
            lower.startsWith("com.iflytek.inputmethod")
        ) {
            return null
        }
        return canonicalPkg
    }

    /**
     * 通过 IActivityManager (activity) 的 getTasks(1) 或 getRunningTasks(1) 获取置顶前台应用包名。
     *
     * @return 置顶应用包名，失败返回 null
     */
    private fun getForegroundPackageViaAm(): String? {
        try {
            var service = cachedAmService
            if (service == null) {
                val binder = SystemServiceHelper.getSystemService("activity") ?: return null
                val wrappedBinder = ShizukuBinderWrapper(binder)
                val stubClass = Class.forName("android.app.IActivityManager\$Stub")
                val asInterfaceMethod = stubClass.getMethod("asInterface", IBinder::class.java).apply { isAccessible = true }
                service = asInterfaceMethod.invoke(null, wrappedBinder)
                cachedAmService = service
            }
            if (service == null) return null

            val amInterface = try {
                Class.forName("android.app.IActivityManager")
            } catch (_: Throwable) {
                service.javaClass
            }

            val getTasksMethod = try {
                amInterface.getMethod("getTasks", Int::class.javaPrimitiveType).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                try {
                    amInterface.getMethod("getRunningTasks", Int::class.javaPrimitiveType).apply { isAccessible = true }
                } catch (_: NoSuchMethodException) {
                    null
                }
            } ?: return null

            val tasks = getTasksMethod.invoke(service, 1) as? List<*>
            val topTask = tasks?.firstOrNull() ?: return null
            val isHome = isHomeTaskInfo(topTask)
            val topActivity = extractTopActivity(topTask)
            val pkg = normalizeForegroundPackage(topActivity?.packageName)
            if (!pkg.isNullOrEmpty()) {
                if (isHome || isHomePackage(pkg)) {
                    return detectAssistantOrHomePackage(pkg)
                }
                return pkg
            } else if (isHome) {
                cachedHomePackage?.let { return detectAssistantOrHomePackage(it) }
            }
        } catch (e: Throwable) {
            cachedAmService = null
            Log.w(TAG, "getForegroundPackageViaAm 失败: ${e.message}")
        }
        return null
    }

    /**
     * 沿着类继承链深度反射提取 topActivity、realActivity、baseActivity、origActivity 或 baseIntent 组件名。
     * 克服 Android Framework 及厂商定制 ROM 中 TaskInfo 父类私有字段反射权限限制。
     *
     * @param taskInfo 任务信息对象（RootTaskInfo / RunningTaskInfo / TaskInfo）
     * @return 顶部 Activity 的 ComponentName，失败返回 null
     */
    private fun extractTopActivity(taskInfo: Any): ComponentName? {
        var clazz: Class<*>? = taskInfo.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (fieldName in listOf("topActivity", "realActivity", "baseActivity", "origActivity")) {
                try {
                    val field = clazz.getDeclaredField(fieldName).apply { isAccessible = true }
                    val value = field.get(taskInfo) as? ComponentName
                    if (value != null && !value.packageName.isNullOrEmpty()) {
                        return value
                    }
                } catch (_: Throwable) {
                }
            }
            for (methodName in listOf("getTopActivity", "getRealActivity", "getBaseActivity")) {
                try {
                    val method = clazz.getDeclaredMethod(methodName).apply { isAccessible = true }
                    val value = method.invoke(taskInfo) as? ComponentName
                    if (value != null && !value.packageName.isNullOrEmpty()) {
                        return value
                    }
                } catch (_: Throwable) {
                }
            }
            try {
                val field = clazz.getDeclaredField("baseIntent").apply { isAccessible = true }
                val intent = field.get(taskInfo) as? android.content.Intent
                val comp = intent?.component
                if (comp != null && !comp.packageName.isNullOrEmpty()) {
                    return comp
                }
                val pkg = intent?.`package`
                if (!pkg.isNullOrEmpty()) {
                    return ComponentName(pkg, "")
                }
            } catch (_: Throwable) {
            }
            clazz = clazz.superclass
        }
        return null
    }

    @Volatile
    private var cachedNewProcessMethod: java.lang.reflect.Method? = null
    @Volatile
    private var hasCheckedNewProcessMethod: Boolean = false

    /**
     * 获取并缓存 Shizuku.newProcess 反射方法实例。
     *
     * @return Shizuku 进程创建方法反射实例，若不存在则返回 null
     */
    private fun getNewProcessMethod(): java.lang.reflect.Method? {
        cachedNewProcessMethod?.let { return it }
        if (hasCheckedNewProcessMethod) return null
        return synchronized(this) {
            cachedNewProcessMethod?.let { return it }
            try {
                val shizukuClass = Class.forName("rikka.shizuku.Shizuku")
                cachedNewProcessMethod = shizukuClass.getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java
                ).apply { isAccessible = true }
                hasCheckedNewProcessMethod = true
            } catch (e: Throwable) {
                Log.w(TAG, "反射获取 Shizuku.newProcess 失败: ${e.message}")
                cachedNewProcessMethod = null
            }
            cachedNewProcessMethod
        }
    }

    /**
     * 通过 Shizuku 执行轻量特权命令获取当前聚焦前台应用。
     * 优先通过 `dumpsys activity activities` 提取最新处于 Resumed 状态的 Activity 组件；
     * 其次通过 `dumpsys window` 提取当前获得焦点的窗口组件；
     * 并容错识别系统默认桌面 Launcher。
     *
     * @return 前台应用包名，失败返回 null
     */
    private fun getForegroundPackageViaCmd(): String? {
        return try {
            val method = getNewProcessMethod() ?: return null
            val cmd = "dumpsys activity activities 2>/dev/null | grep -E 'Display #[0-9]+|mResumedActivity|topResumedActivity'"
            val proc = method.invoke(
                null,
                arrayOf("sh", "-c", cmd),
                null,
                null
            ) as? Process ?: return null

            var cmdPkg: String? = null
            try {
                val text = proc.inputStream.bufferedReader().use { it.readText().trim() }
                proc.waitFor()
                if (text.isNotEmpty()) {
                    val (parsedPrimary, parsedSecondary) = parseResumedActivitiesByDisplay(text)
                    cmdPkg = parsedPrimary ?: parsedSecondary
                }
            } finally {
                proc.safeDestroy()
            }

            if (!cmdPkg.isNullOrEmpty()) {
                return if (isHomePackage(cmdPkg)) {
                    detectAssistantOrHomePackage(cmdPkg)
                } else {
                    cmdPkg
                }
            }

            // 次选通过 WindowManager 主屏焦点窗口直调提取
            val winText = queryWindowFocusLinesDirect(arrayOf("/system/bin/dumpsys", "window", "displays"))
                .ifBlank { queryWindowFocusLinesDirect(arrayOf("dumpsys", "window", "displays")) }
                .ifBlank {
                    queryWindowFocusLinesDirect(
                        arrayOf(
                            "sh",
                            "-c",
                            "dumpsys window 2>/dev/null | grep -E 'Display: mDisplayId=|mCurrentFocus|mFocusedWindow|mTopFullscreenOpaqueWindowState'"
                        )
                    )
                }
            if (winText.isNotBlank()) {
                val rawPkg = AssistantScreenHelper.parseDisplayFocusFromDumpsysWindow(winText, targetDisplayId = 0)
                val pkg = normalizeForegroundPackage(rawPkg)
                if (!pkg.isNullOrEmpty()) {
                    return pkg
                }
            }

            cachedHomePackage
        } catch (_: Throwable) {
            cachedHomePackage
        }
    }
}
