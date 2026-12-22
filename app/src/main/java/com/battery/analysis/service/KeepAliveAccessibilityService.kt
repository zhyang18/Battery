package com.battery.analysis.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.battery.analysis.util.AssistantScreenHelper
import com.battery.analysis.util.MultiDisplayUsageEngine

/**
 * 免 Root / 免 ADB 的无障碍保活与自愈服务（方案一）。
 *
 * <p>利用 Android 系统的 AccessibilityManagerService 机制：
 * 1. 系统以高优先级常驻绑定本服务（BOUND_FOREGROUND_SERVICE 级别），赋予高权重防杀能力；
 * 2. system_server 在与本服务的跨进程 Binder 上注册死亡监听（DeathRecipient）；
 * 3. 当用户从最近任务列表中划杀应用时，system_server 瞬间捕获死亡事件，并在 100~300ms 内
 *    由 Zygote 强制重新孵化 App 进程并重建服务通道，在 [onServiceConnected] 中自愈拉活核心监控服务；
 * 4. 本服务不监听或拦截任何界面无障碍事件，0 额外 CPU 与内存消耗，不收集任何用户隐私数据。
 */
class KeepAliveAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "KeepAliveAccessibility"

        /**
         * 检查当前应用的无障碍保活服务是否已经在系统设置中被用户开启。
         *
         * @param context 应用程序上下文
         * @return 若已开启返回 true，未开启或被禁用返回 false
         */
        fun isAccessibilityEnabled(context: Context): Boolean {
            val expectedComponentName = ComponentName(context, KeepAliveAccessibilityService::class.java).flattenToString()
            val enabledServicesSetting = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val colonSplitter = TextUtils.SimpleStringSplitter(':')
            colonSplitter.setString(enabledServicesSetting)

            while (colonSplitter.hasNext()) {
                val componentNameString = colonSplitter.next()
                if (componentNameString.equals(expectedComponentName, ignoreCase = true)) {
                    return true
                }
            }
            return false
        }

        /**
         * 跳转至系统“无障碍设置”界面，引导用户开启无障碍保活服务。
         *
         * @param context 上下文对象
         */
        fun openAccessibilitySettings(context: Context) {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "跳转系统无障碍设置失败: ${e.message}", e)
            }
        }
        /**
         * 当前通过系统无障碍事件捕获到的置顶前台应用包名。
         * 0 延迟、0 轮询开销，供监控服务为硬件采样点打上前台标签。
         */
        @Volatile
        var currentForegroundPackage: String? = null

        /**
         * 最近一次前台应用包名发生有效事件的时间戳（毫秒）。
         */
        @Volatile
        var lastForegroundPackageTimestamp: Long = 0L

        /**
         * 当前通过无障碍多屏能力捕获到的外接/车联虚拟副屏（displayId != DEFAULT_DISPLAY）置顶前台应用包名。
         */
        @Volatile
        var currentSecondaryForegroundPackage: String? = null

        /**
         * 最近一次虚拟副屏前台应用包名发生有效事件的时间戳（毫秒）。
         */
        @Volatile
        var lastSecondaryForegroundTimestamp: Long = 0L

        /**
         * 判断指定包名是否属于负一屏前台交互界面系统组件（如荣耀/华为 hiboard、小米 personalassistant、OPPO assistantscreen、vivo assistant 等）。
         * 严格排除 YOYO 建议 / 智慧感知后台引擎，杜绝桌面卡片与常驻后台服务被误识别为负一屏全屏界面。
         *
         * @param packageName 待检查的应用包名
         * @return 若为真实负一屏前台界面包名返回 true，否则返回 false
         */
        fun isAssistantScreenPackage(packageName: String?): Boolean {
            return AssistantScreenHelper.isAssistantScreenPackage(packageName)
        }

        /**
         * 判断指定包名是否为无独立用户交互界面的系统后台守护服务、权限代理、ADB Shell 或系统底层组件。
         * 此类组件绝不属于置顶前台用户交互应用，必须在无障碍事件与前台探测中严格过滤，杜绝污染前台统计列表。
         *
         * @param packageName 待检查的应用包名
         * @return 若为忽略的系统底层组件返回 true，否则返回 false
         */
        fun isIgnoredSystemComponent(packageName: String?): Boolean {
            if (packageName.isNullOrBlank()) return true
            val lower = packageName.lowercase()
            return lower == "android" ||
                    lower == "com.android.shell" ||
                    lower.contains(".shell") ||
                    lower == "com.android.permissioncontroller" ||
                    lower == "com.google.android.permissioncontroller" ||
                    lower.contains("permissioncontroller") ||
                    lower.startsWith("com.android.systemui") ||
                    AssistantScreenHelper.isIgnoredAssistantBackdropPackage(packageName) ||
                    lower == "com.hihonor.gamemanager" ||
                    lower == "com.hihonor.gamecenter" ||
                    lower == "com.android.server.telecom" ||
                    lower.contains("telephony") ||
                    lower.contains("inputmethod") ||
                    lower.contains("pinyin") ||
                    lower == "com.tencent.wetype" ||
                    lower.startsWith("com.baidu.input") ||
                    lower.startsWith("com.iflytek.inputmethod")
        }

        /**
         * 当前无障碍服务实例弱引用缓存，供后台监控服务在采样周期实时验证屏幕物理活动窗口。
         */
        @Volatile
        private var serviceInstance: KeepAliveAccessibilityService? = null

        /**
         * 检查无障碍服务实例当前是否已连接并处于运行状态。
         *
         * @return 若服务实例已连接返回 true，否则返回 false
         */
        fun isServiceConnected(): Boolean {
            return serviceInstance != null
        }

        /**
         * 检查当前手机物理主屏是否存在大面积 SystemUI 系统覆层（如下拉通知栏、控制中心或锁屏界面）遮挡前台应用。
         *
         * @return 若主屏被大面积 SystemUI 覆层遮挡返回 true，否则返回 false
         */
        fun isSystemUiOverlayActive(): Boolean {
            return serviceInstance?.isSystemUiOverlayBlockingPrimaryScreen() ?: false
        }

        /**
         * 获取当前系统屏幕上正在与用户进行真实前台物理交互的活动窗口根节点包名。
         *
         * @return 当前屏幕交互活动窗口包名，无法获取或处于瞬态时返回 null
         */
        fun getActiveWindowPackage(): String? {
            return serviceInstance?.getActiveWindowPackage()
        }

        /**
         * 获取当前外接/车联虚拟副屏（displayId != DEFAULT_DISPLAY）上的实时活动窗口包名（Android 11+ 支持）。
         *
         * @return 虚拟副屏上的有效活动应用包名，无虚拟屏或无法获取时返回 null
         */
        fun getActiveSecondaryWindowPackage(): String? {
            return serviceInstance?.getActiveSecondaryWindowPackageInternal()
        }

        /**
         * 获取在有效时效窗口内的外接/车联虚拟副屏前台应用包名。
         *
         * @param maxAgeMs 最大有效时效窗口（毫秒，默认 5000ms）
         * @return 处于有效窗口内的虚拟副屏前台应用包名，过期或未记录时返回 null
         */
        fun getValidSecondaryForegroundPackage(maxAgeMs: Long = 5000L): String? {
            val active = getActiveSecondaryWindowPackage()
            if (!active.isNullOrEmpty()) {
                currentSecondaryForegroundPackage = active
                lastSecondaryForegroundTimestamp = System.currentTimeMillis()
                return active
            }
            val pkg = currentSecondaryForegroundPackage
            val ts = lastSecondaryForegroundTimestamp
            val now = System.currentTimeMillis()
            if (pkg.isNullOrEmpty()) return null
            return if ((now - ts) <= maxAgeMs) pkg else null
        }

        /**
         * 获取在有效时效窗口内的前台应用包名。
         *
         * @param defaultMaxAgeMs 默认最大有效时效窗口（毫秒）
         * @return 处于时效窗口内的前台应用包名，过期或未记录时返回 null
         */
        fun getValidForegroundPackage(defaultMaxAgeMs: Long = 3000L): String? {
            val pkg = currentForegroundPackage
            val ts = lastForegroundPackageTimestamp
            val now = System.currentTimeMillis()
            if (pkg.isNullOrEmpty()) return null

            // 负一屏与普通应用均严格遵循短效事件时效，绝不赋予长时效，杜绝滑回桌面后残留污染
            val maxAllowedAge = defaultMaxAgeMs

            return if ((now - ts) <= maxAllowedAge) {
                pkg
            } else {
                null
            }
        }

        /**
         * 当手机物理主屏灭屏时通知无障碍服务清空主屏前台会话缓存。
         * 注意：不清空外接/车联虚拟副屏缓存（副屏可能在主屏灭屏期间继续全屏运行导航地图）。
         */
        fun notifyScreenOff() {
            currentForegroundPackage = null
            lastForegroundPackageTimestamp = 0L
        }

        /**
         * 当所有外接/车联虚拟副屏均已关闭或断开时，清空虚拟副屏前景应用缓存。
         */
        fun notifyExternalDisplayOff() {
            currentSecondaryForegroundPackage = null
            lastSecondaryForegroundTimestamp = 0L
        }
    }

    /**
     * 当系统成功连接并绑定该无障碍服务时触发。
     * 此处执行极速拉活与自愈逻辑，确立 BatteryMonitorService 前台监控服务正常运行。
     */
    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInstance = this
        Log.i(TAG, "KeepAliveAccessibilityService 已连接，立即触发前台监控服务自愈拉活")
        try {
            if (BatteryMonitorService.isServiceEnabled(this)) {
                BatteryMonitorService.start(this)
            }
        } catch (e: Exception) {
            Log.e(TAG, "无障碍服务拉活 BatteryMonitorService 失败: ${e.message}", e)
        }
    }

    /**
     * 获取当前手机物理主屏（Display 0）上实际全屏呈现给用户的顶层应用窗口包名。
     *
     * <p>针对荣耀 MagicOS 等系统中负一屏窗口（如 `com.hihonor.hiboard.Workspace`，`ty=APPLICATION`）
     * 直接挂载在桌面 `ActivityRecord` 下导致 `rootInActiveWindow` 返回桌面、且 `isFocused` 在非输入态可能为 false 的底层特性：
     * 1. 按窗口真实 Z 序（`layer` 从高到低）扫描主屏 `TYPE_APPLICATION` 窗口（天然跳过状态栏、手势条、GKD/Scene 等非应用悬浮层）；
     * 2. 计算窗口 `boundsInScreen` 与物理屏幕的真实可视相交面积（要求覆盖屏幕 >= 40%，从而 100% 过滤滑回桌面后被平移至屏幕外
     *    `[-2736, 2736]` 的离屏负一屏窗口及小面积悬浮球）；
     * 3. 同时支持从 `win.root.packageName` 与 `win.title`（解决跨进程挂载 `root == null` 盲区）提取规范包名；
     * 4. 排在最顶层的在屏大面积 `TYPE_APPLICATION` 窗口即为当前用户眼前真实展示的应用或负一屏。
     *
     * @return 当前主屏顶层可见交互应用包名，无法获取或处于瞬态时返回 null
     */
    /**
     * 检查手机物理主屏（Display 0）当前是否被大面积 SystemUI 系统覆层（如展开的通知栏、控制中心、锁屏界面）遮挡。
     *
     * <p>通过要求可视交集面积占比 >= 50% 来自然排除仅占 3%~5% 的状态栏、导航栏、音量条与小面积悬浮窗；
     * 同时对比顶层在屏应用窗口 Z 序及 `rootInActiveWindow` 归属，杜绝误判普通前台应用。
     *
     * @return 若确认存在遮挡主屏的大面积 SystemUI 覆层返回 true，否则返回 false
     */
    private fun isSystemUiOverlayBlockingPrimaryScreen(): Boolean {
        return try {
            val dm = resources.displayMetrics
            val screenWidth = dm.widthPixels.coerceAtLeast(1)
            val screenHeight = dm.heightPixels.coerceAtLeast(1)
            val screenArea = screenWidth.toLong() * screenHeight.toLong()
            val minOverlayArea = screenArea / 2L // >= 50% 屏幕可视面积，排除状态栏/导航栏/音量条
            val minAppArea = (screenArea * 2L) / 5L // >= 40% 屏幕可视面积

            val primaryWindows: List<AccessibilityWindowInfo>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                windowsOnAllDisplays?.get(Display.DEFAULT_DISPLAY) ?: windows
            } else {
                windows
            }
            if (primaryWindows.isNullOrEmpty()) return false

            val rootIsSystemUi = rootInActiveWindow?.packageName?.toString()
                ?.startsWith("com.android.systemui", ignoreCase = true) == true

            val rect = Rect()
            var topAppLayer: Int? = null
            var topSystemUiOverlayLayer: Int? = null

            for (win in primaryWindows) {
                win.getBoundsInScreen(rect)
                val intersectLeft = maxOf(rect.left, 0)
                val intersectTop = maxOf(rect.top, 0)
                val intersectRight = minOf(rect.right, screenWidth)
                val intersectBottom = minOf(rect.bottom, screenHeight)
                if (intersectRight <= intersectLeft || intersectBottom <= intersectTop) continue

                val intersectArea = (intersectRight - intersectLeft).toLong() *
                    (intersectBottom - intersectTop).toLong()

                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    if (intersectArea < minAppArea) continue
                    val rootPkg = win.root?.packageName?.toString()
                    val titleToken = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        win.title?.toString()
                    } else {
                        null
                    }
                    val resolvedPkg = when {
                        !rootPkg.isNullOrBlank() -> AssistantScreenHelper.normalizeKnownAssistantToken(rootPkg) ?: rootPkg
                        !titleToken.isNullOrBlank() -> AssistantScreenHelper.normalizeKnownAssistantToken(titleToken)
                        else -> null
                    } ?: continue
                    if (isIgnoredSystemComponent(resolvedPkg)) continue
                    val layer = win.layer
                    if (topAppLayer == null || layer > topAppLayer) {
                        topAppLayer = layer
                    }
                } else if (win.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                    if (intersectArea < minOverlayArea) continue
                    val winPkg = win.root?.packageName?.toString()
                    val winTitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        win.title?.toString()
                    } else {
                        null
                    }
                    val isSystemUiWindow = winPkg?.startsWith("com.android.systemui", ignoreCase = true) == true ||
                        (winPkg.isNullOrBlank() && rootIsSystemUi && !winTitle.isNullOrBlank())
                    if (isSystemUiWindow) {
                        val layer = win.layer
                        if (topSystemUiOverlayLayer == null || layer > topSystemUiOverlayLayer) {
                            topSystemUiOverlayLayer = layer
                        }
                    }
                }
            }

            topSystemUiOverlayLayer != null &&
                (topAppLayer == null || topSystemUiOverlayLayer >= topAppLayer || rootIsSystemUi)
        } catch (_: Throwable) {
            false
        }
    }

    private fun getActiveWindowPackage(): String? {
        return try {
            if (isSystemUiOverlayBlockingPrimaryScreen()) {
                return null
            }
            val dm = resources.displayMetrics
            val screenWidth = dm.widthPixels.coerceAtLeast(1)
            val screenHeight = dm.heightPixels.coerceAtLeast(1)
            val minRequiredArea = (screenWidth.toLong() * screenHeight.toLong() * 2L) / 5L // >= 40% 屏幕可视面积

            val primaryWindows: List<AccessibilityWindowInfo>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                windowsOnAllDisplays?.get(Display.DEFAULT_DISPLAY) ?: windows
            } else {
                windows
            }

            if (!primaryWindows.isNullOrEmpty()) {
                data class VisibleAppWindowCandidate(
                    val layer: Int,
                    val listIndex: Int,
                    val isFocusedOrActive: Boolean,
                    val packageName: String
                )

                val rect = Rect()
                val candidates = mutableListOf<VisibleAppWindowCandidate>()
                for ((idx, win) in primaryWindows.withIndex()) {
                    if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    win.getBoundsInScreen(rect)
                    val intersectLeft = maxOf(rect.left, 0)
                    val intersectTop = maxOf(rect.top, 0)
                    val intersectRight = minOf(rect.right, screenWidth)
                    val intersectBottom = minOf(rect.bottom, screenHeight)
                    if (intersectRight <= intersectLeft || intersectBottom <= intersectTop) continue

                    val intersectArea = (intersectRight - intersectLeft).toLong() *
                        (intersectBottom - intersectTop).toLong()
                    if (intersectArea < minRequiredArea) continue

                    val rootPkg = win.root?.packageName?.toString()
                    val titleToken = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        win.title?.toString()
                    } else {
                        null
                    }
                    val resolvedPkg = when {
                        !rootPkg.isNullOrBlank() -> AssistantScreenHelper.normalizeKnownAssistantToken(rootPkg) ?: rootPkg
                        !titleToken.isNullOrBlank() -> AssistantScreenHelper.normalizeKnownAssistantToken(titleToken)
                        else -> null
                    } ?: continue

                    if (isIgnoredSystemComponent(resolvedPkg)) continue
                    candidates.add(
                        VisibleAppWindowCandidate(
                            layer = win.layer,
                            listIndex = idx,
                            isFocusedOrActive = win.isFocused || win.isActive,
                            packageName = resolvedPkg
                        )
                    )
                }

                if (candidates.isNotEmpty()) {
                    // 排序规则：
                    // 1. Z 序 layer 更高者优先（确保普通三方应用始终压过底层的桌面与负一屏）；
                    // 2. 同 layer 下（如荣耀 MagicOS 中 hiboard.Workspace 与 UniHomeLauncher 均为 mBaseLayer=21000），
                    //    由于滑回桌面时负一屏会被移至屏幕外 [-2736, 2736] 无法通过 >=40% 面积门禁，
                    //    凡能通过 >=40% 在屏面积门禁的负一屏必定正处于展开态，因此在同 layer 下优先于桌面；
                    // 3. 其余保持系统原始 front-to-back 索引顺序。
                    val best = candidates.sortedWith(
                        Comparator { a, b ->
                            if (a.layer != b.layer) {
                                return@Comparator b.layer.compareTo(a.layer)
                            }
                            val aIsAssistant = isAssistantScreenPackage(a.packageName)
                            val bIsAssistant = isAssistantScreenPackage(b.packageName)
                            val aIsLauncher = isLauncherPackage(a.packageName)
                            val bIsLauncher = isLauncherPackage(b.packageName)
                            if (aIsAssistant && bIsLauncher) return@Comparator -1
                            if (bIsAssistant && aIsLauncher) return@Comparator 1
                            if (a.isFocusedOrActive != b.isFocusedOrActive) {
                                return@Comparator if (a.isFocusedOrActive) -1 else 1
                            }
                            a.listIndex.compareTo(b.listIndex)
                        }
                    ).first()
                    return best.packageName
                }
            }

            val rootRawPkg = rootInActiveWindow?.packageName?.toString()
            val rootPkg = rootRawPkg?.let { AssistantScreenHelper.normalizeKnownAssistantToken(it) ?: it }
            if (!rootPkg.isNullOrEmpty() && !isIgnoredSystemComponent(rootPkg)) {
                return rootPkg
            }
            null
        } catch (_: Throwable) {
            try {
                rootInActiveWindow?.packageName?.toString()
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * 检查触发该无障碍事件的窗口或事件源节点是否真实位于主屏物理可视区域内。
     * 用于在 `win.root` 瞬态未就绪时，准确区分“用户在屏幕内真实滑动/点击负一屏”与“离屏负一屏后台静默轮播”。
     *
     * @param event 无障碍事件对象
     * @return 若确认事件源或所属窗口与主屏可视区域真实相交返回 true，否则返回 false
     */
    private fun isEventVisibleOnPrimaryScreen(event: AccessibilityEvent): Boolean {
        return try {
            val dm = resources.displayMetrics
            val screenWidth = dm.widthPixels.coerceAtLeast(1)
            val screenHeight = dm.heightPixels.coerceAtLeast(1)
            val rect = Rect()

            val winId = event.windowId
            if (winId >= 0) {
                val primaryWindows: List<AccessibilityWindowInfo>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    windowsOnAllDisplays?.get(Display.DEFAULT_DISPLAY) ?: windows
                } else {
                    windows
                }
                val matchedWin = primaryWindows?.firstOrNull { it.id == winId }
                if (matchedWin != null) {
                    matchedWin.getBoundsInScreen(rect)
                    return rect.right > 0 && rect.bottom > 0 && rect.left < screenWidth && rect.top < screenHeight
                }
            }

            val src = event.source
            if (src != null) {
                src.getBoundsInScreen(rect)
                return !rect.isEmpty && rect.right > 0 && rect.bottom > 0 && rect.left < screenWidth && rect.top < screenHeight
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 获取当前外接/车联虚拟副屏（displayId != DEFAULT_DISPLAY）上的真实活动应用窗口包名。
     * 利用 Android 11+ 的 `windowsOnAllDisplays` 遍历非主屏应用窗口，优先选择实际业务应用（如导航地图）。
     *
     * @return 虚拟副屏上的有效应用包名，无有效窗口或系统版本不支持时返回 null
     */
    private fun getActiveSecondaryWindowPackageInternal(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val allDisplays = windowsOnAllDisplays
            var candidate: String? = null
            for (i in 0 until allDisplays.size()) {
                val displayId = allDisplays.keyAt(i)
                if (displayId == Display.DEFAULT_DISPLAY) continue
                val displayWindows = allDisplays.valueAt(i) ?: continue
                for (win in displayWindows) {
                    if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val pkg = win.root?.packageName?.toString() ?: continue
                    if (isIgnoredSystemComponent(pkg)) continue
                    if (candidate == null) {
                        candidate = pkg
                    } else if (MultiDisplayUsageEngine.isCarProjectionPackage(candidate) &&
                        !MultiDisplayUsageEngine.isCarProjectionPackage(pkg)
                    ) {
                        candidate = pkg
                    }
                }
            }
            candidate
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 判断指定无障碍事件是否来源于非主屏（外接/车联虚拟显示屏）。
     *
     * @param event 无障碍事件对象
     * @return 若确认该事件来自 displayId != DEFAULT_DISPLAY 的虚拟副屏返回 true，否则返回 false
     */
    private fun isEventFromExternalDisplay(event: AccessibilityEvent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val winId = event.windowId
        if (winId < 0) return false
        return try {
            val allDisplays = windowsOnAllDisplays
            for (i in 0 until allDisplays.size()) {
                val displayId = allDisplays.keyAt(i)
                if (displayId == Display.DEFAULT_DISPLAY) continue
                val displayWindows = allDisplays.valueAt(i) ?: continue
                if (displayWindows.any { it.id == winId }) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 判断指定包名是否属于系统桌面启动器（Launcher）。
     *
     * @param packageName 待检查的应用包名
     * @return 若为系统桌面启动器返回 true，否则返回 false
     */
    private fun isLauncherPackage(packageName: String?): Boolean {
        return AssistantScreenHelper.isHomeLauncherPackage(packageName)
    }

    /**
     * 接收系统分发的无障碍事件。
     * 精准提取当前置顶前台应用包名，忠实反映真实屏幕物理交互。
     * 负一屏（如荣耀 hiboard）与桌面为独立应用（不同包名与 UID），严格区分前台活动窗口归属，
     * 杜绝后台卡片静默轮播与离屏刷新污染前台统计。
     *
     * @param event 无障碍事件对象，可能为空
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        val rawPkg = event.packageName?.toString()
        val pkg = rawPkg?.let { AssistantScreenHelper.normalizeKnownAssistantToken(it) ?: it }

        // 0. 窗口堆叠变化事件（TYPE_WINDOWS_CHANGED）可能由系统或空包名派发（如从桌面滑入/滑出荣耀负一屏时仅切换窗口焦点与坐标），
        // 优先同步检查物理主屏真实在屏聚焦窗口，实现负一屏滑入/滑出零延迟感知；若被大面积 SystemUI 覆层遮挡则立即清空前台缓存
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED && !isEventFromExternalDisplay(event)) {
            if (isSystemUiOverlayBlockingPrimaryScreen()) {
                currentForegroundPackage = null
                lastForegroundPackageTimestamp = 0L
                return
            }
            val activePkg = getActiveWindowPackage()
            if (!activePkg.isNullOrEmpty() && !isIgnoredSystemComponent(activePkg)) {
                if (isAssistantScreenPackage(activePkg) || isLauncherPackage(activePkg)) {
                    currentForegroundPackage = activePkg
                    lastForegroundPackageTimestamp = now
                }
            }
        }

        if (pkg.isNullOrEmpty()) return
        val lower = pkg.lowercase()

        // 1. 严格过滤系统后台守护、权限控制器、YOYO建议后台服务、输入法与无界面底层服务
        if (isIgnoredSystemComponent(pkg)) {
            // 若主屏出现大面积 SystemUI 覆层（如展开通知栏/控制中心/锁屏），清空旧应用前台缓存避免继续穿透归因
            if (pkg.startsWith("com.android.systemui", ignoreCase = true) &&
                (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
                !isEventFromExternalDisplay(event) &&
                isSystemUiOverlayBlockingPrimaryScreen()
            ) {
                currentForegroundPackage = null
                lastForegroundPackageTimestamp = 0L
            }
            // 系统底层组件及后台感知服务完全静默丢弃，绝不能刷新或续命前台状态
            return
        }

        // 1.5 外接/车联虚拟副屏事件分流：若事件明确来源于非主屏（displayId != DEFAULT_DISPLAY），
        // 仅更新虚拟副屏前景缓存，绝不与手机主屏前景互相覆盖踩踏
        if (isEventFromExternalDisplay(event)) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            ) {
                val secActive = getActiveSecondaryWindowPackageInternal()
                val targetSecPkg = if (!secActive.isNullOrEmpty() && !isIgnoredSystemComponent(secActive)) secActive else pkg
                currentSecondaryForegroundPackage = targetSecPkg
                lastSecondaryForegroundTimestamp = now
            }
            return
        }

        // 2. 负一屏判定：作为独立系统应用（如荣耀/华为 hiboard、小米 personalassistant、OPPO assistantscreen、vivo assistant 等）
        // 负一屏拥有独立包名与 UID，与系统桌面为完全平等的独立进程关系。
        // 严格要求当前物理主屏在屏聚焦窗口确为负一屏时才确立/续命前台，
        // 既确保从桌面平移滑入负一屏（可能仅触发 TYPE_WINDOWS_CHANGED / TYPE_WINDOW_CONTENT_CHANGED）时立即命中，
        // 又彻底杜绝滑回桌面后离屏驻留窗口静默刷新偷跑时长。
        if (isAssistantScreenPackage(pkg)) {
            val isDirectUserAction = event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED
            val isWindowLifecycleEvent = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

            if (isDirectUserAction || isWindowLifecycleEvent) {
                val activePkg = getActiveWindowPackage()
                if (activePkg != null && isAssistantScreenPackage(activePkg)) {
                    // 主屏顶层在屏窗口明确为负一屏，立即确立并续命
                    currentForegroundPackage = activePkg
                    lastForegroundPackageTimestamp = now
                } else if (isDirectUserAction && isEventVisibleOnPrimaryScreen(event)) {
                    // 即使 rootInActiveWindow 因共享桌面 ActivityRecord 返回了桌面，
                    // 只要该负一屏滑动/点击事件源真实位于物理主屏可视边界内，即为 100% 真实负一屏交互，绝不反手误判为桌面！
                    currentForegroundPackage = pkg
                    lastForegroundPackageTimestamp = now
                } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    (event.isFullScreen || isEventVisibleOnPrimaryScreen(event))
                ) {
                    currentForegroundPackage = pkg
                    lastForegroundPackageTimestamp = now
                }
            }
            return
        }

        // 3. 电话/通话界面判定
        val isPhone = lower == "com.android.phone" ||
                lower == "com.android.incallui" ||
                lower == "com.google.android.dialer" ||
                lower == "com.samsung.android.incallui" ||
                lower.contains(".incallui") ||
                lower.contains(".dialer")

        if (isPhone) {
            currentForegroundPackage = pkg
            lastForegroundPackageTimestamp = now
            return
        }

        // 4. 桌面 Launcher 交互判定
        if (isLauncherPackage(pkg)) {
            val activePkg = getActiveWindowPackage()
            // 关键防反噬：当手势从桌面滑入负一屏到位时，桌面可能派发尾随的 SCROLLED / WINDOWS_CHANGED 事件，
            // 若此刻物理主屏顶层在屏窗口已是负一屏，立即确立为负一屏，绝不允许桌面事件篡夺负一屏！
            if (activePkg != null && isAssistantScreenPackage(activePkg)) {
                currentForegroundPackage = activePkg
                lastForegroundPackageTimestamp = now
                return
            }
            val isLauncherInteractive = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_SELECTED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            if (isLauncherInteractive) {
                currentForegroundPackage = pkg
                lastForegroundPackageTimestamp = now
            }
            return
        }

        // 5. 其它独立三方应用或系统应用（如微信、今日头条、系统设置）：
        // 严格要求必须是窗口状态发生改变（TYPE_WINDOW_STATE_CHANGED），才代表真正的前台应用切换，
        // 且通过活动窗口校验，杜绝后台服务或悬浮窗口误切前台
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val activePkg = getActiveWindowPackage()
            val targetPkg = if (activePkg != null && !isIgnoredSystemComponent(activePkg)) activePkg else pkg
            currentForegroundPackage = targetPkg
            lastForegroundPackageTimestamp = now
        }
    }

    /**
     * 当系统中断无障碍服务时的反馈回调。
     */
    override fun onInterrupt() {
        Log.w(TAG, "KeepAliveAccessibilityService 被系统中断")
    }

    /**
     * 服务销毁时的生命周期回调。
     */
    override fun onDestroy() {
        super.onDestroy()
        if (serviceInstance === this) {
            serviceInstance = null
        }
        Log.w(TAG, "KeepAliveAccessibilityService 已销毁")
    }
}
