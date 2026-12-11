package com.dirhttp.wear

import androidx.concurrent.futures.ResolvableFuture
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.StateBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.TypeBuilders
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicInstant
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicInt32
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import java.time.Instant

/**
 * Wear OS 磁贴（Tile），相当于手表上的桌面小部件。
 *
 * 磁贴只显示缓存数据；只有按下磁贴里的“刷新”按钮才请求网络。
 */
class DirHttpTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest
    ): ListenableFuture<TileBuilders.Tile> {
        val configs = WearData.loadConfigs(applicationContext)
        val clickedRefresh =
            requestParams.currentState.lastClickableId == REFRESH_CLICKABLE_ID

        if (clickedRefresh && !WearData.isRefreshing() && configs.isNotEmpty()) {
            WearData.refresh(applicationContext, configs)
        }

        val snapshot = WearData.loadSnapshot(applicationContext, configs)
        val refreshing = WearData.isRefreshing()
        val layout = buildTileLayout(configs, snapshot, refreshing)

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setTileTimeline(
                TimelineBuilders.Timeline.fromLayoutElement(layout)
            )
            .setFreshnessIntervalMillis(FRESHNESS_INTERVAL_MS)
            .setState(StateBuilders.State.Builder().build())
            .build()

        val future = ResolvableFuture.create<TileBuilders.Tile>()
        future.set(tile)
        return future
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val resources = ResourceBuilders.Resources.Builder()
            .setVersion(RESOURCES_VERSION)
            .build()
        val future = ResolvableFuture.create<ResourceBuilders.Resources>()
        future.set(resources)
        return future
    }

    // -- 布局 ------------------------------------------------------------

    private fun buildTileLayout(
        configs: List<ApiConfig>,
        snapshot: CountSnapshot,
        refreshing: Boolean
    ): LayoutElementBuilders.LayoutElement {
        val column = LayoutElementBuilders.Column.Builder()
            .setWidth(DimensionBuilders.wrap())
            .setHorizontalAlignment(
                LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER
            )
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(COLOR_BACKGROUND))
                            .setCorner(
                                ModifiersBuilders.Corner.Builder()
                                    .setRadius(DimensionBuilders.dp(18f))
                                    .build()
                            )
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setAll(DimensionBuilders.dp(8f))
                            .build()
                    )
                    .build()
            )
            .addContent(
                text(
                    "文件夹文件数",
                    16f,
                    COLOR_HEADER,
                    LayoutElementBuilders.FONT_WEIGHT_BOLD
                )
            )
            .addContent(spacer(2f))

        if (configs.isEmpty()) {
            column.addContent(text("还没有配置", 13f, COLOR_MUTED))
        } else {
            val grouped = LinkedHashMap<String, MutableList<ApiConfig>>()
            configs.forEach { config ->
                grouped.getOrPut(config.name) { mutableListOf() }.add(config)
            }
            grouped.values.flatten().forEach { config ->
                column.addContent(
                    countRow(config, snapshot.counts[config.id])
                )
            }
        }

        column.addContent(spacer(2f))
        column.addContent(chronometerText(snapshot.lastRefreshAt))
        column.addContent(spacer(4f))
        column.addContent(
            refreshButton(
                enabled = configs.isNotEmpty() && !refreshing,
                refreshing = refreshing
            )
        )

        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand())
            .setHeight(DimensionBuilders.expand())
            .setHorizontalAlignment(
                LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER
            )
            .setVerticalAlignment(
                LayoutElementBuilders.VERTICAL_ALIGN_CENTER
            )
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(ColorBuilders.argb(COLOR_WATCH_BG))
                            .build()
                    )
                    .setPadding(
                        ModifiersBuilders.Padding.Builder()
                            .setAll(DimensionBuilders.dp(4f))
                            .build()
                    )
                    .build()
            )
            .addContent(column.build())
            .build()
    }

    private fun countRow(
        config: ApiConfig,
        count: Long?
    ): LayoutElementBuilders.Spannable {
        val nameText = "${config.name}:"
        val valueText = count?.toString() ?: "--"

        return LayoutElementBuilders.Spannable.Builder()
            .addSpan(
                LayoutElementBuilders.SpanText.Builder()
                    .setText(nameText)
                    .setFontStyle(fontStyle(13f, COLOR_NAME))
                    .build()
            )
            .addSpan(
                LayoutElementBuilders.SpanText.Builder()
                    .setText(valueText)
                    .setFontStyle(fontStyle(13f, COLOR_VALUE))
                    .build()
            )
            .setMaxLines(1)
            .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE_END)
            .setMultilineAlignment(
                LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER
            )
            .build()
    }

    private fun refreshButton(
        enabled: Boolean,
        refreshing: Boolean
    ): LayoutElementBuilders.Box {
        val label = if (refreshing) "刷新中…" else "刷新"
        val modifiers = ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(
                        ColorBuilders.argb(
                            if (enabled) COLOR_ACCENT else COLOR_ACCENT_MUTED
                        )
                    )
                    .setCorner(
                        ModifiersBuilders.Corner.Builder()
                            .setRadius(DimensionBuilders.dp(18f))
                            .build()
                    )
                    .build()
            )

        if (enabled) {
            modifiers.setClickable(
                ModifiersBuilders.Clickable.Builder()
                    .setId(REFRESH_CLICKABLE_ID)
                    .setOnClick(ActionBuilders.LoadAction.Builder().build())
                    .setMinimumClickableHeight(DimensionBuilders.dp(36f))
                    .build()
            )
        }

        return LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.dp(132f))
            .setHeight(DimensionBuilders.dp(36f))
            .setHorizontalAlignment(
                LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER
            )
            .setVerticalAlignment(
                LayoutElementBuilders.VERTICAL_ALIGN_CENTER
            )
            .setModifiers(modifiers.build())
            .addContent(text(label, 14f, COLOR_ON_ACCENT, LayoutElementBuilders.FONT_WEIGHT_BOLD))
            .build()
    }

    /**
     * Tile 不会像普通 View 那样每秒重绘；这里使用 ProtoLayout 的实时时间表达式，
     * 让计时器在手表上自动走动，只有手动刷新后 lastRefreshAt 变化时才会归零。
     */
    private fun chronometerText(
        lastRefreshAt: Long
    ): LayoutElementBuilders.Text {
        val style = fontStyle(12f, COLOR_CHRONO)
        if (lastRefreshAt <= 0L) {
            return LayoutElementBuilders.Text.Builder()
                .setText(STATIC_ZERO_TIME)
                .setFontStyle(style)
                .setMultilineAlignment(
                    LayoutElementBuilders.TEXT_ALIGN_CENTER
                )
                .build()
        }

        val start = DynamicInstant.withSecondsPrecision(
            Instant.ofEpochSecond(lastRefreshAt / 1_000L)
        )
        val now = DynamicInstant.platformTimeWithSecondsPrecision()
        val duration = start.durationUntil(now)
        val totalSeconds = duration.toIntSeconds()
        val totalMinutes = totalSeconds.div(60)
        val hours = totalMinutes.div(60)
        val minutes = totalMinutes.rem(60)
        val seconds = totalSeconds.rem(60)

        val dynamicText = twoDigits(hours)
            .concat(DynamicString.constant(":"))
            .concat(twoDigits(minutes))
            .concat(DynamicString.constant(":"))
            .concat(twoDigits(seconds))

        // StringProp 必须同时有静态回退值，否则 build() 会抛异常。
        val fallbackSeconds = (
            (System.currentTimeMillis() - lastRefreshAt) / 1_000L
        ).coerceAtLeast(0L)
        val fallbackText = String.format(
            java.util.Locale.US,
            "%02d:%02d:%02d",
            fallbackSeconds / 3600L,
            (fallbackSeconds % 3600L) / 60L,
            fallbackSeconds % 60L
        )

        return LayoutElementBuilders.Text.Builder()
            .setText(
                TypeBuilders.StringProp.Builder()
                    .setValue(fallbackText)
                    .setDynamicValue(dynamicText)
                    .build()
            )
            .setLayoutConstraintsForDynamicText(
                TypeBuilders.StringLayoutConstraint.Builder(STATIC_ZERO_TIME)
                    .setAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
                    .build()
            )
            .setFontStyle(style)
            .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
            .build()
    }

    private fun twoDigits(value: DynamicInt32): DynamicString {
        return value.format(
            DynamicInt32.IntFormatter.Builder()
                .setMinIntegerDigits(2)
                .build()
        )
    }

    private fun text(
        value: String,
        sizeSp: Float,
        color: Int,
        weight: Int = LayoutElementBuilders.FONT_WEIGHT_NORMAL
    ): LayoutElementBuilders.Text {
        return LayoutElementBuilders.Text.Builder()
            .setText(value)
            .setFontStyle(fontStyle(sizeSp, color, weight))
            .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
            .build()
    }

    private fun fontStyle(
        sizeSp: Float,
        color: Int,
        weight: Int = LayoutElementBuilders.FONT_WEIGHT_NORMAL
    ): LayoutElementBuilders.FontStyle {
        return LayoutElementBuilders.FontStyle.Builder()
            .setSize(DimensionBuilders.sp(sizeSp))
            .setColor(ColorBuilders.argb(color))
            .setWeight(weight)
            .build()
    }

    private fun spacer(dp: Float): LayoutElementBuilders.Spacer {
        return LayoutElementBuilders.Spacer.Builder()
            .setHeight(DimensionBuilders.dp(dp))
            .build()
    }

    companion object {
        private const val RESOURCES_VERSION = "1"
        private const val REFRESH_CLICKABLE_ID = "refresh"
        private const val FRESHNESS_INTERVAL_MS = 0L
        private const val STATIC_ZERO_TIME = "00:00:00"

        private val COLOR_WATCH_BG = 0xFF0B0F0E.toInt()
        private val COLOR_BACKGROUND = 0xFFFFFFFF.toInt()
        private val COLOR_HEADER = 0xFFE65100.toInt()
        private val COLOR_NAME = 0xFF1565C0.toInt()
        private val COLOR_VALUE = 0xFFD32F2F.toInt()
        private val COLOR_CHRONO = 0xFFD32F2F.toInt()
        private val COLOR_MUTED = 0xFF6F7975.toInt()
        private val COLOR_ACCENT = 0xFF006B5D.toInt()
        private val COLOR_ACCENT_MUTED = 0xFF9AB8B1.toInt()
        private val COLOR_ON_ACCENT = 0xFFFFFFFF.toInt()
    }
}
