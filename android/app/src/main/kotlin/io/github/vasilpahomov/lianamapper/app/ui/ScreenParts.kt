package io.github.vasilpahomov.lianamapper.app.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance

/**
 * The compact bar at the top of the capture and the viewer screen: back, a title with up to three lines under it, and
 * the actions of the screen. 56 dp high (more only when a longer subtitle needs it), so that the picture below keeps
 * as much room as possible.
 */
@Composable
internal fun ScreenTopBar(
    title: String,
    subtitle: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.screen_back))
        }
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = 4.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (!subtitle.isNullOrEmpty()) {
                // up to three lines: beside the actions of a 360 dp phone fewer can cut off the end of a model's
                // summary, which is its verdict ("150 LEDs · ±0.2% · excellent accuracy")
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

/** What the UI remembers between sessions and launches; small, read on the main thread. */
internal class UiPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The flashing-light notice of the capture screen has been read and accepted once. */
    var flashWarningAcknowledged: Boolean
        get() = prefs.getBoolean(KEY_FLASH_WARNING, false)
        set(value) = prefs.edit { putBoolean(KEY_FLASH_WARNING, value) }

    /**
     * The power-supply limit the user set last, amperes; null until then. A garland keeps its power supply, so
     * the next session starts from the same limit.
     */
    var currentBudgetA: Double?
        get() = prefs.getFloat(KEY_BUDGET, Float.NaN).takeIf { it.isFinite() && it > 0f }?.toDouble()
        set(value) = prefs.edit {
            if (value == null || !value.isFinite()) remove(KEY_BUDGET) else putFloat(KEY_BUDGET, value.toFloat())
        }

    /**
     * How still the user said the camera is held, last time; null until they chose. The same hands (or tripod)
     * shoot the next session.
     */
    var motion: MotionTolerance?
        get() = prefs.getString(KEY_MOTION, null)?.let { name -> MotionTolerance.entries.firstOrNull { it.name == name } }
        set(value) = prefs.edit {
            if (value == null) remove(KEY_MOTION) else putString(KEY_MOTION, value.name)
        }

    /**
     * How the user reached the views last time, walking around or turning the object; null until they chose. A
     * tabletop tree is turned again, a tall one walked around again.
     */
    var captureMethod: CaptureMethod?
        get() = prefs.getString(KEY_METHOD, null)?.let { name -> CaptureMethod.entries.firstOrNull { it.name == name } }
        set(value) = prefs.edit {
            if (value == null) remove(KEY_METHOD) else putString(KEY_METHOD, value.name)
        }

    private companion object {
        const val FILE = "ui"
        const val KEY_FLASH_WARNING = "flash_warning_acknowledged"
        const val KEY_BUDGET = "current_budget_a"
        const val KEY_MOTION = "motion_tolerance"
        const val KEY_METHOD = "capture_method"
    }
}

/** The activity a composable runs in, for the calls that need one (the permission rationale). */
internal tailrec fun Context.findActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
