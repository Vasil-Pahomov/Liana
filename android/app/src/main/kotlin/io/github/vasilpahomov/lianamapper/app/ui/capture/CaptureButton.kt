package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState

/**
 * The shutter: a big round button. Enabled exactly when [CaptureState.canCapture]; it reads "Wait" with a
 * spinning ring until [CaptureState.readyToCapture] (the level and the frame timing settle in a few seconds of
 * aiming), "Shoot" when ready, and while a station is shot shows its progress as a ring and "done/total".
 */
@Composable
fun CaptureButton(state: CaptureState, onCapture: () -> Unit, modifier: Modifier = Modifier, size: Dp = 88.dp) {
    val colors = MaterialTheme.colorScheme
    val capturing = state.phase == CapturePhase.Capturing
    val enabled = state.canCapture
    val ready = state.readyToCapture
    val progress = state.progress

    val label = when {
        capturing && progress != null && progress.framesTotal > 0 ->
            stringResource(R.string.capture_button_progress, progress.framesDone, progress.framesTotal)
        capturing -> stringResource(R.string.capture_button_busy)
        enabled && !ready -> stringResource(R.string.capture_button_wait)
        else -> stringResource(R.string.capture_button_shoot)
    }
    val description = stringResource(
        when {
            capturing -> R.string.capture_button_description_busy
            !enabled -> R.string.capture_button_description_off
            !ready -> R.string.capture_button_description_wait
            else -> R.string.capture_button_description_ready
        },
    )
    val (container, content) = when {
        capturing -> colors.primaryContainer to colors.onPrimaryContainer
        enabled && ready -> colors.primary to colors.onPrimary
        enabled -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.onSurface.copy(alpha = 0.12f) to colors.onSurface.copy(alpha = 0.38f)
    }

    Box(modifier.size(size + 20.dp), contentAlignment = Alignment.Center) {
        when {
            capturing && progress != null && progress.framesTotal > 0 -> CircularProgressIndicator(
                progress = { (progress.framesDone.toFloat() / progress.framesTotal).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxSize(),
                color = colors.primary,
                strokeWidth = 6.dp,
                trackColor = colors.primary.copy(alpha = 0.2f),
                strokeCap = StrokeCap.Round,
            )
            capturing || (enabled && !ready) -> CircularProgressIndicator(
                modifier = Modifier.fillMaxSize(),
                color = colors.secondary,
                strokeWidth = 3.dp,
            )
        }
        Surface(
            onClick = onCapture,
            enabled = enabled,
            shape = CircleShape,
            color = container,
            contentColor = content,
            shadowElevation = if (enabled && ready) 6.dp else 0.dp,
            modifier = Modifier
                .size(size)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = description
                    if (capturing) stateDescription = label
                },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    label,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}
