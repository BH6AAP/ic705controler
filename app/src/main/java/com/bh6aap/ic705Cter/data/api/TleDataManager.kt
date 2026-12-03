package com.bh6aap.ic705Cter.data.api

import android.content.Context
import com.bh6aap.ic705Cter.data.database.DatabaseHelper
import com.bh6aap.ic705Cter.data.database.entity.SatelliteEntity
import com.bh6aap.ic705Cter.data.database.entity.SyncRecordEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * TLE 数据管理类
 * 从 SatNOGS 数据库获取卫星 TLE 数据
 */
class TleDataManager(private val context: Context) {

    companion object {
        // 默认使用 Celestrak TLE API (业余卫星组)
        private const val CELESTRAK_TLE_URL = "https://celestrak.org/NORAD/elements/gp.php?GROUP=amateur&FORMAT=tle"
        // 保留 SatNOGS API 作为备选
        private const val SATNOGS_API_BASE_URL = "https://db.satnogs.org/api/"
        private const val REQUEST_TIMEOUT_SECONDS = 30L

        /**
         * 解析 TLE Line 1 中的卫星编号（第 3-7 位）。
         *
         * 标准 TLE 编号字段固定为 5 个字符：普通编号直接使用数字，
         * 6 位 NORAD 编号（>= 100000）按 Alpha-5 规则编码（如 A0000 -> 100000）。
         *
         * @return 规范化后的十进制编号；字段非法时返回 null
         */
        fun parseSatelliteNumber(tleLine1: String): String? {
            if (tleLine1.length < 7) return null
            val field = tleLine1.substring(2, 7).trim()
            if (field.isEmpty()) return null

            // 纯数字：去掉前导零，保持与 SatNOGS/JSON 中的数字编号一致
            if (field.all { it.isDigit() }) {
                return field.trimStart('0').ifEmpty { "0" }
            }

            // Alpha-5：首字符为字母（I、O 不使用），后 4 位为数字
            if (field.length != 5) return null
            val prefix = when (val c = field[0].uppercaseChar()) {
                in 'A'..'H' -> c - 'A' + 10
                in 'J'..'N' -> c - 'J' + 18
                in 'P'..'Z' -> c - 'P' + 23
                else -> return null
            }
            val suffix = field.substring(1)
            if (!suffix.all { it.isDigit() }) return null
            return (prefix * 10_000 + suffix.toInt()).toString()
        }
    }

    private val client = SecureHttp.buildSecureClient(
        connectTimeoutSec = REQUEST_TIMEOUT_SECONDS,
        readTimeoutSec = REQUEST_TIMEOUT_SECONDS,
        callTimeoutSec = REQUEST_TIMEOUT_SECONDS + 5
    )

    private val dbHelper = DatabaseHelper.getInstance(context)

    /**
     * 检查是否需要同步 TLE 数据
     * @param maxAgeHours 数据最大有效时间（小时），默认 24 小时
     * @return 如果需要同步返回 true
     */
    suspend fun needSync(maxAgeHours: Int = 24): Boolean = withContext(Dispatchers.IO) {
        val satelliteCount = dbHelper.getSatelliteCount()
        if (satelliteCount == 0) {
            return@withContext true
        }

        // 写入路径用 "tle_celestrak" (见 fetchTleData)，这里必须读同一个 key；
        // 历史上曾用过 "tle_satnogs"，保留兜底以兼容老数据。
        val lastSync = dbHelper.getLastSyncRecord("tle_celestrak")
            ?: dbHelper.getLastSyncRecord("tle_satnogs")
        if (lastSync == null) {
            return@withContext true
        }

        val maxAgeMillis = maxAgeHours * 60 * 60 * 1000L
        val isExpired = (System.currentTimeMillis() - lastSync.syncTime) > maxAgeMillis

        isExpired
    }

    /**
     * 获取 TLE 数据
     * @param forceRefresh 强制刷新，忽略缓存
     * @return 是否成功
     */
    suspend fun fetchTleData(forceRefresh: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        try {
            // 如果不是强制刷新，检查是否需要同步
            if (!forceRefresh && !needSync()) {
                return@withContext true
            }

            val allSatellites = mutableListOf<SatelliteEntity>()
            // 记录数据真正来自哪条路径（用于 sync_records.source）。
            // 之前不论实际 source 都写 SATNOGS，导致排查同步问题时被误导。
            var actualSource: String = CELESTRAK_TLE_URL
            var celestrakFailed = false

            // 首先尝试从 Celestrak 获取 TLE 数据（纯文本格式）
            try {
                android.util.Log.i("TleDataManager", "从 Celestrak 获取 TLE 数据: $CELESTRAK_TLE_URL")

                val request = Request.Builder()
                    .url(CELESTRAK_TLE_URL)
                    .header("Accept", "text/plain")
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code}")
                    }

                    val responseBody = SecureHttp.readLimitedBody(response)
                        ?: throw IOException("Empty/oversize response")

                    // 解析纯文本 TLE 数据
                    val satellites = parseTleData(responseBody)
                    allSatellites.addAll(satellites)
                    android.util.Log.i("TleDataManager", "从 Celestrak 获取了 ${satellites.size} 颗卫星")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                celestrakFailed = true
                android.util.Log.e("TleDataManager", "从 Celestrak 获取失败，尝试 SatNOGS: ${e.message}")
            }

            // Celestrak 的 amateur 分组并不覆盖白名单里的全部卫星（新发射卫星
            // 常常只存在于 SatNOGS，例如 SO-131），因此对缺失的 NORAD 编号
            // 逐个从 SatNOGS 补齐，而不是仅在 Celestrak 整体失败时才回退。
            val whitelistManager = com.bh6aap.ic705Cter.util.EditableWhitelistManager.getInstance(context)
            whitelistManager.initDefaultWhitelistIfNeeded()
            val whitelistIds = whitelistManager.getAllEntries().map { it.noradId }
            val coveredIds = allSatellites.mapTo(mutableSetOf()) { it.noradId }
            val missingIds = whitelistIds.filter { it !in coveredIds }

            if (missingIds.isNotEmpty()) {
                val supplemented = fetchSatnogsTle(missingIds)
                if (supplemented.isNotEmpty()) {
                    allSatellites.addAll(supplemented)
                    actualSource = "${SATNOGS_API_BASE_URL}tle/?norad_cat_id=${missingIds.joinToString(",")}"
                    android.util.Log.i(
                        "TleDataManager",
                        "从 SatNOGS 补充了 ${supplemented.size}/${missingIds.size} 颗卫星"
                    )
                }

                // Celestrak 失败且补拉也没拿到任何数据，本次同步视为失败
                if (celestrakFailed && supplemented.isEmpty()) {
                    throw IOException("Celestrak failed and SatNOGS returned no data")
                }
            } else if (allSatellites.isEmpty()) {
                throw IOException("Whitelist is empty")
            }

            // 保存到数据库（先清空旧数据）
            if (allSatellites.isNotEmpty()) {
                // 清空旧的卫星数据
                dbHelper.deleteAllSatellites()

                // 插入新的卫星数据
                dbHelper.insertSatellites(allSatellites)

                // 记录同步时间
                val syncRecord = SyncRecordEntity(
                    syncType = "tle_celestrak",
                    syncTime = System.currentTimeMillis(),
                    recordCount = allSatellites.size,
                    source = actualSource
                )
                dbHelper.insertSyncRecord(syncRecord)
            }

            return@withContext true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            return@withContext false
        }
    }

    /**
     * 按 NORAD 编号从 SatNOGS 拉取 TLE。
     *
     * SatNOGS 的 /tle/ 端点只支持单值 norad_cat_id 过滤；此前使用的
     * satellite__norad_cat_id__in 会被服务端忽略并返回全量数据，导致
     * 白名单里 Celestrak 未收录的卫星永远补不进来。这里逐个请求，
     * 并在本地按编号再次过滤，避免服务端忽略参数时把无关卫星写入数据库。
     */
    private suspend fun fetchSatnogsTle(noradIds: List<String>): List<SatelliteEntity> = coroutineScope {
        noradIds.map { noradId ->
            async(Dispatchers.IO) {
                try {
                    val request = Request.Builder()
                        .url("${SATNOGS_API_BASE_URL}tle/?norad_cat_id=$noradId")
                        .header("Accept", "application/json")
                        .build()

                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            android.util.Log.e("TleDataManager", "SatNOGS 请求失败: HTTP ${response.code} (NORAD $noradId)")
                            return@use emptyList<SatelliteEntity>()
                        }

                        val responseBody = SecureHttp.readLimitedBody(response)
                            ?: return@use emptyList<SatelliteEntity>()

                        parseJsonTleData(responseBody).filter { it.noradId == noradId }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.e("TleDataManager", "SatNOGS 获取失败 (NORAD $noradId): ${e.message}")
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    /**
     * 解析 TLE 数据
     * 支持两种格式:
     * 1. JSON格式 (SatNOGS等): tle0, tle1, tle2, norad_cat_id
     * 2. 纯文本格式 (Celestrak): 三行一组 (名称 + TLE Line 1 + TLE Line 2)
     */
    private fun parseTleData(data: String): List<SatelliteEntity> {
        // 首先尝试解析为JSON
        return try {
            if (data.trim().startsWith("[") || data.trim().startsWith("{")) {
                parseJsonTleData(data)
            } else {
                parseTextTleData(data)
            }
        } catch (e: Exception) {
            // JSON解析失败，尝试纯文本格式
            parseTextTleData(data)
        }
    }

    /**
     * 解析 JSON 格式的 TLE 数据
     */
    private fun parseJsonTleData(jsonString: String): List<SatelliteEntity> {
        val satellites = mutableListOf<SatelliteEntity>()

        try {
            val jsonArray = JSONArray(jsonString)

            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)

                // 获取NORAD编号
                val noradId = when {
                    obj.has("norad_cat_id") -> obj.optString("norad_cat_id", "")
                    obj.has("noradId") -> obj.optString("noradId", "")
                    else -> ""
                }
                if (noradId.isEmpty()) continue

                // 获取卫星名称
                val name = when {
                    obj.has("tle0") -> obj.optString("tle0", "").removePrefix("0 ").trim()
                    obj.has("name") -> obj.optString("name", "Unknown")
                    else -> "Unknown"
                }

                // 获取TLE数据
                var tleLine1 = ""
                var tleLine2 = ""

                // 首先尝试直接字段
                tleLine1 = obj.optString("tle1", "")
                tleLine2 = obj.optString("tle2", "")

                // 如果直接字段为空，尝试从tle_set获取
                if (tleLine1.isEmpty() || tleLine2.isEmpty()) {
                    if (obj.has("tle_set")) {
                        val tleSet = obj.getJSONArray("tle_set")
                        if (tleSet.length() > 0) {
                            // 获取最新的TLE数据（第一个元素）
                            val latestTle = tleSet.getJSONObject(0)
                            tleLine1 = latestTle.optString("tle1", "")
                            tleLine2 = latestTle.optString("tle2", "")
                        }
                    }
                }

                // 验证TLE数据完整性
                if (tleLine1.isEmpty() || tleLine2.isEmpty()) {
                    android.util.Log.w("TleDataManager", "卫星 $name (NORAD: $noradId) 的TLE数据不完整，跳过")
                    continue
                }

                val satellite = SatelliteEntity(
                    name = name,
                    noradId = noradId,
                    internationalDesignator = obj.optString("international_designator", "").takeIf { it.isNotEmpty() } ?: obj.optString("intl_designator", "").takeIf { it.isNotEmpty() },
                    tleLine1 = tleLine1,
                    tleLine2 = tleLine2,
                    category = obj.optString("status", "").takeIf { it.isNotEmpty() },
                    isFavorite = false,
                    notes = null
                )

                satellites.add(satellite)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return satellites
    }

    /**
     * Validate a single TLE line using the standard modulo-10 checksum.
     * Each digit contributes its face value; each '-' contributes 1; all other
     * characters contribute 0.  The last character of a valid 69-character line
     * is the decimal checksum digit.
     *
     * An invalid checksum indicates either a truncated download, bit corruption,
     * or a tampered response.  Accepting such data would cause TLEPropagator to
     * throw an unchecked exception during propagation, crashing the tracking loop.
     */
    private fun validateTleChecksum(line: String): Boolean {
        if (line.length < 69) return false
        var sum = 0
        for (i in 0 until 68) {
            val c = line[i]
            when {
                c.isDigit() -> sum += c.digitToInt()
                c == '-'    -> sum++
            }
        }
        val expected = sum % 10
        val actual   = line[68].digitToIntOrNull() ?: return false
        return expected == actual
    }

    /**
     * 解析纯文本格式的 TLE 数据 (Celestrak格式)
     * 格式: 三行一组
     *   第0行: 卫星名称
     *   第1行: TLE Line 1 (以"1 "开头)
     *   第2行: TLE Line 2 (以"2 "开头)
     */
    private fun parseTextTleData(text: String): List<SatelliteEntity> {
        val satellites = mutableListOf<SatelliteEntity>()

        try {
            val lines = text.trim().lines()
            var i = 0

            while (i < lines.size) {
                val line = lines[i].trim()

                // 跳过空行
                if (line.isEmpty()) {
                    i++
                    continue
                }

                // 查找TLE第一行 (以"1 "开头)
                if (line.startsWith("1 ") && i > 0) {
                    // 前一行是卫星名称
                    val name = lines[i - 1].trim()

                    // 当前行是TLE Line 1
                    val tleLine1 = line

                    // 下一行应该是TLE Line 2
                    var tleLine2 = ""
                    if (i + 1 < lines.size && lines[i + 1].trim().startsWith("2 ")) {
                        tleLine2 = lines[i + 1].trim()
                    }

                    // 验证TLE数据完整性
                    if (tleLine1.isNotEmpty() && tleLine2.isNotEmpty()) {
                        // 从 TLE Line 1 提取 NORAD ID (第3-7位，支持 Alpha-5 的6位编号)
                        val noradId = parseSatelliteNumber(tleLine1)

                        // 编号字段非法时跳过，防止 SQL 注入或查询碰撞
                        if (noradId == null) {
                            android.util.Log.w("TleDataManager", "NORAD ID 字段非法，跳过: '${tleLine1.take(7)}'")
                            i++
                            continue
                        }

                        // Validate TLE checksums.  A mismatch means the data was
                        // corrupted in transit or deliberately tampered with;
                        // discard the entry rather than feeding bad orbital data
                        // into the Orekit propagator which would throw an unchecked
                        // exception and crash the tracking coroutine.
                        if (!validateTleChecksum(tleLine1) || !validateTleChecksum(tleLine2)) {
                            android.util.Log.w("TleDataManager", "卫星 $name (NORAD: $noradId) TLE校验和错误，跳过")
                            i++
                            continue
                        }

                        // 从 TLE Line 1 提取国际标识符 (第9-17位)
                        val intlDesignator = tleLine1.substring(9, 17).trim()

                        // Limit name length to guard against OOM when the
                        // database cursor materialises very long strings into UI
                        // widgets.  TLE name fields are at most 24 characters
                        // per NORAD convention; 100 is a generous upper bound.
                        val safeName = name.take(100)

                        val satellite = SatelliteEntity(
                            name = safeName,
                            noradId = noradId,
                            internationalDesignator = intlDesignator.takeIf { it.isNotEmpty() },
                            tleLine1 = tleLine1,
                            tleLine2 = tleLine2,
                            category = "amateur", // Celestrak业余卫星组
                            isFavorite = false,
                            notes = null
                        )

                        satellites.add(satellite)
                        android.util.Log.d("TleDataManager", "解析卫星: $safeName (NORAD: $noradId)")
                    }
                }

                i++
            }

            android.util.Log.i("TleDataManager", "成功解析 ${satellites.size} 颗卫星的TLE数据")
        } catch (e: Exception) {
            android.util.Log.e("TleDataManager", "解析纯文本TLE数据失败", e)
            e.printStackTrace()
        }

        return satellites
    }
}
