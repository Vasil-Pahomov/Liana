package io.github.vasilpahomov.lianamapper.app.ui.viewer

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.core.CoreTexts
import io.github.vasilpahomov.lianamapper.app.core.ExportKind
import io.github.vasilpahomov.lianamapper.app.core.ExportState
import io.github.vasilpahomov.lianamapper.app.core.MapTransfer
import io.github.vasilpahomov.lianamapper.app.core.MapperError
import io.github.vasilpahomov.lianamapper.app.core.MapperViewModel
import io.github.vasilpahomov.lianamapper.app.core.SessionMode
import io.github.vasilpahomov.lianamapper.app.core.ViewerContent
import io.github.vasilpahomov.lianamapper.app.core.ViewerSource
import io.github.vasilpahomov.lianamapper.app.ui.ScreenTopBar
import io.github.vasilpahomov.lianamapper.app.ui.capture.CaptureTexts
import io.github.vasilpahomov.lianamapper.app.ui.capture.MapVerdict
import io.github.vasilpahomov.lianamapper.app.ui.capture.resolve
import io.github.vasilpahomov.lianamapper.base.model.LedStatus
import io.github.vasilpahomov.lianamapper.base.model.Reconstruction
import java.io.IOException
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The map in 3D, full width, with a compact bar above it (back, what is shown, "shoot more", exports) and a panel
 * below it: how the LEDs are drawn, the LED tapped, a slice that walks through the garland, and saving the map
 * to the unit. With a unit or the demo connected, the LED tapped or the slice can be lit on the garland, so that
 * the map can be checked against the real thing; a stored session or a map fetched from a unit is shown without
 * a connection, and those actions are hidden then.
 */
@Composable
fun ViewerScreen(viewModel: MapperViewModel, modifier: Modifier = Modifier) {
    val content by viewModel.viewer.collectAsStateWithLifecycle()
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    val canShowLeds by viewModel.canShowLeds.collectAsStateWithLifecycle()
    val exportable by viewModel.exportable.collectAsStateWithLifecycle()
    val exportState by viewModel.export.collectAsStateWithLifecycle()
    val transfer by viewModel.mapTransfer.collectAsStateWithLifecycle()

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        // null only for the frame in which the back stack has already left the viewer
        val shown = content
        if (shown != null) {
            ViewerContentScreen(
                viewModel = viewModel,
                content = shown,
                garland = mode != SessionMode.None,
                canShowLeds = canShowLeds,
                exportable = exportable,
                exportState = exportState,
                transfer = transfer,
            )
        }
    }
}

private enum class ViewerTab(@StringRes val label: Int) {
    DISPLAY(R.string.screen_viewer_tab_display),
    SLICE(R.string.screen_viewer_tab_slice),
}

/** The capture screen numbers the stations from 1; the markers of the viewer say the same. */
private val StationNumberLabel: (Int) -> String = { CaptureTexts.stationNumber(it).toString() }

@Composable
private fun ViewerContentScreen(
    viewModel: MapperViewModel,
    content: ViewerContent,
    garland: Boolean,
    canShowLeds: Boolean,
    exportable: Set<ExportKind>,
    exportState: ExportState,
    transfer: MapTransfer,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val scene = remember(content.reconstruction, content.map) {
        content.reconstruction?.let { MapScene.of(it) } ?: content.map?.let { MapScene.of(it) }
    }
    val orbit = rememberOrbitState()
    var colorMode by rememberSaveable { mutableStateOf(ColorMode.STATUS) }
    var showWire by rememberSaveable { mutableStateOf(true) }
    var showStations by rememberSaveable { mutableStateOf(true) }
    var tab by rememberSaveable { mutableStateOf(ViewerTab.DISPLAY) }
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    val selectedLed = selected?.takeIf { scene != null && it in 0 until scene.ledCount }
    var axis by rememberSaveable { mutableStateOf(SweepAxis.Z) }
    var slicePosition by rememberSaveable { mutableFloatStateOf(0.5f) }
    var sliceThickness by rememberSaveable { mutableFloatStateOf(SliceTool.DEFAULT_THICKNESS) }
    var lightLed by rememberSaveable { mutableStateOf(false) }
    var lightSlice by rememberSaveable { mutableStateOf(false) }
    var confirmSave by remember { mutableStateOf(false) }

    val range = remember(scene, axis) { scene?.extent(axis) }
    val sweep = if (tab == ViewerTab.SLICE && scene != null && range != null && scene.placedCount > 0) {
        SliceTool.sweep(axis, range, slicePosition, sliceThickness)
    } else {
        null
    }
    val sliceLeds = remember(scene, sweep) { if (scene != null && sweep != null) scene.ledsIn(sweep) else null }

    // What the garland shows follows the panel: the slice while it is open and asked for, else the LED tapped.
    // Sent a moment after the last change, so that dragging a slider does not flood the unit.
    val ledToLight = if (garland && lightLed) selectedLed else null
    val sliceToLight = if (garland && lightSlice) sliceLeds else null
    LaunchedEffect(canShowLeds, ledToLight, sliceToLight) {
        if (!canShowLeds) return@LaunchedEffect
        delay(LIGHT_DEBOUNCE_MS)
        viewModel.showLeds(sliceToLight ?: ledToLight?.let { intArrayOf(it) })
    }

    // results of the map upload and of the exports: told once, then forgotten
    LaunchedEffect(transfer) {
        when (val t = transfer) {
            is MapTransfer.Done -> {
                viewModel.dismissMapTransfer()
                // a finished download is what opened this viewer: nothing to say about it here
                val text = CoreTexts.mapTransfer(t)
                if (t.direction == MapTransfer.Direction.UPLOAD && text != null) {
                    scope.launch { snackbar.showResult(context.getString(text), failed = false) }
                }
            }
            // a failed download belongs to the connect screen, which says why
            is MapTransfer.Failed -> if (t.direction == MapTransfer.Direction.UPLOAD) {
                viewModel.dismissMapTransfer()
                scope.launch { snackbar.showResult(context.getString(t.problem.error.text), failed = true) }
            }
            MapTransfer.Idle, is MapTransfer.Running -> Unit
        }
    }
    LaunchedEffect(exportState) {
        val s = exportState
        if (s is ExportState.Done || s is ExportState.Failed) {
            val text = CoreTexts.export(s) ?: return@LaunchedEffect
            viewModel.dismissExport()
            scope.launch { snackbar.showResult(context.getString(text), failed = s is ExportState.Failed) }
        }
    }

    val exportLaunchers = ExportKind.entries.associateWith { kind ->
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(kind.mimeType)) { uri ->
            if (uri != null) {
                scope.launch {
                    val out = withContext(Dispatchers.IO) { openForExport(context.contentResolver, uri) }
                    if (out != null) {
                        viewModel.export(kind, out)
                    } else {
                        snackbar.showResult(context.getString(MapperError.STORAGE.text), failed = true)
                    }
                }
            }
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // the panel never takes more than this; its content scrolls beyond
        val maxPanelHeight = maxHeight * 0.5f
        Column(Modifier.fillMaxSize()) {
            ScreenTopBar(
                title = viewerTitle(content),
                subtitle = viewerSubtitle(content, scene),
                onBack = { viewModel.back() },
            ) {
                if (content.source == ViewerSource.Live && garland) {
                    TextButton(onClick = {
                        viewModel.showLeds(null)
                        viewModel.openCapture()
                    }) { Text(stringResource(R.string.screen_viewer_continue), maxLines = 1) }
                }
                if (exportable.isNotEmpty()) {
                    ExportMenu(exportable, busy = exportState is ExportState.Running) { kind ->
                        viewModel.exportFileName(kind)?.let { exportLaunchers.getValue(kind).launch(it) }
                    }
                }
            }

            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (scene != null) {
                    MapViewer(
                        scene = scene,
                        modifier = Modifier.fillMaxSize(),
                        orbit = orbit,
                        colorMode = colorMode,
                        showWire = showWire,
                        showStations = showStations,
                        selectedLed = selectedLed,
                        sweep = sweep,
                        onLedTap = { selected = it },
                        stationLabel = StationNumberLabel,
                    )
                    IconButton(onClick = { orbit.reset() }, modifier = Modifier.align(Alignment.TopEnd)) {
                        Icon(Icons.Filled.Home, contentDescription = stringResource(R.string.screen_viewer_reset_view))
                    }
                } else if (content.problem == null) {
                    Text(
                        stringResource(if (content.busy) R.string.screen_viewer_loading else R.string.screen_viewer_no_model),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                    )
                }
                content.problem?.let { problem ->
                    Text(
                        stringResource(problem.error.text),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                    )
                }
                if (content.busy) {
                    LinearProgressIndicator(
                        Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter),
                    )
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }

            if (scene != null) {
                HorizontalDivider()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxPanelHeight)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 8.dp),
                ) {
                    if (selectedLed != null) {
                        LedDetails(
                            scene = scene,
                            reconstruction = content.reconstruction,
                            led = selectedLed,
                            garland = garland,
                            canLight = canShowLeds,
                            light = lightLed,
                            onLight = { lightLed = it },
                            onSelect = { selected = it },
                        )
                        HorizontalDivider()
                    }
                    TabRow(selectedTabIndex = tab.ordinal) {
                        for (t in ViewerTab.entries) {
                            Tab(selected = t == tab, onClick = { tab = t }, text = { Text(stringResource(t.label)) })
                        }
                    }
                    when (tab) {
                        ViewerTab.DISPLAY -> DisplayControls(
                            scene = scene,
                            colorMode = colorMode,
                            onColorMode = { colorMode = it },
                            showWire = showWire,
                            onWire = { showWire = it },
                            showStations = showStations,
                            onStations = { showStations = it },
                            hint = selectedLed == null,
                        )
                        ViewerTab.SLICE -> SliceControls(
                            axis = axis,
                            onAxis = { axis = it },
                            position = slicePosition,
                            onPosition = { slicePosition = it },
                            thickness = sliceThickness,
                            onThickness = { sliceThickness = it },
                            count = sliceLeds?.size ?: 0,
                            garland = garland,
                            canLight = canShowLeds,
                            light = lightSlice,
                            onLight = { lightSlice = it },
                        )
                    }
                    if (garland && !canShowLeds && (lightLed || lightSlice)) {
                        Text(
                            stringResource(R.string.screen_viewer_garland_not_ready),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    // a map fetched from the unit is what the unit has already
                    if (garland && content.reconstruction != null && content.source !is ViewerSource.UnitMap) {
                        val uploading = (transfer as? MapTransfer.Running)?.direction == MapTransfer.Direction.UPLOAD
                        FilledTonalButton(
                            onClick = { confirmSave = true },
                            enabled = transfer !is MapTransfer.Running,
                            modifier = Modifier
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .fillMaxWidth()
                                .heightIn(min = 52.dp),
                        ) {
                            if (uploading) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(10.dp))
                                Text(stringResource(R.string.map_uploading))
                            } else {
                                Text(stringResource(R.string.screen_viewer_save))
                            }
                        }
                    }
                    // the unit has lost its map: the copy shown is the phone's, and it can go back
                    if (content.phoneCopy) {
                        Text(
                            stringResource(R.string.screen_viewer_phone_copy_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                        )
                        val restoring = (transfer as? MapTransfer.Running)?.direction == MapTransfer.Direction.UPLOAD
                        FilledTonalButton(
                            onClick = viewModel::restoreMapToUnit,
                            enabled = transfer !is MapTransfer.Running,
                            modifier = Modifier
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .fillMaxWidth()
                                .heightIn(min = 52.dp),
                        ) {
                            if (restoring) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(10.dp))
                                Text(stringResource(R.string.map_uploading))
                            } else {
                                Text(stringResource(R.string.screen_viewer_restore))
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmSave) {
        AlertDialog(
            onDismissRequest = { confirmSave = false },
            title = { Text(stringResource(R.string.screen_viewer_save_title)) },
            text = { Text(stringResource(R.string.screen_viewer_save_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSave = false
                    viewModel.saveMapToUnit()
                }) { Text(stringResource(R.string.screen_viewer_save_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmSave = false }) { Text(stringResource(R.string.screen_cancel)) } },
        )
    }
}

/**
 * The file the user picked, opened for writing; null when it cannot be. Blocking. The caller hands the stream to
 * MapperViewModel.export, which closes it when done.
 */
private fun openForExport(resolver: ContentResolver, uri: Uri): OutputStream? = try {
    resolver.openOutputStream(uri)
} catch (e: IOException) {
    null
} catch (e: SecurityException) {
    null
}

private suspend fun SnackbarHostState.showResult(text: String, failed: Boolean) {
    showSnackbar(text, withDismissAction = failed, duration = if (failed) SnackbarDuration.Long else SnackbarDuration.Short)
}

@Composable
private fun viewerTitle(content: ViewerContent): String = when (val source = content.source) {
    ViewerSource.Live -> stringResource(R.string.screen_viewer_title_live)
    is ViewerSource.Saved -> source.name
    is ViewerSource.UnitMap -> source.unit
}

/**
 * "150 LEDs · ±0.4% · good accuracy" for a model ("incomplete map" until the map is complete: [MapVerdict], as in
 * the statistics of the capture), "150 LEDs · stored in the unit" for a unit's map ("copy on the phone" when the
 * unit has lost it). Shorter than the statistics' "±0.4% of height": beside the actions of a 360 dp phone the
 * verdict at its end must still fit.
 */
@Composable
private fun viewerSubtitle(content: ViewerContent, scene: MapScene?): String? {
    val ledCount = scene?.ledCount ?: content.ledCount
    if (ledCount <= 0) return null
    val parts = ArrayList<String>(2)
    parts += pluralStringResource(R.plurals.leds_count, ledCount, ledCount)
    val model = content.reconstruction
    val verdict = model?.let(MapVerdict::of)
    when {
        content.phoneCopy -> parts += stringResource(R.string.screen_viewer_phone_copy)
        content.source is ViewerSource.UnitMap -> parts += stringResource(R.string.screen_viewer_stored_in_unit)
        model != null && verdict != null -> parts += stringResource(
            R.string.screen_viewer_accuracy,
            model.stats.medianRelError * 100.0,
            CaptureTexts.verdict(verdict).resolve(),
        )
    }
    return parts.joinToString(" · ")
}

@Composable
private fun ExportMenu(exportable: Set<ExportKind>, busy: Boolean, onExport: (ExportKind) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = !busy) {
            Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.screen_viewer_export))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (kind in ExportKind.entries) {
                DropdownMenuItem(
                    text = { Text(stringResource(exportLabel(kind))) },
                    enabled = kind in exportable,
                    onClick = {
                        open = false
                        onExport(kind)
                    },
                )
            }
        }
    }
}

@StringRes
private fun exportLabel(kind: ExportKind): Int = when (kind) {
    ExportKind.SESSION_JSON -> R.string.screen_viewer_export_json
    ExportKind.MAP_CSV -> R.string.screen_viewer_export_csv
    ExportKind.DIAGNOSTICS_ZIP -> R.string.screen_viewer_export_zip
}

/** The LED tapped: its number, how well it is placed, where, and the switch that lights it on the garland. */
@Composable
private fun LedDetails(
    scene: MapScene,
    reconstruction: Reconstruction?,
    led: Int,
    garland: Boolean,
    canLight: Boolean,
    light: Boolean,
    onLight: (Boolean) -> Unit,
    onSelect: (Int?) -> Unit,
) {
    val placed = scene.hasPosition(led)
    val status = scene.status[led]
    Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val dot = Modifier.size(14.dp)
            if (placed) {
                Box(dot.background(statusColor(status), CircleShape))
            } else {
                Box(dot.border(1.5.dp, MaterialTheme.colorScheme.onSurfaceVariant, CircleShape))
            }
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.screen_viewer_led_title, led),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { onSelect(led - 1) }, enabled = led > 0) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = stringResource(R.string.screen_viewer_led_previous))
            }
            IconButton(onClick = { onSelect(led + 1) }, enabled = led < scene.ledCount - 1) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = stringResource(R.string.screen_viewer_led_next))
            }
            IconButton(onClick = { onSelect(null) }) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.screen_viewer_led_close))
            }
        }
        val parts = ArrayList<String>(3)
        parts += stringResource(statusLabelRes(if (placed) status else LedStatus.UNKNOWN))
        if (scene.views[led] > 0) parts += stringResource(R.string.screen_viewer_led_views, scene.views[led])
        LedFacts.sigmaPercentOfHeight(reconstruction, led)?.let { parts += stringResource(R.string.screen_viewer_led_sigma, it) }
        Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(end = 12.dp))
        if (placed) {
            Text(
                stringResource(
                    R.string.screen_viewer_led_position,
                    LedFacts.coordinate(scene.positions[3 * led]),
                    LedFacts.coordinate(scene.positions[3 * led + 1]),
                    LedFacts.coordinate(scene.positions[3 * led + 2]),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (garland) {
            SwitchRow(stringResource(R.string.screen_viewer_led_light), light, onLight, enabled = canLight, modifier = Modifier.padding(end = 12.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DisplayControls(
    scene: MapScene,
    colorMode: ColorMode,
    onColorMode: (ColorMode) -> Unit,
    showWire: Boolean,
    onWire: (Boolean) -> Unit,
    showStations: Boolean,
    onStations: (Boolean) -> Unit,
    hint: Boolean,
) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val modes = ColorMode.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for ((i, mode) in modes.withIndex()) {
                SegmentedButton(
                    selected = mode == colorMode,
                    onClick = { onColorMode(mode) },
                    shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                    // no check mark: three words have to fit a 360 dp phone, the fill shows the choice
                    icon = {},
                ) { Text(stringResource(mode.labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToggleChip(stringResource(R.string.screen_viewer_wire), showWire, onWire)
            if (scene.stations.isNotEmpty()) ToggleChip(stringResource(R.string.screen_viewer_stations), showStations, onStations)
        }
        ColorLegend(colorMode, scene, Modifier.fillMaxWidth())
        if (hint) {
            Text(
                stringResource(R.string.screen_viewer_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SliceControls(
    axis: SweepAxis,
    onAxis: (SweepAxis) -> Unit,
    position: Float,
    onPosition: (Float) -> Unit,
    thickness: Float,
    onThickness: (Float) -> Unit,
    count: Int,
    garland: Boolean,
    canLight: Boolean,
    light: Boolean,
    onLight: (Boolean) -> Unit,
) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (a in SweepAxis.entries) {
                FilterChip(selected = a == axis, onClick = { onAxis(a) }, label = { Text(stringResource(a.labelRes)) })
            }
        }
        SliderRow(
            label = stringResource(R.string.screen_viewer_slice_position),
            value = stringResource(R.string.screen_viewer_percent, (position * 100f).roundToInt()),
        ) {
            Slider(value = position, onValueChange = onPosition, valueRange = 0f..1f)
        }
        SliderRow(
            label = stringResource(R.string.screen_viewer_slice_thickness),
            value = stringResource(R.string.screen_viewer_percent, (thickness * 100f).roundToInt()),
        ) {
            Slider(value = thickness, onValueChange = onThickness, valueRange = SliceTool.MIN_THICKNESS..SliceTool.MAX_THICKNESS)
        }
        Text(stringResource(R.string.screen_viewer_slice_count, count), style = MaterialTheme.typography.bodyLarge)
        if (garland) SwitchRow(stringResource(R.string.screen_viewer_slice_light), light, onLight, enabled = canLight)
    }
}

@Composable
private fun SliderRow(label: String, value: String, slider: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(104.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.weight(1f)) { slider() }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun ToggleChip(label: String, selected: Boolean, onChange: (Boolean) -> Unit) {
    FilterChip(
        selected = selected,
        onClick = { onChange(!selected) },
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
        } else {
            null
        },
    )
}

/** after the last change of the slice or the selection, the garland is updated this much later */
private const val LIGHT_DEBOUNCE_MS = 80L

/**
 * The slice tool: a slab across the placed LEDs along one axis. Its position and thickness are shares of the
 * extent of the placed LEDs along that axis, so that one slider fits every garland and every axis.
 */
internal object SliceTool {
    const val DEFAULT_THICKNESS = 0.1f
    const val MIN_THICKNESS = 0.02f
    const val MAX_THICKNESS = 0.5f

    /** the thinnest slab, canonical units: all the LEDs of a flat garland lie in it */
    private const val MIN_HALF_WIDTH = 0.005f

    /** The slab at [position] (0 = the low end of [range], 1 = the high end), [thickness] of the range thick. */
    fun sweep(axis: SweepAxis, range: ClosedFloatingPointRange<Float>, position: Float, thickness: Float): Sweep {
        val span = (range.endInclusive - range.start).coerceAtLeast(0f)
        val p = if (position.isNaN()) 0.5f else position.coerceIn(0f, 1f)
        val t = if (thickness.isNaN()) DEFAULT_THICKNESS else thickness.coerceIn(0f, 1f)
        return Sweep(axis, range.start + p * span, maxOf(t * span / 2f, MIN_HALF_WIDTH))
    }
}

/** What the LED panel says beyond the scene. */
internal object LedFacts {
    /** The standard error of [led]'s position in percent of the model height; null when unknown. */
    fun sigmaPercentOfHeight(reconstruction: Reconstruction?, led: Int): Double? {
        val r = reconstruction ?: return null
        val point = r.leds.getOrNull(led)?.takeIf { it.index == led } ?: r.leds.firstOrNull { it.index == led } ?: return null
        val height = r.stats.modelHeight
        if (point.position == null || !point.sigma.isFinite() || point.sigma < 0.0 || !height.isFinite() || height <= 0.0) return null
        return 100.0 * point.sigma / height
    }

    /**
     * [value] as the panel prints it with two decimals: a LED on an axis must not read "-0.00", which looks like
     * a figure that means something.
     */
    fun coordinate(value: Float): Float = if (abs(value) < HALF_LAST_DIGIT) 0f else value

    private const val HALF_LAST_DIGIT = 0.005f
}
