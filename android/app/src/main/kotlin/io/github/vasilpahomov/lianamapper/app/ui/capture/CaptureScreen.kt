package io.github.vasilpahomov.lianamapper.app.ui.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.camera.CameraException
import io.github.vasilpahomov.lianamapper.app.camera.PreviewMapping
import io.github.vasilpahomov.lianamapper.app.core.AutorunProgress
import io.github.vasilpahomov.lianamapper.app.core.AutorunStep
import io.github.vasilpahomov.lianamapper.app.core.CameraStatus
import io.github.vasilpahomov.lianamapper.app.core.CoreTexts
import io.github.vasilpahomov.lianamapper.app.core.DemoPreview
import io.github.vasilpahomov.lianamapper.app.core.MapTransfer
import io.github.vasilpahomov.lianamapper.app.core.MapperViewModel
import io.github.vasilpahomov.lianamapper.app.core.SavedSession
import io.github.vasilpahomov.lianamapper.app.core.SessionMode
import io.github.vasilpahomov.lianamapper.app.core.cameraErrorText
import io.github.vasilpahomov.lianamapper.app.core.lumaToArgb
import io.github.vasilpahomov.lianamapper.app.ui.ScreenTopBar
import io.github.vasilpahomov.lianamapper.app.ui.UiPreferences
import io.github.vasilpahomov.lianamapper.app.ui.findActivity
import io.github.vasilpahomov.lianamapper.base.model.CaptureMethod
import io.github.vasilpahomov.lianamapper.base.model.LedObservation
import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import io.github.vasilpahomov.lianamapper.base.model.MotionTolerance
import io.github.vasilpahomov.lianamapper.capture.CaptureNotice
import io.github.vasilpahomov.lianamapper.capture.CapturePhase
import io.github.vasilpahomov.lianamapper.capture.CaptureState
import io.github.vasilpahomov.lianamapper.capture.StationResult
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The capture screen: what the camera sees, the one instruction for now above it, and below it the top view of
 * the coverage, the shutter and the way to the map. The picture is never covered: the user frames the garland
 * while reading the instruction, and the snackbars come over the controls. Sheets hold the stations with the
 * statistics, and the settings.
 *
 * With a unit it asks for the camera permission and binds the camera while the screen is started; in the demo it
 * shows the simulated camera's low-rate picture with buttons that walk around the garland. A one-time notice warns
 * about the flashing light before the first station; with a unit the camera (and with it the blinking of the
 * aiming) starts only after it was accepted.
 */
@Composable
fun CaptureScreen(viewModel: MapperViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.capture.collectAsStateWithLifecycle()
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    val camera by viewModel.camera.collectAsStateWithLifecycle()
    val demoPreview by viewModel.demoPreview.collectAsStateWithLifecycle()
    val resumeOffer by viewModel.resumeOffer.collectAsStateWithLifecycle()
    val autorun by viewModel.autorun.collectAsStateWithLifecycle()
    val sessionSeq by viewModel.sessionSeq.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val demo = mode == SessionMode.Demo
    val device = mode is SessionMode.Device
    val autorunRunning = autorun?.let { it.step != AutorunStep.DONE && it.step != AutorunStep.FAILED } == true

    KeepScreenOn()

    val preferences = remember(context) { UiPreferences(context) }
    var flashAcknowledged by remember { mutableStateOf(preferences.flashWarningAcknowledged) }
    // keyed by the session as well: a new session may come in the mode of the one before (a demo over a demo)
    LaunchedEffect(mode, sessionSeq) {
        // a garland keeps its power supply: the limit the user set last applies to the new session (not to the
        // autorun, whose result must not depend on what was set by hand)
        if (mode != SessionMode.None && !autorunRunning) {
            preferences.currentBudgetA?.let(viewModel::setCurrentBudget)
            // and the user holds the phone as they did last time, walking around or turning the object
            preferences.motion?.let(viewModel::setMotionTolerance)
            preferences.captureMethod?.let(viewModel::setCaptureMethod)
        }
    }

    // ------------------------------------------------------------------------------- camera permission
    var granted by remember { mutableStateOf(hasCameraPermission(context)) }
    var askedOnce by rememberSaveable { mutableStateOf(false) }
    var deniedForGood by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        // a second "deny" (or "don't ask again") leaves the settings as the only way
        deniedForGood = !ok && context.findActivity()?.let {
            !ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.CAMERA)
        } == true
    }
    LifecycleResumeEffect(context) {
        // back from the system settings, or the permission revoked meanwhile
        granted = hasCameraPermission(context)
        onPauseOrDispose { }
    }
    LaunchedEffect(device, flashAcknowledged, granted) {
        if (device && flashAcknowledged && !granted && !askedOnce) {
            askedOnce = true
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ------------------------------------------------------------------------------------------- camera
    val previewView = remember(context) {
        PreviewView(context).apply {
            // the overlay is placed for FIT_CENTER (PreviewMapping); COMPATIBLE draws into a TextureView, which
            // composes with the overlay on top of it
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    val cameraWanted = demo || (device && flashAcknowledged && granted)
    LifecycleStartEffect(cameraWanted, previewView) {
        if (cameraWanted) viewModel.attachCamera(lifecycleOwner, previewView.surfaceProvider)
        onStopOrDispose { if (cameraWanted) viewModel.detachCamera() }
    }
    // what the instruction above the picture says instead of "waiting for the camera" (the session cannot know)
    val cameraIssue = when {
        !device || !flashAcknowledged -> null
        !granted -> CameraIssue(UiText.Res(R.string.camera_error_no_permission), failed = false)
        else -> (camera as? CameraStatus.Failed)?.let { CameraIssue(UiText.Res(cameraErrorText(it.reason)), failed = true) }
    }

    // ------------------------------------------------------------------------------------------ layout
    val snackbar = remember { SnackbarHostState() }
    NoticeSnackbars(state, snackbar)
    val transfer by viewModel.mapTransfer.collectAsStateWithLifecycle()
    UploadResultSnackbar(transfer, snackbar, onShown = viewModel::dismissMapTransfer)
    var sheet by rememberSaveable { mutableStateOf(CaptureSheet.NONE) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    var aimingCardHeight by remember { mutableIntStateOf(0) }
    val mapping = remember(camera, viewSize) { previewMappingOf(camera, viewSize.width, viewSize.height) }
    val capture = {
        if (flashAcknowledged || autorunRunning) viewModel.captureStation()
    }

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            // the instruction may take up to this much; a longer one scrolls instead of squeezing the picture
            val maxGuidanceHeight = maxHeight * 0.36f
            // the top view gives way on a short phone (360 x 640 dp), where the picture needs the height more
            val maxDiagramWidth = (maxHeight * 0.2f).coerceIn(100.dp, 150.dp)
            Column(Modifier.fillMaxSize()) {
                ScreenTopBar(
                    title = when {
                        demo -> stringResource(R.string.screen_capture_title_demo)
                        else -> state.device?.name ?: (mode as? SessionMode.Device)?.address.orEmpty()
                    },
                    subtitle = CaptureTexts.phase(state.phase).resolve(),
                    onBack = { viewModel.back() },
                ) {
                    IconButton(onClick = { sheet = CaptureSheet.SETTINGS }) {
                        Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.screen_capture_settings))
                    }
                }
                autorun?.let { AutorunBanner(it, Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }
                GuidanceOverPicture(
                    maxGuidanceHeight = maxGuidanceHeight,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    guidance = {
                        Box(
                            Modifier
                                .padding(horizontal = 12.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            // While a station is shot the card says little more than "hold still": shrinking it
                            // would enlarge the picture at the very moment the phone must not move, as if it had.
                            // It keeps the height it had while aiming.
                            val holding = state.phase == CapturePhase.Capturing
                            GuidanceCard(
                                state,
                                Modifier
                                    .fillMaxWidth()
                                    .onSizeChanged { if (!holding) aimingCardHeight = it.height }
                                    .then(if (holding) Modifier.heightIn(min = with(density) { aimingCardHeight.toDp() }) else Modifier),
                                onResume = viewModel::resumeByUser,
                                onRetry = viewModel::retryConnection,
                                cameraIssue = cameraIssue,
                            )
                        }
                    },
                    picture = {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .padding(top = 8.dp)
                                .background(Color.Black)
                                .onSizeChanged { viewSize = it },
                        ) {
                            when {
                                demo -> DemoPicture(demoPreview, Modifier.fillMaxSize())
                                device && !granted -> PermissionPanel(
                                    deniedForGood = deniedForGood,
                                    onAllow = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                                    onSettings = { openAppSettings(context) },
                                    modifier = Modifier.align(Alignment.Center),
                                )
                                device -> AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                            }
                            PreviewOverlay(state.preview, mapping, Modifier.fillMaxSize(), decodedToShow(state))
                            if (device && granted) {
                                CameraStatusOverlay(
                                    camera,
                                    onRetry = { viewModel.attachCamera(lifecycleOwner, previewView.surfaceProvider) },
                                    modifier = Modifier.align(Alignment.Center),
                                )
                            }
                        }
                    },
                )
                // The snackbars cover the controls, never the picture: one comes after every station, just when the
                // user aims at the next one. Laid over the controls, they do not move the picture when they come.
                Box(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        if (demo) {
                            DemoWalkControls(
                                azimuthDeg = demoPreview?.azimuthDeg,
                                enabled = demoWalkEnabled(state.phase, autorunRunning),
                                turning = state.method == CaptureMethod.TURN_OBJECT,
                                // the shutter says "Wait" until a preview of the new view (MappingController.cameraMoved)
                                onWalk = viewModel::demoWalk,
                            )
                        }
                        BottomControls(
                            state = state,
                            maxDiagramWidth = maxDiagramWidth,
                            onCapture = capture,
                            onOpenMap = viewModel::openLiveViewer,
                            onSession = { sheet = CaptureSheet.SESSION },
                        )
                    }
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
                        // a snackbar taller than the controls grows upwards rather than being cut
                        SnackbarHost(snackbar, Modifier.wrapContentHeight(Alignment.Bottom, unbounded = true))
                    }
                }
            }
        }
    }

    if (sheet != CaptureSheet.NONE) {
        CaptureSheetHost(
            sheet = sheet,
            state = state,
            onDismiss = { sheet = CaptureSheet.NONE },
            onRemoveStation = viewModel::removeStation,
            onBudget = { amperes ->
                preferences.currentBudgetA = amperes
                viewModel.setCurrentBudget(amperes)
            },
            onLevel = viewModel::setLevelOverride,
            onMotion = { motion ->
                preferences.motion = motion
                viewModel.setMotionTolerance(motion)
            },
            onMethod = { method ->
                preferences.captureMethod = method
                viewModel.setCaptureMethod(method)
            },
            onPause = viewModel::pauseByUser,
            onResume = viewModel::resumeByUser,
            onClear = viewModel::clearSession,
        )
    }

    val showFlashWarning = !flashAcknowledged && !autorunRunning && mode != SessionMode.None
    if (showFlashWarning) {
        FlashWarningDialog(
            onAccept = {
                preferences.flashWarningAcknowledged = true
                flashAcknowledged = true
            },
            onLeave = { viewModel.back() },
        )
    } else {
        resumeOffer?.let { offer ->
            ResumeOfferDialog(offer, onContinue = viewModel::continueSavedSession, onStartOver = viewModel::dismissResumeOffer)
        }
    }
}

private enum class CaptureSheet { NONE, SESSION, SETTINGS }

/** The capture screen is used for minutes without touching the phone between stations. */
@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

/**
 * One snackbar per new notice of the session ([CaptureState.noticeSeq]); notices from before the screen opened are
 * not repeated. How long it stays: [noticeTiming].
 */
@Composable
private fun NoticeSnackbars(state: CaptureState, host: SnackbarHostState) {
    val resources = LocalContext.current.resources
    val accessibility = LocalAccessibilityManager.current
    var shownSeq by rememberSaveable { mutableLongStateOf(state.noticeSeq) }
    val seq = state.noticeSeq
    val notice = state.notice
    LaunchedEffect(seq) {
        if (seq == shownSeq) return@LaunchedEffect
        shownSeq = seq
        val text = notice?.let { CaptureTexts.notice(it) }?.resolve(resources) ?: return@LaunchedEffect
        when (noticeTiming(notice)) {
            NoticeTiming.QUICK -> {
                // longer when the accessibility settings ask for it, as the snackbar host does for its own timings
                val ms = accessibility?.calculateRecommendedTimeoutMillis(
                    QUICK_NOTICE_MS, containsIcons = false, containsText = true, containsControls = false,
                ) ?: QUICK_NOTICE_MS
                withTimeoutOrNull(ms) { host.showSnackbar(text, duration = SnackbarDuration.Indefinite) }
            }
            NoticeTiming.SHORT -> host.showSnackbar(text, duration = SnackbarDuration.Short)
            NoticeTiming.LONG -> host.showSnackbar(text, withDismissAction = true, duration = SnackbarDuration.Long)
        }
    }
}

/**
 * The outcome of saving the map to the unit when it comes while this screen is shown: the upload goes on when the
 * user leaves the viewer for more stations, and its result must not wait for the viewer to be opened again.
 */
@Composable
private fun UploadResultSnackbar(transfer: MapTransfer, host: SnackbarHostState, onShown: () -> Unit) {
    val resources = LocalContext.current.resources
    // not the effect's own scope: forgetting the result changes the key, which would cancel the snackbar
    val scope = rememberCoroutineScope()
    LaunchedEffect(transfer) {
        val failed = transfer is MapTransfer.Failed && transfer.direction == MapTransfer.Direction.UPLOAD
        val done = transfer is MapTransfer.Done && transfer.direction == MapTransfer.Direction.UPLOAD
        if (!failed && !done) return@LaunchedEffect
        val text = CoreTexts.mapTransfer(transfer) ?: return@LaunchedEffect
        onShown()
        scope.launch {
            host.showSnackbar(
                resources.getString(text),
                withDismissAction = failed,
                duration = if (failed) SnackbarDuration.Long else SnackbarDuration.Short,
            )
        }
    }
}

// --------------------------------------------------------------------------------------------- the picture

/** Draws the demo camera's grey frames fitted into the box like the camera preview (FIT_CENTER). */
@Composable
private fun DemoPicture(preview: DemoPreview?, modifier: Modifier) {
    val bitmaps = remember { DemoBitmaps() }
    val image = remember(preview) { preview?.let { bitmaps.render(it.frame) } }
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = stringResource(R.string.screen_capture_demo_picture),
            modifier = modifier,
            contentScale = ContentScale.Fit,
        )
    }
}

/**
 * Two bitmaps used in turn: a frame is written into the one not on screen, and the new image instance makes the
 * Image draw it. The pixel buffer is kept: a preview comes a few times a second.
 */
private class DemoBitmaps {
    private var pixels = IntArray(0)
    private val bitmaps = arrayOfNulls<Bitmap>(2)
    private var next = 0

    fun render(frame: LumaFrame): ImageBitmap {
        val count = frame.width * frame.height
        if (pixels.size != count) pixels = IntArray(count)
        lumaToArgb(frame, pixels)
        val reusable = bitmaps[next]?.takeIf { it.width == frame.width && it.height == frame.height }
        val bitmap = reusable ?: createBitmap(frame.width, frame.height).also { bitmaps[next] = it }
        bitmap.setPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
        next = 1 - next
        return bitmap.asImageBitmap()
    }
}

@Composable
private fun PermissionPanel(deniedForGood: Boolean, onAllow: () -> Unit, onSettings: () -> Unit, modifier: Modifier) {
    Card(
        modifier = modifier
            .padding(16.dp)
            .widthIn(max = 420.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.screen_capture_permission_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(if (deniedForGood) R.string.screen_capture_permission_denied else R.string.screen_capture_permission_body),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (deniedForGood) {
                Button(onClick = onSettings, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(stringResource(R.string.screen_capture_permission_settings))
                }
                TextButton(onClick = onAllow, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.screen_capture_permission_allow))
                }
            } else {
                Button(onClick = onAllow, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(stringResource(R.string.screen_capture_permission_allow))
                }
            }
        }
    }
}

/** Over the picture: the camera starting, or why it does not run and what to do. */
@Composable
private fun CameraStatusOverlay(camera: CameraStatus, onRetry: () -> Unit, modifier: Modifier) {
    when (camera) {
        CameraStatus.Opening -> Row(
            modifier
                .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f), MaterialTheme.shapes.medium)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.screen_capture_camera_opening), style = MaterialTheme.typography.bodyLarge)
        }
        is CameraStatus.Failed -> Card(
            modifier = modifier
                .padding(16.dp)
                .widthIn(max = 420.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(cameraErrorText(camera.reason)), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(cameraRemedy(camera.reason)), style = MaterialTheme.typography.bodyLarge)
                if (camera.reason != CameraException.Reason.NO_CAMERA) {
                    Button(
                        onClick = onRetry,
                        modifier = Modifier.heightIn(min = 52.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) { Text(stringResource(R.string.screen_capture_camera_retry)) }
                }
            }
        }
        CameraStatus.Off, is CameraStatus.Open -> Unit
    }
}

@StringRes
private fun cameraRemedy(reason: CameraException.Reason): Int = when (reason) {
    CameraException.Reason.NO_PERMISSION -> R.string.screen_capture_camera_remedy_permission
    CameraException.Reason.NO_CAMERA -> R.string.screen_capture_camera_remedy_no_camera
    CameraException.Reason.UNAVAILABLE, CameraException.Reason.NO_FRAMES -> R.string.screen_capture_camera_remedy_busy
    CameraException.Reason.CLOSED -> R.string.screen_capture_camera_remedy_closed
}

/**
 * The instruction above the picture, the two sharing the height: the instruction takes what it needs, up to
 * [maxGuidanceHeight] and never more than [GUIDANCE_SHARE] of the room (a longer one scrolls), and the picture gets
 * the rest. On a short phone a long instruction would otherwise leave no picture at all.
 */
@Composable
private fun GuidanceOverPicture(
    maxGuidanceHeight: Dp,
    modifier: Modifier,
    guidance: @Composable () -> Unit,
    picture: @Composable () -> Unit,
) {
    Layout(contents = listOf(guidance, picture), modifier = modifier) { (guidanceParts, pictureParts), constraints ->
        val height = constraints.maxHeight
        val cap = minOf(maxGuidanceHeight.roundToPx(), (height * GUIDANCE_SHARE).roundToInt()).coerceAtLeast(0)
        val top = guidanceParts.map { it.measure(constraints.copy(minHeight = 0, maxHeight = cap)) }
        val guidanceHeight = top.maxOfOrNull { it.height } ?: 0
        val pictureHeight = (height - guidanceHeight).coerceAtLeast(0)
        val bottom = pictureParts.map { it.measure(constraints.copy(minHeight = pictureHeight, maxHeight = pictureHeight)) }
        layout(constraints.maxWidth, height) {
            top.forEach { it.placeRelative(0, 0) }
            bottom.forEach { it.placeRelative(0, guidanceHeight) }
        }
    }
}

/** at most this share of the room between the bars goes to the instruction; the picture keeps the rest */
private const val GUIDANCE_SHARE = 0.55f

// -------------------------------------------------------------------------------------- around the picture

@Composable
private fun AutorunBanner(progress: AutorunProgress, modifier: Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            val station = (progress.stationsDone + 1).coerceAtMost(progress.stationsWanted)
            Text(
                stringResource(
                    R.string.screen_capture_autorun_status,
                    stringResource(CoreTexts.autorunTitle),
                    stringResource(CoreTexts.autorunProgress, station, progress.stationsWanted),
                    stringResource(CoreTexts.autorunStep(progress.step)),
                ),
                style = MaterialTheme.typography.labelLarge,
            )
            // The reason of a failure as logged, for whoever runs the autorun (not translated). The result of a run
            // that worked is in the log and in the map that opens; on the screen its four lines of figures would
            // only take the picture's room when the user comes back to shoot more.
            if (progress.step == AutorunStep.FAILED) {
                progress.line?.let { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
            }
        }
    }
}

/**
 * The buttons that walk the demo camera around the garland, and where it stands. While the object is turned
 * ([turning]) they turn the virtual garland in front of a fixed camera instead, and the line tells how far it is
 * turned. The step passed on is the same: the camera to the right is the garland turned clockwise.
 */
@Composable
private fun DemoWalkControls(azimuthDeg: Double?, enabled: Boolean, turning: Boolean, onWalk: (Double) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), modifier = Modifier.fillMaxWidth()) {
            for (step in demoSteps(turning)) {
                // positive = to the right = counter-clockwise seen from above, the sense of the advice; turning, the
                // garland goes clockwise, its near side to the left
                val right = step > 0
                val description = stringResource(
                    when {
                        turning && right -> R.string.screen_capture_turn_cw_description
                        turning -> R.string.screen_capture_turn_ccw_description
                        right -> R.string.screen_capture_walk_right_description
                        else -> R.string.screen_capture_walk_left_description
                    },
                    abs(step),
                )
                val label = when {
                    turning && right -> R.string.screen_capture_turn_cw
                    turning -> R.string.screen_capture_turn_ccw
                    right -> R.string.screen_capture_walk_right
                    else -> R.string.screen_capture_walk_left
                }
                OutlinedButton(
                    onClick = { onWalk(step.toDouble()) },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .semantics { contentDescription = description },
                ) {
                    Text(stringResource(label, abs(step)))
                }
            }
        }
        // the line is there before the first picture too: its coming would push the picture up
        val shownDeg = azimuthDeg?.takeIf { it.isFinite() }
        Text(
            if (shownDeg == null) {
                ""
            } else if (turning) {
                CaptureTexts.demoTurned(shownDeg).resolve()
            } else {
                stringResource(R.string.screen_capture_demo_position, CaptureTexts.azimuth(shownDeg).resolve())
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** degrees the demo camera walks per tap: positive to the right */
private val DEMO_WALK_STEPS = listOf(-15, -5, 5, 15)

/**
 * The steps of the demo buttons from left to right ([DEMO_WALK_STEPS]). Turning the garland ([turning]), the
 * steps that turn it clockwise, its near side to the left, come first: the same steps in the reverse order.
 */
internal fun demoSteps(turning: Boolean): List<Int> = if (turning) DEMO_WALK_STEPS.reversed() else DEMO_WALK_STEPS

/**
 * The coverage on the left, the shutter in the middle, the map and the stations on the right. The shutter follows
 * CaptureState.readyToCapture, which is false after a station or a jump of the demo camera until a preview of
 * the new view has come.
 */
@Composable
private fun BottomControls(
    state: CaptureState,
    maxDiagramWidth: Dp,
    onCapture: () -> Unit,
    onOpenMap: () -> Unit,
    onSession: () -> Unit,
) {
    val placed = state.reconstruction?.stats?.placed ?: 0
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            CoverageDiagram(state, Modifier.widthIn(max = maxDiagramWidth))
        }
        CaptureButton(state, onCapture)
        Column(
            Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (placed > 0) {
                val description = stringResource(R.string.screen_capture_open_map_description)
                FilledTonalButton(
                    onClick = onOpenMap,
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .semantics { contentDescription = description },
                ) { Text(stringResource(R.string.screen_capture_open_map), maxLines = 1) }
            }
            SessionButton(state, placed, onSession)
        }
    }
}

@Composable
private fun SessionButton(state: CaptureState, placed: Int, onClick: () -> Unit) {
    val ledCount = state.reconstruction?.ledCount ?: 0
    // no description of its own: the counts it shows are what a screen reader should read
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        // a column a third of a 360 dp phone wide: small type, and the second line may wrap; one line alone sits
        // in the middle of the 48 dp, not at its top
        Column(
            Modifier
                .heightIn(min = 48.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                stringResource(R.string.screen_capture_stations, state.stations.size),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (ledCount > 0) {
                // while the model of the new station is computed this is still the previous model's count: faded,
                // so that "Stations: 2" beside the one-station model's "Placed 0" does not read as a failure
                val stale = state.reconstructing
                Text(
                    stringResource(R.string.screen_capture_placed, placed, ledCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (stale) STALE_ALPHA else 1f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------- sheets

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CaptureSheetHost(
    sheet: CaptureSheet,
    state: CaptureState,
    onDismiss: () -> Unit,
    onRemoveStation: (Int) -> Unit,
    onBudget: (Double) -> Unit,
    onLevel: (Int?) -> Unit,
    onMotion: (MotionTolerance) -> Unit,
    onMethod: (CaptureMethod) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onClear: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (sheet) {
                CaptureSheet.SESSION -> {
                    SheetTitle(stringResource(R.string.screen_capture_session_title))
                    CaptureStatsPanel(
                        state,
                        Modifier
                            .padding(horizontal = 16.dp)
                            .fillMaxWidth(),
                    )
                    StationList(state, onRemove = onRemoveStation, modifier = Modifier.fillMaxWidth())
                }
                CaptureSheet.SETTINGS -> {
                    SheetTitle(stringResource(R.string.screen_capture_settings_title))
                    SettingsContent(state, onBudget, onLevel, onMotion, onMethod, onPause, onResume, onClear)
                }
                CaptureSheet.NONE -> Unit
            }
        }
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 20.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsContent(
    state: CaptureState,
    onBudget: (Double) -> Unit,
    onLevel: (Int?) -> Unit,
    onMotion: (MotionTolerance) -> Unit,
    onMethod: (CaptureMethod) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onClear: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // the power supply
        var budget by remember { mutableFloatStateOf(BudgetSlider.snap(state.currentBudgetA)) }
        LabelledValue(stringResource(R.string.screen_capture_budget), stringResource(R.string.screen_capture_budget_value, budget))
        Slider(
            value = budget,
            onValueChange = { budget = BudgetSlider.snap(it.toDouble()) },
            valueRange = BudgetSlider.MIN_A..BudgetSlider.MAX_A,
            onValueChangeFinished = { onBudget(budget.toDouble()) },
        )
        Hint(stringResource(R.string.screen_capture_budget_hint, state.levelCap.coerceAtLeast(1)))
        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        // the LED level
        val cap = state.levelCap.coerceAtLeast(1)
        val manual = state.levelOverride != null
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.screen_capture_level_auto), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Switch(
                checked = !manual,
                onCheckedChange = { auto -> onLevel(if (auto) null else state.level.coerceIn(1, cap)) },
            )
        }
        if (manual) {
            var level by remember(state.levelOverride, cap) { mutableFloatStateOf((state.levelOverride ?: 1).coerceIn(1, cap).toFloat()) }
            LabelledValue(stringResource(R.string.screen_capture_level), stringResource(R.string.screen_capture_level_value, level.roundToInt(), cap))
            if (cap > 1) {
                Slider(
                    value = level,
                    onValueChange = { level = it.roundToInt().toFloat() },
                    valueRange = 1f..cap.toFloat(),
                    onValueChangeFinished = { onLevel(level.roundToInt()) },
                )
            }
        }
        Hint(stringResource(R.string.screen_capture_level_hint))
        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        // how the views are reached: the phone carried around the garland, or the object turned in front of it
        Text(stringResource(R.string.screen_capture_method), style = MaterialTheme.typography.bodyLarge)
        val methods = CaptureMethod.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for ((i, method) in methods.withIndex()) {
                SegmentedButton(
                    selected = method == state.method,
                    onClick = { onMethod(method) },
                    shape = SegmentedButtonDefaults.itemShape(i, methods.size),
                    icon = {},
                ) { Text(stringResource(methodLabel(method)), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        val turning = state.method == CaptureMethod.TURN_OBJECT
        Hint(stringResource(methodHint(state.method)))
        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        // how still the camera is held; a turned object is shot from a tripod, whatever was chosen for walking
        val dimmed = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
        Text(
            stringResource(R.string.screen_capture_motion),
            style = MaterialTheme.typography.bodyLarge,
            color = if (turning) dimmed else Color.Unspecified,
        )
        val motions = MotionTolerance.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for ((i, motion) in motions.withIndex()) {
                SegmentedButton(
                    selected = if (turning) motion == MotionTolerance.TRIPOD else motion == state.motion,
                    onClick = { onMotion(motion) },
                    shape = SegmentedButtonDefaults.itemShape(i, motions.size),
                    enabled = !turning,
                    // no check mark: three words have to fit a 360 dp phone, the fill shows the choice
                    icon = {},
                ) { Text(stringResource(motionLabel(motion)), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        // a turned object: the choice above stays for the next walk, the note says what applies instead
        val motionHint = if (turning) R.string.screen_capture_motion_turn_note else R.string.screen_capture_motion_hint
        Hint(stringResource(motionHint))
        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        // the session
        if (state.phase is CapturePhase.Interrupted) {
            Button(onClick = onResume, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text(stringResource(R.string.capture_action_resume))
            }
        } else {
            OutlinedButton(onClick = onPause, enabled = state.mapping, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text(stringResource(R.string.screen_capture_pause))
            }
            Hint(stringResource(R.string.screen_capture_pause_hint))
        }
        OutlinedButton(
            onClick = { confirmClear = true },
            enabled = state.stations.isNotEmpty() && state.phase != CapturePhase.Capturing,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        ) { Text(stringResource(R.string.screen_capture_clear)) }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.screen_capture_clear_title)) },
            text = { Text(stringResource(R.string.screen_capture_clear_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    onClear()
                }) { Text(stringResource(R.string.screen_capture_clear_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.screen_cancel)) } },
        )
    }
}

@StringRes
private fun motionLabel(motion: MotionTolerance): Int = when (motion) {
    MotionTolerance.TRIPOD -> R.string.screen_capture_motion_tripod
    MotionTolerance.STEADY -> R.string.screen_capture_motion_steady
    MotionTolerance.HANDHELD -> R.string.screen_capture_motion_handheld
}

@StringRes
private fun methodLabel(method: CaptureMethod): Int = when (method) {
    CaptureMethod.WALK_AROUND -> R.string.screen_capture_method_walk
    CaptureMethod.TURN_OBJECT -> R.string.screen_capture_method_turn
}

@StringRes
private fun methodHint(method: CaptureMethod): Int = when (method) {
    CaptureMethod.WALK_AROUND -> R.string.screen_capture_method_walk_hint
    CaptureMethod.TURN_OBJECT -> R.string.screen_capture_method_turn_hint
}

/** the Material alpha of a disabled control's text */
private const val DISABLED_ALPHA = 0.38f

@Composable
private fun LabelledValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

// ------------------------------------------------------------------------------------------------ dialogs

@Composable
private fun FlashWarningDialog(onAccept: () -> Unit, onLeave: () -> Unit) {
    AlertDialog(
        onDismissRequest = onLeave,
        properties = DialogProperties(dismissOnClickOutside = false),
        icon = { Icon(Icons.Filled.Warning, contentDescription = null) },
        title = { Text(stringResource(R.string.screen_capture_flash_title), textAlign = TextAlign.Center) },
        text = { Text(stringResource(R.string.screen_capture_flash_body), style = MaterialTheme.typography.bodyLarge) },
        confirmButton = { TextButton(onClick = onAccept) { Text(stringResource(R.string.screen_capture_flash_accept)) } },
        dismissButton = { TextButton(onClick = onLeave) { Text(stringResource(R.string.screen_capture_flash_leave)) } },
    )
}

@Composable
private fun ResumeOfferDialog(offer: SavedSession, onContinue: () -> Unit, onStartOver: () -> Unit) {
    AlertDialog(
        onDismissRequest = onStartOver,
        title = { Text(stringResource(CoreTexts.resumeTitle)) },
        text = {
            Text(
                stringResource(
                    CoreTexts.resumeBody,
                    offer.name,
                    pluralStringResource(CoreTexts.stationsCount, offer.stations, offer.stations),
                ),
            )
        },
        confirmButton = { TextButton(onClick = onContinue) { Text(stringResource(CoreTexts.resumeContinue)) } },
        dismissButton = { TextButton(onClick = onStartOver) { Text(stringResource(CoreTexts.resumeStartOver)) } },
    )
}

// --------------------------------------------------------------------------------------- pure helpers

/** How long the snackbar of a notice stays. */
internal enum class NoticeTiming {
    /** [QUICK_NOTICE_MS]: a station added with nothing to do better, which the next station would only repeat */
    QUICK,

    /**
     * the snackbar's short time: a station added with something to do better next time (a complaint, a sway, a
     * view that repeats an earlier one), two sentences to read; a station turned down, which the guidance card
     * repeats until the next station; an exposure step, which comes while the user aims and would otherwise
     * cover the shutter
     */
    SHORT,

    /** the long time with a close button: a problem stays until read */
    LONG,
}

/** a station added says little: gone before the user has walked to the next one */
internal const val QUICK_NOTICE_MS = 2_500L

/** a count that the model being computed will replace */
private const val STALE_ALPHA = 0.45f

internal fun noticeTiming(notice: CaptureNotice): NoticeTiming = when (notice) {
    is CaptureNotice.StationFinished -> when (val result = notice.result) {
        is StationResult.Added -> {
            val summary = result.summary
            val clean = summary.problems.isEmpty() && !summary.phoneMoved && summary.duplicateOf == null
            if (clean) NoticeTiming.QUICK else NoticeTiming.SHORT
        }
        // the guidance card keeps saying what went wrong; the user wants the shutter back to shoot again
        is StationResult.Rejected -> NoticeTiming.SHORT
    }
    is CaptureNotice.ExposureStepped -> NoticeTiming.SHORT
    else -> NoticeTiming.LONG
}

/**
 * The demo walks around the garland only while the session aims or stands by, like a user with a phone: not
 * while a station is shot, not while the session is paused or interrupted (Resume comes first), not before it is
 * connected, and not while the autorun walks itself.
 */
internal fun demoWalkEnabled(phase: CapturePhase, autorunRunning: Boolean): Boolean =
    !autorunRunning && (phase == CapturePhase.Aiming || phase == CapturePhase.Standby)

/** After this turn from the last station its decoded LEDs no longer line up with the picture. */
internal const val DECODED_MAX_TURN_DEG = 4.0

/**
 * The LEDs decoded at the last station, to be drawn over the picture while aiming from about where they were
 * shot; null when there is nothing to show (no station added last, or the phone has turned away since). Never
 * while the object is turned in front of the phone: it is turned after every station, and nothing measures that
 * turn, so the dots would mark where the LEDs were.
 */
internal fun decodedToShow(state: CaptureState): List<LedObservation>? {
    if (state.phase != CapturePhase.Aiming) return null
    val added = state.lastStation as? StationResult.Added ?: return null
    val id = added.summary.stationId
    val station = state.stations.lastOrNull { it.summary.stationId == id }?.capture ?: return null
    if (state.method == CaptureMethod.TURN_OBJECT || station.meta.method == CaptureMethod.TURN_OBJECT) return null
    val turn = state.headingChangeDeg
    if (turn == null) {
        // Without a gyroscope nothing tells that the phone moved: the dots stay. With one, an unknown turn (the
        // camera was attached again since the station, or no preview has come yet) may be any turn.
        if (station.meta.headingDeg.isFinite()) return null
    } else if (!turn.isFinite() || abs(turn) > DECODED_MAX_TURN_DEG) {
        return null
    }
    return station.observations.takeIf { it.isNotEmpty() }
}

/** Where the frames of an open camera appear in a view of [viewWidth] x [viewHeight] pixels (FIT_CENTER); null otherwise. */
internal fun previewMappingOf(camera: CameraStatus, viewWidth: Int, viewHeight: Int): PreviewMapping? {
    val open = camera as? CameraStatus.Open ?: return null
    if (viewWidth <= 0 || viewHeight <= 0 || open.frameWidth <= 0 || open.frameHeight <= 0 || open.rotationDegrees % 90 != 0) return null
    return PreviewMapping(open.frameWidth, open.frameHeight, open.rotationDegrees, viewWidth.toFloat(), viewHeight.toFloat())
}

/** The power-supply limit as the settings offer it: half an ampere steps from a USB port to a large supply. */
internal object BudgetSlider {
    const val MIN_A = 0.5f
    const val MAX_A = 20f
    private const val STEP_A = 0.5

    /** [amperes] on the nearest step, within the range; a non-finite value gives the default limit. */
    fun snap(amperes: Double): Float {
        val a = if (amperes.isFinite()) amperes else DEFAULT_A
        return ((a / STEP_A).roundToInt() * STEP_A).toFloat().coerceIn(MIN_A, MAX_A)
    }

    private const val DEFAULT_A = 2.0
}

private fun hasCameraPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun openAppSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}
