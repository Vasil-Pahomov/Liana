package io.github.vasilpahomov.lianamapper.app.ui.viewer

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureTexts
import io.github.vasilpahomov.lianamapper.base.model.LedStatus

/**
 * What the colours of [MapViewer] mean in [colorMode]: the statuses with their LED counts, or the ramp of the wire
 * order or of the height with its two ends.
 */
@Composable
fun ColorLegend(colorMode: ColorMode, scene: MapScene, modifier: Modifier = Modifier) {
    val dark = isViewerDark()
    when (colorMode) {
        ColorMode.STATUS -> StatusLegend(scene, dark, modifier)
        ColorMode.INDEX -> RampLegend(
            title = stringResource(R.string.viewer_legend_index),
            start = stringResource(R.string.viewer_legend_start),
            end = stringResource(R.string.viewer_legend_end),
            colors = rampColors(ColorMode.INDEX, dark),
            modifier = modifier,
        )
        ColorMode.HEIGHT -> RampLegend(
            title = stringResource(R.string.viewer_legend_height),
            start = stringResource(R.string.viewer_legend_bottom),
            end = stringResource(R.string.viewer_legend_top),
            colors = rampColors(ColorMode.HEIGHT, dark),
            modifier = modifier,
        )
    }
}

/** The colour [MapViewer] gives a LED of [status] in [ColorMode.STATUS] on the current theme. */
@Composable
fun statusColor(status: LedStatus): Color = Color(ViewerPalette.statusArgb(status, isViewerDark()))

/** Short name of [status], as the legend shows it: the same name as in the statistics of the capture. */
@StringRes
fun statusLabelRes(status: LedStatus): Int = CaptureTexts.ledStatusRes(status)

/** Short name of a colour mode, for a selector. */
@get:StringRes
val ColorMode.labelRes: Int
    get() = when (this) {
        ColorMode.STATUS -> R.string.viewer_color_status
        ColorMode.INDEX -> R.string.viewer_color_index
        ColorMode.HEIGHT -> R.string.viewer_color_height
    }

/** Short name of a sweep direction as seen from the first station, for a selector. */
@get:StringRes
val SweepAxis.labelRes: Int
    get() = when (this) {
        SweepAxis.X -> R.string.viewer_sweep_x
        SweepAxis.Y -> R.string.viewer_sweep_y
        SweepAxis.Z -> R.string.viewer_sweep_z
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusLegend(scene: MapScene, dark: Boolean, modifier: Modifier) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (status in ViewerPalette.PLACED_STATUSES) {
            LegendEntry(
                swatch = Color(ViewerPalette.statusArgb(status, dark)),
                label = stringResource(statusLabelRes(status)),
                count = scene.countOf(status),
            )
        }
        val unknown = scene.countOf(LedStatus.UNKNOWN)
        if (unknown > 0) {
            LegendEntry(swatch = null, label = stringResource(statusLabelRes(LedStatus.UNKNOWN)), count = unknown)
        }
    }
}

/** A coloured dot (a hollow one for LEDs that are not drawn), the label and the count. */
@Composable
private fun LegendEntry(swatch: Color?, label: String, count: Int) {
    Row(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val dot = Modifier.size(12.dp)
        if (swatch != null) {
            Box(dot.background(swatch, CircleShape))
        } else {
            Box(dot.border(1.5.dp, MaterialTheme.colorScheme.onSurfaceVariant, CircleShape))
        }
        Spacer(Modifier.width(6.dp))
        Text(text = label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.width(4.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun RampLegend(title: String, start: String, end: String, colors: List<Color>, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Text(text = title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Box(
            Modifier
                .padding(vertical = 4.dp)
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(Brush.horizontalGradient(colors)),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(text = start, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(text = end, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The bucket colours [MapViewer] uses, so that the legend shows the same steps. */
@Composable
private fun rampColors(mode: ColorMode, dark: Boolean): List<Color> = remember(mode, dark) {
    ViewerPalette.bucketColors(mode, dark).map { Color(it) }
}
