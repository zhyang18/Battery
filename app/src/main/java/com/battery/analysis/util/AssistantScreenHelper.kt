package com.battery.analysis.util

/**
 * 负一屏（Assistant Screen）与系统桌面（Home Launcher）统一识别及窗口焦点解析工具。
 *
 * <p>集中收敛各 OEM（荣耀/华为、小米/澎湃、OPPO/一加/真我、vivo/iQOO、三星、魅族等）的
 * 负一屏真实前台窗口包名判定、无斜杠窗口标题还原、多显示屏 `dumpsys window displays` 主屏焦点解析，
 * 以及高精度桌面启动器识别规则，彻底消除分散硬编码与误判。
 */
object AssistantScreenHelper {

    /**
     * 各大 OEM 真实负一屏前台界面主包名列表。
     * 用于窗口标题前缀还原（例如将荣耀 `com.hihonor.hiboard.Workspace` 精准还原为 `com.hihonor.hiboard`）。
     */
    private val KNOWN_ASSISTANT_PACKAGES = listOf(
        "com.hihonor.hiboard",
        "com.huawei.hiboard",
        "com.miui.personalassistant",
        "com.coloros.assistantscreen",
        "com.oplus.assistantscreen",
        "com.heytap.assistantscreen",
        "com.vivo.assistant",
        "com.iqoo.assistant",
        "com.samsung.android.app.spage",
        "com.meizu.flyme.launcher.minus"
    )

    /**
     * 明确属于后台感知/桌面卡片/智慧建议引擎、绝不可被误判为负一屏前台全屏界面的包名集合。
     */
    private val IGNORED_ASSISTANT_BACKDROP_PACKAGES = setOf(
        "com.hihonor.intelligent",
        "com.huawei.intelligent",
        "com.honor.yoyocards",
        "com.honor.yoyoappsug"
    )

    /**
     * 常见系统桌面启动器精确包名集合（用于未携带 PackageManager 查询集合时的可靠兜底）。
     */
    private val KNOWN_HOME_LAUNCHER_PACKAGES = setOf(
        "com.hihonor.android.launcher",
        "com.huawei.android.launcher",
        "com.miui.home",
        "com.oppo.launcher",
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
        "com.bbk.launcher2",
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.oneplus.launcher",
        "com.meizu.flyme.launcher",
        "com.transsion.hilauncher",
        "com.zui.launcher",
        "com.realme.launcher",
        "com.teslacoilsw.launcher",
        "com.microsoft.launcher"
    )

    private val DISPLAY_HEADER_REGEX = Regex("""Display(?::\s*mDisplayId=|\s*#)(\d+)""")
    private val WINDOW_TOKEN_REGEX = Regex("""Window\{[^}]*\bu\d+\s+([^}\s]+)""")
    private val SLASH_PKG_REGEX = Regex("""([a-zA-Z0-9._-]+)/""")

    /**
     * 判断指定包名是否属于各 OEM 真实负一屏前台交互界面主组件。
     *
     * <p>严格排除 YOYO 建议/卡片/智慧感知等常驻后台引擎，也排除带有 `assistant` 字样但非负一屏的系统工具
     * （如 `com.hihonor.pcassistant`、`com.hihonor.recordassistant`、`com.hihonor.gameassistant` 等）。
     *
     * @param packageName 待判断的应用包名或窗口规范化名称
     * @return 若属于真实负一屏前台主包名返回 true，否则返回 false
     */
    fun isAssistantScreenPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val lower = packageName.trim().lowercase()
        if (lower in IGNORED_ASSISTANT_BACKDROP_PACKAGES) return false

        if (KNOWN_ASSISTANT_PACKAGES.any { lower == it }) return true
        return lower.endsWith(".hiboard") ||
                lower.contains(".hiboard.") ||
                lower.endsWith(".personalassistant") ||
                lower.contains(".personalassistant.") ||
                lower.endsWith(".assistantscreen") ||
                lower.contains(".assistantscreen.")
    }

    /**
     * 判断指定包名是否属于需要忽略的负一屏周边后台感知/卡片建议服务（如 YOYO 建议与桌面卡片服务）。
     *
     * @param packageName 待判断的应用包名
     * @return 若为需静默忽略的后台感知/卡片组件返回 true，否则返回 false
     */
    fun isIgnoredAssistantBackdropPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim().lowercase() in IGNORED_ASSISTANT_BACKDROP_PACKAGES
    }

    /**
     * 为负一屏应用解析统一且用户友好的展示名称。
     *
     * <p>针对荣耀/华为 `hiboard` 统一展示为“负一屏”，避免不同代码路径分别显示系统原始标签与自定义名称造成割裂。
     *
     * @param packageName 应用包名
     * @param rawLabel PackageManager 读取到的原始应用标签（可为 null）
     * @return 规范化后的展示名称
     */
    fun resolveDisplayName(packageName: String, rawLabel: String?): String {
        val lower = packageName.trim().lowercase()
        return when (lower) {
            "com.hihonor.hiboard", "com.huawei.hiboard" -> "负一屏"
            else -> rawLabel?.takeIf { it.isNotBlank() } ?: packageName.substringAfterLast('.')
        }
    }

    /**
     * 将已知负一屏窗口标题（可能不含 `/` 且附带内部窗口类名后缀）规范化还原为真实包名。
     *
     * <p>例如：荣耀 MagicOS 10 上 `mCurrentFocus` 输出 `com.hihonor.hiboard.Workspace`，
     * 本方法将其精准还原为真实安装的应用包名 `com.hihonor.hiboard`。
     *
     * @param rawToken 从 WindowManager 窗口描述提取出的原始窗口标识
     * @return 命中已知负一屏前缀时返回规范真实包名，未命中时返回 null
     */
    fun normalizeKnownAssistantToken(rawToken: String?): String? {
        if (rawToken.isNullOrBlank()) return null
        val trimmed = rawToken.trim().trimEnd('}', ':', ',')
        val lower = trimmed.lowercase()
        for (knownPkg in KNOWN_ASSISTANT_PACKAGES) {
            if (lower == knownPkg || lower.startsWith("$knownPkg.") || lower.startsWith("$knownPkg/")) {
                return knownPkg
            }
        }
        return null
    }

    /**
     * 从单行 `dumpsys window` 焦点描述（如 `mCurrentFocus=Window{...}` 或 `mTopFullscreenOpaqueWindowState=Window{...}`）
     * 中精准提取真实应用包名。
     *
     * <p>同时兼容标准 `pkg/activity` 格式与无斜杠窗口标题格式（如荣耀负一屏 `Window{dc05b5 u0 com.hihonor.hiboard.Workspace}`）。
     *
     * @param line 单行 WindowManager 文本
     * @return 提取并规范化后的真实应用包名；若该行为 null、状态栏/非应用窗口或无法解析则返回 null
     */
    fun extractPackageFromWindowLine(line: String?): String? {
        if (line.isNullOrBlank()) return null
        val trimmed = line.trim()
        if (trimmed.endsWith("=null") || trimmed.contains("=null ")) return null

        val windowMatch = WINDOW_TOKEN_REGEX.find(trimmed)
        if (windowMatch != null) {
            val token = windowMatch.groupValues[1].trim().trimEnd('}', ':', ',')
            if (token.isEmpty()) return null

            // 1. 优先匹配已知负一屏窗口标题前缀（解决无斜杠且带 .Workspace 等后缀的 OEM 窗口名）
            normalizeKnownAssistantToken(token)?.let { return it }

            // 2. 标准 "packageName/className" 格式
            val slashIdx = token.indexOf('/')
            if (slashIdx > 0) {
                val pkg = token.substring(0, slashIdx)
                return normalizeKnownAssistantToken(pkg) ?: pkg.takeIf { isPlausiblePackageName(it) }
            }

            // 3. 无斜杠窗口名：若形如 "com.foo.bar.WindowTitle"（末段首字母大写且前段为有效包名），剥离窗口类名后缀
            if (isPlausiblePackageName(token)) {
                val lastDot = token.lastIndexOf('.')
                if (lastDot > 0 && lastDot < token.length - 1) {
                    val suffix = token.substring(lastDot + 1)
                    val prefix = token.substring(0, lastDot)
                    if (suffix.first().isUpperCase() && isPlausiblePackageName(prefix)) {
                        return prefix
                    }
                }
                return token
            }
            return null
        }

        // 兜底：兼容非标准 Window{} 文本但包含 "pkg/cls" 的场景
        val slashMatch = SLASH_PKG_REGEX.find(trimmed)
        val fallbackPkg = slashMatch?.groupValues?.getOrNull(1)
        if (!fallbackPkg.isNullOrEmpty()) {
            return normalizeKnownAssistantToken(fallbackPkg) ?: fallbackPkg.takeIf { isPlausiblePackageName(it) }
        }
        return null
    }

    /**
     * 解析 `dumpsys window displays`（或 `dumpsys window`）输出，精准提取指定物理/逻辑显示屏上的真实焦点应用包名。
     *
     * <p>专门解决多 Display 设备（如荣耀 MagicOS 10 中 `Display: mDisplayId=31` 排在 `Display: mDisplayId=0` 之前且
     * 其 `mCurrentFocus=null`）导致传统 `grep mCurrentFocus | head -n 1` 抓空失效的问题。
     *
     * @param dumpText `dumpsys window displays` 或 `dumpsys window` 原始文本输出
     * @param targetDisplayId 目标显示屏 ID（默认 0，即手机物理主屏）
     * @return 目标显示屏当前获得真实输入焦点的应用包名；无有效焦点时返回 null
     */
    fun parseDisplayFocusFromDumpsysWindow(dumpText: String?, targetDisplayId: Int = 0): String? {
        if (dumpText.isNullOrBlank()) return null

        var hasDisplaySections = false
        var currentDisplayId: Int? = null
        var targetCurrentFocusPkg: String? = null
        var targetTopOpaquePkg: String? = null
        var fallbackCurrentFocusPkg: String? = null
        var fallbackTopOpaquePkg: String? = null

        for (rawLine in dumpText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            val displayMatch = DISPLAY_HEADER_REGEX.find(line)
            if (displayMatch != null) {
                hasDisplaySections = true
                currentDisplayId = displayMatch.groupValues[1].toIntOrNull()
                continue
            }

            if (line.startsWith("mCurrentFocus=") || line.startsWith("mFocusedWindow=")) {
                val pkg = extractPackageFromWindowLine(line)
                if (!pkg.isNullOrEmpty()) {
                    if (currentDisplayId == targetDisplayId && targetCurrentFocusPkg == null) {
                        targetCurrentFocusPkg = pkg
                    }
                    if (fallbackCurrentFocusPkg == null) {
                        fallbackCurrentFocusPkg = pkg
                    }
                }
            } else if (line.startsWith("mTopFullscreenOpaqueWindowState=")) {
                val pkg = extractPackageFromWindowLine(line)
                if (!pkg.isNullOrEmpty()) {
                    if (currentDisplayId == targetDisplayId && targetTopOpaquePkg == null) {
                        targetTopOpaquePkg = pkg
                    }
                    if (fallbackTopOpaquePkg == null) {
                        fallbackTopOpaquePkg = pkg
                    }
                }
            }
        }

        if (hasDisplaySections) {
            return targetCurrentFocusPkg ?: targetTopOpaquePkg
        }
        return fallbackCurrentFocusPkg ?: fallbackTopOpaquePkg
    }

    /**
     * 高精度判断指定包名是否属于系统桌面启动器（Home Launcher）。
     *
     * <p>优先依据 PackageManager 解析的 `CATEGORY_HOME` 默认及候选桌面包名集合；
     * 在兜底规则中彻底移除宽泛的 `contains("home")`，避免将智能家居/汽车之家/浏览器主页等普通应用
     * （如 `com.xiaomi.smarthome`、`com.cubic.autohome`、`com.hihonor.magichome`）误判为桌面启动器。
     *
     * @param packageName 目标应用包名
     * @param resolvedHomePackages 通过 `Intent.CATEGORY_HOME` 解析出的真实桌面包名集合（可选）
     * @param defaultHomePackage 当前生效的默认桌面包名（可选）
     * @return 若确认为系统桌面启动器返回 true，否则返回 false
     */
    fun isHomeLauncherPackage(
        packageName: String?,
        resolvedHomePackages: Set<String> = emptySet(),
        defaultHomePackage: String? = null
    ): Boolean {
        if (packageName.isNullOrBlank()) return false
        val trimmed = packageName.trim()
        if (!defaultHomePackage.isNullOrBlank() && defaultHomePackage.equals(trimmed, ignoreCase = true)) {
            return true
        }
        if (resolvedHomePackages.any { it.equals(trimmed, ignoreCase = true) }) {
            return true
        }
        val lower = trimmed.lowercase()
        if (lower in KNOWN_HOME_LAUNCHER_PACKAGES) return true
        // 排除非桌面的办公/游戏/辅助启动器组件
        if (lower.contains("officelauncher") || lower.contains("gamelauncher")) return false
        return lower.endsWith(".launcher") ||
                lower.endsWith(".launcher2") ||
                lower.endsWith(".launcher3") ||
                lower.contains(".launcher.") ||
                lower.contains("nexuslauncher") ||
                lower.contains("trebuchet") ||
                lower.contains("quickstep")
    }

    /**
     * 校验字符串是否具备 Android 合法包名的基本结构特征（含点分多段且仅由包名合法字符构成）。
     *
     * @param candidate 待校验字符串
     * @return 若符合基本包名形态返回 true，否则返回 false
     */
    private fun isPlausiblePackageName(candidate: String): Boolean {
        if (!candidate.contains('.')) return false
        if (candidate.startsWith('.') || candidate.endsWith('.')) return false
        return candidate.all { ch ->
            ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-'
        }
    }
}
