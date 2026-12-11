package com.dirhttp.wear

import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat

/**
 * Wear OS 版“文件夹文件数”小部件页面。
 *
 * 页面不会自动请求网络：启动时只显示缓存，只有点击“刷新”才会更新。
 */
class MainActivity : ComponentActivity() {

    private lateinit var rowsContainer: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var chronometer: TextView
    private lateinit var statusText: TextView
    private lateinit var refreshButton: Button

    private var configs: List<ApiConfig> = emptyList()
    private val counts = LinkedHashMap<String, Long>()
    private var lastRefreshAt = 0L
    private var errorCount = 0
    private var refreshing = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private val chronoTick = object : Runnable {
        override fun run() {
            updateChronometer()
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rowsContainer = findViewById(R.id.rowsContainer)
        emptyText = findViewById(R.id.emptyText)
        chronometer = findViewById(R.id.chronometer)
        statusText = findViewById(R.id.statusText)
        refreshButton = findViewById(R.id.refreshButton)
        refreshButton.contentDescription = getString(R.string.refresh_description)

        configs = WearData.loadConfigs(this)
        val snapshot = WearData.loadSnapshot(this, configs)
        counts.putAll(snapshot.counts)
        lastRefreshAt = snapshot.lastRefreshAt
        errorCount = snapshot.errorCount

        refreshButton.setOnClickListener { refreshAll() }

        renderRows()
        updateRefreshButton()
        updateChronometer()
        showStatus()
    }

    override fun onResume() {
        super.onResume()
        if (!refreshing && !WearData.isRefreshing()) {
            val snapshot = WearData.loadSnapshot(this, configs)
            counts.clear()
            counts.putAll(snapshot.counts)
            lastRefreshAt = snapshot.lastRefreshAt
            errorCount = snapshot.errorCount
            renderRows()
            updateRefreshButton()
            updateChronometer()
            showStatus()
        }
        mainHandler.post(chronoTick)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(chronoTick)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // -- 手动刷新 --------------------------------------------------------

    private fun refreshAll() {
        if (refreshing || configs.isEmpty() || WearData.isRefreshing()) {
            return
        }

        refreshing = true
        updateRefreshButton()
        statusText.visibility = View.GONE

        val started = WearData.refresh(this, configs) { snapshot, _ ->
            if (isFinishing || isDestroyed) {
                return@refresh
            }
            refreshing = false
            counts.clear()
            counts.putAll(snapshot.counts)
            lastRefreshAt = snapshot.lastRefreshAt
            errorCount = snapshot.errorCount
            renderRows()
            updateRefreshButton()
            updateChronometer()
            showStatus()
        }

        if (!started) {
            refreshing = false
            updateRefreshButton()
        }
    }

    // -- 界面 ------------------------------------------------------------

    private fun renderRows() {
        rowsContainer.removeAllViews()

        if (configs.isEmpty()) {
            emptyText.visibility = View.VISIBLE
            return
        }
        emptyText.visibility = View.GONE

        val grouped = LinkedHashMap<String, MutableList<ApiConfig>>()
        configs.forEach { config ->
            grouped.getOrPut(config.name) { mutableListOf() }.add(config)
        }

        grouped.values.flatten().forEach { config ->
            val nameText = "${config.name}:"
            val valueText = counts[config.id]?.toString() ?: "--"
            val text = SpannableStringBuilder()
                .append(nameText)
                .append(valueText)

            text.setSpan(
                ForegroundColorSpan(
                    ContextCompat.getColor(this, R.color.widget_name)
                ),
                0,
                nameText.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            text.setSpan(
                ForegroundColorSpan(
                    ContextCompat.getColor(this, R.color.widget_value)
                ),
                nameText.length,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            val row = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                gravity = Gravity.CENTER
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setIncludeFontPadding(false)
                setPadding(0, dp(1), 0, dp(1))
                this.text = text
            }
            rowsContainer.addView(row)
        }
    }

    private fun updateRefreshButton() {
        refreshButton.isEnabled = !refreshing && configs.isNotEmpty()
        refreshButton.setText(
            if (refreshing) R.string.refreshing else R.string.refresh
        )
        refreshButton.alpha = when {
            refreshing -> 0.65f
            configs.isEmpty() -> 0.45f
            else -> 1f
        }
    }

    private fun updateChronometer() {
        val seconds = if (lastRefreshAt > 0L) {
            ((System.currentTimeMillis() - lastRefreshAt) / 1_000L)
                .coerceAtLeast(0L)
        } else {
            0L
        }
        chronometer.text = DateUtils.formatElapsedTime(seconds)
    }

    private fun showStatus() {
        when {
            configs.isEmpty() -> statusText.visibility = View.GONE
            lastRefreshAt == 0L && counts.isEmpty() -> {
                statusText.setText(R.string.status_tap_refresh)
                statusText.visibility = View.VISIBLE
            }
            errorCount >= configs.size && errorCount > 0 -> {
                statusText.setText(R.string.status_failed)
                statusText.visibility = View.VISIBLE
            }
            errorCount > 0 -> {
                statusText.text = getString(R.string.status_partial, errorCount)
                statusText.visibility = View.VISIBLE
            }
            else -> statusText.visibility = View.GONE
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
