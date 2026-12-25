package io.github.vasilpahomov.lianamapper.app

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vasilpahomov.lianamapper.app.core.AutorunStep
import io.github.vasilpahomov.lianamapper.app.core.MapperViewModel
import io.github.vasilpahomov.lianamapper.app.core.Screen
import io.github.vasilpahomov.lianamapper.app.core.ViewerSource
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureScreen
import io.github.vasilpahomov.lianamapper.app.ui.connect.ConnectScreen
import io.github.vasilpahomov.lianamapper.app.ui.theme.LianaMapperTheme
import io.github.vasilpahomov.lianamapper.app.ui.viewer.ViewerScreen

/**
 * The one activity: renders the screen on top of the view model's back stack, edge to edge.
 *
 * Launch extras for agents and CI ([LaunchRequest]):
 * `adb shell am start -n io.github.vasilpahomov.lianamapper/io.github.vasilpahomov.lianamapper.app.MainActivity
 * --ez demo true --ez autorun true --ei stations 8` starts the demo, shoots the stations, logs the result line
 * (tag [MapperViewModel.LOG_TAG]) and opens the viewer on the model; `--ez demo true` alone opens the demo's
 * capture screen.
 */
class MainActivity : ComponentActivity() {
    private val viewModel: MapperViewModel by viewModels()

    /** An autorun was asked for by the launch intent: the viewer opens on its model once it is done. */
    private var viewerAfterAutorun by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // a recreated activity (process death) must not start the run again
        if (savedInstanceState == null) handleLaunch(intent)
        setContent {
            val screen by viewModel.screen.collectAsStateWithLifecycle()
            // The capture screen and the live map are used in a dark room, whatever the system says: a bright
            // screen there would dazzle the user and light up the scene the camera films.
            val systemDark = isSystemInDarkTheme()
            val dark = systemDark || screen == Screen.Capture || screen == Screen.Viewer(ViewerSource.Live)
            DisposableEffect(dark) {
                val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, DARK_SCRIM)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                onDispose { }
            }
            // The windows of the bottom sheets set their bars from isSystemInDarkTheme(): on a screen made dark
            // here they would get dark icons on a light bar, a bright band at the bottom in a dark room.
            val configuration = LocalConfiguration.current
            val themed = remember(configuration, dark, systemDark) {
                if (dark == systemDark) configuration else configuration.withNightMode(dark)
            }
            CompositionLocalProvider(LocalConfiguration provides themed) {
                LianaMapperTheme(darkTheme = dark) {
                    MapperApp(viewModel, viewerAfterAutorun, onAutorunHandled = { viewerAfterAutorun = false })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        val extras = intent?.extras ?: return
        val request = LaunchRequest.of(
            demo = extras.getBoolean(LaunchRequest.EXTRA_DEMO, false),
            autorun = extras.getBoolean(LaunchRequest.EXTRA_AUTORUN, false),
            stations = if (extras.containsKey(LaunchRequest.EXTRA_STATIONS)) extras.getInt(LaunchRequest.EXTRA_STATIONS, 0) else null,
            stepDeg = stepExtra(extras),
        ) ?: return
        if (request.autorun) {
            viewerAfterAutorun = true
            viewModel.runDemoAutorun(request.stations, request.stepDeg)
        } else {
            viewModel.startDemo()
        }
    }

    /** `--ef step 30` or `--ei step 30`; null when absent. */
    private fun stepExtra(extras: Bundle): Double? {
        if (!extras.containsKey(LaunchRequest.EXTRA_STEP)) return null
        val asFloat = extras.getFloat(LaunchRequest.EXTRA_STEP, Float.NaN)
        return if (asFloat.isNaN()) extras.getInt(LaunchRequest.EXTRA_STEP, 0).toDouble() else asFloat.toDouble()
    }

    private companion object {
        /** behind the dark icons of a light bar where the system cannot draw them dark (old releases) */
        const val DARK_SCRIM = 0x801B1B1B.toInt()
    }
}

/** A copy of this configuration whose night mode says [dark]; resources keep the activity's own. */
private fun Configuration.withNightMode(dark: Boolean): Configuration = Configuration(this).apply {
    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
        if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
}

/**
 * The screens and what goes with every one of them: the back stack with the system back, the session paused while
 * the app is in the background, background failures, and the viewer opened after an autorun of the launch intent.
 */
@Composable
private fun MapperApp(viewModel: MapperViewModel, viewerAfterAutorun: Boolean, onAutorunHandled: () -> Unit) {
    val screen by viewModel.screen.collectAsStateWithLifecycle()
    val canGoBack by viewModel.canGoBack.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val autorun by viewModel.autorun.collectAsStateWithLifecycle()

    BackHandler(enabled = canGoBack) { viewModel.back() }

    // The unit must not be left blinking (or a LED lit by the viewer) while nobody looks: the mapping mode ends
    // when the app goes to the background and is entered again when it comes back.
    LifecycleStartEffect(viewModel) {
        viewModel.resume()
        onStopOrDispose { viewModel.pause() }
    }

    val step = autorun?.step
    LaunchedEffect(viewerAfterAutorun, step) {
        if (!viewerAfterAutorun) return@LaunchedEffect
        when (step) {
            AutorunStep.DONE -> {
                onAutorunHandled()
                viewModel.openLiveViewer()
            }
            AutorunStep.FAILED -> onAutorunHandled()
            else -> Unit
        }
    }

    when (screen) {
        Screen.Connect -> ConnectScreen(viewModel)
        Screen.Capture -> CaptureScreen(viewModel)
        is Screen.Viewer -> ViewerScreen(viewModel)
    }

    problem?.let { p ->
        AlertDialog(
            onDismissRequest = viewModel::dismissProblem,
            title = { Text(stringResource(R.string.screen_problem_title)) },
            text = { Text(stringResource(p.error.text)) },
            confirmButton = { TextButton(onClick = viewModel::dismissProblem) { Text(stringResource(R.string.screen_ok)) } },
        )
    }
}

/** What the launch intent asks for; see [MainActivity]. Pure, so that it can be tested without Android. */
internal data class LaunchRequest(val autorun: Boolean, val stations: Int, val stepDeg: Double) {
    companion object {
        const val EXTRA_DEMO = "demo"
        const val EXTRA_AUTORUN = "autorun"
        const val EXTRA_STATIONS = "stations"
        const val EXTRA_STEP = "step"
        const val DEFAULT_STATIONS = 8
        const val DEFAULT_STEP_DEG = 45.0

        /**
         * Null when the intent asks for nothing (a plain launch). The autorun runs only in the demo, so `autorun`
         * alone means the demo too. A missing, non-positive or non-finite count or step falls back to the default
         * (the view model also caps the count).
         */
        fun of(demo: Boolean, autorun: Boolean, stations: Int?, stepDeg: Double?): LaunchRequest? {
            if (!demo && !autorun) return null
            return LaunchRequest(
                autorun = autorun,
                stations = stations?.takeIf { it > 0 } ?: DEFAULT_STATIONS,
                stepDeg = stepDeg?.takeIf { it.isFinite() && it != 0.0 } ?: DEFAULT_STEP_DEG,
            )
        }
    }
}
