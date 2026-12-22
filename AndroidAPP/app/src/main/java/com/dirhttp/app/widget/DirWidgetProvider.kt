package com.dirhttp.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.widget.RemoteViews
import com.dirhttp.app.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * A 1x1 home-screen widget with a fixed top heading and one line per configuration:
 * "配置名称:文件数量". Every configuration is fetched and shown at once. Tapping the widget
 * opens the configuration editor.
 */
class DirWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (appWidgetIds.isEmpty()) return
        val pendingResult = goAsync()
        val remaining = AtomicInteger(appWidgetIds.size)
        val appContext = context.applicationContext

        appWidgetIds.forEach { widgetId ->
            EXECUTOR.execute {
                try {
                    refreshWidget(appContext, appWidgetManager, widgetId)
                } catch (e: Exception) {
                    Log.e(TAG, "Widget update failed for $widgetId", e)
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            val widgetId = intent.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID
            )
            if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return

            val pendingResult = goAsync()
            val appContext = context.applicationContext
            EXECUTOR.execute {
                try {
                    refreshWidget(
                        appContext,
                        AppWidgetManager.getInstance(appContext),
                        widgetId
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Manual widget refresh failed for $widgetId", e)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        appWidgetIds.forEach { WidgetConfigStore.delete(context, it) }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        EXECUTOR.execute {
            try {
                renderFromCache(appContext, appWidgetManager, appWidgetId)
            } catch (e: Exception) {
                Log.e(TAG, "Widget resize failed for $appWidgetId", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun refreshWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        widgetId: Int
    ) {
        val configSet = WidgetConfigStore.loadSet(context, widgetId)
        val configs = configSet?.configs.orEmpty()
        if (configs.isEmpty()) {
            renderMissingConfig(context, appWidgetManager, widgetId)
            return
        }

        val globalFontSize = configs.first().fontSizeSp.coerceIn(
            WidgetConfig.MIN_FONT_SIZE,
            WidgetConfig.MAX_FONT_SIZE
        )
        val cached = WidgetConfigStore.loadCachedCounts(context, widgetId)
            ?.takeIf { it.size == configs.size }
        val previousRefresh = WidgetConfigStore.lastRefresh(context, widgetId)
        val initialCounts = cached ?: List(configs.size) { null }
        renderLines(
            context,
            appWidgetManager,
            widgetId,
            buildDisplayLines(configs, initialCounts),
            globalFontSize,
            previousRefresh
        )

        val counts = fetchCounts(configs)
        val mergedCounts = counts.mapIndexed { index, count ->
            count ?: cached?.getOrNull(index)
        }
        val refreshedAt = System.currentTimeMillis()
        WidgetConfigStore.setLastRefresh(context, widgetId, refreshedAt)
        WidgetConfigStore.saveCachedCounts(context, widgetId, mergedCounts)
        renderLines(
            context,
            appWidgetManager,
            widgetId,
            buildDisplayLines(configs, mergedCounts),
            globalFontSize,
            refreshedAt
        )
    }

    private fun renderFromCache(
        context: Context,
        appWidgetManager: AppWidgetManager,
        widgetId: Int
    ) {
        val configs = WidgetConfigStore.loadSet(context, widgetId)?.configs.orEmpty()
        if (configs.isEmpty()) {
            renderMissingConfig(context, appWidgetManager, widgetId)
            return
        }
        val globalFontSize = configs.first().fontSizeSp.coerceIn(
            WidgetConfig.MIN_FONT_SIZE,
            WidgetConfig.MAX_FONT_SIZE
        )
        val cached = WidgetConfigStore.loadCachedCounts(context, widgetId)
            ?.takeIf { it.size == configs.size }
            ?: List(configs.size) { null }
        renderLines(
            context,
            appWidgetManager,
            widgetId,
            buildDisplayLines(configs, cached),
            globalFontSize,
            WidgetConfigStore.lastRefresh(context, widgetId)
        )
    }

    private data class CountLine(
        val config: WidgetConfig,
        val count: Long?
    )

    /**
     * Groups configurations with the same name together while preserving the order in which
     * each name first appears. This keeps both "s20u" rows adjacent at the top.
     */
    private fun buildDisplayLines(
        configs: List<WidgetConfig>,
        counts: List<Long?>
    ): List<CountLine> {
        val grouped = LinkedHashMap<String, MutableList<CountLine>>()
        configs.forEachIndexed { index, config ->
            grouped.getOrPut(config.name) { mutableListOf() }
                .add(CountLine(config, counts.getOrNull(index)))
        }
        return grouped.values.flatten()
    }

    private fun renderLines(
        context: Context,
        appWidgetManager: AppWidgetManager,
        widgetId: Int,
        lines: List<CountLine>,
        fontSizeSp: Float,
        lastRefreshWallClock: Long
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_dir_http)
        views.removeAllViews(R.id.widget_lines)
        val displayFontSize = (fontSizeSp - LINE_FONT_SHRINK_SP).coerceIn(
            MIN_LINE_FONT_SP,
            WidgetConfig.MAX_FONT_SIZE
        )
        views.setTextViewTextSize(
            R.id.widget_header,
            TypedValue.COMPLEX_UNIT_SP,
            displayFontSize
        )
        views.setTextViewTextSize(
            R.id.widget_chronometer,
            TypedValue.COMPLEX_UNIT_SP,
            displayFontSize
        )

        lines.forEach { countLine ->
            val config = countLine.config
            val line = RemoteViews(context.packageName, R.layout.widget_line)
            val name = config.name.ifBlank { context.getString(R.string.widget_unnamed_config) }
            val value = countLine.count?.toString() ?: "--"
            line.setTextViewText(
                R.id.widget_line_text,
                buildLineText(context, name, value)
            )
            line.setTextViewTextSize(
                R.id.widget_line_text,
                TypedValue.COMPLEX_UNIT_SP,
                displayFontSize
            )
            views.addView(R.id.widget_lines, line)
        }

        updateChronometer(views, lastRefreshWallClock)
        attachEditorClick(context, views, widgetId)
        appWidgetManager.updateAppWidget(widgetId, views)
    }

    /**
     * Builds a single "name:value" line so it wraps naturally inside the widget width instead
     * of being clipped. Name and value keep their respective colors.
     */
    private fun buildLineText(
        context: Context,
        name: String,
        value: String
    ): CharSequence {
        val builder = SpannableStringBuilder()
        builder.append(name).append(':').append(value)
        val valueStart = name.length + 1
        builder.setSpan(
            ForegroundColorSpan(context.getColor(R.color.widget_line_text)),
            0,
            valueStart,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        if (value.isNotEmpty()) {
            builder.setSpan(
                ForegroundColorSpan(context.getColor(R.color.widget_value_text)),
                valueStart,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return builder
    }

    private fun renderMissingConfig(
        context: Context,
        appWidgetManager: AppWidgetManager,
        widgetId: Int
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_dir_http)
        views.removeAllViews(R.id.widget_lines)
        val displayFontSize = (WidgetConfig.DEFAULT_FONT_SIZE - LINE_FONT_SHRINK_SP)
            .coerceIn(MIN_LINE_FONT_SP, WidgetConfig.MAX_FONT_SIZE)
        views.setTextViewTextSize(
            R.id.widget_header,
            TypedValue.COMPLEX_UNIT_SP,
            displayFontSize
        )
        views.setTextViewTextSize(
            R.id.widget_chronometer,
            TypedValue.COMPLEX_UNIT_SP,
            displayFontSize
        )
        val line = RemoteViews(context.packageName, R.layout.widget_line)
        line.setTextViewText(
            R.id.widget_line_text,
            context.getString(R.string.widget_config_missing)
        )
        line.setTextViewTextSize(
            R.id.widget_line_text,
            TypedValue.COMPLEX_UNIT_SP,
            displayFontSize
        )
        views.addView(R.id.widget_lines, line)
        updateChronometer(views, 0L)
        attachEditorClick(context, views, widgetId)
        appWidgetManager.updateAppWidget(widgetId, views)
    }

    private fun updateChronometer(
        views: RemoteViews,
        lastRefreshWallClock: Long
    ) {
        val elapsed = if (lastRefreshWallClock > 0L) {
            (System.currentTimeMillis() - lastRefreshWallClock).coerceAtLeast(0L)
        } else {
            0L
        }
        val base = SystemClock.elapsedRealtime() - elapsed
        views.setChronometer(
            R.id.widget_chronometer,
            base,
            null,
            true
        )
    }

    private fun attachEditorClick(
        context: Context,
        views: RemoteViews,
        widgetId: Int
    ) {
        val editIntent = Intent(context, WidgetConfigActivity::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val editPendingIntent = PendingIntent.getActivity(
            context,
            widgetId,
            editIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, editPendingIntent)
    }

    private fun fetchCounts(configs: List<WidgetConfig>): List<Long?> {
        if (configs.isEmpty()) return emptyList()
        val results = AtomicReferenceArray<Long?>(configs.size)
        val latch = CountDownLatch(configs.size)

        configs.forEachIndexed { index, config ->
            EXECUTOR.execute {
                try {
                    val body = fetchBody(config.apiUrl)
                    results.set(index, extractCountFromBody(body.trim()))
                } catch (e: Exception) {
                    Log.w(TAG, "Could not fetch count from ${config.apiUrl}", e)
                } finally {
                    latch.countDown()
                }
            }
        }

        try {
            latch.await(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        return List(configs.size) { index -> results.get(index) }
    }

    private fun fetchBody(apiUrl: String): String {
        val parsed = Uri.parse(apiUrl)
        if (parsed.scheme?.lowercase(Locale.US) !in setOf("http", "https") ||
            parsed.host.isNullOrBlank()
        ) {
            throw IOException("API 地址必须是有效的 http/https URL")
        }

        var connection: HttpURLConnection? = null
        try {
            connection = URL(apiUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 3_500
            connection.readTimeout = 4_500
            connection.instanceFollowRedirects = true
            connection.requestMethod = "GET"
            connection.setRequestProperty(
                "Accept",
                "application/json, text/plain;q=0.9, */*;q=0.7"
            )
            connection.setRequestProperty("User-Agent", "DirHTTP-Widget/1.0")

            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            val charset = charsetFor(connection.contentType)
            val body = connection.inputStream.use { readLimited(it, MAX_RESPONSE_BYTES) }
            return String(body, charset)
        } finally {
            connection?.disconnect()
        }
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(8192, limit))
        val buffer = ByteArray(8192)
        var total = 0
        while (total < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - total))
            if (read < 0) break
            output.write(buffer, 0, read)
            total += read
        }
        return output.toByteArray()
    }

    private fun charsetFor(contentType: String?): Charset {
        if (contentType != null) {
            val match = Regex(
                "charset\\s*=\\s*\"?([^\\s;\"]+)",
                RegexOption.IGNORE_CASE
            ).find(contentType)
            val name = match?.groupValues?.getOrNull(1)
            if (!name.isNullOrBlank()) {
                try {
                    return Charset.forName(name)
                } catch (_: Exception) {
                }
            }
        }
        return Charsets.UTF_8
    }

    /**
     * Extracts only a numeric count from the API body. Raw JSON is never shown in the widget.
     */
    private fun extractCountFromBody(trimmed: String): Long? {
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("{")) {
            try {
                val json = JSONObject(trimmed)
                val roots = json.optJSONArray("roots")
                if (roots != null) {
                    var sum = 0L
                    var found = false
                    for (i in 0 until roots.length()) {
                        val item = roots.optJSONObject(i) ?: continue
                        val count = extractCount(item) ?: continue
                        sum += count
                        found = true
                    }
                    if (found) return sum
                }
                extractCount(json)?.let { return it }
            } catch (_: Exception) {
                // Not valid JSON; fall through to the plain-text checks.
            }
        } else if (trimmed.startsWith("[")) {
            try {
                val roots = JSONArray(trimmed)
                var sum = 0L
                var found = false
                for (i in 0 until roots.length()) {
                    val item = roots.optJSONObject(i) ?: continue
                    val count = extractCount(item) ?: continue
                    sum += count
                    found = true
                }
                if (found) return sum
            } catch (_: Exception) {
                // Not valid JSON; fall through.
            }
        }

        val compact = trimmed.replace(Regex("\\s+"), " ")
        compact.toLongOrNull()?.let { return it }

        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var sum = 0L
        var found = false
        for (line in lines) {
            val match = COUNT_LINE.find(line) ?: continue
            val count = match.groupValues[1].toLongOrNull() ?: continue
            sum += count
            found = true
        }
        return if (found) sum else null
    }

    private fun extractCount(json: JSONObject): Long? {
        for (key in COUNT_KEYS) {
            if (!json.has(key) || json.isNull(key)) continue
            return when (val value = json.opt(key)) {
                is Number -> value.toLong()
                is String -> value.trim().toLongOrNull()
                else -> null
            }
        }
        return null
    }

    companion object {
        private const val TAG = "DirWidgetProvider"
        private const val ACTION_REFRESH = "com.dirhttp.app.action.REFRESH_WIDGET"
        private const val MAX_RESPONSE_BYTES = 256 * 1024
        private const val FETCH_TIMEOUT_SECONDS = 7L
        private const val LINE_FONT_SHRINK_SP = 1f
        private const val MIN_LINE_FONT_SP = 4f
        private val COUNT_KEYS = listOf("fileCount", "count", "totalFileCount")
        private val COUNT_LINE = Regex("^.*[:：]\\s*(-?\\d+)\\s*$")

        private val EXECUTOR = Executors.newCachedThreadPool()

        fun requestRefresh(context: Context, widgetId: Int) {
            val intent = Intent(context, DirWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            }
            context.sendBroadcast(intent)
        }

        fun requestRefreshAll(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = manager.getAppWidgetIds(providerComponent(appContext))
            ids.forEach { requestRefresh(appContext, it) }
        }

        fun providerComponent(context: Context): ComponentName =
            ComponentName(context, DirWidgetProvider::class.java)
    }
}
