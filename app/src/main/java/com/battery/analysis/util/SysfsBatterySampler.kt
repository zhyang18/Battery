package com.battery.analysis.util

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.util.Log
import rikka.shizuku.Shizuku
import java.io.File

/**
 * Linux 内核底层电源节点 (sysfs) 硬件直读采样器。
 *
 * 架构，优先通过 C/C++ JNI 直读
 * /sys/class/power_supply/battery/current_now、voltage_now 等节点，
 * 支持三级降级：JNI → 直接文件读取 → Shizuku Shell 通道。
 * 全面优化：已验证可用的路径会被缓存，Shizuku 可用性每 5 秒重新检查一次，
 * 彻底绕过 Android Framework 低通平滑滤波，实现瞬时真实功耗。
 */
object SysfsBatterySampler {

    private const val TAG = "SysfsSampler"

    /** JNI 动态库是否成功加载 */
    @Volatile
    private var jniLoaded: Boolean = false

    /** JNI 底层节点文件描述符缓存是否已完成初始化 */
    @Volatile
    private var jniInitialized: Boolean = false

    /**
     * 已验证可用的电流 sysfs 节点路径缓存。
     * 一旦发现某路径可读，后续直接用该路径，不再遍历所有候选。
     */
    @Volatile
    private var cachedCurrentPath: String? = null

    /**
     * 已验证可用的电压 sysfs 节点路径缓存。
     */
    @Volatile
    private var cachedVoltagePath: String? = null

    /**
     * 已验证可用的温度 sysfs 节点路径缓存。
     */
    @Volatile
    private var cachedTempPath: String? = null

    /**
     * Shizuku 上次可用性检测时间戳（毫秒），避免每次采样都 pingBinder。
     */
    @Volatile
    private var shizukuCheckedAt: Long = 0L

    /**
     * 上次 Shizuku 可用性检测结果缓存。
     */
    @Volatile
    private var shizukuAvailable: Boolean = false

    /** Shizuku 可用性缓存有效期：5 秒 */
    private const val SHIZUKU_CACHE_MS = 5_000L

    /** Shizuku 进程 fork 采样最小冷却间隔（3 秒），彻底杜绝秒级循环高频 fork 进程唤醒 CPU */
    private const val SHIZUKU_SAMPLE_COOLDOWN_MS = 3_000L

    /** Shizuku 采样失败最大退避冷却间隔（60 秒），防止异常节点下持续高频唤醒 */
    private const val SHIZUKU_SAMPLE_MAX_COOLDOWN_MS = 60_000L

    /** Shizuku 连续采样失败计数器，用于指数退避 */
    @Volatile
    private var shizukuFailCount: Int = 0

    /** 上次执行 Shizuku 进程 fork 采样的时间戳（毫秒） */
    @Volatile
    private var lastShizukuSampleTime: Long = 0L

    /** Shizuku 采样结果缓存，在冷却期内复用以降低系统能耗 */
    @Volatile
    private var cachedShizukuSample: HardwareSample? = null

    /** 直接读取系统底层文件通道在全部候选路径均无权限时的重试熔断间隔（30 秒），避免高频重复抛出异常 */
    private const val DIRECT_FILES_RETRY_INTERVAL_MS = 30_000L

    /** 下一次允许重新执行底层文件全量扫描的时间戳（毫秒） */
    @Volatile
    private var directFilesUnreadableUntil: Long = 0L

    /** Shizuku 路径探查失败后的熔断重试冷却间隔（60 秒），杜绝高频重复 fork 探测进程 */
    private const val SHIZUKU_PROBE_RETRY_INTERVAL_MS = 60_000L

    /** 下一次允许重新执行 Shizuku 节点路径扫描的时间戳（毫秒） */
    @Volatile
    private var shizukuProbeUnreadableUntil: Long = 0L

    /** 静态缓存的 Shizuku.newProcess 反射 Method 引用，消除每秒反射查找开销 */
    @Volatile
    private var cachedNewProcessMethod: java.lang.reflect.Method? = null

    /** 是否已尝试查找并初始化 newProcess 反射 Method 引用 */
    @Volatile
    private var hasCheckedNewProcessMethod: Boolean = false

    /**
     * 获取或初始化已缓存的 Shizuku.newProcess 反射 Method 对象。
     *
     * @return 成功解析出的 Method 实例，若反射失败则返回 null
     */
    private fun getNewProcessMethod(): java.lang.reflect.Method? {
        if (hasCheckedNewProcessMethod) return cachedNewProcessMethod
        return synchronized(this) {
            if (hasCheckedNewProcessMethod) return cachedNewProcessMethod
            try {
                cachedNewProcessMethod = Shizuku::class.java.getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java
                ).apply { isAccessible = true }
            } catch (_: Throwable) {
                cachedNewProcessMethod = null
            }
            hasCheckedNewProcessMethod = true
            cachedNewProcessMethod
        }
    }

    /** 上次采样获取到的库仑计真实电荷量（毫安时 mAh，已完成量纲规范化） */
    @Volatile
    private var lastCoulombChargeMah: Float = 0f

    /** 上次记录库仑计真实电荷量的时间戳（SystemClock.elapsedRealtime 毫秒） */
    @Volatile
    private var lastCoulombTimestampMs: Long = 0L

    /** 非充电（放电）状态下观测到的 sysfs 电流符号极性，用于识别 Linux 标准“-充/+放”内核节点 */
    @Volatile
    private var observedSysfsDischargePolarity: com.battery.analysis.model.CurrentPolarity =
        com.battery.analysis.model.CurrentPolarity.UNKNOWN

    /**
     * 基于底层硬件库仑计真实剩余电荷量 [BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER]，
     * 结合前后时间微元通过差分公式推算真实瞬时物理电流（毫安 mA）。
     * 先经由 [BatteryUnitNormalizer.normalizeChargeCounterToMah] 统一转换量纲，兼容 uAh / 0.1uAh / mAh。
     *
     * @param bm 系统底层 BatteryManager 服务
     * @return 推算出的真实瞬时电流（毫安 mA），若差分条件未就绪或未发生电荷流动则返回 null
     */
    private fun calculateCurrentFromChargeCounter(bm: BatteryManager): Float? {
        val rawCounter = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).toLong()
        if (rawCounter <= 0L || rawCounter == Int.MIN_VALUE.toLong()) return null
        val levelProp = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val levelOpt = if (levelProp in 0..100) levelProp else null
        val chargeMah = BatteryUnitNormalizer.normalizeChargeCounterToMah(rawCounter, levelOpt)
        if (chargeMah <= 0f) return null

        val now = android.os.SystemClock.elapsedRealtime()
        val prevMah = lastCoulombChargeMah
        val prevTime = lastCoulombTimestampMs

        if (prevTime <= 0L || prevMah <= 0f) {
            lastCoulombChargeMah = chargeMah
            lastCoulombTimestampMs = now
            return null
        }

        val deltaMah = Math.abs(chargeMah - prevMah)
        if (deltaMah <= 0f) {
            // 电荷尚未发生离散步进，保持 prevTime 记录步进起始时间
            return null
        }

        // 仅在电荷量真实发生跳变时更新基准时间与电荷量
        val dtMs = now - prevTime
        lastCoulombChargeMah = chargeMah
        lastCoulombTimestampMs = now

        // 步进周期在有效合理窗口（3秒 ~ 5分钟）内推算真实物理平均电流，不设置虚假上限钳位
        if (dtMs in 3_000L..300_000L) {
            val ma = (deltaMah * 3_600_000f) / dtMs
            if (ma.isFinite() && ma >= 1f) {
                return ma
            }
        }
        return null
    }

    /** 所有已知的电流节点候选路径（按常见设备及国产厂商专用节点优先级排序） */
    private val CURRENT_PATHS = listOf(
        "/sys/class/power_supply/battery/current_now",
        "/sys/class/power_supply/Battery/current_now",
        "/sys/class/power_supply/bms/current_now",
        "/sys/class/power_supply/battery_gauge/current_now",
        "/sys/class/power_supply/bq27z561-0/current_now",
        "/sys/class/power_supply/sc8545-standalone/current_now",
        "/sys/class/power_supply/qcom-battery/current_now",
        "/sys/class/power_supply/battery/current_avg",
        "/sys/class/power_supply/Battery/current_avg",
        "/sys/class/power_supply/battery/batt_current",
        "/sys/class/power_supply/parallel/current_now",
        "/sys/class/power_supply/main/current_now",
        "/sys/class/power_supply/bk_battery/current_now",
        "/sys/class/power_supply/mtk-gauge/current_now",
        "/sys/class/power_supply/mtk_gauge/current_now",
        "/sys/class/power_supply/mtk-battery/current_now",
        "/sys/class/power_supply/mtk_battery/current_now",
        "/sys/class/power_supply/battery/hw_current_now",
        "/sys/class/power_supply/Battery/hw_current_now",
        "/sys/class/power_supply/battery/fg_current",
        "/sys/class/power_supply/battery/current_meas",
        "/sys/class/power_supply/primary_battery/current_now"
    )

    /** 所有已知的电压节点候选路径 */
    private val VOLTAGE_PATHS = listOf(
        "/sys/class/power_supply/battery/voltage_now",
        "/sys/class/power_supply/Battery/voltage_now",
        "/sys/class/power_supply/bms/voltage_now",
        "/sys/class/power_supply/battery_gauge/voltage_now",
        "/sys/class/power_supply/bq27z561-0/voltage_now",
        "/sys/class/power_supply/sc8545-standalone/voltage_now",
        "/sys/class/power_supply/qcom-battery/voltage_now",
        "/sys/class/power_supply/battery/batt_vol",
        "/sys/class/power_supply/battery/voltage_avg",
        "/sys/class/power_supply/main/voltage_now",
        "/sys/class/power_supply/parallel/voltage_now",
        "/sys/class/power_supply/bk_battery/voltage_now",
        "/sys/class/power_supply/mtk-gauge/voltage_now",
        "/sys/class/power_supply/mtk_gauge/voltage_now",
        "/sys/class/power_supply/primary_battery/voltage_now"
    )

    /** 所有已知的温度节点候选路径 */
    private val TEMP_PATHS = listOf(
        "/sys/class/power_supply/battery/temp",
        "/sys/class/power_supply/Battery/temp",
        "/sys/class/power_supply/bms/temp",
        "/sys/class/power_supply/battery_gauge/temp",
        "/sys/class/power_supply/bq27z561-0/temp",
        "/sys/class/power_supply/sc8545-standalone/temp",
        "/sys/class/power_supply/qcom-battery/temp"
    )

    /** 所有已知的状态节点候选路径 */
    private val STATUS_PATHS = listOf(
        "/sys/class/power_supply/battery/status",
        "/sys/class/power_supply/Battery/status",
        "/sys/class/power_supply/bms/status",
        "/sys/class/power_supply/battery_gauge/status",
        "/sys/class/power_supply/qcom-battery/status"
    )

    /** USB 输入端口电压传感器候选 sysfs 路径列表 */
    private val USB_VOLTAGE_PATHS = listOf(
        "/sys/class/power_supply/usb/voltage_now",
        "/sys/class/power_supply/usb/voltage_max",
        "/sys/class/power_supply/main/voltage_now",
        "/sys/class/power_supply/charger/voltage_now",
        "/sys/class/power_supply/tcpm-source-psy-0/voltage_now"
    )

    /** USB 输入端口电流传感器候选 sysfs 路径列表 */
    private val USB_CURRENT_PATHS = listOf(
        "/sys/class/power_supply/usb/current_now",
        "/sys/class/power_supply/usb/input_current_now",
        "/sys/class/power_supply/main/current_now",
        "/sys/class/power_supply/charger/current_now",
        "/sys/class/power_supply/tcpm-source-psy-0/current_now"
    )

    /**
     * 尝试读取硬件 USB 充电输入端口的真实物理功率（单位：瓦特 W）。
     * 依次探测常见 Linux 内核充电芯片暴露的 USB 供电硬件传感器节点（电压与输入电流），
     * 仅当硬件真实暴露有效物理节点时如实计算并返回真实功率；
     * 若未插入充电器、节点不存在或无法直接获取真实读数时，如实返回 null，严禁假数据或人工经验能效折算。
     *
     * @return 硬件 USB 端口真实物理输入功率（单位：W），无法直接获取时返回 null
     */
    fun getUsbInputPowerWatts(): Float? {
        var volt: Float? = null
        for (path in USB_VOLTAGE_PATHS) {
            val v = tryReadVoltageFile(path)
            if (v != null && v >= 4.0f) {
                volt = v
                break
            }
        }
        if (volt == null) return null

        var currentMa: Float? = null
        for (path in USB_CURRENT_PATHS) {
            val c = tryReadCurrentFile(path)
            if (c != null && c > 0f) {
                currentMa = c
                break
            }
        }
        if (currentMa == null) return null

        val power = (volt * currentMa) / 1000f
        return if (power > 0.05f) power else null
    }

    /**
     * 已验证可用的状态 sysfs 节点路径缓存。
     */
    @Volatile
    private var cachedStatusPath: String? = null

    init {
        try {
            System.loadLibrary("battery_sampler")
            jniLoaded = true
            jniInitialized = (nativeInit() == 1)
            Log.i(TAG, "JNI 加载成功，nativeInit=${if (jniInitialized) "节点已就绪" else "节点不可访问（将降级）"}")
        } catch (e: Throwable) {
            jniLoaded = false
            jniInitialized = false
            Log.w(TAG, "JNI 加载失败（将降级至文件/Shizuku 通道）: ${e.message}")
        }
    }

    /**
     * JNI 原生方法：初始化底层节点文件描述符缓存。
     *
     * @return 1 表示成功打开至少一个关键节点，0 表示初始化失败
     */
    @JvmStatic
    external fun nativeInit(): Int

    /**
     * JNI 原生方法：从底层节点直接读取当前瞬时电压（微伏 uV 或毫伏 mV）。
     *
     * @return 瞬时电压原始数值，0 表示不可用
     */
    @JvmStatic
    external fun nativeGetVoltage(): Long

    /**
     * JNI 原生方法：从底层节点直接读取当前瞬时放电电流（微安 uA 或毫安 mA）。
     *
     * @return 瞬时放电电流原始数值（带符号），0 表示不可用
     */
    @JvmStatic
    external fun nativeGetCurrent(): Long

    /**
     * JNI 原生方法：从底层节点直接读取当前电池剩余容量百分比。
     *
     * @return 电池容量百分比 (0-100)，0 表示不可用
     */
    @JvmStatic
    external fun nativeGetCapacity(): Int

    /**
     * JNI 原生方法：从底层节点直接读取当前电池充放电状态 ASCII 字符。
     *
     * @return 状态字符 ASCII 码，0 表示不可用
     */
    @JvmStatic
    external fun nativeGetStatus(): Int

    /**
     * JNI 原生方法：从底层节点直接读取当前瞬时电池温度（通常为十分之一摄氏度）。
     *
     * @return 电池温度原始数值，0 表示不可用
     */
    @JvmStatic
    external fun nativeGetTemp(): Int

    /**
     * 瞬时硬件采样物理指标数据类。
     *
     * @property currentMa 瞬时电流（毫安 mA，充电正向，净放电为负值）
     * @property voltageVolts 瞬时电压（伏特 V）
     * @property powerWatts 瞬时物理功率（瓦特 W，充电正向，净放电为负值）
     * @property temperatureCelsius 瞬时电池温度（摄氏度 ℃），可为 null
     */
    data class HardwareSample(
        val currentMa: Float,
        val voltageVolts: Float,
        val powerWatts: Float,
        val temperatureCelsius: Float? = null,
        val rawCurrentUa: Int? = null,
        val rawCurrentAvgUa: Int? = null,
        val currentSource: com.battery.analysis.model.CurrentSource = com.battery.analysis.model.CurrentSource.UNKNOWN,
        val currentPolarity: com.battery.analysis.model.CurrentPolarity = com.battery.analysis.model.CurrentPolarity.UNKNOWN,
        val isNetDischarging: Boolean = true,
        val chargeCounterUah: Long? = null
    )

    /**
     * 从 Linux 底层节点直接采样当前瞬时硬件物理指标（通用方法，支持充电与放电场景）。
     *
     * 依次尝试：JNI 原生缓存直读 → 直接文件读取 → Shizuku Shell 特权通道；
     * 若均受权限限制，自动回退至系统 [BatteryManager] 软件滤波值（最终兜底）。
     *
     * 充电场景下：
     * 若硬件底层识别为净放电（例如 `status` 节点为 Discharging / Not charging，或电流上报为负值），
     * 保持真实的物理方向，返回负向功率（如 -12.3W）与负向电流，供图表在 0W 基准线下方绘制，
     * 杜绝将重载/弱充时的放电尖峰错误统计为正向充电峰值功率。
     *
     * @param context 应用程序上下文（用于 BatteryManager 回退）
     * @param isCharging 是否处于充电连接状态
     * @param fallbackVoltageVolts 广播提供的备用电压（伏特 V）
     * @param fallbackTempCelsius 广播提供的备用温度（摄氏度 ℃）
     * @return 包含电流、电压、功率与温度的硬件采样实体，若无法获取则返回 null
     */
    /**
     * 从 Linux 底层节点或 Android Health HAL 直接采样当前瞬时硬件物理指标（通用方法，支持充电与放电场景）。
     *
     * 优化能效阶梯策略（极致低功耗设计）：
     * 1. 优先尝试 JNI 原生缓存直读（微秒级，0 IPC，0 fork）；
     * 2. 尝试 App 内部直接文件流读取（若权限允许，0 IPC，0 fork）；
     * 3. 优先通过 Android Health HAL 原生硬件寄存器直读（BatteryManager.BATTERY_PROPERTY_CURRENT_NOW，微秒级，0 进程 fork）；
     * 4. 仅在上述通道均无法获取时，尝试 Shizuku Shell 批量通道（带 3000ms 冷却保护，彻底杜绝秒级高频 fork 进程）；
     * 5. 若均无法获取则如实返回 null。
     *
     * 充电场景下：
     * 若硬件底层识别为净放电（例如 `status` 节点为 Discharging / Not charging，或电流上报为负值），
     * 保持真实的物理方向，返回负向功率（如 -12.3W）与负向电流，供图表在 0W 基准线下方绘制，
     * 杜绝将重载/弱充时的放电尖峰错误统计为正向充电峰值功率。
     *
     * @param context 应用程序上下文
     * @param isCharging 是否处于充电连接状态
     * @param fallbackVoltageVolts 广播提供的备用电压（伏特 V）
     * @param fallbackTempCelsius 广播提供的备用温度（摄氏度 ℃）
     * @return 包含电流、电压、功率与温度的硬件采样实体，若无法获取则返回 null
     */
    /**
     * 从 Linux 底层节点或 Android Health HAL 直接采样当前瞬时硬件物理指标（通用方法，支持充电与放电场景）。
     *
     * 优化能效阶梯策略（极致低功耗设计）：
     * 1. 优先尝试 JNI 原生缓存直读（微秒级，0 IPC，0 fork）；
     * 2. 尝试 App 内部直接文件流读取（若权限允许，0 IPC，0 fork）；
     * 3. 优先通过 Android Health HAL 原生硬件寄存器直读（BatteryManager.BATTERY_PROPERTY_CURRENT_NOW，微秒级，0 进程 fork）；
     * 4. 仅在前序低开销通道均无法获取时，尝试 Shizuku Shell 受控批量通道（带 3000ms 冷却保护与 60 秒路径探测熔断，彻底杜绝循环 fork 进程）；
     * 5. 若均无法获取则如实返回 null，绝不捏造假数据或保底脏数据。
     *
     * 充电场景下：
     * 若硬件底层识别为净放电（例如 `status` 节点为 Discharging / Not charging，或电流上报为负值），
     * 保持真实的物理方向，返回负向功率（如 -12.3W）与负向电流，供图表在 0W 基准线下方绘制，
     * 杜绝将重载/弱充时的放电尖峰错误统计为正向充电峰值功率。
     *
     * @param context 应用程序上下文
     * @param isCharging 是否处于充电连接状态
     * @param fallbackVoltageVolts 广播提供的备用电压（伏特 V）
     * @param fallbackTempCelsius 广播提供的备用温度（摄氏度 ℃）
     * @param allowProcessFork 是否允许在所有低开销通道均未命中时降级使用 Shizuku 进程 Fork（亮屏高频 1 秒循环必须为 false，杜绝拉高 CPU 频率；息屏采样为 true）
     * @return 包含电流、电压、功率与温度的硬件采样实体，若无法获取则返回 null
     */
    fun sampleHardwareBattery(
        context: Context,
        isCharging: Boolean,
        fallbackVoltageVolts: Float? = null,
        fallbackTempCelsius: Float? = null,
        allowProcessFork: Boolean = true
    ): HardwareSample? {
        // 1. 优先尝试 JNI 原生缓存直读（微秒级，0 IPC，0 fork）
        if (jniLoaded) {
            try {
                if (!jniInitialized) {
                    jniInitialized = (nativeInit() == 1)
                }
                val rawCur = nativeGetCurrent()
                val rawVolt = nativeGetVoltage()
                val rawTemp = nativeGetTemp()
                val rawStatus = nativeGetStatus()
                if (rawCur != 0L && rawVolt > 0L) {
                    val rawCurMa = normalizeCurrentToMa(Math.abs(rawCur))
                    val curMa = com.battery.analysis.manager.CurrentCalibrationManager.applyCalibration(rawCurMa, context)
                    val voltV = normalizeVoltageToVolts(rawVolt)
                    val tempC = if (rawTemp != 0) (if (rawTemp >= 100 || rawTemp <= -100) rawTemp / 10f else rawTemp.toFloat()) else fallbackTempCelsius
                    val isDischargingStatus = rawStatus == 'D'.code || rawStatus == 'd'.code || rawStatus == 'N'.code || rawStatus == 'n'.code
                    val resolved = resolveSignedSampleValues(
                        context = context,
                        rawCurrent = rawCur,
                        isDischargingStatus = isDischargingStatus,
                        isCharging = isCharging,
                        magnitudeMa = curMa,
                        voltageVolts = voltV,
                        isSysfsSource = true
                    )
                    val rawUa = if (rawCur != 0L && rawCur != Long.MIN_VALUE && rawCur.toInt() != Int.MIN_VALUE) rawCur.toInt() else null
                    return HardwareSample(
                        currentMa = resolved.signedCurMa,
                        voltageVolts = voltV,
                        powerWatts = resolved.signedPowerWatts,
                        temperatureCelsius = tempC,
                        rawCurrentUa = rawUa,
                        currentSource = com.battery.analysis.model.CurrentSource.SYSFS_BATTERY,
                        currentPolarity = resolved.polarity,
                        isNetDischarging = resolved.isNetDischarging,
                        chargeCounterUah = readValidChargeCounterUah(context)
                    )
                }
            } catch (_: Throwable) {}
        }

        // 2. 尝试 App 内部直接文件读取（若有权限直接读取 sysfs 节点，0 IPC，0 fork）
        val directCurRawPair = cachedCurrentPath?.let { tryReadCurrentFileRaw(it) }
        val directVolt = cachedVoltagePath?.let { tryReadVoltageFile(it) }
        if (directCurRawPair != null && directVolt != null && directCurRawPair.second > 0f && directVolt > 0f) {
            val (rawDirectCur, directCurMa) = directCurRawPair
            val directTemp = cachedTempPath?.let { tryReadTempFile(it) } ?: fallbackTempCelsius
            val calibratedCur = com.battery.analysis.manager.CurrentCalibrationManager.applyCalibration(directCurMa, context)
            val isDischargingStatus = cachedStatusPath?.let { tryReadStatusFile(it) }?.let {
                it.startsWith("D", ignoreCase = true) || it.startsWith("N", ignoreCase = true)
            } ?: false
            val resolved = resolveSignedSampleValues(
                context = context,
                rawCurrent = rawDirectCur,
                isDischargingStatus = isDischargingStatus,
                isCharging = isCharging,
                magnitudeMa = calibratedCur,
                voltageVolts = directVolt,
                isSysfsSource = true
            )
            val rawUa = if (rawDirectCur != 0L && rawDirectCur.toInt() != Int.MIN_VALUE && kotlin.math.abs(rawDirectCur) < Int.MAX_VALUE) {
                rawDirectCur.toInt()
            } else {
                (calibratedCur * 1000f).toInt()
            }
            return HardwareSample(
                currentMa = resolved.signedCurMa,
                voltageVolts = directVolt,
                powerWatts = resolved.signedPowerWatts,
                temperatureCelsius = directTemp,
                rawCurrentUa = rawUa,
                currentSource = com.battery.analysis.model.CurrentSource.SYSFS_BATTERY,
                currentPolarity = resolved.polarity,
                isNetDischarging = resolved.isNetDischarging,
                chargeCounterUah = readValidChargeCounterUah(context)
            )
        }

        // 3. 优先通过 Android Health HAL 原生硬件寄存器直读（微秒级，0 进程 fork， 极致低能耗）
        val bmSample = readViaBatteryManager(context, isCharging, fallbackVoltageVolts, fallbackTempCelsius)
        if (bmSample != null && Math.abs(bmSample.currentMa) > 0f) {
            return bmSample
        }

        // 4. Shizuku 受控批量通道（仅在前序低开销通道均无法获取、Shizuku 授权且允许进程 Fork 时使用）
        // 亮屏秒级循环严禁使用进程 Fork（allowProcessFork=false），避免拉高 CPU 频率；息屏状态下（allowProcessFork=true）保留此通道
        if (allowProcessFork && isShizukuAvailable()) {
            if (cachedCurrentPath == null || cachedVoltagePath == null) {
                probeShizukuPathsOnce()
            }
            if (cachedCurrentPath != null && cachedVoltagePath != null) {
                val batchSample = readHardwareBatchViaShizuku(context, fallbackVoltageVolts, fallbackTempCelsius, isCharging)
                if (batchSample != null && Math.abs(batchSample.currentMa) > 0f) {
                    return batchSample
                }
            }
        }

        return null
    }

    /**
     * 针对未探明的 sysfs 节点执行一次性受控探测，杜绝在每个采样循环重复循环 fork 进程。
     * 探测具备 60 秒熔断冷却机制，一旦未命中，60 秒内禁止再次尝试探测。
     *
     * @return 若成功探明电流与电压节点返回 true，否则返回 false
     */
    private fun probeShizukuPathsOnce(): Boolean {
        val now = System.currentTimeMillis()
        if (now < shizukuProbeUnreadableUntil) {
            return false
        }
        if (!isShizukuAvailable()) {
            return false
        }

        try {
            val method = getNewProcessMethod() ?: return false
            // 拼接单次探查脚本，通过标准 shell 循环一次性找出首个可读的电流与电压节点（合法 break 退出）
            val curPathsStr = CURRENT_PATHS.joinToString(" ")
            val voltPathsStr = VOLTAGE_PATHS.joinToString(" ")
            val fullCmd = "for f in $curPathsStr; do [ -r \"\$f\" ] && echo \"CUR:\$f\" && break; done; for f in $voltPathsStr; do [ -r \"\$f\" ] && echo \"VOLT:\$f\" && break; done"
            val proc = method.invoke(
                null,
                arrayOf("sh", "-c", fullCmd),
                null,
                null
            ) as? Process ?: return false

            try {
                val lines = proc.inputStream.bufferedReader().use { it.readLines() }
                proc.waitFor()

                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("CUR:")) {
                        cachedCurrentPath = trimmed.removePrefix("CUR:")
                    } else if (trimmed.startsWith("VOLT:")) {
                        cachedVoltagePath = trimmed.removePrefix("VOLT:")
                    }
                }
            } finally {
                proc.safeDestroy()
            }
        } catch (_: Throwable) {
        }

        if (cachedCurrentPath == null || cachedVoltagePath == null) {
            shizukuProbeUnreadableUntil = now + SHIZUKU_PROBE_RETRY_INTERVAL_MS
            return false
        }
        return true
    }

    /**
     * 读取 Android Health HAL 原生硬件库仑计剩余电荷量（单位：微安时 uAh）。
     * 过滤不支持或无效哨兵值，若不可用则如实返回 null。
     *
     * @param context 应用程序上下文
     * @return 有效的剩余电荷量（uAh），无法获取时返回 null
     */
    fun readValidChargeCounterUah(context: Context): Long? {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
            val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            if (raw != Int.MIN_VALUE && raw > 0) raw.toLong() else null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 通过 Android Framework 原生 BatteryManager 与底层 Health HAL 硬件寄存器直读瞬时指标。
     *
     * 该通道直连底层芯片库仑计硬件寄存器，耗时仅微秒级且无任何进程 fork 开销，
     * 优先复用广播已缓存的电压与温度，消除重复跨进程注册 Receiver 的 Binder IPC，
     * 具备极高能效比，且忠实反映底层硬件真实物理数据。
     *
     * @param context 应用程序上下文
     * @param isCharging 是否处于充电连接状态
     * @param fallbackVoltageVolts 备用电压（伏特 V）
     * @param fallbackTempCelsius 备用温度（摄氏度 ℃）
     * @return 包含瞬时电流、电压、功率与温度的采样结果，若无法获取则返回 null
     */
    private fun readViaBatteryManager(
        context: Context,
        isCharging: Boolean,
        fallbackVoltageVolts: Float?,
        fallbackTempCelsius: Float?
    ): HardwareSample? {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                ?: return null
            val rawCur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            val avgCur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
            val rawCounter = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            val validRawCurUa = if (rawCur != Int.MIN_VALUE && rawCur != 0) rawCur else null
            val validAvgCurUa = if (avgCur != Int.MIN_VALUE && avgCur != 0) avgCur else null
            val validCounterUah = if (rawCounter != Int.MIN_VALUE && rawCounter > 0) rawCounter.toLong() else null

            var effectiveCurForCalc = validRawCurUa ?: validAvgCurUa
            var curMa = 0f

            if (validRawCurUa != null) {
                curMa = BatteryUnitNormalizer.normalizeCurrentMa(validRawCurUa.toLong(), isCharging = isCharging)
            }

            // 1. 若 CURRENT_NOW 为 0 或不可用，尝试读取硬件平均电流 CURRENT_AVERAGE
            if (curMa <= 0f && validAvgCurUa != null) {
                curMa = BatteryUnitNormalizer.normalizeCurrentMa(validAvgCurUa.toLong(), isCharging = isCharging)
            }

            // 2. 若依然为 0 且允许库仑计差分推算，尝试通过硬件库仑计电荷差分推算真实物理电流
            if (curMa <= 0f && com.battery.analysis.manager.CurrentCalibrationManager.isCoulombFallbackEnabled(context)) {
                val coulombMa = calculateCurrentFromChargeCounter(bm)
                if (coulombMa != null && coulombMa > 0f) {
                    curMa = coulombMa
                    effectiveCurForCalc = if (isCharging) 1 else -1
                }
            }

            if (curMa <= 0f) {
                return null
            }

            var resolvedVoltage: Float? = if (fallbackVoltageVolts != null && fallbackVoltageVolts > 0f) fallbackVoltageVolts else null
            var resolvedTemp: Float? = fallbackTempCelsius

            // 仅在关键电压缺失时，单次注册一次系统广播获取当前最新参数，杜绝多次重复跨进程注册
            if (resolvedVoltage == null || resolvedTemp == null) {
                try {
                    val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                    val stickyIntent = context.registerReceiver(null, filter)
                    if (stickyIntent != null) {
                        if (resolvedVoltage == null) {
                            val rawMv = stickyIntent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
                            if (rawMv > 0) resolvedVoltage = BatteryUnitNormalizer.normalizeVoltageVolts(rawMv.toLong())
                        }
                        if (resolvedTemp == null) {
                            val rawTemp = stickyIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                            if (rawTemp > 0) resolvedTemp = rawTemp / 10f
                        }
                    }
                } catch (_: Throwable) {}
            }

            val finalVoltage = resolvedVoltage ?: cachedVoltagePath?.let { tryReadVoltageFile(it) } ?: return null
            if (finalVoltage <= 0f) return null

            val calibratedMa = com.battery.analysis.manager.CurrentCalibrationManager.applyCalibration(curMa, context)
            val finalTemp = resolvedTemp ?: cachedTempPath?.let { tryReadTempFile(it) }
            val resolved = resolveSignedSampleValues(
                context = context,
                rawCurrent = effectiveCurForCalc?.toLong(),
                isDischargingStatus = false,
                isCharging = isCharging,
                magnitudeMa = calibratedMa,
                voltageVolts = finalVoltage,
                isSysfsSource = false
            )

            HardwareSample(
                currentMa = resolved.signedCurMa,
                voltageVolts = finalVoltage,
                powerWatts = resolved.signedPowerWatts,
                temperatureCelsius = finalTemp,
                rawCurrentUa = validRawCurUa,
                rawCurrentAvgUa = validAvgCurUa,
                currentSource = com.battery.analysis.model.CurrentSource.BATTERY_MANAGER,
                currentPolarity = resolved.polarity,
                isNetDischarging = resolved.isNetDischarging,
                chargeCounterUah = validCounterUah
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 从 Linux 底层节点直接采样当前瞬时放电硬件物理指标。
     *
     * @param context 应用程序上下文
     * @param fallbackVoltageVolts 广播提供的备用电压（伏特 V）
     * @param fallbackTempCelsius 广播提供的备用温度（摄氏度 ℃）
     * @param allowProcessFork 是否允许在低开销通道未命中时降级使用 Shizuku 进程 Fork（亮屏高频采样默认为 false 彻底杜绝 Fork，息屏低频采样为 true 保障数据完整性）
     * @return 包含放电电流、电压、功率与温度的硬件采样实体，若无法获取则返回 null
     */
    fun sampleHardwareDischarge(
        context: Context,
        fallbackVoltageVolts: Float? = null,
        fallbackTempCelsius: Float? = null,
        allowProcessFork: Boolean = false
    ): HardwareSample? {
        return sampleHardwareBattery(context, isCharging = false, fallbackVoltageVolts, fallbackTempCelsius, allowProcessFork)
    }

    /**
     * 从 Linux 底层节点直接采样当前瞬时充电硬件物理指标（JNI 直读架构）。
     *
     * @param context 应用程序上下文
     * @param fallbackVoltageVolts 广播提供的备用电压（伏特 V）
     * @param fallbackTempCelsius 广播提供的备用温度（摄氏度 ℃）
     * @param allowProcessFork 是否允许在低开销通道未命中时降级使用 Shizuku 进程 Fork
     * @return 包含充电电流、电压、功率与温度的硬件采样实体，若无法获取则返回 null
     */
    fun sampleHardwareCharging(
        context: Context,
        fallbackVoltageVolts: Float? = null,
        fallbackTempCelsius: Float? = null,
        allowProcessFork: Boolean = false
    ): HardwareSample? {
        return sampleHardwareBattery(context, isCharging = true, fallbackVoltageVolts, fallbackTempCelsius, allowProcessFork)
    }

    /**
     * 从 Linux 内核 sysfs 节点读取瞬时电流，归一化为绝对值毫安 (mA)。
     *
     * 优先级：JNI 原生直读 → 缓存路径文件读取 → 全量路径扫描 → Shizuku Shell 通道。
     * 已成功读取的路径会被缓存，后续无需重新遍历所有候选。
     *
     * @return 瞬时电流绝对值（毫安 mA），若所有通道均无权限则返回 null
     */
    fun readSysfsCurrentMa(): Float? {
        // ── 1. JNI 原生通道（最快，微秒级；SELinux 允许时直接返回） ──
        if (jniLoaded) {
            try {
                if (!jniInitialized) {
                    jniInitialized = (nativeInit() == 1)
                }
                val raw = nativeGetCurrent()
                if (raw != 0L) {
                    return normalizeCurrentToMa(Math.abs(raw))
                }
            } catch (_: Throwable) {}
        }

        // ── 2. 缓存路径直接文件读取（跳过 exists() 检查，避免 sysfs 虚拟文件 stat 误判） ──
        cachedCurrentPath?.let { path ->
            val result = tryReadCurrentFile(path)
            if (result != null) return result
            // 缓存路径失效，清除后重新探测
            cachedCurrentPath = null
        }

        // ── 3. 全量候选路径直接文件读取（不调用 exists()，熔断期间跳过以防抛出大量异常） ──
        val now = System.currentTimeMillis()
        val canScanDirectFiles = now >= directFilesUnreadableUntil
        if (canScanDirectFiles) {
            for (path in CURRENT_PATHS) {
                val result = tryReadCurrentFile(path)
                if (result != null) {
                    Log.d(TAG, "电流节点直接读取成功：$path")
                    cachedCurrentPath = path
                    return result
                }
            }
            directFilesUnreadableUntil = now + DIRECT_FILES_RETRY_INTERVAL_MS
        }

        // ── 4. Shizuku Shell 通道（仅在路径已探明时读取，禁止遍历 candidates 频繁 fork 进程） ──
        if (isShizukuAvailable() && cachedCurrentPath != null) {
            val text = readViaShizuku(cachedCurrentPath!!)
            val raw = text?.toLongOrNull()
            if (raw != null && raw != 0L) {
                return normalizeCurrentToMa(Math.abs(raw))
            }
        }

        return null
    }

    /**
     * 从 Linux 内核 sysfs 节点读取瞬时电压，归一化为伏特 (V)。
     *
     * 优先级：JNI 原生直读 → 缓存路径文件读取 → 全量路径扫描 → Shizuku Shell 通道。
     *
     * @return 瞬时电压（伏特 V），若所有通道均无权限则返回 null
     */
    fun readSysfsVoltageVolts(): Float? {
        // ── 1. JNI 原生通道 ──
        if (jniLoaded) {
            try {
                if (!jniInitialized) {
                    jniInitialized = (nativeInit() == 1)
                }
                val raw = nativeGetVoltage()
                if (raw > 0L) {
                    return normalizeVoltageToVolts(raw)
                }
            } catch (_: Throwable) {}
        }

        // ── 2. 缓存路径直接文件读取 ──
        cachedVoltagePath?.let { path ->
            val result = tryReadVoltageFile(path)
            if (result != null) return result
            cachedVoltagePath = null
        }

        // ── 3. 全量候选路径扫描 ──
        val now = System.currentTimeMillis()
        val canScanDirectFiles = now >= directFilesUnreadableUntil
        if (canScanDirectFiles) {
            for (path in VOLTAGE_PATHS) {
                val result = tryReadVoltageFile(path)
                if (result != null) {
                    Log.d(TAG, "电压节点直接读取成功：$path")
                    cachedVoltagePath = path
                    return result
                }
            }
            directFilesUnreadableUntil = now + DIRECT_FILES_RETRY_INTERVAL_MS
        }

        // ── 4. Shizuku Shell 通道（仅在路径已探明时读取，禁止遍历 candidates 频繁 fork 进程） ──
        if (isShizukuAvailable() && cachedVoltagePath != null) {
            val text = readViaShizuku(cachedVoltagePath!!)
            val raw = text?.toLongOrNull()
            if (raw != null && raw > 0L) {
                return normalizeVoltageToVolts(raw)
            }
        }

        return null
    }

    /**
     * 从 Linux 内核 sysfs 节点读取瞬时电池温度（摄氏度 ℃）。
     *
     * 优先级：JNI 原生直读 → 缓存路径文件读取 → 全量路径扫描。
     *
     * @return 瞬时温度（摄氏度 ℃），若无可用节点则返回 null
     */
    fun readSysfsTemperature(): Float? {
        // ── 1. JNI 原生通道 ──
        if (jniLoaded) {
            try {
                if (!jniInitialized) {
                    jniInitialized = (nativeInit() == 1)
                }
                val raw = nativeGetTemp()
                if (raw > 0) {
                    return if (raw >= 100) raw / 10f else raw.toFloat()
                }
            } catch (_: Throwable) {}
        }

        // ── 2. 缓存路径直接文件读取 ──
        cachedTempPath?.let { path ->
            val result = tryReadTempFile(path)
            if (result != null) return result
            cachedTempPath = null
        }

        // ── 3. 全量候选路径扫描 ──
        val now = System.currentTimeMillis()
        if (now >= directFilesUnreadableUntil) {
            for (path in TEMP_PATHS) {
                val result = tryReadTempFile(path)
                if (result != null) {
                    cachedTempPath = path
                    return result
                }
            }
        }

        return null
    }

    /**
     * 从 Linux 内核 sysfs 节点读取电池状态字符串（例如 "Charging", "Discharging", "Not charging", "Full"）。
     *
     * 优先级：JNI 原生直读 → 缓存路径文件读取 → 全量候选路径扫描 → Shizuku 通道。
     *
     * @return 电池状态文本，若无可用节点则返回 null
     */
    fun readSysfsStatus(): String? {
        // ── 1. JNI 原生通道 ──
        if (jniLoaded) {
            try {
                if (!jniInitialized) {
                    jniInitialized = (nativeInit() == 1)
                }
                val rawChar = nativeGetStatus()
                if (rawChar != 0) {
                    return when (rawChar.toChar().uppercaseChar()) {
                        'C' -> "Charging"
                        'D' -> "Discharging"
                        'N' -> "Not charging"
                        'F' -> "Full"
                        else -> rawChar.toChar().toString()
                    }
                }
            } catch (_: Throwable) {}
        }

        // ── 2. 缓存路径直接文件读取 ──
        cachedStatusPath?.let { path ->
            val result = tryReadStatusFile(path)
            if (result != null) return result
            cachedStatusPath = null
        }

        // ── 3. 全量候选路径扫描 ──
        for (path in STATUS_PATHS) {
            val result = tryReadStatusFile(path)
            if (result != null) {
                cachedStatusPath = path
                return result
            }
        }

        // ── 4. Shizuku 通道（仅在路径已探明时读取） ──
        if (isShizukuAvailable() && cachedStatusPath != null) {
            val text = readViaShizuku(cachedStatusPath!!)
            if (!text.isNullOrEmpty()) {
                return text
            }
        }

        return null
    }

    // ──────────────────────────── 私有辅助方法 ────────────────────────────

    /**
     * 轻量直接读取节点文件首行 ASCII 文本内容，采用 64 字节定长栈缓冲区，
     * 彻底杜绝 [File.readText] 产生的多层封装输入流与动态扩容字节数组对象分配，
     * 在每秒高频硬件采样场景下大幅削减堆内存对象分配与垃圾回收（GC）开销。
     *
     * @param path 目标节点文件绝对路径
     * @return 读取并修剪空白后的首行字符串，读取失败或内容为空则返回 null
     */
    private fun readFirstLineDirect(path: String): String? {
        var fis: java.io.FileInputStream? = null
        return try {
            fis = java.io.FileInputStream(path)
            val buf = ByteArray(64)
            val n = fis.read(buf, 0, 63)
            if (n <= 0) return null
            var len = n
            for (i in 0 until n) {
                if (buf[i] == '\n'.code.toByte() || buf[i] == '\r'.code.toByte()) {
                    len = i
                    break
                }
            }
            if (len <= 0) null else String(buf, 0, len, java.nio.charset.StandardCharsets.US_ASCII).trim()
        } catch (_: Throwable) {
            null
        } finally {
            try { fis?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * 直接尝试从指定路径读取状态文本原始值（不调用 exists()）。
     *
     * @param path sysfs 节点文件绝对路径
     * @return 状态文本，若读取失败则返回 null
     */
    private fun tryReadStatusFile(path: String): String? {
        val raw = readFirstLineDirect(path) ?: return null
        return if (raw.isNotEmpty()) raw else null
    }

    /**
     * 直接尝试从指定路径读取原始有符号电流与规范化绝对值（不调用 exists()）。
     *
     * @param path sysfs 节点文件绝对路径
     * @return Pair(原始有符号整数, 归一化正毫安值)，读取失败或为 0 返回 null
     */
    private fun tryReadCurrentFileRaw(path: String): Pair<Long, Float>? {
        val raw = readFirstLineDirect(path)?.toLongOrNull() ?: return null
        if (raw == 0L) return null
        return raw to normalizeCurrentToMa(Math.abs(raw))
    }

    /**
     * 直接尝试从指定路径读取电流归一化绝对值（不调用 exists()）。
     *
     * @param path sysfs 节点文件绝对路径
     * @return 归一化后的毫安值，若读取失败则返回 null
     */
    private fun tryReadCurrentFile(path: String): Float? = tryReadCurrentFileRaw(path)?.second

    /**
     * sysfs/HAL 统一符号与极性判定内部载体。
     *
     * @property signedCurMa 带方向符号的毫安电流值
     * @property signedPowerWatts 带方向符号的功率值（W）
     * @property isNetDischarging 当前是否处于净放电状态
     * @property polarity 底层硬件原始极性特征
     */
    private data class ResolvedPolarityMetrics(
        val signedCurMa: Float,
        val signedPowerWatts: Float,
        val isNetDischarging: Boolean,
        val polarity: com.battery.analysis.model.CurrentPolarity
    )

    /**
     * 统一解析硬件电流与功率方向极性。
     * 在充电期若 sysfs 返回负值且状态非 Discharging/Not charging、未手动启用极性反转时，
     * 自动交叉校验系统 Health HAL 符号与已知放电符号，识别 Linux 标准“-充/+放”内核节点，防止充电电流被误翻转。
     *
     * @param context 应用上下文（可为 null）
     * @param rawCurrent 传感器原始有符号电流值
     * @param isDischargingStatus 状态文本或系统状态是否表明正在放电或未充电
     * @param isCharging 当前采样意图是否为充电监测
     * @param magnitudeMa 已规范化并经缩放的电流幅值（mA）
     * @param voltageVolts 已规范化的电池端电压（V）
     * @param isSysfsSource 数据源是否为 Linux sysfs 节点（区别于 Android BatteryManager HAL）
     * @return 包含最终有符号电流、功率、净放电标记与原始极性的 [ResolvedPolarityMetrics]
     */
    private fun resolveSignedSampleValues(
        context: Context?,
        rawCurrent: Long?,
        isDischargingStatus: Boolean,
        isCharging: Boolean,
        magnitudeMa: Float,
        voltageVolts: Float,
        isSysfsSource: Boolean
    ): ResolvedPolarityMetrics {
        if (!isCharging && isSysfsSource && rawCurrent != null && rawCurrent != 0L) {
            observedSysfsDischargePolarity = if (rawCurrent < 0L) {
                com.battery.analysis.model.CurrentPolarity.DISCHARGE_NEGATIVE
            } else {
                com.battery.analysis.model.CurrentPolarity.DISCHARGE_POSITIVE
            }
        }

        val pWatts = (magnitudeMa * voltageVolts) / 1000f
        val manualInvert = context != null && com.battery.analysis.manager.CurrentCalibrationManager.isEffectiveInvertPolarity(context)

        var isNetDischarging = if (isSysfsSource) {
            if (isDischargingStatus) {
                true
            } else if (rawCurrent != null && rawCurrent < 0L) {
                if (isCharging && !manualInvert) {
                    val bmCur = context?.let {
                        (it.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)
                            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                    } ?: 0
                    val bmPositiveCharging = bmCur != 0 && bmCur != Int.MIN_VALUE && bmCur > 0
                    val knownDischargePositive = observedSysfsDischargePolarity == com.battery.analysis.model.CurrentPolarity.DISCHARGE_POSITIVE
                    !(bmPositiveCharging || knownDischargePositive)
                } else {
                    true
                }
            } else if (isCharging && rawCurrent != null && rawCurrent > 0L && !manualInvert &&
                observedSysfsDischargePolarity == com.battery.analysis.model.CurrentPolarity.DISCHARGE_POSITIVE
            ) {
                val bmCur = context?.let {
                    (it.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)
                        ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                } ?: 0
                bmCur != 0 && bmCur != Int.MIN_VALUE && bmCur < 0
            } else {
                false
            }
        } else {
            isDischargingStatus || (rawCurrent != null && rawCurrent < 0L)
        }

        if (manualInvert) {
            isNetDischarging = !isNetDischarging
        }

        val signedPower = if (isCharging) {
            if (isNetDischarging) -pWatts else pWatts
        } else {
            pWatts
        }
        val signedCur = if (isCharging) {
            if (isNetDischarging) -magnitudeMa else magnitudeMa
        } else {
            magnitudeMa
        }
        val pol = when {
            rawCurrent == null || rawCurrent == 0L -> com.battery.analysis.model.CurrentPolarity.UNKNOWN
            rawCurrent < 0L -> com.battery.analysis.model.CurrentPolarity.DISCHARGE_NEGATIVE
            else -> com.battery.analysis.model.CurrentPolarity.DISCHARGE_POSITIVE
        }
        return ResolvedPolarityMetrics(
            signedCurMa = signedCur,
            signedPowerWatts = Math.round(signedPower * 1000f) / 1000f,
            isNetDischarging = isNetDischarging,
            polarity = pol
        )
    }

    /**
     * 直接尝试从指定路径读取电压原始值（不调用 exists()）。
     *
     * @param path sysfs 节点文件绝对路径
     * @return 归一化后的伏特值，若读取失败则返回 null
     */
    private fun tryReadVoltageFile(path: String): Float? {
        val raw = readFirstLineDirect(path)?.toLongOrNull() ?: return null
        if (raw <= 0L) return null
        return normalizeVoltageToVolts(raw)
    }

    /**
     * 直接尝试从指定路径读取温度原始值（不调用 exists()）。
     *
     * @param path sysfs 节点文件绝对路径
     * @return 摄氏度温度值，若读取失败则返回 null
     */
    private fun tryReadTempFile(path: String): Float? {
        val raw = readFirstLineDirect(path)?.toFloatOrNull() ?: return null
        if (raw <= 0f) return null
        return if (raw >= 100f) raw / 10f else raw
    }

    /**
     * 将原始电流绝对值（uA、mA 或 0.1uA）规范化为标准毫安（mA）。
     * 统一委托给 [BatteryUnitNormalizer.normalizeCurrentMa] 执行多机型自适应归一化。
     *
     * @param absVal 电流绝对值
     * @return 归一化后的毫安值 (mA)
     */
    private fun normalizeCurrentToMa(absVal: Long): Float {
        return BatteryUnitNormalizer.normalizeCurrentMa(absVal)
    }

    /**
     * 将原始电压值（uV 或 mV）归一化为伏特（V）。
     *
     * @param raw 电压原始值
     * @return 伏特值
     */
    private fun normalizeVoltageToVolts(raw: Long): Float {
        return when {
            raw >= 100_000L -> raw / 1_000_000f  // uV → V
            raw >= 1_000L   -> raw / 1000f        // mV → V
            else            -> raw.toFloat()
        }
    }

    /**
     * 检测 Shizuku 是否可用且已授权。
     * 结果缓存 [SHIZUKU_CACHE_MS] 毫秒，避免每次采样都发起 pingBinder IPC。
     *
     * @return true 表示 Shizuku 已就绪并已授权，可通过 Shell 通道读取 sysfs
     */
    private fun isShizukuAvailable(): Boolean {
        val now = System.currentTimeMillis()
        if (now - shizukuCheckedAt < SHIZUKU_CACHE_MS) return shizukuAvailable
        shizukuCheckedAt = now
        shizukuAvailable = try {
            Shizuku.pingBinder() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (shizukuAvailable) {
            Log.i(TAG, "Shizuku 可用，将通过 Shell UID 通道直读 sysfs（绕过 Framework 滤波）")
        }
        return shizukuAvailable
    }

    /**
     * 通过 Shizuku Shell 通道读取指定 sysfs 节点内容。
     * Shell UID 可读取普通 App 因 SELinux 无法访问的内核 sysfs 节点。
     *
     * 注意：Shizuku 13.x 中 newProcess 为 package-private，必须通过反射调用。
     * pingBinder / checkSelfPermission 为公开 API，可直接调用。
     *
     * @param path 目标 sysfs 文件绝对路径
     * @return 节点文本内容，若不可用则返回 null
     */
    private fun readViaShizuku(path: String): String? {
        return try {
            val method = getNewProcessMethod() ?: return null
            val proc = method.invoke(null, arrayOf("cat", path), null, null) as? Process
                ?: return null
            try {
                val text = proc.inputStream.bufferedReader().use { it.readText().trim() }
                proc.waitFor()
                if (text.isNotEmpty() &&
                    !text.contains("No such") &&
                    !text.contains("Permission denied") &&
                    !text.contains("Operation not permitted")
                ) text else null
            } finally {
                proc.safeDestroy()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 通过 Shizuku 单次进程并发读取电流、电压、温度与状态节点，极大降低系统 fork 进程开销并提升采样准度。
     * 内部增加 3000ms 冷却限频机制，在冷却期内复用有效物理采样结果，杜绝高频唤醒 CPU 大小核。
     *
     * @param context 应用程序上下文（用于读取电流校准配置）
     * @param fallbackVoltage 广播或备用电压（伏特 V）
     * @param fallbackTemp 广播或备用温度（摄氏度 ℃）
     * @param isCharging 是否处于充电连接状态
     * @return 硬件采样物理实体，若读取失败则返回 null
     */
    fun readHardwareBatchViaShizuku(
        context: Context? = null,
        fallbackVoltage: Float?,
        fallbackTemp: Float?,
        isCharging: Boolean = false
    ): HardwareSample? {
        val now = System.currentTimeMillis()
        val currentCooldown = if (shizukuFailCount > 0) {
            minOf(SHIZUKU_SAMPLE_COOLDOWN_MS * (1L shl minOf(shizukuFailCount, 5)), SHIZUKU_SAMPLE_MAX_COOLDOWN_MS)
        } else {
            SHIZUKU_SAMPLE_COOLDOWN_MS
        }
        if (now - lastShizukuSampleTime < currentCooldown) {
            return cachedShizukuSample
        }

        val curPath = cachedCurrentPath ?: return null
        val voltPath = cachedVoltagePath ?: return null
        val tempPath = cachedTempPath
        val statusPath = cachedStatusPath

        val pathList = mutableListOf(curPath, voltPath)
        val tempIndex = if (tempPath != null) { pathList.add(tempPath); pathList.size - 1 } else -1
        val statusIndex = if (statusPath != null) { pathList.add(statusPath); pathList.size - 1 } else -1

        return try {
            val method = getNewProcessMethod() ?: run {
                lastShizukuSampleTime = now
                shizukuFailCount++
                return null
            }
            val cmd = "cat ${pathList.joinToString(" ")} 2>/dev/null"
            val proc = method.invoke(
                null,
                arrayOf("sh", "-c", cmd),
                null,
                null
            ) as? Process ?: run {
                lastShizukuSampleTime = now
                shizukuFailCount++
                return null
            }

            try {
                val lines = proc.inputStream.bufferedReader().use { it.readLines() }
                proc.waitFor()
                if (lines.size >= 2) {
                    val rawCur = lines[0].trim().toLongOrNull() ?: run {
                        lastShizukuSampleTime = now
                        shizukuFailCount++
                        return null
                    }
                    val rawVolt = lines[1].trim().toLongOrNull() ?: run {
                        lastShizukuSampleTime = now
                        shizukuFailCount++
                        return null
                    }
                    val rawTemp = if (tempIndex in lines.indices) lines[tempIndex].trim().toFloatOrNull() else null
                    val rawStatus = if (statusIndex in lines.indices) lines[statusIndex].trim() else null

                    val rawCurMa = normalizeCurrentToMa(Math.abs(rawCur))
                    val curMa = if (context != null) com.battery.analysis.manager.CurrentCalibrationManager.applyCalibration(rawCurMa, context) else rawCurMa
                    val voltV = normalizeVoltageToVolts(rawVolt)
                    val tempC = if (rawTemp != null && rawTemp != 0f) {
                        if (rawTemp >= 100f || rawTemp <= -100f) rawTemp / 10f else rawTemp
                    } else {
                        fallbackTemp
                    }

                    if (curMa > 0f && voltV > 0f) {
                        cachedCurrentPath = curPath
                        cachedVoltagePath = voltPath
                        if (rawTemp != null) cachedTempPath = tempPath
                        if (rawStatus != null && rawStatus.isNotEmpty()) cachedStatusPath = statusPath

                        val isDischargingStatus = rawStatus != null && (rawStatus.startsWith("D", ignoreCase = true) || rawStatus.startsWith("N", ignoreCase = true))
                        val resolved = resolveSignedSampleValues(
                            context = context,
                            rawCurrent = rawCur,
                            isDischargingStatus = isDischargingStatus,
                            isCharging = isCharging,
                            magnitudeMa = curMa,
                            voltageVolts = voltV,
                            isSysfsSource = true
                        )

                        val sample = HardwareSample(
                            currentMa = resolved.signedCurMa,
                            voltageVolts = voltV,
                            powerWatts = resolved.signedPowerWatts,
                            temperatureCelsius = tempC,
                            rawCurrentUa = if (rawCur.toInt() != Int.MIN_VALUE) rawCur.toInt() else null,
                            currentSource = com.battery.analysis.model.CurrentSource.SYSFS_BATTERY,
                            currentPolarity = resolved.polarity,
                            isNetDischarging = resolved.isNetDischarging,
                            chargeCounterUah = if (context != null) readValidChargeCounterUah(context) else null
                        )
                        lastShizukuSampleTime = now
                        cachedShizukuSample = sample
                        shizukuFailCount = 0
                        sample
                    } else {
                        lastShizukuSampleTime = now
                        shizukuFailCount++
                        null
                    }
                } else {
                    lastShizukuSampleTime = now
                    shizukuFailCount++
                    null
                }
            } finally {
                proc.safeDestroy()
            }
        } catch (_: Throwable) {
            lastShizukuSampleTime = now
            shizukuFailCount++
            null
        }
    }
}
