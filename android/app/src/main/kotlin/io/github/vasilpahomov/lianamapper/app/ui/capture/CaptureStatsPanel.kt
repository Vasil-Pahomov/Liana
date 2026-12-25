package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.ReconStats
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.StationResult

/**
 * The numbers of the session, compact enough for a 360 dp wide phone: stations in the model, LEDs in the frame
 * now and at the last station, the positions by quality as a bar with counts, the expected accuracy, the verdict
 * on the map ([MapVerdict]) and the warnings of the model. The LED level, the current against the budget and the
 * timing of the link and the camera are folded away under "Details".
 */
@Composable
fun CaptureStatsPanel(state: CaptureState, modifier: Modifier = Modifier, initiallyExpanded: Boolean = false) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val recon = state.reconstruction
    val ids = state.stations.mapTo(HashSet()) { it.summary.stationId }
    val ledCount = recon?.ledCount ?: state.params?.ledCount ?: state.sessionLedCount
    val none = stringResource(R.string.capture_none)

    Card(modifier.animateContentSize()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val stationsValue = if (recon != null && state.stations.isNotEmpty()) {
                val registered = recon.stations.count { it.registered && it.stationId in ids }
                stringResource(R.string.capture_stats_stations_value, registered, state.stations.size)
            } else {
                state.stations.size.toString()
            }
            StatRow(stringResource(R.string.capture_stats_stations), stationsValue)
            state.preview?.let {
                StatRow(
                    stringResource(R.string.capture_stats_in_view),
                    if (ledCount > 0) stringResource(R.string.capture_stats_of_total, it.blobCount, ledCount) else it.blobCount.toString(),
                )
            }
            lastStationValue(state)?.let { StatRow(stringResource(R.string.capture_stats_last_station), it) }

            if (recon != null && ledCount > 0) {
                ModelStats(recon, ledCount, CaptureTexts.registeredStationTurned(state))
            } else {
                Text(
                    stringResource(R.string.capture_stats_no_model),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(if (expanded) R.string.capture_stats_less else R.string.capture_stats_more))
                Icon(if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null)
            }
            if (expanded) {
                val level = when {
                    state.level <= 0 -> none
                    state.levelOverride != null -> stringResource(R.string.capture_stats_level_manual, state.level, state.levelCap)
                    else -> stringResource(R.string.capture_stats_level_auto, state.level, state.levelCap)
                }
                StatRow(stringResource(R.string.capture_stats_level), level)
                StatRow(
                    stringResource(R.string.capture_stats_current),
                    stringResource(R.string.capture_stats_current_value, state.estimatedCurrentA, state.currentBudgetA),
                    warn = state.estimatedCurrentA > state.currentBudgetA,
                )
                val roundTrip = state.link.roundTripMs
                StatRow(
                    stringResource(R.string.capture_stats_round_trip),
                    if (roundTrip.isFinite()) stringResource(R.string.capture_stats_ms, roundTrip) else none,
                )
                val lag = state.link.pipelineLagMs
                StatRow(
                    stringResource(R.string.capture_stats_camera_lag),
                    when {
                        state.link.timingCalibrated && lag.isFinite() -> stringResource(R.string.capture_stats_ms, lag)
                        state.cameraAttached -> stringResource(R.string.capture_stats_measuring)
                        else -> none
                    },
                )
                val rms = recon?.stats?.rmsReprojPx ?: Double.NaN
                if (rms.isFinite()) StatRow(stringResource(R.string.capture_stats_reprojection), stringResource(R.string.capture_stats_px, rms))
            }
        }
    }
}

@Composable
private fun lastStationValue(state: CaptureState): String? = when (val last = state.lastStation) {
    is StationResult.Added -> last.summary.ledsDecoded.toString()
    is StationResult.Rejected -> stringResource(R.string.capture_stats_last_rejected)
    // after a restore there is no last attempt, but there is a last station
    null -> state.stations.lastOrNull()?.summary?.ledsDecoded?.toString()
}

/** [objectTurned]: a station of the model was shot by turning the object, which words the gravity warning. */
@Composable
private fun ModelStats(recon: Reconstruction, ledCount: Int, objectTurned: Boolean) {
    val stats = recon.stats
    StatRow(stringResource(R.string.capture_stats_placed), stringResource(R.string.capture_stats_of_total, stats.placed, ledCount))
    StatusBar(stats, ledCount)
    val entries = listOf(
        LedStatus.MULTI_VIEW to stats.multiView,
        LedStatus.TWO_VIEWS to stats.twoViews,
        LedStatus.SINGLE_VIEW to stats.singleView,
        LedStatus.INTERPOLATED to stats.interpolated,
        LedStatus.UNKNOWN to stats.unknown,
    )
    // two columns: the five statuses of the bar, each with its colour, in three short rows
    for (row in entries.chunked(2)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for ((status, count) in row) {
                LegendEntry(CaptureColors.status(status), CaptureTexts.ledStatus(status).resolve(), count, Modifier.weight(1f))
            }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
    // not a status of its own (a LED never seen is placed from its neighbours or not at all): a count, not in the bar
    StatRow(stringResource(R.string.capture_stats_never_seen), (ledCount - stats.seen).coerceAtLeast(0).toString())

    val median = stats.medianRelError
    if (median.isFinite()) {
        StatRow(stringResource(R.string.capture_stats_accuracy), stringResource(R.string.capture_stats_accuracy_value, median * 100.0))
        val p90 = stats.p90RelError
        if (p90.isFinite()) {
            StatRow(stringResource(R.string.capture_stats_accuracy_p90), stringResource(R.string.capture_stats_percent, p90 * 100.0))
        }
    }
    // the same verdict as the viewer's subtitle: an incomplete map is not called excellent for its figure
    MapVerdict.of(recon)?.let { verdict ->
        StatRow(
            stringResource(R.string.capture_stats_verdict),
            CaptureTexts.verdict(verdict).resolve(),
            warn = verdict == MapVerdict.UNRELIABLE,
        )
    }
    for (warning in stats.warnings) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
            Text(
                CaptureTexts.warning(warning, objectTurned).resolve(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** The positions by status as one bar: verified, two views, one view, interpolated, none. */
@Composable
private fun StatusBar(stats: ReconStats, ledCount: Int) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val segments = listOf(
        CaptureColors.status(LedStatus.MULTI_VIEW) to stats.multiView,
        CaptureColors.status(LedStatus.TWO_VIEWS) to stats.twoViews,
        CaptureColors.status(LedStatus.SINGLE_VIEW) to stats.singleView,
        CaptureColors.status(LedStatus.INTERPOLATED) to stats.interpolated,
        CaptureColors.status(LedStatus.UNKNOWN) to stats.unknown,
    )
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(12.dp),
    ) {
        val corner = CornerRadius(size.height / 2f)
        drawRoundRect(track, cornerRadius = corner)
        val total = ledCount.coerceAtLeast(1).toFloat()
        var x = 0f
        for ((color, count) in segments) {
            if (count <= 0) continue
            val w = size.width * count / total
            drawRect(color, topLeft = Offset(x, 0f), size = Size(w.coerceAtMost(size.width - x), size.height))
            x += w
        }
    }
}

@Composable
private fun LegendEntry(color: Color, label: String, count: Int, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(10.dp)) { drawCircle(color) }
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 2)
        Text(count.toString(), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun StatRow(label: String, value: String, warn: Boolean = false) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
    }
}
