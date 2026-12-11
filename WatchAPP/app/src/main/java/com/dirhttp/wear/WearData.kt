package com.dirhttp.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.wear.tiles.TileService
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ApiConfig(
    val id: String,
    val name: String,
    val apiUrl: String
)

data class CountSnapshot(
    val counts: Map<String, Long>,
    val lastRefreshAt: Long,
    val errorCount: Int
)

/**
 * Activity 和 Tile 共用的配置、缓存和刷新逻辑。
 *
 * 这里只会在用户主动点击刷新时发起网络请求。
 */
object WearData {

    private const val TAG = "DirHTTPWear"
    private const val CONFIG_ASSET = "config.json"
    private const val PREFS_NAME = "wear_counts"
    private const val KEY_LAST_REFRESH = "last_refresh"
    private const val KEY_ERROR_COUNT = "last_error_count"
    private const val COUNT_KEY_PREFIX = "count_"

    private val ioExecutor = Executors.newFixedThreadPool(4)
    private val busy = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun loadConfigs(context: Context): List<ApiConfig> {
        return try {
            val raw = context.assets.open(CONFIG_ASSET)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val json = JSONObject(raw)
            val array = json.optJSONArray("configs") ?: return emptyList()
            val result = mutableListOf<ApiConfig>()
            val usedIds = mutableSetOf<String>()

            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name").trim()
                val apiUrl = item.optString("apiUrl").trim()
                if (name.isEmpty() || apiUrl.isEmpty()) continue

                var id = item.optString("id").trim()
                if (id.isEmpty() || !usedIds.add(id)) {
                    var suffix = 1
                    var candidate = "row-${index + 1}"
                    while (!usedIds.add(candidate)) {
                        suffix++
                        candidate = "row-${index + 1}-$suffix"
                    }
                    id = candidate
                }
                result.add(ApiConfig(id, name.take(80), apiUrl))
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "读取 $CONFIG_ASSET 失败", e)
            emptyList()
        }
    }

    fun loadSnapshot(context: Context, configs: List<ApiConfig>): CountSnapshot {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val counts = LinkedHashMap<String, Long>()
        configs.forEach { config ->
            val value = prefs.getLong("$COUNT_KEY_PREFIX${config.id}", Long.MIN_VALUE)
            if (value != Long.MIN_VALUE) {
                counts[config.id] = value
            }
        }
        return CountSnapshot(
            counts = counts,
            lastRefreshAt = prefs.getLong(KEY_LAST_REFRESH, 0L),
            errorCount = prefs.getInt(KEY_ERROR_COUNT, 0)
        )
    }

    fun isRefreshing(): Boolean = busy.get()

    /**
     * 开始一次手动刷新。返回 false 表示另一次刷新正在进行。
     * 刷新结束后 Activity 回调更新界面，同时主动通知 Tile 更新。
     */
    fun refresh(
        context: Context,
        configs: List<ApiConfig>,
        onComplete: ((CountSnapshot, Map<String, String>) -> Unit)? = null
    ): Boolean {
        if (configs.isEmpty()) {
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            return false
        }

        val appContext = context.applicationContext
        val previous = loadSnapshot(appContext, configs)
        val results = ConcurrentHashMap<String, Long>()
        val errors = ConcurrentHashMap<String, String>()
        val remaining = AtomicInteger(configs.size)

        configs.forEach { config ->
            ioExecutor.execute {
                try {
                    results[config.id] = CountFetcher.fetch(config.apiUrl)
                } catch (e: Exception) {
                    errors[config.id] = e.message ?: "读取失败"
                    Log.w(TAG, "读取失败 ${config.apiUrl}", e)
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        finishRefresh(
                            appContext,
                            previous,
                            results,
                            errors,
                            onComplete
                        )
                    }
                }
            }
        }
        return true
    }

    private fun finishRefresh(
        context: Context,
        previous: CountSnapshot,
        results: Map<String, Long>,
        errors: Map<String, String>,
        onComplete: ((CountSnapshot, Map<String, String>) -> Unit)?
    ) {
        val mergedCounts = LinkedHashMap(previous.counts)
        results.forEach { (id, value) ->
            mergedCounts[id] = value
        }
        val refreshedAt = System.currentTimeMillis()
        val snapshot = CountSnapshot(
            counts = mergedCounts,
            lastRefreshAt = refreshedAt,
            errorCount = errors.size
        )

        saveSnapshot(context, snapshot)
        busy.set(false)

        mainHandler.post {
            requestTileUpdate(context)
            onComplete?.invoke(snapshot, errors)
        }
    }

    private fun saveSnapshot(context: Context, snapshot: CountSnapshot) {
        val editor = context.getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE
        ).edit()
        editor.clear()
        snapshot.counts.forEach { (id, value) ->
            editor.putLong("$COUNT_KEY_PREFIX$id", value)
        }
        editor.putLong(KEY_LAST_REFRESH, snapshot.lastRefreshAt)
        editor.putInt(KEY_ERROR_COUNT, snapshot.errorCount)
        editor.apply()
    }

    private fun requestTileUpdate(context: Context) {
        try {
            TileService.getUpdater(context)
                .requestUpdate(DirHttpTileService::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "请求 Tile 更新失败", e)
        }
    }
}
