package com.battery.analysis.manager

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.battery.analysis.db.ChargingHistoryDbHelper
import com.battery.analysis.model.ChargingHistoryRecord
import com.battery.analysis.model.ChargingSamplePoint
import com.battery.analysis.model.ChargingSessionSummary
import com.battery.analysis.provider.NormalApiProvider
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * 充电过程统计业务管理器。
 * 负责自动检测设备连接充电器与断开状态、周期性采集瞬时充电物理指标（功率、电量、温度、电压与电流）、
 * 维护内存中三维趋势轨迹点，并持久化保存最近一次充电完整摘要供界面随时调阅。
 */
class ChargingStatsManager private constructor(private val context: Context) {

    private val prefs = context.getSharedPreferences("charging_stats_prefs", Context.MODE_PRIVATE)

    // 线程安全的当前会话采样点内存列表
    private val samplePoints = Collections.synchronizedList(mutableListOf<ChargingSamplePoint>())

    // 内存中缓存的当前或最近一次充电会话摘要
    @Volatile
    private var currentSummary: ChargingSessionSummary = ChargingSessionSummary()

    // 标识当前系统是否处于充电中
    @Volatile
    private var isCurrentlyCharging: Boolean = false

    // 标记当前充电会话是否已完成数据库归档持久化，防止多源并发广播导致重复入库
    @Volatile
    private var hasPersistedCurrentSession: Boolean = false

    // 上一次持久化归档的会话起始时间戳，辅助进行双重幂等防重拦截
    @Volatile
    private var lastPersistedStartTimestamp: Long = 0L

    // 上一次采样时刻与电量、瞬时功率、电流，用于精准核算梯形微元能量、电荷量与息屏增量
    @Volatile
    private var lastSampleTimestamp: Long = 0L
    @Volatile
    private var lastSampleLevel: Int = -1
    @Volatile
    private var lastSamplePower: Float = 0f
    @Volatile
    private var lastSampleCurrentMa: Float = 0f

    companion object {
        private const val PREF_KEY_SAVED_SUMMARY = "pref_last_charging_summary"
        private const val PREF_KEY_SAVED_POINTS = "pref_last_charging_points"
        private const val PREF_KEY_HAS_PERSISTED = "pref_has_persisted_session"
        private const val PREF_KEY_LAST_PERSISTED_START = "pref_last_persisted_start"
        private const val MAX_SAMPLE_POINTS = 5000
        /** 连续慢充会话挂起超时判定窗口（30 分钟）：避免低功率 4-5W 息屏被动广播超过 3 分钟时误中断或重置进行中的充电会话 */
        private const val ACTIVE_CHARGING_STALE_TIMEOUT_MS = 1_800_000L
        /** 无线充电短暂移位微断开后的平滑续接允许窗口（3 分钟） */
        private const val MICRO_DISCONNECT_RECONNECT_MS = 180_000L

        @Volatile
        private var instance: ChargingStatsManager? = null

        /**
         * 线程安全的时间格式化器，采用 ThreadLocal 实现每线程单例，
         * 避免在充电会话持久化等高频调用场景内重复创建 SimpleDateFormat 对象，
         * 降低 GC 分配压力。SimpleDateFormat 非线程安全，ThreadLocal 保证每线程独占实例。
         */
        val dateFormatter: ThreadLocal<java.text.SimpleDateFormat> = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        }

        /**
         * 获取 ChargingStatsManager 单例对象。
         *
         * @param context 应用程序上下文
         * @return [ChargingStatsManager] 业务单例
         */
        fun getInstance(context: Context): ChargingStatsManager {
            return instance ?: synchronized(this) {
                instance ?: ChargingStatsManager(context.applicationContext).also { instance = it }
            }
        }
    }

    /**
     * 充电采样点后台异步持久化单线程池，消除在采样主线程/协程中执行大 JSON 序列化与写盘造成的 CPU 阻塞。
     */
    private val chargingDiskExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    @Volatile
    private var unsavedChargingPointsCount = 0

    @Volatile
    private var lastChargingSaveTimeMs = 0L

    /**
     * 系统电池运行状态轻量内存缓存实体，用于 3000ms 防抖复用。
     *
     * @property timestamp 缓存获取时间戳（毫秒）
     * @property isCharging 是否处于充电连接状态
     * @property chargeType 充电接口类型描述
     * @property level 当前电量百分比
     * @property voltageVolts 实时电压（伏特 V）
     * @property temperatureCelsius 实时温度（摄氏度 ℃）
     * @property currentMa 实时电流（毫安 mA）
     */
    private data class CachedSystemBatteryStatus(
        val timestamp: Long,
        val isCharging: Boolean,
        val chargeType: String,
        val level: Int,
        val voltageVolts: Float?,
        val temperatureCelsius: Float?,
        val currentMa: Float?
    )

    @Volatile
    private var cachedSystemStatus: CachedSystemBatteryStatus? = null

    init {
        // 恢复保存在本地的最近一次充电记录
        loadSavedChargingSession()
        // 检测系统当前初始充电状态
        checkCurrentSystemChargingState()
        // 执行充放电状态自愈对齐检测
        checkAndReconcileChargingState()
    }

    /**
     * 校验并自愈充放电状态断层。
     * 当应用被强杀、进程被杀死或设备重启后再次启动时，比对持久化的充电摘要状态与当前系统底层实际电源状态：
     * 1. 若持久化显示处于充电中（isCharging == true），但当前系统实际已断开外部电源，
     *    内部通过 force = true 二次确认底层广播，消除切前台瞬间粘性广播可能出现的虚假断电，确认后将未闭合会话归档；
     * 2. 若当前系统正处于充电中，且短时间内断开但电量未跌落，平滑接续当前充电会话并保留所有采样点；
     *    若断开已久或无有效会话，则根据系统状态初始化全新充电采样；
     * 3. 若处于未充电状态，仅同步当前真实电量，严禁伪造离线充电记录。
     *
     * @return 若检测并执行了状态自愈修复返回 true，否则返回 false
     */
    fun checkAndReconcileChargingState(): Boolean {
        val (nowCharging, currentChargeType) = checkCurrentSystemChargingState()
        val provider = NormalApiProvider()
        val info = provider.getBatteryInfo(context)
        val currentLevel = info.level ?: 0
        val now = System.currentTimeMillis()
        var reconciled = false

        // 场景 1 防抖：后台切前台瞬间系统粘性广播偶发未就绪，强制跨进程获取最新电池状态二次确认，杜绝误判断电
        val confirmedCharging = if (currentSummary.isCharging && !nowCharging) {
            getOrRefreshSystemBatteryStatus(force = true).isCharging
        } else {
            nowCharging
        }

        // 场景 0：当前底层系统确在充电，但内存记录为陈旧悬挂会话（超时断开未闭合、电量倒跌、或已归档）
        val isStaleOngoing = currentSummary.isCharging && confirmedCharging && (
                (now - currentSummary.endTimestamp).coerceAtLeast(0L) > ACTIVE_CHARGING_STALE_TIMEOUT_MS ||
                (currentLevel in 1..100 && currentSummary.currentLevel in 1..100 && currentLevel < (currentSummary.currentLevel - 2)) ||
                hasPersistedCurrentSession ||
                (currentSummary.startTimestamp > 0L && currentSummary.startTimestamp == lastPersistedStartTimestamp)
        )

        if (isStaleOngoing) {
            // 结算并归档陈旧悬挂会话
            val sampleLastPoint = synchronized(samplePoints) { samplePoints.lastOrNull() }
            val sampleLastLevel = sampleLastPoint?.batteryLevel ?: -1
            val sampleMaxLevel = synchronized(samplePoints) { samplePoints.maxOfOrNull { it.batteryLevel } } ?: -1
            val effectiveEndTs = if (sampleLastPoint != null && sampleLastPoint.timestamp > 0L) {
                sampleLastPoint.timestamp
            } else if (currentSummary.endTimestamp > 0L) {
                currentSummary.endTimestamp
            } else {
                currentSummary.startTimestamp
            }
            val duration = (effectiveEndTs - currentSummary.startTimestamp).coerceAtLeast(0L)
            val candidateEnd = maxOf(
                currentSummary.currentLevel,
                sampleLastLevel,
                sampleMaxLevel,
                currentSummary.startLevel + currentSummary.screenOffLevelGain
            )
            val realEndLevel = candidateEnd.coerceIn(0, 100)
            val levelGain = (realEndLevel - currentSummary.startLevel).coerceAtLeast(0)

            val alreadyPersisted = hasPersistedCurrentSession || (currentSummary.startTimestamp > 0L && currentSummary.startTimestamp == lastPersistedStartTimestamp)
            if (!alreadyPersisted && (duration >= 10000L || currentSummary.chargedEnergyWh > 0.005f || levelGain > 0)) {
                try {
                    val snapshotPoints = synchronized(samplePoints) { samplePoints.toList() }
                    val pointsJson = ChargingHistoryRecord.pointsToJson(snapshotPoints)
                    val record = createHistoryRecordFromSummary(
                        summary = currentSummary,
                        endTimestamp = effectiveEndTs,
                        durationMs = duration,
                        endLevel = realEndLevel,
                        levelGain = levelGain,
                        chargedEnergyWh = currentSummary.chargedEnergyWh,
                        avgPowerWatts = currentSummary.avgPowerWatts,
                        pointsJson = pointsJson
                    )
                    ChargingHistoryDbHelper.getInstance(context).insertRecord(record)
                    BatteryCapacityManager.getInstance(context).onChargingSessionArchived(record)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            hasPersistedCurrentSession = true
            lastPersistedStartTimestamp = currentSummary.startTimestamp

            // 彻底重置并开启当前真正的新一轮充电
            onPowerConnected(currentLevel, currentChargeType)
            return true
        }

        // 场景 1：持久化显示还在充电中，但实际确认已拔掉充电器
        if (currentSummary.isCharging && !confirmedCharging) {
            val sampleLastPoint = synchronized(samplePoints) { samplePoints.lastOrNull() }
            val sampleLastLevel = sampleLastPoint?.batteryLevel ?: -1
            val sampleMaxLevel = synchronized(samplePoints) { samplePoints.maxOfOrNull { it.batteryLevel } } ?: -1
            val effectiveEndTs = if (sampleLastPoint != null && sampleLastPoint.timestamp > 0L) {
                sampleLastPoint.timestamp
            } else if (currentSummary.endTimestamp > 0L) {
                currentSummary.endTimestamp
            } else {
                now
            }
            val duration = (effectiveEndTs - currentSummary.startTimestamp).coerceAtLeast(0L)
            val candidateEnd = maxOf(
                currentSummary.currentLevel,
                sampleLastLevel,
                sampleMaxLevel,
                currentSummary.startLevel + currentSummary.screenOffLevelGain
            )
            val realEndLevel = candidateEnd.coerceIn(0, 100)
            val levelGain = (realEndLevel - currentSummary.startLevel).coerceAtLeast(0)

            val designCapMah = NormalApiProvider.getDesignCapacity(context) ?: 0f
            val volt = info.voltage?.let { it / 1000f } ?: (samplePoints.lastOrNull()?.voltageVolts ?: 3.85f)
            val levelGainEnergyWh = if (designCapMah > 0f && volt > 0f && levelGain > 0) {
                (levelGain / 100.0f) * designCapMah * volt / 1000.0f
            } else 0f
            val finalChargedEnergyWh = if (currentSummary.chargedEnergyWh > 0.005f) {
                currentSummary.chargedEnergyWh
            } else if (levelGain > 0) {
                levelGainEnergyWh
            } else {
                currentSummary.chargedEnergyWh
            }

            val durationHours = duration / 3600000.0f
            val finalAvgPower = if (durationHours > 0.001f && finalChargedEnergyWh > 0f) {
                finalChargedEnergyWh / durationHours
            } else {
                currentSummary.avgPowerWatts
            }

            val alreadyPersisted = hasPersistedCurrentSession || (currentSummary.startTimestamp > 0L && currentSummary.startTimestamp == lastPersistedStartTimestamp)
            if (!alreadyPersisted && (duration >= 10000L || finalChargedEnergyWh > 0.005f || levelGain > 0)) {
                try {
                    val snapshotPoints = synchronized(samplePoints) { samplePoints.toList() }
                    val pointsJson = ChargingHistoryRecord.pointsToJson(snapshotPoints)
                    val record = createHistoryRecordFromSummary(
                        summary = currentSummary,
                        endTimestamp = effectiveEndTs,
                        durationMs = duration,
                        endLevel = realEndLevel,
                        levelGain = levelGain,
                        chargedEnergyWh = finalChargedEnergyWh,
                        avgPowerWatts = finalAvgPower,
                        pointsJson = pointsJson
                    )
                    ChargingHistoryDbHelper.getInstance(context).insertRecord(record)
                    BatteryCapacityManager.getInstance(context).onChargingSessionArchived(record)
                    hasPersistedCurrentSession = true
                    lastPersistedStartTimestamp = currentSummary.startTimestamp
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            currentSummary = currentSummary.copy(
                endTimestamp = effectiveEndTs,
                currentLevel = realEndLevel,
                isCharging = false,
                chargedEnergyWh = finalChargedEnergyWh,
                avgPowerWatts = finalAvgPower
            )
            saveChargingSessionToPrefs()
            reconciled = true
        } else if (!currentSummary.isCharging && confirmedCharging) {
            // 场景 2：当前实际在充电，但上次记录为未充电
            val hasValidPoints = synchronized(samplePoints) { samplePoints.isNotEmpty() }
            val isRecentSession = currentSummary.startTimestamp > 0L &&
                    !hasPersistedCurrentSession &&
                    currentSummary.startTimestamp != lastPersistedStartTimestamp &&
                    (now - currentSummary.endTimestamp).coerceAtLeast(0L) < MICRO_DISCONNECT_RECONNECT_MS &&
                    currentLevel >= (currentSummary.currentLevel - 2)

            if (hasValidPoints && isRecentSession) {
                // 平滑接续：恢复进行中状态，保持累计时长、充入能量与历史采样点连续性
                isCurrentlyCharging = true
                currentSummary = currentSummary.copy(
                    isCharging = true,
                    endTimestamp = now,
                    currentLevel = currentLevel,
                    chargeType = if (currentChargeType.isNotEmpty() && currentChargeType != "未充电") currentChargeType else currentSummary.chargeType
                )
                saveChargingSessionToPrefs()
                reconciled = true
            } else {
                // 真正的新一轮充电周期（如拔掉已久后重新插入）
                onPowerConnected(currentLevel, currentChargeType)
                reconciled = true
            }
        } else if (!currentSummary.isCharging && !confirmedCharging) {
            // 场景 3：均未充电，首先检查是否存在未归档的孤儿充电会话（如应用曾被强制杀死且未触发拔电回调）
            val sampleLastPoint = synchronized(samplePoints) { samplePoints.lastOrNull() }
            val sampleLastLevel = sampleLastPoint?.batteryLevel ?: -1
            val sampleMaxLevel = synchronized(samplePoints) { samplePoints.maxOfOrNull { it.batteryLevel } } ?: -1
            val effectiveEndTs = if (sampleLastPoint != null && sampleLastPoint.timestamp > 0L) {
                sampleLastPoint.timestamp
            } else if (currentSummary.endTimestamp > 0L) {
                currentSummary.endTimestamp
            } else {
                currentSummary.endTimestamp.coerceAtLeast(currentSummary.startTimestamp)
            }
            val orphanDuration = (effectiveEndTs - currentSummary.startTimestamp).coerceAtLeast(0L)
            val candidateEnd = maxOf(
                currentSummary.currentLevel,
                sampleLastLevel,
                sampleMaxLevel,
                currentSummary.startLevel + currentSummary.screenOffLevelGain
            ).coerceIn(0, 100)
            val orphanLevelGain = (candidateEnd - currentSummary.startLevel).coerceAtLeast(0)
            val isOrphanUnsaved = currentSummary.startTimestamp > 0L &&
                    !hasPersistedCurrentSession &&
                    currentSummary.startTimestamp != lastPersistedStartTimestamp &&
                    (orphanDuration >= 10000L || currentSummary.chargedEnergyWh > 0.005f || orphanLevelGain > 0)

            if (isOrphanUnsaved) {
                try {
                    val snapshotPoints = synchronized(samplePoints) { samplePoints.toList() }
                    val pointsJson = ChargingHistoryRecord.pointsToJson(snapshotPoints)
                    val record = createHistoryRecordFromSummary(
                        summary = currentSummary,
                        endTimestamp = effectiveEndTs,
                        durationMs = orphanDuration,
                        endLevel = candidateEnd,
                        levelGain = orphanLevelGain,
                        chargedEnergyWh = currentSummary.chargedEnergyWh,
                        avgPowerWatts = currentSummary.avgPowerWatts,
                        pointsJson = pointsJson
                    )
                    ChargingHistoryDbHelper.getInstance(context).insertRecord(record)
                    BatteryCapacityManager.getInstance(context).onChargingSessionArchived(record)
                    hasPersistedCurrentSession = true
                    lastPersistedStartTimestamp = currentSummary.startTimestamp
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        return reconciled
    }


    /**
     * 查询系统底层当前最新的电池广播运行参数，内部具备 3000ms 短期内存防抖缓存，
     * 单次广播读取同时解析充电状态、接口类型、电量、电压、温度与电流，
     * 彻底消除每秒多次重复向系统跨进程注册 [Intent.ACTION_BATTERY_CHANGED] 粘性广播造成的锁争用与 CPU 唤醒。
     *
     * @param force 是否强制跨进程刷新而不读取缓存
     * @return 电池最新运行参数实体 [CachedSystemBatteryStatus]
     */
    private fun getOrRefreshSystemBatteryStatus(force: Boolean = false): CachedSystemBatteryStatus {
        val now = System.currentTimeMillis()
        val cached = cachedSystemStatus
        if (!force && cached != null && (now - cached.timestamp) < 3_000L) {
            return cached
        }
        return synchronized(this) {
            val inner = cachedSystemStatus
            if (!force && inner != null && (now - inner.timestamp) < 3_000L) {
                return inner
            }
            val intentFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = context.registerReceiver(null, intentFilter)
            val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val plugged = batteryStatus?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL ||
                    plugged > 0

            val isWireless = (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 ||
                    (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU && (plugged and BatteryManager.BATTERY_PLUGGED_DOCK) != 0)
            val isAc = (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0
            val isUsb = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0

            val chargeType = when {
                isWireless -> "无线充电"
                isAc -> "交流快充"
                isUsb -> "USB充电"
                else -> if (charging) "外部供电" else "未充电"
            }

            val rawLevel = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val level = if (rawLevel in 0..100) rawLevel else 0
            val tempRaw = batteryStatus?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
            val temp = if (tempRaw > 0) tempRaw / 10f else null
            val voltRaw = batteryStatus?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
            val volt = if (voltRaw > 0) com.battery.analysis.util.BatteryUnitNormalizer.normalizeVoltageVolts(voltRaw.toLong()) else null

            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val rawCurrent = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
            val currentMa = if (rawCurrent != 0 && rawCurrent != Int.MIN_VALUE) {
                val curMa = com.battery.analysis.util.BatteryUnitNormalizer.normalizeCurrentMa(rawCurrent.toLong(), charging)
                var isNetDischarging = rawCurrent < 0 || status == BatteryManager.BATTERY_STATUS_DISCHARGING || status == BatteryManager.BATTERY_STATUS_NOT_CHARGING
                if (CurrentCalibrationManager.isEffectiveInvertPolarity(context)) {
                    isNetDischarging = !isNetDischarging
                }
                if (isNetDischarging) -curMa else curMa
            } else null

            isCurrentlyCharging = charging
            val newStatus = CachedSystemBatteryStatus(
                timestamp = now,
                isCharging = charging,
                chargeType = chargeType,
                level = level,
                voltageVolts = volt,
                temperatureCelsius = temp,
                currentMa = currentMa
            )
            cachedSystemStatus = newStatus
            newStatus
        }
    }

    /**
     * 实时检测系统当前是否处于充电状态及充电接口类型。
     *
     * @param force 是否强制穿透 3000ms 缓存刷新底层广播数据
     * @return 包含Pair(是否在充电, 充电类型文本)
     */
    fun checkCurrentSystemChargingState(force: Boolean = false): Pair<Boolean, String> {
        val status = getOrRefreshSystemBatteryStatus(force)
        return Pair(status.isCharging, status.chargeType)
    }

    /**
     * 判断当前系统是否正在充电。
     *
     * @return 若正在充电返回 true，否则返回 false
     */
    fun isCharging(): Boolean {
        return checkCurrentSystemChargingState().first
    }

    /**
     * 当检测到连接充电器或系统由放电转为充电时调用，初始化全新充电统计周期。
     * 具备完善的会话幂等防重与平滑接续守卫：
     * 1. 若底层系统当前正处于充电中且当前会话已有有效采样数据，仅同步接口类型与当前电量，严禁清空历史采样点；
     * 2. 若发生无线充电放置微调、温控保护短暂断开或车载颠簸等短时间微断开（180 秒内）重新握手恢复，平滑接续原有会话，杜绝历史采样点丢失。
     *
     * @param initialLevel 当前接入时刻的电池电量百分比
     * @param chargeType 充电连接类型
     */
    fun onPowerConnected(initialLevel: Int, chargeType: String) {
        val now = System.currentTimeMillis()
        val (isSysCharging, sysChargeType) = checkCurrentSystemChargingState(force = true)
        val hasPoints = synchronized(samplePoints) { samplePoints.isNotEmpty() }
        val hasOngoingSession = currentSummary.isCharging && currentSummary.startTimestamp > 0L

        // 幂等防重守卫 1：若底层系统当前确在充电，且当前内存中已有进行中的有效充电会话，
        // 且未被归档、距离上次采样在连续窗口内且电量未跌落，判定为同一充电周期的重复通知或生命周期重入事件，严禁清空采样点与重置会话！
        val isRecentActive = (now - currentSummary.endTimestamp).coerceAtLeast(0L) < ACTIVE_CHARGING_STALE_TIMEOUT_MS &&
                !hasPersistedCurrentSession &&
                (currentSummary.startTimestamp == 0L || currentSummary.startTimestamp != lastPersistedStartTimestamp) &&
                (initialLevel <= 0 || initialLevel >= (currentSummary.currentLevel - 2))

        if (isSysCharging && hasOngoingSession && hasPoints && isRecentActive) {
            isCurrentlyCharging = true
            val effectiveType = if (chargeType.isNotEmpty() && chargeType != "未充电") chargeType else sysChargeType
            if (effectiveType.isNotEmpty() && effectiveType != currentSummary.chargeType) {
                currentSummary = currentSummary.copy(
                    chargeType = effectiveType,
                    currentLevel = if (initialLevel > 0) initialLevel else currentSummary.currentLevel
                )
                saveChargingSessionToPrefs()
            }
            return
        }

        // 幂等防重守卫 2（无线充电短时微断开/温控保护/线圈晃动平滑接续）：
        // 若当前会话已有有效采样点，且未被归档，且距离上次断开时间非常短（如 180 秒内），且电量未跌落，
        // 判定为同一充电会话的物理短暂微断开后自动重新握手恢复，平滑接续当前会话，严禁清空历史采样点！
        val isRecentSession = currentSummary.startTimestamp > 0L &&
                !hasPersistedCurrentSession &&
                (currentSummary.startTimestamp == 0L || currentSummary.startTimestamp != lastPersistedStartTimestamp) &&
                (now - currentSummary.endTimestamp).coerceAtLeast(0L) < MICRO_DISCONNECT_RECONNECT_MS &&
                (initialLevel <= 0 || initialLevel >= (currentSummary.currentLevel - 2))
        if (hasPoints && isRecentSession) {
            isCurrentlyCharging = true
            val effectiveType = if (chargeType.isNotEmpty() && chargeType != "未充电") chargeType else sysChargeType
            currentSummary = currentSummary.copy(
                isCharging = true,
                endTimestamp = now,
                currentLevel = if (initialLevel > 0) initialLevel else currentSummary.currentLevel,
                chargeType = if (effectiveType.isNotEmpty() && effectiveType != "未充电") effectiveType else currentSummary.chargeType
            )
            saveChargingSessionToPrefs()
            return
        }

        isCurrentlyCharging = true
        hasPersistedCurrentSession = false
        lastPersistedStartTimestamp = 0L

        val sysStatus = getOrRefreshSystemBatteryStatus(force = true)
        val fallbackTemp = sysStatus.temperatureCelsius
        val fallbackVolt = sysStatus.voltageVolts

        // 优先采用JNI / sysfs 硬件直读通道获取无滤波瞬时快充物理指标
        val hwSample = com.battery.analysis.util.SysfsBatterySampler.sampleHardwareCharging(
            context = context,
            fallbackVoltageVolts = fallbackVolt,
            fallbackTempCelsius = fallbackTemp
        )

        val currentVolt = hwSample?.voltageVolts ?: (fallbackVolt ?: 0f)
        val currentMa = hwSample?.currentMa ?: (sysStatus.currentMa ?: 0f)
        val currentTemp = hwSample?.temperatureCelsius ?: (fallbackTemp ?: 0f)
        val rawPower = hwSample?.powerWatts ?: com.battery.analysis.util.BatteryUnitNormalizer.calculatePowerWatts(currentVolt, currentMa, isCharging = true)
        val currentPower = rawPower

        lastSampleTimestamp = now
        lastSampleLevel = initialLevel
        lastSamplePower = currentPower
        lastSampleCurrentMa = max(0f, currentMa)
        val startCounterMah = readCurrentChargeCounterMah(initialLevel)

        synchronized(samplePoints) {
            samplePoints.clear()
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive ?: true

        val firstPoint = ChargingSamplePoint(
            timestamp = now,
            powerWatts = currentPower,
            batteryLevel = initialLevel,
            temperature = currentTemp,
            voltageVolts = currentVolt,
            currentMa = currentMa,
            isScreenOn = isInteractive
        )
        synchronized(samplePoints) {
            samplePoints.add(firstPoint)
        }

        currentSummary = ChargingSessionSummary(
            startTimestamp = now,
            endTimestamp = now,
            startLevel = initialLevel,
            currentLevel = initialLevel,
            maxPowerWatts = max(0f, currentPower),
            avgPowerWatts = max(0f, currentPower),
            maxTemperature = currentTemp,
            avgTemperature = currentTemp,
            chargedEnergyWh = 0f,
            chargeType = chargeType,
            isCharging = true,
            screenOffDurationMs = 0L,
            screenOffLevelGain = 0,
            screenOffEnergyWh = 0f,
            chargedMah = 0f,
            screenOffChargedMah = 0f,
            chargeCounterStartMah = startCounterMah,
            chargeCounterDeltaMah = 0f
        )

        saveChargingSessionToPrefs()
    }

    /**
     * 周期性采样并记录当前瞬时充电指标（功率、电量、温度、电压与电流），同时累计息屏充电数据。
     * 优先通过 JNI / sysfs 原生内核文件描述符直读芯片寄存器，
     * 绕过 Android Framework 低通滤波，并在权限受限时自动平滑降级至 Shizuku 与 BatteryManager 兜底。
     *
     * @return 采样生成的最新 [ChargingSamplePoint] 数据点，若未在充电则返回最新合成点
     */
    fun sampleCurrentPoint(): ChargingSamplePoint {
        val now = System.currentTimeMillis()
        val sysStatus = getOrRefreshSystemBatteryStatus()
        val charging = sysStatus.isCharging
        val type = sysStatus.chargeType

        val level = sysStatus.level
        val fallbackTemp = sysStatus.temperatureCelsius
        val fallbackVolt = sysStatus.voltageVolts

        //  JNI / sysfs 硬件直读通道获取真实瞬时快充物理指标
        val hwSample = com.battery.analysis.util.SysfsBatterySampler.sampleHardwareCharging(
            context = context,
            fallbackVoltageVolts = fallbackVolt,
            fallbackTempCelsius = fallbackTemp
        )

        val volt = hwSample?.voltageVolts ?: (fallbackVolt ?: 0f)
        val curMa = hwSample?.currentMa ?: (sysStatus.currentMa ?: 0f)
        val temp = hwSample?.temperatureCelsius ?: (fallbackTemp ?: 0f)
        val rawPower = hwSample?.powerWatts ?: com.battery.analysis.util.BatteryUnitNormalizer.calculatePowerWatts(volt, curMa, charging)
        val power = rawPower

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive ?: true

        val point = ChargingSamplePoint(
            timestamp = now,
            powerWatts = power,
            batteryLevel = level,
            temperature = temp,
            voltageVolts = volt,
            currentMa = curMa,
            isScreenOn = isInteractive
        )

        // 核心守卫：若当前设备未处于充电状态（处于放电使用中），仅返回瞬时点供 UI 读数展示，
        // 严禁向充电走势折线图追加放电数据点，严禁更新充电会话指标与时间戳！
        if (!charging) {
            return point
        }

        // 核心会话有效性守卫：检测当前是否存在合法且进行中的活跃充电会话。
        // 若当前未处于充电会话中、会话已持久化归档、距离上次采样超过 180 秒（微断开超时）或电量发生明显下跌：
        // 判定为全新充电周期启动！必须立即调用 onPowerConnected 初始化开启全新会话，绝不允许向旧会话盲目追加采样点！
        val hasActiveOngoingSession = isCurrentlyCharging &&
                currentSummary.isCharging &&
                currentSummary.startTimestamp > 0L &&
                !hasPersistedCurrentSession &&
                (currentSummary.startTimestamp != lastPersistedStartTimestamp) &&
                (now - currentSummary.endTimestamp).coerceAtLeast(0L) <= ACTIVE_CHARGING_STALE_TIMEOUT_MS &&
                (level <= 0 || level >= (currentSummary.currentLevel - 2))

        if (!hasActiveOngoingSession) {
            onPowerConnected(level, type)
            return synchronized(samplePoints) { samplePoints.lastOrNull() } ?: point
        }

        // 梯形数值积分微元：同步计算全分辨率能量增量 dE (Wh) 与净电荷增量 dQ (mAh)
        var deltaEnergyWh = 0f
        var deltaChargeMah = 0f
        if (lastSampleTimestamp > 0L && now > lastSampleTimestamp) {
            val dtMs = (now - lastSampleTimestamp).coerceAtLeast(0L)
            if (dtMs in 100L..ACTIVE_CHARGING_STALE_TIMEOUT_MS) {
                val avgSlicePower = (lastSamplePower.coerceAtLeast(0f) + power.coerceAtLeast(0f)) / 2f
                val dtHours = dtMs / 3600000.0
                val powerEnergy = (avgSlicePower * dtHours).toFloat()

                val avgSliceCurrentMa = (lastSampleCurrentMa.coerceAtLeast(0f) + curMa.coerceAtLeast(0f)) / 2f
                val integratedMah = (avgSliceCurrentMa * dtHours).toFloat()
                if (integratedMah.isFinite() && integratedMah > 0f) {
                    deltaChargeMah = integratedMah
                }

                val designCapMah = NormalApiProvider.getDesignCapacity(context) ?: 0f
                val deltaLevel = (level - lastSampleLevel).coerceAtLeast(0)
                val levelEnergy = if (designCapMah > 0f && volt > 0f) {
                    (deltaLevel / 100.0f) * designCapMah * volt / 1000.0f
                } else 0f

                // 若物理功率微积分有效优先采用；若硬件传感器受限读数为0且电量有净增，则使用电量增量物理守恒兜底
                deltaEnergyWh = if (powerEnergy > 0.00001f) {
                    powerEnergy
                } else if (deltaLevel > 0) {
                    levelEnergy
                } else {
                    0f
                }
            }
        }

        // 息屏采样与增量累计逻辑（允许长达 30 分钟的慢充广播间距同步累计，不再错误截断在 120s）
        var deltaScreenOffMs = 0L
        var deltaScreenOffEnergy = 0f
        var deltaScreenOffChargeMah = 0f
        var deltaScreenOffGain = 0

        if (!isInteractive && charging) {
            if (lastSampleTimestamp > 0L) {
                val dt = (now - lastSampleTimestamp).coerceIn(0L, ACTIVE_CHARGING_STALE_TIMEOUT_MS)
                deltaScreenOffMs = dt
                deltaScreenOffEnergy = deltaEnergyWh
                deltaScreenOffChargeMah = deltaChargeMah
            }
            if (lastSampleLevel in 0..100 && level > lastSampleLevel) {
                deltaScreenOffGain = level - lastSampleLevel
            }
        }
        lastSampleTimestamp = now
        lastSampleLevel = level
        lastSamplePower = power
        lastSampleCurrentMa = max(0f, curMa)
        val latestCounterMah = readCurrentChargeCounterMah(level)

        synchronized(samplePoints) {
            // 若长时间跨度或列表为空，初始化首点
            if (samplePoints.isEmpty()) {
                currentSummary = currentSummary.copy(
                    startTimestamp = now,
                    startLevel = level,
                    chargeType = type,
                    isCharging = charging
                )
            }
            samplePoints.add(point)
            // 采用按时间跨度保间距抽稀替代按下标删奇数点，防止长时息屏慢充区间被误抽稀成大断层
            if (samplePoints.size > 2000) {
                val compacted = ChargingHistoryRecord.downsamplePreservingGaps(samplePoints, maxPoints = 1500)
                samplePoints.clear()
                samplePoints.addAll(compacted)
            }
        }

        // 重新计算并汇总指标
        updateSummaryMetrics(
            latestPoint = point,
            chargeType = type,
            isCharging = charging,
            deltaEnergyWh = deltaEnergyWh,
            deltaChargeMah = deltaChargeMah,
            deltaScreenOffMs = deltaScreenOffMs,
            deltaScreenOffGain = deltaScreenOffGain,
            deltaScreenOffEnergy = deltaScreenOffEnergy,
            deltaScreenOffChargeMah = deltaScreenOffChargeMah,
            latestCounterMah = latestCounterMah
        )

        // 极致低功耗设计：日常采样纯内存追加，每积累 60 个点（约 1~2 分钟）或超过 2 分钟才异步落盘一次，
        // 彻底消除每秒为 500 个点频繁全量创建 JSONObject 与 SharedPreferences 频繁写盘开销
        unsavedChargingPointsCount++
        val nowMs = System.currentTimeMillis()
        if (unsavedChargingPointsCount >= 60 || (nowMs - lastChargingSaveTimeMs >= 120_000L && unsavedChargingPointsCount >= 10)) {
            unsavedChargingPointsCount = 0
            lastChargingSaveTimeMs = nowMs
            flushChargingSessionToPrefsAsync()
        }

        return point
    }

    /**
     * 异步持久化充电会话与采样点至本地 SharedPreferences，避免阻塞采样轮询线程。
     */
    fun flushChargingSessionToPrefsAsync() {
        chargingDiskExecutor.execute {
            saveChargingSessionToPrefs()
        }
    }

    /**
     * 读取系统当前底层硬件库仑计（BATTERY_PROPERTY_CHARGE_COUNTER）并换算为标准 mAh。
     *
     * @param levelHint 可选的当前电量百分比（0..100），用于辅助区分驱动量纲
     * @return 当前剩余物理电荷量（mAh），无效或硬件不支持时返回 0f
     */
    private fun readCurrentChargeCounterMah(levelHint: Int? = null): Float {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return 0f
            val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).toLong()
            com.battery.analysis.util.BatteryUnitNormalizer.normalizeChargeCounterToMah(raw, levelHint)
        } catch (_: Throwable) {
            0f
        }
    }

    /**
     * 从会话统计摘要与快照采样点列表构建待持久化的 [ChargingHistoryRecord] 归档实体。
     * 统一收敛四处归档构建路径，保证全分辨率安时积分账本与硬件库仑计差值字段一致落库。
     *
     * @param summary 当前充电统计摘要实体
     * @param endTimestamp 会话结束时间戳（毫秒）
     * @param durationMs 会话总持续时长（毫秒）
     * @param endLevel 会话结束时电量百分比
     * @param levelGain 净充入电量百分比
     * @param chargedEnergyWh 最终累计充入能量（Wh）
     * @param avgPowerWatts 最终平均充电功率（W）
     * @param pointsJson 已按时间分层保间距抽稀后的采样点 JSON 串
     * @param chargeCounterDeltaOverride 可选的最新硬件库仑计净变化量（mAh）
     * @return 构建完成的 [ChargingHistoryRecord] 历史记录
     */
    private fun createHistoryRecordFromSummary(
        summary: ChargingSessionSummary,
        endTimestamp: Long,
        durationMs: Long,
        endLevel: Int,
        levelGain: Int,
        chargedEnergyWh: Float,
        avgPowerWatts: Float,
        pointsJson: String,
        chargeCounterDeltaOverride: Float? = null
    ): ChargingHistoryRecord {
        val recordTime = dateFormatter.get()!!.format(Date(endTimestamp))
        return ChargingHistoryRecord(
            id = endTimestamp,
            recordTime = recordTime,
            startTimestamp = summary.startTimestamp,
            endTimestamp = endTimestamp,
            durationMs = durationMs,
            startLevel = summary.startLevel,
            endLevel = endLevel,
            levelGain = levelGain,
            chargedEnergyWh = chargedEnergyWh,
            avgPowerWatts = avgPowerWatts,
            maxPowerWatts = summary.maxPowerWatts,
            maxTemperature = summary.maxTemperature,
            chargeType = summary.chargeType,
            screenOffDurationMs = summary.screenOffDurationMs,
            screenOffLevelGain = summary.screenOffLevelGain,
            screenOffEnergyWh = summary.screenOffEnergyWh,
            samplePointsJson = pointsJson,
            chargedMah = summary.chargedMah,
            screenOffChargedMah = summary.screenOffChargedMah,
            chargeCounterDeltaMah = chargeCounterDeltaOverride ?: summary.chargeCounterDeltaMah
        )
    }

    /**
     * 根据新加入的采样点动态更新内存中的会话摘要指标，并累加息屏统计数据与全分辨率安时积分主账本。
     *
     * @param latestPoint 最新采样的物理数据点
     * @param chargeType 当前充电类型
     * @param isCharging 是否正在充电
     * @param deltaEnergyWh 本周期新增充入能量（Wh）
     * @param deltaChargeMah 本周期基于瞬时电池电流积分得到的净充入电荷量（mAh）
     * @param deltaScreenOffMs 本周期新增息屏时长（毫秒）
     * @param deltaScreenOffGain 本周期新增息屏充入电量百分比增量
     * @param deltaScreenOffEnergy 本周期新增息屏充入能量（Wh）
     * @param deltaScreenOffChargeMah 本周期息屏充电净充入电荷量（mAh）
     * @param latestCounterMah 最新读取的硬件库仑计剩余电荷量（mAh，<=0 表示无效）
     */
    private fun updateSummaryMetrics(
        latestPoint: ChargingSamplePoint,
        chargeType: String,
        isCharging: Boolean,
        deltaEnergyWh: Float,
        deltaChargeMah: Float = 0f,
        deltaScreenOffMs: Long = 0L,
        deltaScreenOffGain: Int = 0,
        deltaScreenOffEnergy: Float = 0f,
        deltaScreenOffChargeMah: Float = 0f,
        latestCounterMah: Float = 0f
    ) {
        // O(1) 增量更新：仅与当前最大值比较，无需遍历全部历史点
        val newMaxP = if (latestPoint.powerWatts > 0f && latestPoint.powerWatts > currentSummary.maxPowerWatts) {
            latestPoint.powerWatts
        } else {
            currentSummary.maxPowerWatts
        }
        val newMaxT = if (latestPoint.temperature > currentSummary.maxTemperature) {
            latestPoint.temperature
        } else {
            currentSummary.maxTemperature
        }

        // 采用时序微元持续累加充入能量 Wh 与全分辨率电荷 mAh，保证单调递增，绝不因后续抽稀丢失已累计积分
        val accumulatedEnergyWh = (currentSummary.chargedEnergyWh + deltaEnergyWh).coerceAtLeast(0f)
        val accumulatedChargeMah = (currentSummary.chargedMah + deltaChargeMah.coerceAtLeast(0f)).coerceAtLeast(0f)
        val accumulatedOffChargeMah = (currentSummary.screenOffChargedMah + deltaScreenOffChargeMah.coerceAtLeast(0f)).coerceAtLeast(0f)

        val effectiveStartCounter = if (currentSummary.chargeCounterStartMah > 0f) {
            currentSummary.chargeCounterStartMah
        } else {
            latestCounterMah.takeIf { it > 0f } ?: 0f
        }
        val effectiveCounterDelta = if (effectiveStartCounter > 0f && latestCounterMah > effectiveStartCounter) {
            latestCounterMah - effectiveStartCounter
        } else {
            currentSummary.chargeCounterDeltaMah
        }

        val levelGain = (latestPoint.batteryLevel - currentSummary.startLevel).coerceAtLeast(0)
        val durationHours = ((latestPoint.timestamp - currentSummary.startTimestamp).coerceAtLeast(0L)) / 3600000.0f
        val designCapMah = NormalApiProvider.getDesignCapacity(context) ?: 0f
        val levelGainEnergyWh = if (designCapMah > 0f && latestPoint.voltageVolts > 0f) {
            (levelGain / 100.0f) * designCapMah * latestPoint.voltageVolts / 1000.0f
        } else {
            0f
        }

        val finalChargedWh = if (accumulatedEnergyWh > 0.005f) {
            accumulatedEnergyWh
        } else if (levelGain > 0) {
            levelGainEnergyWh
        } else {
            0f
        }

        val avgP = if (durationHours > 0.001f && finalChargedWh > 0f) {
            finalChargedWh / durationHours
        } else if (latestPoint.powerWatts > 0f) {
            latestPoint.powerWatts
        } else {
            currentSummary.avgPowerWatts
        }

        // O(1) 更新平均温度：用已存的 avgTemperature 和新点做指数平滑（避免全量求和）
        val pointCount = synchronized(samplePoints) { samplePoints.size }.coerceAtLeast(1)
        val newAvgT = if (pointCount <= 1) {
            latestPoint.temperature
        } else {
            // 指数移动平均（EMA）近似：新均值 = 旧均值 * (n-1)/n + 新点/n
            currentSummary.avgTemperature * ((pointCount - 1).toFloat() / pointCount) +
                    latestPoint.temperature / pointCount
        }

        currentSummary = currentSummary.copy(
            endTimestamp = latestPoint.timestamp,
            currentLevel = latestPoint.batteryLevel,
            maxPowerWatts = newMaxP,
            avgPowerWatts = avgP,
            maxTemperature = newMaxT,
            avgTemperature = newAvgT,
            chargedEnergyWh = finalChargedWh,
            chargeType = if (chargeType.isNotEmpty()) chargeType else currentSummary.chargeType,
            isCharging = isCharging,
            screenOffDurationMs = currentSummary.screenOffDurationMs + deltaScreenOffMs,
            screenOffLevelGain = currentSummary.screenOffLevelGain + deltaScreenOffGain,
            screenOffEnergyWh = currentSummary.screenOffEnergyWh + deltaScreenOffEnergy,
            chargedMah = accumulatedChargeMah,
            screenOffChargedMah = accumulatedOffChargeMah,
            chargeCounterStartMah = effectiveStartCounter,
            chargeCounterDeltaMah = effectiveCounterDelta
        )
    }

    /**
     * 当断开充电器（拔出电源）时触发，固化本次充电周期的完整数据，并自动归档至充电历史数据库中。
     * 内部具备线程级互斥加锁（@Synchronized）与会话持久化状态守卫，杜绝 Service 与 Receiver
     * 并发广播导致的重复归档，确保每次拔电仅生成唯一一份充电历史记录。
     *
     * 针对慢充、边充边用（高负载看视频/游戏）工况进行全面加固：
     * 1. 严格使用拔电物理时刻与会话起始时刻之差核算持续时长，杜绝依赖旧采样时间戳导致时长计算归零；
     * 2. 拔电瞬间强制向系统查询断电时刻真实底层物理电量，杜绝因内存变量滞后导致电量增量归零；
     * 3. 能量微积分在物理功率为 0 或负（边充边用净放电）但电量实际净增时，依据电池额定容量与真实电压进行物理守恒补偿；
     * 4. 充电持续时长超过 10 秒或充入能量大于 0.005Wh 或有电量增量时，100% 持久化入库。
     */
    @Synchronized
    fun onPowerDisconnected() {
        // 1. 若当前会话已被归档持久化过，或者与上一次已归档的会话起始时间相同，直接拦截退出
        if (hasPersistedCurrentSession || (currentSummary.startTimestamp > 0L && currentSummary.startTimestamp == lastPersistedStartTimestamp)) {
            isCurrentlyCharging = false
            return
        }

        // 2. 若当前并未处于充电中状态，直接退出
        if (!isCurrentlyCharging && !currentSummary.isCharging) {
            return
        }

        isCurrentlyCharging = false
        val now = System.currentTimeMillis()

        // 关键修正 1：严格以拔电时刻当前系统时间与起始时刻差值核准持续时长，杜绝依赖旧 endTimestamp
        val duration = if (currentSummary.startTimestamp > 0L) {
            (now - currentSummary.startTimestamp).coerceAtLeast(0L)
        } else {
            currentSummary.getDurationMs()
        }

        // 关键修正 2：主动向系统跨进程查询断电瞬间真实的物理电量与电压，并结合采样点与息屏增量进行完备守卫
        val sysStatus = getOrRefreshSystemBatteryStatus(force = true)
        val sampleLastPoint = synchronized(samplePoints) { samplePoints.lastOrNull() }
        val sampleLastLevel = sampleLastPoint?.batteryLevel ?: -1
        val sampleMaxLevel = synchronized(samplePoints) { samplePoints.maxOfOrNull { it.batteryLevel } } ?: -1
        val safeSysLevel = if (sysStatus.level in 1..100) sysStatus.level else -1
        val candidateEndLevel = maxOf(
            safeSysLevel,
            sampleLastLevel,
            sampleMaxLevel,
            currentSummary.currentLevel,
            currentSummary.startLevel + currentSummary.screenOffLevelGain
        )
        val realEndLevel = candidateEndLevel.coerceIn(0, 100)
        val levelGain = (realEndLevel - currentSummary.startLevel).coerceAtLeast(0)

        // 关键修正 3：能量守恒补偿，当慢充边充边用导致微积分读数不足但电量实际有净增时，基于真实额定容量补偿能量
        val accumulatedEnergy = currentSummary.chargedEnergyWh
        val designCapMah = NormalApiProvider.getDesignCapacity(context) ?: 0f
        val volt = sysStatus.voltageVolts ?: (samplePoints.lastOrNull()?.voltageVolts ?: 3.85f)
        val levelGainEnergyWh = if (designCapMah > 0f && volt > 0f && levelGain > 0) {
            (levelGain / 100.0f) * designCapMah * volt / 1000.0f
        } else {
            0f
        }
        val finalEnergy = if (accumulatedEnergy > 0.005f) {
            accumulatedEnergy
        } else if (levelGain > 0) {
            levelGainEnergyWh
        } else {
            accumulatedEnergy
        }

        val durationHours = duration / 3600000.0f
        val finalAvgPower = if (durationHours > 0.001f && finalEnergy > 0f) {
            finalEnergy / durationHours
        } else {
            currentSummary.avgPowerWatts
        }

        // 关键修正 4：断电收尾采样点补齐，确保时序走势图首尾连续的同时不以 0f 拖垮最后一个梯形积分切片
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive ?: true
        val latestCounterMah = readCurrentChargeCounterMah(realEndLevel)
        val finalCounterDelta = if (currentSummary.chargeCounterStartMah > 0f && latestCounterMah > currentSummary.chargeCounterStartMah) {
            latestCounterMah - currentSummary.chargeCounterStartMah
        } else {
            currentSummary.chargeCounterDeltaMah
        }

        synchronized(samplePoints) {
            val lastPoint = samplePoints.lastOrNull()
            if (lastPoint != null && (now - lastPoint.timestamp) in 100L..15_000L && lastPoint.batteryLevel != realEndLevel) {
                samplePoints.add(
                    ChargingSamplePoint(
                        timestamp = now,
                        powerWatts = 0f,
                        batteryLevel = realEndLevel,
                        temperature = sysStatus.temperatureCelsius ?: lastPoint.temperature,
                        voltageVolts = volt,
                        currentMa = lastPoint.currentMa,
                        isScreenOn = isInteractive
                    )
                )
            }
        }

        currentSummary = currentSummary.copy(
            endTimestamp = now,
            currentLevel = realEndLevel,
            isCharging = false,
            chargedEnergyWh = finalEnergy,
            avgPowerWatts = finalAvgPower,
            chargeCounterDeltaMah = finalCounterDelta
        )
        saveChargingSessionToPrefs()

        // 3. 充电持续时长超过 10 秒或充入能量大于 0.005Wh 或有电量增量时，自动持久化至充电历史数据库
        if (duration >= 10000L || finalEnergy > 0.005f || levelGain > 0) {
            try {
                val snapshotPoints = synchronized(samplePoints) { samplePoints.toList() }
                val pointsJson = ChargingHistoryRecord.pointsToJson(snapshotPoints)
                val record = createHistoryRecordFromSummary(
                    summary = currentSummary,
                    endTimestamp = now,
                    durationMs = duration,
                    endLevel = realEndLevel,
                    levelGain = levelGain,
                    chargedEnergyWh = finalEnergy,
                    avgPowerWatts = finalAvgPower,
                    pointsJson = pointsJson,
                    chargeCounterDeltaOverride = finalCounterDelta
                )
                ChargingHistoryDbHelper.getInstance(context).insertRecord(record)
                BatteryCapacityManager.getInstance(context).onChargingSessionArchived(record)
                hasPersistedCurrentSession = true
                lastPersistedStartTimestamp = currentSummary.startTimestamp
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * 获取当前所有充电采样点列表的不可变副本。
     *
     * @return 采样点列表 [List]
     */
    fun getSamplePoints(): List<ChargingSamplePoint> {
        return synchronized(samplePoints) { samplePoints.toList() }
    }

    /**
     * 获取当前或最近一次的充电统计摘要信息。
     *
     * @return 充电摘要实体 [ChargingSessionSummary]
     */
    fun getCurrentSummary(): ChargingSessionSummary {
        return currentSummary
    }

    /**
     * 清空重置当前充电统计数据与图表走势。
     */
    fun resetChargingStats() {
        synchronized(samplePoints) {
            samplePoints.clear()
        }
        val (charging, type) = checkCurrentSystemChargingState()
        val provider = NormalApiProvider()
        val info = provider.getBatteryInfo(context)
        val level = info.level ?: 50
        val now = System.currentTimeMillis()

        currentSummary = ChargingSessionSummary(
            startTimestamp = now,
            endTimestamp = now,
            startLevel = level,
            currentLevel = level,
            chargeType = type,
            isCharging = charging,
            screenOffDurationMs = 0L,
            screenOffLevelGain = 0,
            screenOffEnergyWh = 0f
        )
        lastSampleTimestamp = 0L
        lastSampleLevel = -1
        lastSamplePower = 0f
        lastSampleCurrentMa = 0f
        hasPersistedCurrentSession = false
        lastPersistedStartTimestamp = 0L
        prefs.edit().clear().apply()
    }

    /**
     * 将当前充电会话摘要与采样点持久化存入本地 SharedPreferences。
     * 采样点采用跨越全局时间轴的等距均匀抽样，最多保存 500 个点，确保图表恢复后完整呈现从头至尾的时间跨度。
     */
    private fun saveChargingSessionToPrefs() {
        try {
            val summaryJson = JSONObject().apply {
                put("startTimestamp", currentSummary.startTimestamp)
                put("endTimestamp", currentSummary.endTimestamp)
                put("startLevel", currentSummary.startLevel)
                put("currentLevel", currentSummary.currentLevel)
                put("maxPowerWatts", currentSummary.maxPowerWatts.toDouble())
                put("avgPowerWatts", currentSummary.avgPowerWatts.toDouble())
                put("maxTemperature", currentSummary.maxTemperature.toDouble())
                put("avgTemperature", currentSummary.avgTemperature.toDouble())
                put("chargedEnergyWh", currentSummary.chargedEnergyWh.toDouble())
                put("chargeType", currentSummary.chargeType)
                put("isCharging", currentSummary.isCharging)
                put("screenOffDurationMs", currentSummary.screenOffDurationMs)
                put("screenOffLevelGain", currentSummary.screenOffLevelGain)
                put("screenOffEnergyWh", currentSummary.screenOffEnergyWh.toDouble())
                put("chargedMah", currentSummary.chargedMah.toDouble())
                put("screenOffChargedMah", currentSummary.screenOffChargedMah.toDouble())
                put("chargeCounterStartMah", currentSummary.chargeCounterStartMah.toDouble())
                put("chargeCounterDeltaMah", currentSummary.chargeCounterDeltaMah.toDouble())
            }

            // 采用按时间分层保间距抽稀保留至多 300 个点，避免长时慢充被挤占断层
            val pointsArray = JSONArray()
            val pointsToSave = synchronized(samplePoints) {
                ChargingHistoryRecord.downsamplePreservingGaps(samplePoints, maxPoints = 300)
            }

            for (p in pointsToSave) {
                val item = JSONObject().apply {
                    put("ts", p.timestamp)
                    put("pw", p.powerWatts.toDouble())
                    put("lv", p.batteryLevel)
                    put("tp", p.temperature.toDouble())
                    put("vt", p.voltageVolts.toDouble())
                    put("cm", p.currentMa.toDouble())
                    put("so", p.isScreenOn)
                }
                pointsArray.put(item)
            }

            prefs.edit()
                .putString(PREF_KEY_SAVED_SUMMARY, summaryJson.toString())
                .putString(PREF_KEY_SAVED_POINTS, pointsArray.toString())
                .putBoolean(PREF_KEY_HAS_PERSISTED, hasPersistedCurrentSession)
                .putLong(PREF_KEY_LAST_PERSISTED_START, lastPersistedStartTimestamp)
                .apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * 从本地 SharedPreferences 读取恢复先前持久化保存的充电摘要与采样点记录。
     * 若上次持久化显示会话处于充电中，同步恢复内存状态标记，支撑跨前后台及进程重启的无缝连续接续。
     */
    private fun loadSavedChargingSession() {
        try {
            hasPersistedCurrentSession = prefs.getBoolean(PREF_KEY_HAS_PERSISTED, false)
            lastPersistedStartTimestamp = prefs.getLong(PREF_KEY_LAST_PERSISTED_START, 0L)

            val summaryStr = prefs.getString(PREF_KEY_SAVED_SUMMARY, null)
            if (!summaryStr.isNullOrEmpty()) {
                val json = JSONObject(summaryStr)
                currentSummary = ChargingSessionSummary(
                    startTimestamp = json.optLong("startTimestamp", 0L),
                    endTimestamp = json.optLong("endTimestamp", 0L),
                    startLevel = json.optInt("startLevel", 0),
                    currentLevel = json.optInt("currentLevel", 0),
                    maxPowerWatts = json.optDouble("maxPowerWatts", 0.0).toFloat(),
                    avgPowerWatts = json.optDouble("avgPowerWatts", 0.0).toFloat(),
                    maxTemperature = json.optDouble("maxTemperature", 0.0).toFloat(),
                    avgTemperature = json.optDouble("avgTemperature", 0.0).toFloat(),
                    chargedEnergyWh = json.optDouble("chargedEnergyWh", 0.0).toFloat(),
                    chargeType = json.optString("chargeType", "外部供电"),
                    isCharging = json.optBoolean("isCharging", false),
                    screenOffDurationMs = json.optLong("screenOffDurationMs", 0L),
                    screenOffLevelGain = json.optInt("screenOffLevelGain", 0),
                    screenOffEnergyWh = json.optDouble("screenOffEnergyWh", 0.0).toFloat(),
                    chargedMah = json.optDouble("chargedMah", 0.0).toFloat(),
                    screenOffChargedMah = json.optDouble("screenOffChargedMah", 0.0).toFloat(),
                    chargeCounterStartMah = json.optDouble("chargeCounterStartMah", 0.0).toFloat(),
                    chargeCounterDeltaMah = json.optDouble("chargeCounterDeltaMah", 0.0).toFloat()
                )
                if (currentSummary.isCharging) {
                    isCurrentlyCharging = true
                }
            }

            val pointsStr = prefs.getString(PREF_KEY_SAVED_POINTS, null)
            if (!pointsStr.isNullOrEmpty()) {
                val array = JSONArray(pointsStr)
                synchronized(samplePoints) {
                    samplePoints.clear()
                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        samplePoints.add(
                            ChargingSamplePoint(
                                timestamp = obj.optLong("ts"),
                                powerWatts = obj.optDouble("pw").toFloat(),
                                batteryLevel = obj.optInt("lv"),
                                temperature = obj.optDouble("tp").toFloat(),
                                voltageVolts = obj.optDouble("vt").toFloat(),
                                currentMa = obj.optDouble("cm").toFloat(),
                                isScreenOn = obj.optBoolean("so", true)
                            )
                        )
                    }
                }
            }

            lastSampleTimestamp = currentSummary.endTimestamp
            lastSampleLevel = currentSummary.currentLevel
            val lastSavedPoint = synchronized(samplePoints) { samplePoints.lastOrNull() }
            lastSamplePower = lastSavedPoint?.powerWatts ?: currentSummary.avgPowerWatts
            lastSampleCurrentMa = (lastSavedPoint?.currentMa ?: 0f).coerceAtLeast(0f)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
