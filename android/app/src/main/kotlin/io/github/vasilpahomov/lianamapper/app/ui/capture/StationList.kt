package io.github.vasilpahomov.lianamapper.app.ui.capture

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.StationPose
import io.github.vasilpahomov.lianamapper.base.model.StationProblem
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.StationRecord

/**
 * One row per station: its number and place around the garland, the LEDs it decoded, how many were new and
 * how many it shares with the earlier ones, what the decoder complained about, whether it nearly repeats an
 * earlier view, and whether the model could use it; a delete button asks for confirmation before [onRemove]
 * (MappingController.removeStation) is called with the station id. A plain column, not a lazy list: there are a
 * dozen stations at most, and the caller may put it into a scrolling sheet.
 */
@Composable
fun StationList(state: CaptureState, onRemove: (Int) -> Unit, modifier: Modifier = Modifier) {
    var pending by rememberSaveable { mutableStateOf<Int?>(null) }
    val poses = state.reconstruction?.stations?.associateBy { it.stationId }.orEmpty()
    val canRemove = state.phase != CapturePhase.Capturing

    Column(modifier) {
        if (state.stations.isEmpty()) {
            Text(
                stringResource(R.string.capture_stations_empty),
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for ((index, record) in state.stations.withIndex()) {
            if (index > 0) HorizontalDivider()
            StationRow(record, poses[record.summary.stationId], state.reconstructing, canRemove) { pending = record.summary.stationId }
        }
    }

    pending?.let { id ->
        val number = CaptureTexts.stationNumber(id)
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.capture_station_remove_title, number)) },
            text = { Text(stringResource(R.string.capture_station_remove_text)) },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    onRemove(id)
                }) { Text(stringResource(R.string.capture_station_remove_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text(stringResource(R.string.capture_cancel)) }
            },
        )
    }
}

@Composable
private fun StationRow(
    record: StationRecord,
    pose: StationPose?,
    reconstructing: Boolean,
    canRemove: Boolean,
    onRemoveClick: () -> Unit,
) {
    val summary = record.summary
    val number = CaptureTexts.stationNumber(summary.stationId)
    val azimuth = pose?.azimuthDeg?.takeIf { pose.registered && it.isFinite() }
    val title = if (azimuth != null) {
        stringResource(R.string.capture_station_heading, number, CaptureTexts.azimuth(azimuth).resolve())
    } else {
        stringResource(R.string.capture_station_title, number)
    }
    val status = when {
        pose == null -> if (reconstructing) R.string.capture_station_pending else null
        pose.registered -> R.string.capture_station_registered
        else -> R.string.capture_station_not_registered
    }
    val method = record.capture.meta.method
    val problems = summary.problems.map { CaptureTexts.problemShort(it, method).resolve() }.toMutableList()
    // the sway of the accelerometer is advice, not the decoder's complaint of a moved camera
    if (summary.phoneMoved && StationProblem.CAMERA_MOVED !in summary.problems) {
        val shaken = if (method == CaptureMethod.TURN_OBJECT) {
            R.string.capture_problem_short_shaken_tripod
        } else {
            R.string.capture_problem_short_shaken
        }
        problems += stringResource(shaken)
    }
    // a view that nearly repeats an earlier one: the object was not turned, or the phone not moved
    val duplicate = summary.duplicateOf?.let { CaptureTexts.duplicate(it, method).resolve() }

    ListItem(
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        leadingContent = {
            Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                when {
                    pose == null && reconstructing -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    pose == null -> Unit
                    pose.registered -> Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = CaptureColors.verified)
                    else -> Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                }
            }
        },
        headlineContent = { Text(title, style = MaterialTheme.typography.titleMedium) },
        supportingContent = {
            Column {
                Text(stringResource(R.string.capture_station_counts, summary.ledsDecoded, summary.newLeds, summary.sharedWithEarlier))
                if (status != null) {
                    Text(
                        stringResource(status),
                        color = if (pose != null && !pose.registered) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (problems.isNotEmpty()) {
                    Text(
                        stringResource(R.string.capture_station_problems, problems.joinToString(", ")),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (duplicate != null) Text(duplicate, color = MaterialTheme.colorScheme.error)
            }
        },
        trailingContent = {
            IconButton(onClick = onRemoveClick, enabled = canRemove) {
                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.capture_station_remove, number))
            }
        },
    )
}
