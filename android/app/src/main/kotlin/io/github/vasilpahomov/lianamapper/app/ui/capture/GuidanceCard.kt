package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState

/**
 * The one instruction for now in large type ([CaptureTexts.guidance]), with the small lines under it: the
 * walked turn against the advised one, the next or the second advice, the other aim hints, why the last
 * station was not used. Its colour follows the tone: a problem, waiting, something to do, done.
 *
 * With [onResume] / [onRetry] it also offers the button its headline asks for ("tap Resume") while the session
 * is interrupted / failed: MappingController.resumeByUser() and connect(). [cameraIssue]: see [CaptureTexts.guidance].
 */
@Composable
fun GuidanceCard(
    state: CaptureState,
    modifier: Modifier = Modifier,
    onResume: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    cameraIssue: CameraIssue? = null,
) {
    val texts = CaptureTexts.guidance(state, cameraIssue)
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (texts.tone) {
        GuidanceTone.PROBLEM -> colors.errorContainer to colors.onErrorContainer
        GuidanceTone.WAIT -> colors.surfaceVariant to colors.onSurfaceVariant
        GuidanceTone.ACTION -> colors.primaryContainer to colors.onPrimaryContainer
        GuidanceTone.DONE -> colors.tertiaryContainer to colors.onTertiaryContainer
    }
    val action: Pair<Int, () -> Unit>? = when (state.phase) {
        is CapturePhase.Interrupted -> onResume?.let { R.string.capture_action_resume to it }
        is CapturePhase.Failed -> onRetry?.let { R.string.capture_action_retry to it }
        else -> null
    }

    Card(
        modifier = modifier.animateContentSize(),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (texts.tone == GuidanceTone.WAIT) {
                    CircularProgressIndicator(Modifier.size(22.dp), color = LocalContentColor.current, strokeWidth = 2.5.dp)
                }
                val headline = texts.headline.resolve()
                Text(
                    headline,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    // the long ones (a failure with its remedy) a size smaller, so that they stay within a few lines
                    style = if (headline.length > LONG_HEADLINE) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            for (detail in texts.details) {
                Text(detail.resolve(), style = MaterialTheme.typography.bodyLarge, color = LocalContentColor.current.muted())
            }
            if (action != null) {
                // red only for a problem: resuming a pause the user made is the ordinary next step
                val problem = texts.tone == GuidanceTone.PROBLEM
                Button(
                    onClick = action.second,
                    modifier = Modifier
                        .align(Alignment.End)
                        .heightIn(min = 56.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (problem) colors.error else colors.primary,
                        contentColor = if (problem) colors.onError else colors.onPrimary,
                    ),
                ) {
                    Text(stringResource(action.first), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

/** characters from which a headline is set a size smaller */
private const val LONG_HEADLINE = 70

/** Secondary text on a coloured card: a little softer than the headline, the on-container colour nearly opaque. */
private fun Color.muted(): Color = copy(alpha = 0.85f)
