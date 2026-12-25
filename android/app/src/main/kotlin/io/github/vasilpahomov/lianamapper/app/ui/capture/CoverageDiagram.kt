package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.base.model.AdviceKind
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.GUIDANCE_SECTORS
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The canonical azimuth of the first registered station: the front of the garland, the bottom of the diagram. */
const val FRONT_AZIMUTH_DEG = -90.0

/** An arc of the diagram: from [fromDeg], [sweepDeg] counter-clockwise seen from above (negative: clockwise). */
data class AzimuthArc(val fromDeg: Double, val sweepDeg: Double)

/** What the coverage diagram draws, in canonical azimuths; built without Compose so that it can be tested. */
data class CoveragePlan(
    /** [GUIDANCE_SECTORS] shares of verified LEDs (NaN: none faces that way); null without a model */
    val sectorCoverage: List<Double>?,
    /** stations with a known place: registered ones, or the first one before a model exists */
    val stations: List<Double>,
    /** stations placed only by the turns the gyroscope measured, drawn hollow */
    val estimatedStations: List<Double>,
    /** stations that cannot be placed, numbered as the user sees them */
    val unplacedStations: List<Int>,
    /** where to shoot next */
    val targetDeg: Double?,
    /** the advised step before a model exists */
    val hintArc: AzimuthArc?,
    /** where the phone is now */
    val phoneDeg: Double?,
    /** the turn walked since the last station, ending at the phone */
    val walkedArc: AzimuthArc?,
    /** the object is turned in front of a fixed phone: the target is the next view, not a place to walk to */
    val turned: Boolean = false,
)

/** A mark of the diagram that the key under it explains. */
enum class CoverageMark { PHONE, TARGET }

/** The marks this plan draws, in the order of the key: the phone, then the next point. */
fun CoveragePlan.legend(): List<CoverageMark> = buildList {
    if (phoneDeg != null) add(CoverageMark.PHONE)
    if (targetDeg != null) add(CoverageMark.TARGET)
}

/**
 * The plan of the diagram from a model. [estimatedAzimuths]: azimuths for stations the model left out (see
 * [estimateStationAzimuthsDeg]). [stationIds]: the stations of the session, in order. Without a model the first
 * station stands at the front (where the model will put it) and the advised step is shown from there.
 */
fun coveragePlan(
    reconstruction: Reconstruction?,
    currentAzimuthDeg: Double?,
    walkedDeg: Double? = null,
    estimatedAzimuths: Map<Int, Double> = emptyMap(),
    stationIds: List<Int> = reconstruction?.stations?.map { it.stationId }.orEmpty(),
    showTarget: Boolean = true,
): CoveragePlan {
    val walked = walkedDeg?.takeIf { it.isFinite() }
    val current = currentAzimuthDeg?.takeIf { it.isFinite() }
    val registered = HashMap<Int, Double>()
    reconstruction?.stations?.forEach { pose ->
        val azimuth = pose.azimuthDeg
        if (pose.registered && azimuth != null && azimuth.isFinite()) registered[pose.stationId] = azimuth
    }
    val placed = ArrayList<Double>()
    val estimated = ArrayList<Double>()
    val unplaced = ArrayList<Int>()

    if (registered.isNotEmpty() && reconstruction != null) {
        for (id in stationIds) {
            val known = registered[id]
            val guess = estimatedAzimuths[id]?.takeIf { it.isFinite() }
            when {
                known != null -> placed += known
                guess != null -> estimated += guess
                else -> unplaced += CaptureTexts.stationNumber(id)
            }
        }
        val sectors = reconstruction.guidance.sectorCoverage
        return CoveragePlan(
            sectorCoverage = if (sectors.size == GUIDANCE_SECTORS) sectors.toList() else null,
            stations = placed,
            estimatedStations = estimated,
            unplacedStations = unplaced,
            targetDeg = reconstruction.guidance.recommendedAzimuthDeg?.takeIf { showTarget && it.isFinite() },
            hintArc = null,
            phoneDeg = current,
            walkedArc = if (current != null && walked != null) AzimuthArc(current - walked, walked) else null,
        )
    }

    // no model: the first station is where the model will put it
    if (stationIds.isEmpty()) {
        return CoveragePlan(null, emptyList(), emptyList(), emptyList(), FRONT_AZIMUTH_DEG.takeIf { showTarget }, null, null, null)
    }
    placed += FRONT_AZIMUTH_DEG
    for (id in stationIds.drop(1)) {
        val guess = estimatedAzimuths[id]?.takeIf { it.isFinite() }
        if (guess != null) estimated += guess else unplaced += CaptureTexts.stationNumber(id)
    }
    val step = reconstruction?.guidance?.advice
        ?.firstOrNull { it.kind == AdviceKind.SHOOT_SECOND_STATION }?.degrees?.takeIf { it.isFinite() }
    val single = stationIds.size == 1
    val phone = current ?: if (single && walked != null) FRONT_AZIMUTH_DEG + walked else null
    return CoveragePlan(
        sectorCoverage = null,
        stations = placed,
        estimatedStations = estimated,
        unplacedStations = unplaced,
        targetDeg = if (single && step != null && showTarget) FRONT_AZIMUTH_DEG + step else null,
        hintArc = if (single && step != null && showTarget) AzimuthArc(FRONT_AZIMUTH_DEG, step) else null,
        phoneDeg = phone,
        walkedArc = if (phone != null && walked != null) AzimuthArc(phone - walked, walked) else null,
    )
}

/**
 * The plan for a session: with a model, the stations it left out are placed by the gyroscope where possible;
 * without one, the first station stands at the front, the others follow by the measured turns, and the step
 * advised for the second station is shown. The target is hidden while a new model is computed (it is stale). The
 * phone and its walked arc are shown only for a walked turn ([walkedDeg]): not while the object is turned
 * ([CoveragePlan.turned]).
 */
fun coveragePlan(state: CaptureState): CoveragePlan =
    sessionPlan(state).copy(turned = state.method == CaptureMethod.TURN_OBJECT)

private fun sessionPlan(state: CaptureState): CoveragePlan {
    val ids = state.stations.map { it.summary.stationId }
    val recon = state.reconstruction
    val walked = walkedDeg(state)
    val hasModel = recon?.stations?.any { it.registered && it.azimuthDeg?.isFinite() == true } == true
    if (hasModel) {
        return coveragePlan(
            recon, estimateCurrentAzimuthDeg(state), walked, estimateStationAzimuthsDeg(state), ids,
            showTarget = !state.reconstructing,
        )
    }
    // the turns between the stations, counted from the first one at the front
    val provisional = HashMap<Int, Double>()
    var azimuth: Double? = FRONT_AZIMUTH_DEG
    for ((i, record) in state.stations.withIndex()) {
        if (i > 0) {
            val turn = record.summary.headingChangeDeg
            azimuth = if (azimuth != null && turn != null) wrapDeg(azimuth + turn) else null
        }
        azimuth?.let { provisional[record.summary.stationId] = it }
    }
    val lastId = ids.lastOrNull()
    val current = if (lastId != null && walked != null) provisional[lastId]?.let { wrapDeg(it + walked) } else null
    val plan = coveragePlan(recon, current, walked, provisional, ids, showTarget = !state.reconstructing)
    // a reconstruction of the one station carries the advised step; while it is computed, the same rule applies
    if (plan.hintArc != null || state.stations.size != 1 || recon != null) return plan
    val step = staticAdvice(state).degrees.takeIf { it.isFinite() } ?: return plan
    return plan.copy(targetDeg = FRONT_AZIMUTH_DEG + step, hintArc = AzimuthArc(FRONT_AZIMUTH_DEG, step))
}

/**
 * Top view of the garland (looking down +Z, X to the right, the front - the first station - at the bottom): a
 * ring of the coverage by azimuth (red: few LEDs verified that way, green: all; grey: no LED faces it), the
 * stations on the ring (hollow: placed by the gyroscope only), the next point as a target, the phone as a
 * triangle pointing at the garland and the turn walked since the last station as an arc. Before a model exists,
 * the first station is at the bottom and the advised step a dashed arc. Meant for a width of 140..180 dp.
 */
@Composable
fun CoverageDiagram(
    reconstruction: Reconstruction?,
    currentAzimuthDeg: Double?,
    modifier: Modifier = Modifier,
    walkedDeg: Double? = null,
    estimatedAzimuths: Map<Int, Double> = emptyMap(),
) {
    CoverageCanvas(coveragePlan(reconstruction, currentAzimuthDeg, walkedDeg, estimatedAzimuths), modifier)
}

/** [CoverageDiagram] of a whole session: see [coveragePlan] of a [CaptureState]. */
@Composable
fun CoverageDiagram(state: CaptureState, modifier: Modifier = Modifier) {
    CoverageCanvas(coveragePlan(state), modifier)
}

@Composable
private fun CoverageCanvas(plan: CoveragePlan, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(
        if (plan.turned) R.string.capture_coverage_description_turn else R.string.capture_coverage_description,
    )
    val neutral = colors.onSurface.copy(alpha = 0.14f)
    val garland = colors.onSurface.copy(alpha = 0.10f)
    val station = colors.onSurfaceVariant
    val outline = colors.surface
    val target = colors.primary
    val phone = colors.onSurface
    val missing = colors.error

    Column(modifier.widthIn(max = 200.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .semantics { contentDescription = description },
        ) {
            val s = size.minDimension
            val c = center
            val marker = s * 0.075f
            val ringWidth = s * 0.085f
            val rOuter = s / 2f - marker * 0.75f
            val rRing = rOuter - marker * 0.9f - ringWidth / 2f
            val rInner = rRing - ringWidth / 2f - s * 0.035f

            drawCircle(garland, radius = rInner * 0.55f, center = c)
            drawCircle(station.copy(alpha = 0.5f), radius = s * 0.018f, center = c)

            val ring = Stroke(width = ringWidth)
            for (k in 0 until GUIDANCE_SECTORS) {
                val share = plan.sectorCoverage?.getOrNull(k) ?: Double.NaN
                val color = if (share.isNaN()) neutral else CaptureColors.coverage(share)
                val from = -180.0 + 360.0 / GUIDANCE_SECTORS * k
                drawAzimuthArc(c, rRing, from + 0.6, 360.0 / GUIDANCE_SECTORS - 1.2, color, ring)
            }

            plan.hintArc?.let {
                val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
                drawAzimuthArc(c, rInner, it.fromDeg, it.sweepDeg, target, Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, pathEffect = dash))
            }
            plan.walkedArc?.let {
                drawAzimuthArc(c, rInner, it.fromDeg, it.sweepDeg, phone, Stroke(3.5.dp.toPx(), cap = StrokeCap.Round))
            }

            for (azimuth in plan.stations) {
                val p = pointAt(c, rRing, azimuth)
                drawCircle(outline, marker * 0.58f, p)
                drawCircle(station, marker * 0.42f, p)
            }
            for (azimuth in plan.estimatedStations) {
                val p = pointAt(c, rRing, azimuth)
                drawCircle(outline, marker * 0.58f, p)
                drawCircle(missing, marker * 0.36f, p, style = Stroke(2.dp.toPx()))
            }
            plan.targetDeg?.let { drawTarget(pointAt(c, rOuter, it), marker, target, outline) }
            plan.phoneDeg?.let { drawPhone(c, rOuter, it, marker, phone, outline) }
        }
        if (plan.unplacedStations.isNotEmpty()) {
            Text(
                stringResource(R.string.capture_coverage_not_placed, plan.unplacedStations.joinToString(", ")),
                style = MaterialTheme.typography.bodySmall,
                color = missing,
                textAlign = TextAlign.Center,
            )
        }
        // The key names only the marks drawn: a "you" the diagram does not show sends the user looking for it.
        // Its line keeps its height when empty, or the picture above would jump as the marks come and go.
        val labelStyle = MaterialTheme.typography.labelMedium
        val lineHeight = with(LocalDensity.current) { labelStyle.lineHeight.toDp() }
        Row(
            Modifier.height(maxOf(lineHeight, 14.dp)),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for ((i, mark) in plan.legend().withIndex()) {
                if (i > 0) Spacer(Modifier.width(12.dp))
                when (mark) {
                    CoverageMark.PHONE -> Canvas(Modifier.size(14.dp)) {
                        // the glyph of the phone at the front, tip up, centred in the box
                        val marker = size.minDimension * 0.8f
                        val tip = Offset(size.width / 2f, (size.height - 1.05f * marker) / 2f)
                        drawPhone(tip, 0.6f * marker, FRONT_AZIMUTH_DEG, marker, phone, outline)
                    }
                    CoverageMark.TARGET -> Canvas(Modifier.size(14.dp)) { drawTarget(center, size.minDimension * 0.75f, target, outline) }
                }
                Spacer(Modifier.width(4.dp))
                val label = when {
                    mark == CoverageMark.PHONE -> R.string.capture_coverage_you
                    plan.turned -> R.string.capture_coverage_next_turn
                    else -> R.string.capture_coverage_next
                }
                Text(stringResource(label), style = labelStyle, maxLines = 1)
            }
        }
    }
}

/** The point at [azimuthDeg] on a circle of [radius]: X to the right, +Y up on the screen (whose y points down). */
private fun pointAt(center: Offset, radius: Float, azimuthDeg: Double): Offset {
    val a = Math.toRadians(azimuthDeg)
    return Offset(center.x + radius * cos(a).toFloat(), center.y - radius * sin(a).toFloat())
}

private fun DrawScope.drawAzimuthArc(center: Offset, radius: Float, fromDeg: Double, sweepDeg: Double, color: Color, style: Stroke) {
    if (!fromDeg.isFinite() || !sweepDeg.isFinite() || sweepDeg == 0.0 || radius <= 0f) return
    val sweep = min(abs(sweepDeg), 360.0)
    val high = min(fromDeg, fromDeg + sweepDeg) + sweep
    // screen angles grow clockwise from +x: the azimuth a sits at -a, so the arc starts at its high end
    drawArc(
        color = color,
        startAngle = (-high).toFloat(),
        sweepAngle = sweep.toFloat(),
        useCenter = false,
        topLeft = Offset(center.x - radius, center.y - radius),
        size = Size(2f * radius, 2f * radius),
        style = style,
    )
}

private fun DrawScope.drawTarget(at: Offset, marker: Float, color: Color, outline: Color) {
    drawCircle(outline, marker * 0.66f, at)
    drawCircle(color, marker * 0.52f, at, style = Stroke(width = marker * 0.2f))
    drawCircle(color, marker * 0.2f, at)
}

/** A triangle at [radius] whose tip points at the centre: the phone looking at the garland. */
private fun DrawScope.drawPhone(center: Offset, radius: Float, azimuthDeg: Double, marker: Float, color: Color, outline: Color) {
    val a = Math.toRadians(azimuthDeg)
    val ux = cos(a).toFloat()
    val uy = -sin(a).toFloat()
    val tip = Offset(center.x + ux * (radius - marker * 0.6f), center.y + uy * (radius - marker * 0.6f))
    val base = Offset(center.x + ux * (radius + marker * 0.45f), center.y + uy * (radius + marker * 0.45f))
    val half = marker * 0.55f
    val path = Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(base.x - uy * half, base.y + ux * half)
        lineTo(base.x + uy * half, base.y - ux * half)
        close()
    }
    drawPath(path, outline, style = Stroke(width = marker * 0.3f, join = StrokeJoin.Round))
    drawPath(path, color)
}
