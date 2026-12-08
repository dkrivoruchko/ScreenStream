package io.screenstream.mjpeg.ui.main

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.os.ConfigurationCompat
import io.screenstream.mjpeg.MjpegCaptureSession.SessionStatistics
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.ui.ExpandableCard
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.settings.SettingEditor
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.DurationUnit

@Composable
internal fun StreamStatisticsContent(
    uiState: State<UiController.State>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onShowClientConnections: () -> Unit,
) {
    var showEngineStatistics by retain { mutableStateOf(false) }
    val integerFormat = statisticsNumberFormat(0)
    val decimalFormat = statisticsNumberFormat(1)
    val colors = MaterialTheme.colorScheme
    val summaryValues by remember(uiState) {
        computedStateOf {
            val statistics = uiState.value.statistics
            Triple(
                statistics.currentFps ?: 0.0,
                statistics.clients.count { it.state == HttpDelivery.ClientInfo.State.Active },
                statistics.outgoingBytesPerSecond ?: 0.0,
            )
        }
    }

    ExpandableCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        modifier = Modifier.fillMaxWidth(),
        contentModifier = Modifier
            .fillMaxWidth()
            .background(ListItemDefaults.containerColor),
        headerContent = {
            Row(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth()
                    .padding(start = 48.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatisticsIcon(colors.onSurface)
                Row(
                    Modifier
                        .weight(1F)
                        .padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.mjpeg_stats_title), style = MaterialTheme.typography.titleMedium)
                    if (!expanded) {
                        val (fps, activeClients, bytesPerSecond) = summaryValues
                        val frameRateNumber = integerFormat.format(fps)
                        val connectedClients = integerFormat.format(activeClients)
                        val trafficNumber = decimalFormat.format(bytesPerSecond * 8 / 1_000_000)
                        val frameRate = stringResource(R.string.mjpeg_stats_fps_value, frameRateNumber)
                        val traffic = stringResource(R.string.mjpeg_stats_mbps_value, trafficNumber)
                        val activeConnections = stringResource(R.string.mjpeg_stats_connected_clients_count, connectedClients)
                        Box(Modifier.weight(1F), contentAlignment = Alignment.CenterEnd) {
                            Text(
                                "$frameRate · $connectedClients · $traffic".highlightValues(
                                    SpanStyle(fontWeight = FontWeight.Bold),
                                    frameRateNumber,
                                    connectedClients,
                                    trafficNumber,
                                ),
                                modifier = Modifier.clearAndSetSemantics {
                                    text = AnnotatedString("$frameRate · $activeConnections · $traffic")
                                },
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Normal,
                                textAlign = TextAlign.End,
                            )
                        }
                    }
                }
            }
        },
    ) {
        val statistics = uiState.value.statistics
        val unavailable = stringResource(R.string.mjpeg_stats_unavailable)
        val currentFrameRate = statistics.currentFps?.let {
            stringResource(R.string.mjpeg_stats_fps_value, integerFormat.format(it))
        } ?: unavailable
        val outgoingTraffic = statistics.outgoingBytesPerSecond?.let {
            stringResource(R.string.mjpeg_stats_mbps_value, decimalFormat.format(it * 8 / 1_000_000))
        } ?: unavailable
        val frameRateSample: (UiController.HistoryPoint) -> Double? = { it.fps }
        val trafficSample: (UiController.HistoryPoint) -> Double? = { it.outgoingBytesPerSecond?.times(8)?.div(1_000_000) }
        val (frameRateHistory, frameRateHasRecordedZero) = chartHistory(statistics.history, frameRateSample)
        val (trafficHistory, trafficHasRecordedZero) = chartHistory(statistics.history, trafficSample)

        Spacer(Modifier.height(8.dp))
        StatisticsChart(
            label = stringResource(R.string.mjpeg_stats_frame_rate),
            currentValue = currentFrameRate,
            valueNumberFormat = integerFormat,
            valueFormatResId = R.string.mjpeg_stats_fps_value,
            history = frameRateHistory,
            flatHistoryHasRecordedZero = frameRateHasRecordedZero,
            color = colors.primary,
            value = frameRateSample,
        )
        Spacer(Modifier.height(16.dp))
        StatisticsChart(
            label = stringResource(R.string.mjpeg_stats_outgoing_traffic),
            currentValue = outgoingTraffic,
            valueNumberFormat = decimalFormat,
            valueFormatResId = R.string.mjpeg_stats_mbps_value,
            history = trafficHistory,
            flatHistoryHasRecordedZero = trafficHasRecordedZero,
            color = colors.tertiary,
            value = trafficSample,
        )
        Spacer(Modifier.height(16.dp))
        Column(Modifier.padding(horizontal = 16.dp)) {
            val (connected, disconnected) = statistics.clients.partition { it.state == HttpDelivery.ClientInfo.State.Active }
            Text(
                stringResource(R.string.mjpeg_stats_connected_clients_count, integerFormat.format(connected.size)),
                style = MaterialTheme.typography.titleSmall,
            )
            val previewConnected = connected.take(3)
            val previewDisconnected = disconnected.take(3 - previewConnected.size)
            for ((index, client) in previewConnected.withIndex()) key(client.id) {
                if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                StatisticsClient(client, statistics.clientBytesPerSecond[client.id], decimalFormat)
            }
            if (previewDisconnected.isNotEmpty()) {
                Text(
                    stringResource(R.string.mjpeg_stats_recently_disconnected, integerFormat.format(disconnected.size)),
                    Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.labelMedium,
                )
                for ((index, client) in previewDisconnected.withIndex()) key(client.id) {
                    if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                    StatisticsClient(client, null, decimalFormat)
                }
            }
            val hiddenClientCount = statistics.clients.size - previewConnected.size - previewDisconnected.size
            if (hiddenClientCount > 0) {
                val viewAllConnectionsLabel = stringResource(R.string.mjpeg_stats_view_all_connections)
                TextButton(
                    onClick = onShowClientConnections,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .semantics { onClick(label = viewAllConnectionsLabel, action = null) },
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.mjpeg_stats_more_connections_count, integerFormat.format(hiddenClientCount)),
                            Modifier.padding(end = 8.dp),
                            color = colors.onSurfaceVariant,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.mjpeg_stats_show_full_list), Modifier.weight(1f, fill = false))
                            Icon(painterResource(R.drawable.mjpeg_icon_chevron), contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (statistics.sessionStatistics != null) {
            TextButton(
                onClick = { showEngineStatistics = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .heightIn(min = 48.dp),
            ) {
                Icon(painterResource(R.drawable.mjpeg_icon_info), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.mjpeg_stats_engine_title), Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Icon(painterResource(R.drawable.mjpeg_icon_chevron), contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (showEngineStatistics) {
        val sessionStatistics by remember(uiState) { computedStateOf { uiState.value.statistics.sessionStatistics } }
        sessionStatistics?.let { stats ->
            EngineStatisticsEditor(stats, integerFormat, decimalFormat) { showEngineStatistics = false }
        }
    }
}

@Composable
internal fun ClientConnectionsEditor(
    clients: List<HttpDelivery.ClientInfo>,
    clientBytesPerSecond: Map<Long, Double>,
    onDismiss: () -> Unit,
) {
    val integerFormat = statisticsNumberFormat(0)
    val decimalFormat = statisticsNumberFormat(1)
    val colors = MaterialTheme.colorScheme
    val (connected, disconnected) = clients.partition { it.state == HttpDelivery.ClientInfo.State.Active }
    val listState = rememberLazyListState()
    SettingEditor(
        title = stringResource(R.string.mjpeg_stats_connections_title),
        onDismiss = onDismiss,
        scrollableContent = false,
    ) {
        LazyColumn(modifier = Modifier.fillMaxWidth(), state = listState) {
            item(key = "active-count", contentType = "section-header") {
                Text(
                    stringResource(R.string.mjpeg_stats_active_connections_count, integerFormat.format(connected.size)),
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            itemsIndexed(connected, key = { _, client -> client.id }, contentType = { _, _ -> "client" }) { index, client ->
                if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                StatisticsClient(client, clientBytesPerSecond[client.id], decimalFormat)
            }
            if (disconnected.isNotEmpty()) {
                item(key = "recently-disconnected", contentType = "section-header") {
                    Text(
                        stringResource(R.string.mjpeg_stats_recently_disconnected, integerFormat.format(disconnected.size)),
                        Modifier
                            .padding(top = 12.dp)
                            .semantics { heading() },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                itemsIndexed(disconnected, key = { _, client -> client.id }, contentType = { _, _ -> "client" }) { index, client ->
                    if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                    StatisticsClient(client, null, decimalFormat)
                }
            }
            item(key = "clients-end", contentType = "divider") {
                HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
            }
        }
    }
}

@Composable
private fun StatisticsRow(label: String, value: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            Modifier.weight(1F),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            value,
            modifier = Modifier.widthIn(max = 160.dp),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
        )
    }
}

private fun chartHistory(
    history: List<UiController.HistoryPoint>,
    value: (UiController.HistoryPoint) -> Double?,
): Pair<List<UiController.HistoryPoint>, Boolean> {
    var hasRecordedZero = false
    for (point in history) {
        val sample = value(point) ?: continue
        if (sample != 0.0) return history to false
        hasRecordedZero = true
    }
    // The flat path needs no timestamps. A measured zero still contributes to the accessible range.
    return emptyList<UiController.HistoryPoint>() to hasRecordedZero
}

@Composable
private fun StatisticsChart(
    label: String,
    currentValue: String,
    valueNumberFormat: NumberFormat,
    @StringRes valueFormatResId: Int,
    history: List<UiController.HistoryPoint>,
    flatHistoryHasRecordedZero: Boolean,
    color: Color,
    value: (UiController.HistoryPoint) -> Double?,
) {
    var recordedMinimum: Double? = if (flatHistoryHasRecordedZero) 0.0 else null
    var observedMaximum = 0.0
    for (point in history) {
        val sampleValue = value(point) ?: continue
        recordedMinimum = minOf(recordedMinimum ?: sampleValue, sampleValue)
        observedMaximum = maxOf(observedMaximum, sampleValue)
    }
    val magnitude = 10.0.pow(floor(log10(if (observedMaximum > 0) observedMaximum.coerceAtLeast(0.01) else 1.0)))
    val maximum = maxOf(magnitude, ceil(observedMaximum / magnitude) * magnitude)
    val numberFormat = statisticsNumberFormat(if (maximum >= 10) 0 else if (maximum >= 1) 1 else 3)
    val intervalMillis = UiController.Statistics.HISTORY_INTERVAL.inWholeMilliseconds
    val historyMillis = UiController.Statistics.HISTORY_DURATION.inWholeMilliseconds
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35F)
    val title = stringResource(R.string.mjpeg_stats_chart_title, label, currentValue)
    val rangeNumberFormat = if (numberFormat.maximumFractionDigits > valueNumberFormat.maximumFractionDigits) numberFormat else valueNumberFormat
    val accessibleTitle = recordedMinimum?.let { minimum ->
        stringResource(
            R.string.mjpeg_stats_chart_recorded_range,
            title,
            rangeNumberFormat.format(minimum),
            stringResource(valueFormatResId, rangeNumberFormat.format(observedMaximum)),
        )
    } ?: title
    Text(
        title.highlightValues(SpanStyle(fontWeight = FontWeight.Bold), currentValue),
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clearAndSetSemantics { text = AnnotatedString(accessibleTitle) },
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Normal,
    )
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 8.dp, end = 16.dp)
    ) {
        Column(
            Modifier
                .width(IntrinsicSize.Max)
                .height(100.dp)
                .padding(end = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.End,
        ) {
            for (tick in listOf(maximum, maximum / 2, 0.0)) {
                Text(numberFormat.format(tick), color = axisColor, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
        Column(Modifier.weight(1F)) {
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .height(100.dp)
                    .clipToBounds()
                    .drawWithCache {
                        val width = size.width
                        val top = 6.dp.toPx()
                        val bottom = size.height - top
                        val gradient = Brush.verticalGradient(
                            0.05F to color.copy(alpha = 0.32F),
                            0.95F to color.copy(alpha = 0.04F),
                            startY = top,
                            endY = bottom,
                        )
                        val stroke = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                        val strokePath = Path()
                        val latestTimeMillis = history.lastOrNull()?.atElapsedRealtimeMillis ?: 0L
                        var previousPosition = Offset(0F, bottom)
                        var previousTimeMillis: Long? = null
                        strokePath.moveTo(0F, bottom)
                        for (point in history) {
                            val sampleValue = value(point) ?: 0.0
                            val position = Offset(
                                ((point.atElapsedRealtimeMillis - latestTimeMillis + historyMillis).toFloat() / historyMillis * width).coerceIn(0F, width),
                                top + (1 - sampleValue / maximum).toFloat() * (bottom - top),
                            )
                            val previousTime = previousTimeMillis
                            if (previousTime == null || point.atElapsedRealtimeMillis / intervalMillis - previousTime / intervalMillis > 1L) {
                                // Unknown intervals stay at zero instead of bridging measured values.
                                strokePath.lineTo(previousPosition.x, bottom)
                                strokePath.lineTo(position.x, bottom)
                                strokePath.lineTo(position.x, position.y)
                            } else {
                                // Horizontal endpoint tangents keep the curve within the two measured values.
                                val middleX = (previousPosition.x + position.x) / 2
                                strokePath.cubicTo(middleX, previousPosition.y, middleX, position.y, position.x, position.y)
                            }
                            previousPosition = position
                            previousTimeMillis = point.atElapsedRealtimeMillis
                        }
                        if (history.isEmpty()) strokePath.lineTo(width, bottom)
                        val areaPath = Path().apply {
                            addPath(strokePath)
                            lineTo(width, bottom)
                            lineTo(0F, bottom)
                            close()
                        }
                        val gridLines = FloatArray(3) { index -> top + index / 2F * (bottom - top) }
                        val gridStrokeWidth = 0.75.dp.toPx()
                        onDrawBehind {
                            for (y in gridLines) {
                                drawLine(gridColor, Offset(0F, y), Offset(width, y), strokeWidth = gridStrokeWidth)
                            }
                            drawPath(areaPath, gradient)
                            drawPath(strokePath, color, style = stroke)
                        }
                    })
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp), horizontalArrangement = Arrangement.Absolute.SpaceBetween
            ) {
                Text(stringResource(R.string.mjpeg_stats_chart_start), color = axisColor, style = MaterialTheme.typography.labelSmall)
                Text(stringResource(R.string.mjpeg_stats_chart_middle), color = axisColor, style = MaterialTheme.typography.labelSmall)
                Text(stringResource(R.string.mjpeg_stats_chart_now), color = axisColor, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun StatisticsClient(client: HttpDelivery.ClientInfo, bytesPerSecond: Double?, numberFormat: NumberFormat) {
    val connected = client.state == HttpDelivery.ClientInfo.State.Active
    val colors = MaterialTheme.colorScheme
    val sentValue = numberFormat.format(client.completedJpegBytes / 1_000_000.0)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            if (':' in client.ip) "[${client.ip}]:${client.remotePort}" else "${client.ip}:${client.remotePort}",
            color = if (connected) colors.onSurface else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        if (connected && client.isSlow) {
            val warning = if (colors.surface.luminance() < 0.5F) Color(0xFFFFCF76) else Color(0xFF815500)
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.mjpeg_icon_warning), contentDescription = null, tint = warning, modifier = Modifier.size(15.dp))
                Text(stringResource(R.string.mjpeg_stats_slow_reader), color = warning, style = MaterialTheme.typography.labelSmall)
            }
        }
        val sent = stringResource(R.string.mjpeg_stats_sent_value, sentValue)
        if (connected) {
            val speedValue = bytesPerSecond?.let { numberFormat.format(it * 8 / 1_000_000) }
                ?: stringResource(R.string.mjpeg_stats_unavailable)
            val speed = if (bytesPerSecond != null) stringResource(R.string.mjpeg_stats_mbps_value, speedValue) else speedValue
            val current = stringResource(R.string.mjpeg_stats_client_current_value, speed)
            ClientMetric("$sent · $current", sentValue, speedValue)
        } else ClientMetric(sent, sentValue)
    }
}

@Composable
private fun ClientMetric(text: String, vararg values: String) {
    val valueStyle = SpanStyle(
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.Medium,
        fontSize = MaterialTheme.typography.bodyMedium.fontSize,
    )
    Text(
        text.highlightValues(valueStyle, *values),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Normal
    )
}

private fun String.highlightValues(style: SpanStyle, vararg values: String): AnnotatedString = buildAnnotatedString {
    append(this@highlightValues)
    var searchStart = 0
    for (value in values) {
        val valueStart = this@highlightValues.indexOf(value, searchStart)
        if (valueStart < 0) continue
        val valueEnd = valueStart + value.length
        addStyle(style, valueStart, valueEnd)
        searchStart = valueEnd
    }
}

@Composable
private fun StatisticsIcon(color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val strokeWidth = 3.dp.toPx()
        drawLine(color, Offset(size.width * 0.2F, size.height), Offset(size.width * 0.2F, size.height * (1 - 0.45F)), strokeWidth)
        drawLine(color, Offset(size.width * 0.5F, size.height), Offset(size.width * 0.5F, size.height * (1 - 0.85F)), strokeWidth)
        drawLine(color, Offset(size.width * 0.8F, size.height), Offset(size.width * 0.8F, size.height * (1 - 0.65F)), strokeWidth)
    }
}

@Composable
private fun EngineStatisticsEditor(statistics: SessionStatistics, integerFormat: NumberFormat, decimalFormat: NumberFormat, onClose: () -> Unit) {
    val capture = statistics.captureStats
    val jpeg = statistics.jpegStats
    SettingEditor(title = stringResource(R.string.mjpeg_stats_engine_title), onDismiss = onClose) {
        Column {
            Text(
                stringResource(R.string.mjpeg_stats_frames),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            StatisticsRow(stringResource(R.string.mjpeg_stats_encoded), integerFormat.format(jpeg.encodedFrameCount))
            StatisticsRow(stringResource(R.string.mjpeg_stats_produced), integerFormat.format(jpeg.committedFrameCount))
            StatisticsRow(stringResource(R.string.mjpeg_stats_mean_fps), decimalFormat.format(jpeg.averageCommittedFps))
            Text(
                stringResource(R.string.mjpeg_stats_processing),
                Modifier.padding(top = 8.dp),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            StatisticsRow(
                stringResource(R.string.mjpeg_stats_mean_read),
                stringResource(
                    R.string.mjpeg_stats_ms_value,
                    decimalFormat.format((capture.averageReadbackDuration ?: Duration.ZERO).toDouble(DurationUnit.MILLISECONDS))
                ),
            )
            StatisticsRow(
                stringResource(R.string.mjpeg_stats_mean_encode),
                stringResource(R.string.mjpeg_stats_ms_value, decimalFormat.format(jpeg.averageEncodingDuration.toDouble(DurationUnit.MILLISECONDS))),
            )
            StatisticsRow(
                stringResource(R.string.mjpeg_stats_last_jpeg),
                stringResource(R.string.mjpeg_stats_kb_value, decimalFormat.format(jpeg.lastEncodedByteCount / 1_000.0)),
            )
            StatisticsRow(
                stringResource(R.string.mjpeg_stats_mean_jpeg),
                stringResource(R.string.mjpeg_stats_kb_value, decimalFormat.format(jpeg.averageEncodedByteCount / 1_000.0)),
            )
            Text(
                stringResource(R.string.mjpeg_stats_skipped_frames),
                Modifier.padding(top = 8.dp),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            StatisticsRow(stringResource(R.string.mjpeg_stats_production_stale), integerFormat.format(statistics.staleProductionReasons))
            StatisticsRow(stringResource(R.string.mjpeg_stats_production_failed), integerFormat.format(statistics.failedProductionReasons))
            StatisticsRow(stringResource(R.string.mjpeg_stats_production_total), integerFormat.format(statistics.totalProductionReasons))
            StatisticsRow(stringResource(R.string.mjpeg_stats_delivery_busy), integerFormat.format(jpeg.droppedDeliveries.byHandoffBusy))
            StatisticsRow(stringResource(R.string.mjpeg_stats_delivery_errors), integerFormat.format(jpeg.droppedDeliveries.byCallbackFailure))
            StatisticsRow(stringResource(R.string.mjpeg_stats_delivery_total), integerFormat.format(jpeg.droppedDeliveries.total))
        }
    }
}

@Composable
private fun statisticsNumberFormat(fractionDigits: Int): NumberFormat {
    val configuration = LocalConfiguration.current
    return remember(configuration, fractionDigits) {
        val locale = ConfigurationCompat.getLocales(configuration)[0] ?: Locale.getDefault()
        NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = fractionDigits }
    }
}
