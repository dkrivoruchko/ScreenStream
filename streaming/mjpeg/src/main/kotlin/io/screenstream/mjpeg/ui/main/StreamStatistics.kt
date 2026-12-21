package io.screenstream.mjpeg.ui.main

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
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
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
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
    hasCurrentClients: () -> Boolean,
) {
    var showEngineStatistics by retain { mutableStateOf(false) }
    var showClientConnections by retain { mutableStateOf(false) }
    val integerFormat = rememberStatisticsNumberFormat(0)
    val decimalFormat = rememberStatisticsNumberFormat(1)
    val mbpsFormat = rememberStatisticsNumberFormat(2)
    val colors = MaterialTheme.colorScheme
    val summaryValues by remember(uiState) {
        computedStateOf {
            val statistics = uiState.value.statistics
            Triple(
                statistics.currentFps,
                statistics.clients.count { it.state == HttpDelivery.ClientInfo.State.Active },
                statistics.outgoingBytesPerSecond,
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
                Column(
                    Modifier
                        .weight(1F)
                        .padding(start = 8.dp),
                ) {
                    Text(
                        stringResource(R.string.mjpeg_stats_title),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (!expanded) {
                        val (fps, activeClients, bytesPerSecond) = summaryValues
                        val unavailable = stringResource(R.string.mjpeg_stats_unavailable)
                        val frameRateNumber = fps?.let { integerFormat.format(it) } ?: unavailable
                        val connectedClients = integerFormat.format(activeClients)
                        val trafficNumber = bytesPerSecond?.let { mbpsFormat.format(megabitsPerSecond(it)) } ?: unavailable
                        val frameRate = stringResource(R.string.mjpeg_stats_fps_value, frameRateNumber)
                        val traffic = stringResource(R.string.mjpeg_stats_mbps_value, trafficNumber)
                        val activeConnections = stringResource(R.string.mjpeg_stats_active_connections_full, connectedClients)
                        val spokenFrameRate = spokenMetric(
                            stringResource(R.string.mjpeg_stats_frame_rate),
                            frameRate.takeIf { fps != null },
                        )
                        val spokenTraffic = spokenMetric(
                            stringResource(R.string.mjpeg_stats_outgoing_traffic),
                            traffic.takeIf { bytesPerSecond != null },
                        )
                        FlowRow(
                            modifier = Modifier.clearAndSetSemantics {
                                text = AnnotatedString("$spokenFrameRate · $activeConnections · $spokenTraffic")
                            },
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            SummaryMetric(frameRate, frameRateNumber, R.drawable.mjpeg_icon_burst_mode)
                            SummaryMetric(connectedClients, connectedClients, R.drawable.mjpeg_icon_group, showSeparator = true)
                            SummaryMetric(traffic, trafficNumber, R.drawable.mjpeg_icon_upload, showSeparator = true)
                        }
                    }
                }
            }
        },
    ) {
        val statistics = uiState.value.statistics

        Spacer(Modifier.height(8.dp))
        StatisticsChart(
            label = stringResource(R.string.mjpeg_stats_frame_rate),
            currentValue = statistics.currentFps,
            valueNumberFormat = integerFormat,
            valueFormatRes = R.string.mjpeg_stats_fps_value,
            history = statistics.history,
            color = colors.primary,
            value = { it.fps },
        )
        Spacer(Modifier.height(16.dp))
        StatisticsChart(
            label = stringResource(R.string.mjpeg_stats_outgoing_traffic),
            currentValue = statistics.outgoingBytesPerSecond?.let(::megabitsPerSecond),
            valueNumberFormat = mbpsFormat,
            rangeNumberFormat = mbpsFormat,
            valueFormatRes = R.string.mjpeg_stats_mbps_value,
            history = statistics.history,
            color = colors.tertiary,
            value = { it.outgoingBytesPerSecond?.let(::megabitsPerSecond) },
        )
        Spacer(Modifier.height(16.dp))
        Column(Modifier.padding(horizontal = 16.dp)) {
            val (connected, disconnected) = statistics.clients.partition { it.state == HttpDelivery.ClientInfo.State.Active }
            Text(
                stringResource(R.string.mjpeg_stats_active_connections_full, integerFormat.format(connected.size)),
                style = MaterialTheme.typography.titleSmall,
            )
            val previewConnected = connected.take(3)
            val previewDisconnected = disconnected.take(3 - previewConnected.size)
            for ((index, client) in previewConnected.withIndex()) key(client.id) {
                if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                StatisticsClient(client, statistics.clientBytesPerSecond[client.id], decimalFormat, mbpsFormat)
            }
            if (previewDisconnected.isNotEmpty()) {
                Text(
                    stringResource(R.string.mjpeg_stats_recently_disconnected, integerFormat.format(disconnected.size)),
                    Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.labelMedium,
                )
                for ((index, client) in previewDisconnected.withIndex()) key(client.id) {
                    if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                    StatisticsClient(client, null, decimalFormat, mbpsFormat)
                }
            }
            val hiddenClientCount = statistics.clients.size - previewConnected.size - previewDisconnected.size
            if (hiddenClientCount > 0) {
                val viewAllConnectionsLabel = stringResource(R.string.mjpeg_stats_view_all_connections)
                TextButton(
                    onClick = { if (hasCurrentClients()) showClientConnections = true },
                    shape = ButtonDefaults.squareShape,
                    contentPadding = PaddingValues(
                        top = ButtonDefaults.TextButtonContentPadding.calculateTopPadding(),
                        end = ButtonDefaults.TextButtonContentPadding.calculateEndPadding(LocalLayoutDirection.current),
                        bottom = ButtonDefaults.TextButtonContentPadding.calculateBottomPadding(),
                    ),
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
        val stats = sessionStatistics
        if (stats == null) {
            SideEffect(Unit) { showEngineStatistics = false }
        } else {
            EngineStatisticsModal(stats, integerFormat, decimalFormat) { showEngineStatistics = false }
        }
    }
    if (showClientConnections) {
        val (clients, clientBytesPerSecond) = remember(uiState) {
            computedStateOf {
                val statistics = uiState.value.statistics
                Pair(statistics.clients, statistics.clientBytesPerSecond)
            }
        }.value
        if (clients.isEmpty()) {
            SideEffect(Unit) { showClientConnections = false }
        } else {
            ClientConnectionsModal(clients, clientBytesPerSecond) { showClientConnections = false }
        }
    }
}

@Composable
internal fun ClientConnectionsModal(
    clients: List<HttpDelivery.ClientInfo>,
    clientBytesPerSecond: Map<Long, Double>,
    onDismiss: () -> Unit,
) {
    val integerFormat = rememberStatisticsNumberFormat(0)
    val decimalFormat = rememberStatisticsNumberFormat(1)
    val mbpsFormat = rememberStatisticsNumberFormat(2)
    val colors = MaterialTheme.colorScheme
    val (connected, disconnected) = clients.partition { it.state == HttpDelivery.ClientInfo.State.Active }
    val listState = rememberLazyListState()
    ModalHost.current.Modal(title = stringResource(R.string.mjpeg_stats_connections_title), onDismissRequest = onDismiss) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            state = listState,
        ) {
            item(key = "active-count", contentType = "section-header") {
                Text(
                    stringResource(R.string.mjpeg_stats_active_connections_short, integerFormat.format(connected.size)),
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            itemsIndexed(connected, key = { _, client -> client.id }, contentType = { _, _ -> "client" }) { index, client ->
                if (index > 0) HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                StatisticsClient(client, clientBytesPerSecond[client.id], decimalFormat, mbpsFormat)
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
                    StatisticsClient(client, null, decimalFormat, mbpsFormat)
                }
            }
            item(key = "clients-end", contentType = "divider") {
                HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
            }
        }
    }
}

@Composable
@ReadOnlyComposable
private fun spokenMetric(label: String, value: String?): String =
    stringResource(R.string.mjpeg_stats_chart_title, label, value ?: stringResource(R.string.mjpeg_value_unavailable))

@Composable
private fun StatisticsRow(label: String, value: String?) {
    val spoken = spokenMetric(label, value)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clearAndSetSemantics { text = AnnotatedString(spoken) },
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
            value ?: stringResource(R.string.mjpeg_stats_unavailable),
            modifier = Modifier.widthIn(max = 160.dp),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
        )
    }
}

private data class ChartRange(
    val recordedMinimum: Double?,
    val recordedMaximum: Double,
    val axisMaximum: Double,
)

private fun chartRange(
    history: List<UiController.HistoryPoint>,
    value: (UiController.HistoryPoint) -> Double?,
): ChartRange {
    var recordedMinimum: Double? = null
    var recordedMaximum = 0.0
    for (point in history) {
        val sampleValue = value(point) ?: continue
        recordedMinimum = minOf(recordedMinimum ?: sampleValue, sampleValue)
        recordedMaximum = maxOf(recordedMaximum, sampleValue)
    }
    val magnitude = 10.0.pow(floor(log10(if (recordedMaximum > 0) recordedMaximum.coerceAtLeast(0.01) else 1.0)))
    val axisMaximum = maxOf(magnitude, ceil(recordedMaximum / magnitude) * magnitude)
    return ChartRange(recordedMinimum, recordedMaximum, axisMaximum)
}

@Composable
private fun StatisticsChart(
    label: String,
    currentValue: Double?,
    valueNumberFormat: NumberFormat,
    @StringRes valueFormatRes: Int,
    history: List<UiController.HistoryPoint>,
    color: Color,
    rangeNumberFormat: NumberFormat? = null,
    value: (UiController.HistoryPoint) -> Double?,
) {
    val (recordedMinimum, recordedMaximum, axisMaximum) = chartRange(history, value)
    val axisFormat = rememberStatisticsNumberFormat(if (axisMaximum >= 10) 0 else if (axisMaximum >= 1) 1 else 3)
    val intervalMillis = UiController.Statistics.HISTORY_INTERVAL.inWholeMilliseconds
    val historyMillis = UiController.Statistics.HISTORY_DURATION.inWholeMilliseconds
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35F)
    val formattedValue = currentValue?.let { stringResource(valueFormatRes, valueNumberFormat.format(it)) }
    val displayValue = formattedValue ?: stringResource(R.string.mjpeg_stats_unavailable)
    val title = stringResource(R.string.mjpeg_stats_chart_title, label, displayValue)
    val spokenTitle = spokenMetric(label, formattedValue)
    val accessibleTitle = recordedMinimum?.let { minimum ->
        val rangeFormat = rangeNumberFormat ?: axisFormat
        stringResource(
            R.string.mjpeg_stats_chart_recorded_range,
            spokenTitle,
            rangeFormat.format(minimum),
            stringResource(valueFormatRes, rangeFormat.format(recordedMaximum)),
        )
    } ?: spokenTitle
    var tickHeight by remember { mutableIntStateOf(0) }
    Text(
        title.highlightValues(SpanStyle(fontWeight = FontWeight.Bold), displayValue),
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
            .padding(start = 16.dp, top = 8.dp, end = 16.dp),
    ) {
        Column(
            Modifier
                .width(IntrinsicSize.Max)
                .height(100.dp)
                .padding(end = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.End,
        ) {
            for (tick in listOf(axisMaximum, axisMaximum / 2, 0.0)) {
                Text(
                    axisFormat.format(tick),
                    modifier = if (tick == axisMaximum) Modifier.onSizeChanged { tickHeight = it.height } else Modifier,
                    color = axisColor,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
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
                        val top = tickHeight / 2F
                        val bottom = size.height - top
                        val gradient = Brush.verticalGradient(
                            0.05F to color.copy(alpha = 0.32F),
                            0.95F to color.copy(alpha = 0.04F),
                            startY = top,
                            endY = bottom,
                        )
                        val stroke = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                        val strokePath = Path()
                        val areaPath = Path()
                        val singlePoints = mutableListOf<Offset>()
                        val latestTimeMillis = history.lastOrNull()?.atElapsedRealtimeMillis ?: 0L
                        val segment = Path()
                        var segmentSize = 0
                        var firstX = 0F
                        var previousPosition = Offset.Zero
                        var previousInterval = 0L

                        fun finishSegment() {
                            if (segmentSize == 0) return
                            if (segmentSize == 1) {
                                singlePoints.add(previousPosition)
                            } else {
                                strokePath.addPath(segment)
                                segment.lineTo(previousPosition.x, bottom)
                                segment.lineTo(firstX, bottom)
                                segment.close()
                                areaPath.addPath(segment)
                            }
                            segment.rewind()
                            segmentSize = 0
                        }

                        for (point in history) {
                            val sampleValue = value(point)
                            val interval = point.atElapsedRealtimeMillis / intervalMillis
                            // Missing samples and skipped history intervals leave gaps in both the line and the fill.
                            if (sampleValue == null || (interval - previousInterval > 1L)) finishSegment()
                            if (sampleValue == null) continue
                            val position = Offset(
                                ((point.atElapsedRealtimeMillis - latestTimeMillis + historyMillis).toFloat() / historyMillis * width).coerceIn(0F, width),
                                top + (1 - sampleValue / axisMaximum).toFloat() * (bottom - top),
                            )
                            if (segmentSize == 0) {
                                firstX = position.x
                                segment.moveTo(firstX, position.y)
                            } else {
                                // Horizontal endpoint tangents keep the curve within the two measured values.
                                val middleX = (previousPosition.x + position.x) / 2
                                segment.cubicTo(middleX, previousPosition.y, middleX, position.y, position.x, position.y)
                            }
                            segmentSize++
                            previousPosition = position
                            previousInterval = interval
                        }
                        finishSegment()
                        val gridLines = FloatArray(3) { index -> top + index / 2F * (bottom - top) }
                        val gridStrokeWidth = 0.75.dp.toPx()
                        onDrawBehind {
                            for (y in gridLines) {
                                drawLine(gridColor, Offset(0F, y), Offset(width, y), strokeWidth = gridStrokeWidth)
                            }
                            drawPath(areaPath, gradient)
                            drawPath(strokePath, color, style = stroke)
                            for (point in singlePoints) drawCircle(color, radius = 2.dp.toPx(), center = point)
                        }
                    },
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.Absolute.SpaceBetween,
            ) {
                Text(
                    stringResource(R.string.mjpeg_stats_chart_start),
                    Modifier.weight(1F),
                    color = axisColor,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Left,
                )
                Text(
                    stringResource(R.string.mjpeg_stats_chart_middle),
                    Modifier.weight(1F),
                    color = axisColor,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                )
                Text(
                    stringResource(R.string.mjpeg_stats_chart_now),
                    Modifier.weight(1F),
                    color = axisColor,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Right,
                )
            }
        }
    }
}

@Composable
private fun StatisticsClient(client: HttpDelivery.ClientInfo, bytesPerSecond: Double?, megabytesFormat: NumberFormat, mbpsFormat: NumberFormat) {
    val connected = client.state == HttpDelivery.ClientInfo.State.Active
    val colors = MaterialTheme.colorScheme
    val sentValue = megabytesFormat.format(client.completedJpegBytes / 1_000_000.0)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val ipv6 = ':' in client.ip
        val host = if (ipv6) "[${client.ip}]" else client.ip
        val address = "$host:${client.remotePort}"
        // Allow a break before the port without adding the invisible separator to the spoken address.
        Text(
            if (ipv6) "$host\u200B:${client.remotePort}" else address,
            modifier = Modifier.clearAndSetSemantics { text = AnnotatedString(address) },
            color = if (connected) colors.onSurface else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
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
            val speedValue = bytesPerSecond?.let { mbpsFormat.format(megabitsPerSecond(it)) }
                ?: stringResource(R.string.mjpeg_stats_unavailable)
            val speed = if (bytesPerSecond != null) stringResource(R.string.mjpeg_stats_mbps_value, speedValue) else speedValue
            val current = stringResource(R.string.mjpeg_stats_client_current_value, speed)
            val modifier = if (bytesPerSecond == null) {
                val unavailable = stringResource(R.string.mjpeg_value_unavailable)
                val spokenCurrent = stringResource(R.string.mjpeg_stats_client_current_value, unavailable)
                Modifier.clearAndSetSemantics { text = AnnotatedString("$sent · $spokenCurrent") }
            } else Modifier
            ClientMetric("$sent · $current", sentValue, speedValue, modifier = modifier)
        } else ClientMetric(sent, sentValue)
    }
}

@Composable
private fun ClientMetric(text: String, vararg values: String, modifier: Modifier = Modifier) {
    val valueStyle = SpanStyle(
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.Medium,
        fontSize = MaterialTheme.typography.bodyMedium.fontSize,
    )
    Text(
        text.highlightValues(valueStyle, *values),
        modifier = modifier,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Normal,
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
private fun SummaryMetric(value: String, number: String, @DrawableRes iconRes: Int, showSeparator: Boolean = false) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (showSeparator) Canvas(Modifier.size(4.dp)) { drawCircle(color, radius = 1.dp.toPx()) }
        Icon(painterResource(iconRes), contentDescription = null, modifier = Modifier.size(16.dp), tint = color)
        Text(
            value.highlightValues(SpanStyle(fontWeight = FontWeight.Bold), number),
            color = color,
            style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.ContentOrLtr),
            fontWeight = FontWeight.Normal,
        )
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
private fun StatisticsSectionTitle(@StringRes titleRes: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(titleRes),
        modifier = modifier,
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun EngineStatisticsModal(statistics: SessionStatistics, integerFormat: NumberFormat, decimalFormat: NumberFormat, onDismiss: () -> Unit) {
    val capture = statistics.captureStats
    val jpeg = statistics.jpegStats
    SettingEditor(title = stringResource(R.string.mjpeg_stats_engine_title), onDismiss = onDismiss) {
        Column {
            StatisticsSectionTitle(R.string.mjpeg_stats_frames)
            StatisticsRow(stringResource(R.string.mjpeg_stats_encoded_frames), integerFormat.format(jpeg.encodedFrameCount))
            StatisticsRow(stringResource(R.string.mjpeg_stats_produced), integerFormat.format(jpeg.publishedFrameCount))
            StatisticsSectionTitle(R.string.mjpeg_stats_processing, Modifier.padding(top = 8.dp))
            StatisticsRow(stringResource(R.string.mjpeg_stats_mean_read), durationText(capture.averageReadbackDuration, decimalFormat))
            StatisticsRow(stringResource(R.string.mjpeg_stats_mean_encode), durationText(jpeg.averageEncodingDuration, decimalFormat))
            StatisticsRow(
                stringResource(R.string.mjpeg_stats_last_jpeg),
                jpeg.lastEncodedByteCount?.let { stringResource(R.string.mjpeg_stats_kb_value, decimalFormat.format(it / 1_000.0)) },
            )
            StatisticsSectionTitle(R.string.mjpeg_stats_drops_and_errors, Modifier.padding(top = 8.dp))
            StatisticsRow(stringResource(R.string.mjpeg_stats_production_stale), integerFormat.format(statistics.staleDropReasonCount))
            StatisticsRow(stringResource(R.string.mjpeg_stats_production_failed), integerFormat.format(statistics.failedDropReasonCount))
            StatisticsRow(stringResource(R.string.mjpeg_stats_production_drop_reasons_total), integerFormat.format(statistics.totalDropReasonCount))
            StatisticsRow(stringResource(R.string.mjpeg_stats_delivery_errors), integerFormat.format(jpeg.callbackFailureCount))
        }
    }
}

@Composable
@ReadOnlyComposable
private fun durationText(value: Duration?, decimalFormat: NumberFormat): String? {
    val milliseconds = value?.toDouble(DurationUnit.MILLISECONDS) ?: return null
    return if (milliseconds > 0.0 && milliseconds < 0.1) {
        stringResource(R.string.mjpeg_stats_less_than_ms_value, decimalFormat.format(0.1))
    } else {
        stringResource(R.string.mjpeg_stats_ms_value, decimalFormat.format(milliseconds))
    }
}

private fun megabitsPerSecond(bytesPerSecond: Double): Double = bytesPerSecond * 8 / 1_000_000

@Composable
private fun rememberStatisticsNumberFormat(fractionDigits: Int): NumberFormat {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale, fractionDigits) {
        NumberFormat.getNumberInstance(locale ?: Locale.getDefault()).apply { maximumFractionDigits = fractionDigits }
    }
}
