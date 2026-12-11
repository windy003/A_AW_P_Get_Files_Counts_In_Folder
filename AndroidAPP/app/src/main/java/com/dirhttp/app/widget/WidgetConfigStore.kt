package com.dirhttp.app.widget

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

data class WidgetConfig(
    val name: String,
    val apiUrl: String,
    val fontSizeSp: Float
) {
    companion object {
        const val DEFAULT_NAME = "s20u"
        const val DEFAULT_API_URL = "http://192.168.2.8:8080/api/roots/47d444f7ea43"
        const val DEFAULT_NAME_2 = "s22u"
        const val DEFAULT_API_URL_2 = "http://192.168.2.135:8081/api/roots/47d444f7ea43"
        const val DEFAULT_NAME_3 = "三"
        const val DEFAULT_API_URL_3 = "http://192.168.2.94:8081/api/roots/47d444f7ea43"
        const val DEFAULT_NAME_4 = "s20u"
        const val DEFAULT_API_URL_4 = "http://192.168.2.130:8080/api/roots/47d444f7ea43"
        const val DEFAULT_FONT_SIZE = 8f
        const val MIN_FONT_SIZE = 4f
        const val MAX_FONT_SIZE = 24f
    }
}

data class WidgetConfigSet(
    val configs: List<WidgetConfig>,
    val activeIndex: Int
)

/**
 * Stores multiple configurations per widget. The active configuration rotates periodically;
 * each configuration has its own name, API URL and font size.
 */
object WidgetConfigStore {

    private const val TAG = "WidgetConfigStore"
    private const val PREFS_NAME = "widget_configs"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun defaultConfig(): WidgetConfig = WidgetConfig(
        name = WidgetConfig.DEFAULT_NAME,
        apiUrl = WidgetConfig.DEFAULT_API_URL,
        fontSizeSp = WidgetConfig.DEFAULT_FONT_SIZE
    )

    fun defaultConfig2(): WidgetConfig = WidgetConfig(
        name = WidgetConfig.DEFAULT_NAME_2,
        apiUrl = WidgetConfig.DEFAULT_API_URL_2,
        fontSizeSp = WidgetConfig.DEFAULT_FONT_SIZE
    )

    fun defaultConfig3(): WidgetConfig = WidgetConfig(
        name = WidgetConfig.DEFAULT_NAME_3,
        apiUrl = WidgetConfig.DEFAULT_API_URL_3,
        fontSizeSp = WidgetConfig.DEFAULT_FONT_SIZE
    )

    fun defaultConfig4(): WidgetConfig = WidgetConfig(
        name = WidgetConfig.DEFAULT_NAME_4,
        apiUrl = WidgetConfig.DEFAULT_API_URL_4,
        fontSizeSp = WidgetConfig.MIN_FONT_SIZE
    )

    fun defaultSet(): WidgetConfigSet = WidgetConfigSet(
        configs = listOf(
            defaultConfig(),
            defaultConfig4(),
            defaultConfig2(),
            defaultConfig3()
        ),
        activeIndex = 0
    )

    fun loadSet(context: Context, widgetId: Int): WidgetConfigSet? {
        val prefs = prefs(context)
        val raw = prefs.getString("configs_$widgetId", null)
        if (!raw.isNullOrBlank()) {
            try {
                val array = JSONArray(raw)
                val configs = ArrayList<WidgetConfig>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val name = item.optString("name").trim()
                    val apiUrl = item.optString("apiUrl").trim()
                    if (name.isBlank() || apiUrl.isBlank()) continue
                    val fontSize = item.optDouble(
                        "fontSize",
                        WidgetConfig.DEFAULT_FONT_SIZE.toDouble()
                    ).toFloat().coerceIn(
                        WidgetConfig.MIN_FONT_SIZE,
                        WidgetConfig.MAX_FONT_SIZE
                    )
                    configs.add(WidgetConfig(name, apiUrl, fontSize))
                }
                if (configs.isNotEmpty()) {
                    val active = prefs.getInt("active_$widgetId", 0)
                        .coerceIn(0, configs.lastIndex)
                    return WidgetConfigSet(configs, active)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not read widget configurations", e)
            }
        }

        // Migrate the single-configuration format used by earlier versions.
        val legacyName = prefs.getString("name_$widgetId", null)
        val legacyUrl = prefs.getString("url_$widgetId", null)
        if (!legacyName.isNullOrBlank() && !legacyUrl.isNullOrBlank()) {
            return WidgetConfigSet(
                configs = listOf(
                    WidgetConfig(
                        name = legacyName,
                        apiUrl = legacyUrl,
                        fontSizeSp = prefs.getFloat(
                            "font_$widgetId",
                            WidgetConfig.DEFAULT_FONT_SIZE
                        )
                    )
                ),
                activeIndex = 0
            )
        }
        return null
    }

    fun saveSet(context: Context, widgetId: Int, configSet: WidgetConfigSet) {
        if (configSet.configs.isEmpty()) return
        val active = configSet.activeIndex.coerceIn(0, configSet.configs.lastIndex)
        val array = JSONArray()
        configSet.configs.forEach { config ->
            array.put(
                JSONObject()
                    .put("name", config.name)
                    .put("apiUrl", config.apiUrl)
                    .put("fontSize", config.fontSizeSp.toDouble())
            )
        }
        prefs(context).edit()
            .putString("configs_$widgetId", array.toString())
            .putInt("active_$widgetId", active)
            .remove("name_$widgetId")
            .remove("url_$widgetId")
            .remove("font_$widgetId")
            .apply()
    }

    fun delete(context: Context, widgetId: Int) {
        prefs(context).edit()
            .remove("configs_$widgetId")
            .remove("active_$widgetId")
            .remove("last_switch_$widgetId")
            .remove("last_refresh_$widgetId")
            .remove("name_$widgetId")
            .remove("url_$widgetId")
            .remove("font_$widgetId")
            .remove("content_$widgetId")
            .remove("counts_$widgetId")
            .apply()
    }

    fun lastRefresh(context: Context, widgetId: Int): Long =
        prefs(context).getLong("last_refresh_$widgetId", 0L)

    fun setLastRefresh(context: Context, widgetId: Int, wallClockMillis: Long) {
        prefs(context).edit()
            .putLong("last_refresh_$widgetId", wallClockMillis)
            .apply()
    }

    fun loadCachedCounts(context: Context, widgetId: Int): List<Long?>? {
        val raw = prefs(context).getString("counts_$widgetId", null) ?: return null
        return try {
            val array = JSONArray(raw)
            buildList<Long?> {
                for (i in 0 until array.length()) {
                    add(
                        if (array.isNull(i)) {
                            null
                        } else {
                            when (val value = array.opt(i)) {
                                is Number -> value.toLong()
                                is String -> value.toLongOrNull()
                                else -> null
                            }
                        }
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read cached counts", e)
            null
        }
    }

    fun saveCachedCounts(context: Context, widgetId: Int, counts: List<Long?>) {
        val array = JSONArray()
        counts.forEach { count ->
            if (count == null) array.put(JSONObject.NULL) else array.put(count)
        }
        prefs(context).edit()
            .putString("counts_$widgetId", array.toString())
            .remove("content_$widgetId")
            .apply()
    }

    fun clearCache(context: Context, widgetId: Int) {
        prefs(context).edit()
            .remove("content_$widgetId")
            .remove("counts_$widgetId")
            .apply()
    }
}
