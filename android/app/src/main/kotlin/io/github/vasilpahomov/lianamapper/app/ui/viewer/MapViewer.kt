package io.github.vasilpahomov.lianamapper.app.ui.viewer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.vasilpahomov.lianamapper.app.R
import kotlin.math.abs

/** How the viewer labels a station by default: with its id, as the session numbers it. */
val DefaultStationLabel: (stationId: Int) -> String = { it.toString() }

/**
 * The map in 3D: one-finger drag orbits, pinch zooms, double tap goes back to the view of the first station, a
 * tap reports the LED under the finger.
 *
 * Drawing reads [orbit] inside the draw phase only, so orbiting redraws without recomposing; keep [scene] the same
 * instance between recompositions (the drawing buffers are cached per instance). The viewer fills the size
 * [modifier] gives it (it has no intrinsic size) and draws no background of its own.
 *
 * @param orbit hoist it to turn the view from outside ([OrbitState.lookFrom] a station, [OrbitState.reset])
 * @param colorMode how the LEDs are coloured; [ColorLegend] explains it
 * @param showWire a line through consecutive placed LEDs, fainter where one end is interpolated
 * @param showStations a dot and a short ray in the viewing direction per registered station, labelled; the view
 *   then also takes the stations in, the garland keeping more than half of its size
 *   ([OrbitCamera.MAX_FRAME_GROWTH]), and a station still off the view gets a labelled arrow at the edge
 * @param selectedLed drawn enlarged with a ring
 * @param sweep the LEDs inside the slab drawn bright, the others dimmed
 * @param onLedTap the LED nearest to the tap within 24 dp (of overlapping dots the front-most), null when none
 * @param stationLabel the text next to a station marker; keep the same instance (the labels are cached per instance)
 */
@Composable
fun MapViewer(
    scene: MapScene,
    modifier: Modifier = Modifier,
    orbit: OrbitState = rememberOrbitState(),
    colorMode: ColorMode = ColorMode.STATUS,
    showWire: Boolean = true,
    showStations: Boolean = true,
    selectedLed: Int? = null,
    sweep: Sweep? = null,
    onLedTap: (Int?) -> Unit = {},
    stationLabel: (stationId: Int) -> String = DefaultStationLabel,
) {
    val renderer = remember(scene) { SceneRenderer(scene) }
    val style = rememberViewerStyle()
    val currentOnLedTap by rememberUpdatedState(onLedTap)
    // the stations change the framing: a tap must be tested against the view that is drawn
    val currentShowStations by rememberUpdatedState(showStations)
    val description = stringResource(R.string.viewer_description, scene.placedCount, scene.ledCount)
    val selected = selectedLed ?: -1

    Box(modifier) {
        Canvas(
            Modifier
                .fillMaxSize()
                .clipToBounds()
                .semantics { contentDescription = description }
                .pointerInput(orbit) { detectOrbitGestures(orbit) }
                .pointerInput(orbit, renderer, style) {
                    val radiusPx = TAP_RADIUS_DP.dp.toPx()
                    detectTapGestures(
                        onDoubleTap = { orbit.reset() },
                        onTap = { at ->
                            val led = renderer.ledAt(
                                size.width.toFloat(), size.height.toFloat(),
                                orbit.yawDeg, orbit.pitchDeg, orbit.zoom, currentShowStations, style,
                                at.x, at.y, radiusPx,
                            )
                            currentOnLedTap(if (led >= 0) led else null)
                        },
                    )
                },
        ) {
            val width = size.width
            val height = size.height
            drawIntoCanvas { canvas ->
                renderer.draw(
                    canvas.nativeCanvas, width, height,
                    orbit.yawDeg, orbit.pitchDeg, orbit.zoom, style,
                    colorMode, showWire, showStations, selected, sweep, stationLabel,
                )
            }
        }
        if (scene.placedCount == 0) {
            Text(
                text = stringResource(R.string.viewer_empty),
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Dark when the surface the viewer sits on is: the point colours have a variant for each. */
@Composable
internal fun isViewerDark(): Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f

@Composable
private fun rememberViewerStyle(): ViewerStyle {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val dark = isViewerDark()
    val onSurface = colors.onSurface
    val station = colors.secondary
    return remember(density, dark, onSurface, station) {
        with(density) {
            ViewerStyle(
                dark = dark,
                wireArgb = onSurface.copy(alpha = 0.4f).toArgb(),
                wireFaintArgb = onSurface.copy(alpha = 0.16f).toArgb(),
                groundArgb = onSurface.copy(alpha = 0.18f).toArgb(),
                axisArgb = onSurface.copy(alpha = 0.32f).toArgb(),
                stationArgb = station.toArgb(),
                ringArgb = onSurface.toArgb(),
                pointPx = 6.dp.toPx(),
                wirePx = 1.25.dp.toPx(),
                groundPx = 1.dp.toPx(),
                axisPx = 1.5.dp.toPx(),
                stationDotPx = 4.dp.toPx(),
                stationLinePx = 2.dp.toPx(),
                labelPx = 13.sp.toPx(),
                ringPx = 2.5.dp.toPx(),
                ringGapPx = 2.dp.toPx(),
            )
        }
    }
}

/**
 * One finger orbits (left-right turns about Z, up-down tilts), two or more pinch-zoom. Nothing moves before the
 * touch slop is passed, so that taps and double taps reach the tap detector.
 */
private suspend fun PointerInputScope.detectOrbitGestures(orbit: OrbitState) {
    val slop = viewConfiguration.touchSlop
    val degPerPx = ORBIT_DEG_PER_DP / density
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var moving = false
        var pan = Offset.Zero
        var zoom = 1f
        do {
            val event = awaitPointerEvent()
            if (event.changes.any { it.isConsumed }) break
            val zoomChange = event.calculateZoom()
            val panChange = event.calculatePan()
            if (!moving) {
                zoom *= zoomChange
                pan += panChange
                val centroidSize = event.calculateCentroidSize(useCurrent = false)
                moving = abs(1f - zoom) * centroidSize > slop || pan.getDistance() > slop
            }
            if (moving) {
                val fingers = event.changes.count { it.pressed }
                if (fingers >= 2) {
                    if (zoomChange != 1f) orbit.zoomBy(zoomChange.toDouble())
                } else if (fingers == 1 && panChange != Offset.Zero) {
                    // dragging right turns the model to the right: the eye goes the other way round
                    orbit.orbitBy(-panChange.x * degPerPx.toDouble(), panChange.y * degPerPx.toDouble())
                }
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (event.changes.any { it.pressed })
    }
}

private const val TAP_RADIUS_DP = 24
private const val ORBIT_DEG_PER_DP = 0.4f
