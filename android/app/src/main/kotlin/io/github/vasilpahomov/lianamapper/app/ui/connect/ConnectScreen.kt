package io.github.vasilpahomov.lianamapper.app.ui.connect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vasilpahomov.lianamapper.app.R
import io.github.vasilpahomov.lianamapper.app.core.MapTransfer
import io.github.vasilpahomov.lianamapper.app.core.MapperError
import io.github.vasilpahomov.lianamapper.app.core.MapperViewModel
import io.github.vasilpahomov.lianamapper.app.core.SavedSession
import io.github.vasilpahomov.lianamapper.app.core.UnitAddress
import io.github.vasilpahomov.lianamapper.app.net.DiscoveredUnit
import io.github.vasilpahomov.lianamapper.app.net.OkHttpMapperLink

/** Everything the connect screen shows. */
@Immutable
data class ConnectState(
    val units: List<DiscoveredUnit> = emptyList(),
    val searching: Boolean = false,
    /** the gateway of the Wi-Fi; a unit when it is the address of a unit's own access point */
    val gateway: String? = null,
    val addressError: MapperError? = null,
    val sessions: List<SavedSession> = emptyList(),
    val transfer: MapTransfer = MapTransfer.Idle,
)

/** What the connect screen asks for. */
class ConnectActions(
    val connect: (address: String) -> Unit,
    val viewStoredMap: (address: String) -> Unit,
    val startDemo: () -> Unit,
    val openSession: (SavedSession) -> Unit,
    val deleteSession: (SavedSession) -> Unit,
    val searchAgain: () -> Unit,
    val dismissTransfer: () -> Unit,
    /** the typed address changed: an error said about the previous one no longer applies */
    val addressEdited: () -> Unit = {},
)

/**
 * The first screen: the units on the network, the unit's own access point, an address typed in, the demo, and
 * the stored sessions. Searches for units while it is started.
 */
@Composable
fun ConnectScreen(viewModel: MapperViewModel, modifier: Modifier = Modifier) {
    LifecycleStartEffect(viewModel) {
        viewModel.startDiscovery()
        viewModel.refreshSessions()
        onStopOrDispose { viewModel.stopDiscovery() }
    }
    val units by viewModel.units.collectAsStateWithLifecycle()
    val searching by viewModel.searching.collectAsStateWithLifecycle()
    val gateway by viewModel.gatewayAddress.collectAsStateWithLifecycle()
    val addressError by viewModel.addressError.collectAsStateWithLifecycle()
    val sessions by viewModel.savedSessions.collectAsStateWithLifecycle()
    val transfer by viewModel.mapTransfer.collectAsStateWithLifecycle()
    val actions = remember(viewModel) {
        ConnectActions(
            connect = { viewModel.connect(it) },
            viewStoredMap = { viewModel.loadMapFromUnit(it) },
            startDemo = viewModel::startDemo,
            openSession = { viewModel.openSession(it.unit, it.name) },
            deleteSession = { viewModel.deleteSession(it.unit, it.name) },
            searchAgain = {
                viewModel.stopDiscovery()
                viewModel.startDiscovery()
                viewModel.refreshSessions()
            },
            dismissTransfer = viewModel::dismissMapTransfer,
            addressEdited = viewModel::clearAddressError,
        )
    }
    ConnectContent(ConnectState(units, searching, gateway, addressError, sessions, transfer), actions, modifier)
}

/** The connect screen without the view model, for previews and for a screen that wires it differently. */
@Composable
fun ConnectContent(state: ConnectState, actions: ConnectActions, modifier: Modifier = Modifier) {
    var address by rememberSaveable { mutableStateOf("") }
    var toDelete by remember { mutableStateOf<SavedSession?>(null) }
    val busy = state.transfer is MapTransfer.Running
    val accessPoint = state.gateway?.takeIf { UnitAddress.isUnitAccessPoint(it) }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "title") { Title() }

                if (busy) {
                    item(key = "fetching") {
                        Text(
                            stringResource(R.string.map_downloading),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                if (accessPoint != null) {
                    item(key = "ap") { AccessPointCard(accessPoint, enabled = !busy, actions = actions) }
                }

                item(key = "units-header") {
                    SectionHeader(stringResource(R.string.connect_units_header)) {
                        if (state.searching) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.connect_searching), style = MaterialTheme.typography.bodyMedium)
                            }
                        } else {
                            TextButton(onClick = actions.searchAgain) {
                                Icon(Icons.Filled.Refresh, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.connect_refresh))
                            }
                        }
                    }
                }
                val units = state.units.filter { it.address != accessPoint }
                if (units.isEmpty()) {
                    item(key = "no-units") {
                        Text(
                            stringResource(R.string.connect_no_units),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    items(units, key = { "unit-" + it.name + "@" + it.address }) { unit ->
                        UnitCard(unit, enabled = !busy, actions = actions)
                    }
                }

                item(key = "manual") {
                    ManualAddress(
                        address = address,
                        onAddressChange = {
                            address = UnitAddress.sanitizeInput(it)
                            actions.addressEdited()
                        },
                        error = state.addressError,
                        enabled = !busy,
                        actions = actions,
                    )
                }

                item(key = "demo") { DemoCard(enabled = !busy, onStart = actions.startDemo) }

                item(key = "sessions-header") { SectionHeader(stringResource(R.string.connect_sessions_header)) {} }
                if (state.sessions.isEmpty()) {
                    item(key = "no-sessions") {
                        Text(
                            stringResource(R.string.connect_no_sessions),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    items(state.sessions, key = { "session-" + it.unit + "/" + it.name }) { session ->
                        SessionCard(session, onOpen = { actions.openSession(session) }, onDelete = { toDelete = session })
                    }
                }
            }
        }
    }

    toDelete?.let { session ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text(stringResource(R.string.connect_delete_title)) },
            text = { Text(stringResource(R.string.connect_delete_body, session.unit, session.name)) },
            confirmButton = {
                TextButton(onClick = {
                    actions.deleteSession(session)
                    toDelete = null
                }) { Text(stringResource(R.string.connect_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text(stringResource(R.string.connect_cancel)) } },
        )
    }

    val failed = state.transfer as? MapTransfer.Failed
    if (failed != null && failed.direction == MapTransfer.Direction.DOWNLOAD) {
        AlertDialog(
            onDismissRequest = actions.dismissTransfer,
            title = { Text(stringResource(R.string.connect_view_stored_map)) },
            text = { Text(stringResource(failed.problem.error.text)) },
            confirmButton = { TextButton(onClick = actions.dismissTransfer) { Text(stringResource(R.string.connect_dismiss)) } },
        )
    }
}

private val PrimaryButtonHeight = 52.dp

@Composable
private fun Title() {
    Column(Modifier.padding(bottom = 4.dp)) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            stringResource(R.string.connect_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionHeader(text: String, trailing: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        trailing()
    }
}

@Composable
private fun AccessPointCard(address: String, enabled: Boolean, actions: ConnectActions) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.connect_access_point_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.connect_access_point_body, address), style = MaterialTheme.typography.bodyLarge)
            Button(
                onClick = { actions.connect(address) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = PrimaryButtonHeight),
            ) { Text(stringResource(R.string.connect_start)) }
            TextButton(onClick = { actions.viewStoredMap(address) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.connect_view_stored_map))
            }
        }
    }
}

@Composable
private fun UnitCard(unit: DiscoveredUnit, enabled: Boolean, actions: ConnectActions) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(unit.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(unit.address, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // two buttons side by side on a phone; one under the other when a large font does not let them fit
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { actions.connect(unit.address) },
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = PrimaryButtonHeight),
                ) { Text(stringResource(R.string.connect_start)) }
                OutlinedButton(
                    onClick = { actions.viewStoredMap(unit.address) },
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = PrimaryButtonHeight),
                ) { Text(stringResource(R.string.connect_view_stored_map)) }
            }
        }
    }
}

@Composable
private fun ManualAddress(
    address: String,
    onAddressChange: (String) -> Unit,
    error: MapperError?,
    enabled: Boolean,
    actions: ConnectActions,
) {
    val valid = UnitAddress.isValid(address)
    // a complete-looking address that is not one is said at once; a half-typed one only when sent
    val looksDone = address.count { it == '.' } == 3 && !address.endsWith('.')
    val shownError = when {
        looksDone && !valid -> MapperError.INVALID_ADDRESS
        address.isEmpty() -> null
        else -> error
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeader(stringResource(R.string.connect_manual_header)) {}
        OutlinedTextField(
            value = address,
            onValueChange = onAddressChange,
            label = { Text(stringResource(R.string.connect_address_label)) },
            placeholder = { Text(OkHttpMapperLink.ACCESS_POINT_ADDRESS) },
            singleLine = true,
            enabled = enabled,
            isError = shownError != null,
            supportingText = shownError?.let { e -> { Text(stringResource(e.text)) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { actions.connect(address) }),
            textStyle = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { actions.connect(address) },
                enabled = enabled && address.isNotEmpty(),
                modifier = Modifier.heightIn(min = PrimaryButtonHeight),
            ) { Text(stringResource(R.string.connect_connect)) }
            OutlinedButton(
                onClick = { actions.viewStoredMap(address) },
                enabled = enabled && valid,
                modifier = Modifier.heightIn(min = PrimaryButtonHeight),
            ) { Text(stringResource(R.string.connect_view_stored_map)) }
        }
    }
}

@Composable
private fun DemoCard(enabled: Boolean, onStart: () -> Unit) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FilledTonalButton(
            onClick = onStart,
            enabled = enabled,
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            modifier = Modifier.fillMaxWidth().heightIn(min = PrimaryButtonHeight),
        ) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.connect_demo))
        }
        Text(
            stringResource(R.string.connect_demo_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun SessionCard(session: SavedSession, onOpen: () -> Unit, onDelete: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = session.readable, onClick = onOpen)
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(session.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    session.unit,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(sessionDetails(session), style = MaterialTheme.typography.bodyMedium, color = detailColor(session))
            }
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.connect_session_delete))
                }
            }
        }
    }
}

@Composable
private fun sessionDetails(session: SavedSession): String {
    if (!session.readable) return stringResource(R.string.connect_session_unreadable)
    val parts = ArrayList<String>(3)
    parts += pluralStringResource(R.plurals.stations_count, session.stations, session.stations)
    parts += pluralStringResource(R.plurals.leds_count, session.ledCount, session.ledCount)
    when {
        session.complete == true -> parts += stringResource(R.string.connect_session_complete)
        session.placed != null -> parts += stringResource(R.string.connect_session_placed, session.placed, session.ledCount)
    }
    return parts.joinToString(" · ")
}

@Composable
private fun detailColor(session: SavedSession) = when {
    !session.readable -> MaterialTheme.colorScheme.error
    session.complete == true -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
