package com.bettercallsoul.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Speaker
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bettercallsoul.BluetoothDevices
import com.bettercallsoul.DeviceKind
import com.bettercallsoul.R
import com.bettercallsoul.container
import com.bettercallsoul.telecom.DeviceRule
import com.bettercallsoul.telecom.DrivingAction

/**
 * The Bluetooth menu, in parts that each have their own switch: the devices' rules in calls, the
 * general rule, WhatsApp calls, the car, and noting which device was used. Below them the devices,
 * each with its rule; a switch that is off changes nothing.
 */
@Composable
fun DevicesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val devices = context.container.devices
    val changes by devices.changes.collectAsState()
    var permissionAsked by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permissionAsked++ }
    var editing by remember { mutableStateOf<BluetoothDevices.Device?>(null) }
    // Read again after every change and after the permission answer.
    val list = remember(changes, permissionAsked) { devices.list() }
    val rules = remember(changes) { devices.rulesEnabled }

    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())) {
        DetailToolbar(onBack)
        LargeTitle(stringResource(R.string.devices_title), null)
        Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SwitchCard(R.string.rules_title, R.string.rules_body, rules, onChange = devices::setRules)
            SwitchCard(R.string.keep_route_title, R.string.keep_route_body, devices.keepRoute, onChange = devices::setKeepRoute)
            SwitchCard(R.string.whatsapp_rules_title, R.string.whatsapp_rules_body, rules && devices.whatsAppRules, enabled = rules, onChange = devices::setWhatsAppRules)
            DrivingCard(devices)
            SwitchCard(R.string.usage_title, R.string.usage_body, devices.trackUsage, onChange = devices::setTrackUsage)
            if (!devices.canList() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Card {
                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                        Text(stringResource(R.string.devices_permission_body), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                        TextButton(
                            onClick = { permission.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                            modifier = Modifier.align(Alignment.End),
                        ) { Text(stringResource(R.string.devices_permission_button)) }
                    }
                }
            }
        }
        run {
            DayHeader(stringResource(R.string.devices_list_title))
            if (list.isEmpty()) {
                Text(
                    stringResource(R.string.devices_empty),
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp),
                )
            } else {
                Card {
                    list.forEachIndexed { index, device ->
                        if (index > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), modifier = Modifier.padding(start = 52.dp))
                        }
                        DeviceRow(device) { editing = device }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    editing?.let { device ->
        DeviceDialog(
            device,
            onDismiss = { editing = null },
            onSave = { nickname, kind, rule ->
                editing = null
                devices.save(device, nickname, kind, rule)
            },
            onRemove = {
                editing = null
                devices.remove(device)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DrivingCard(devices: BluetoothDevices) {
    val changes by devices.changes.collectAsState()
    val on = remember(changes) { devices.drivingEnabled }
    val action = remember(changes) { devices.drivingChoice }
    val delay = remember(changes) { devices.drivingDelaySeconds }
    val spareFavourites = remember(changes) { devices.drivingSparesFavourites }
    var message by remember { mutableStateOf(devices.drivingMessage) }
    Card {
        Column(Modifier.fillMaxWidth().padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.driving_title), fontSize = 17.sp, color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.driving_body), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(6.dp))
                Switch(checked = on, onCheckedChange = devices::setDriving)
            }
            if (!on) return@Column
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DrivingAction.entries.filter { it != DrivingAction.Nothing }.forEach { choice ->
                    FilterChip(
                        selected = choice == action,
                        onClick = { devices.setDrivingAction(choice) },
                        label = { Text(stringResource(drivingLabel(choice))) },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DELAYS.forEach { seconds ->
                    FilterChip(
                        selected = seconds == delay,
                        onClick = { devices.setDrivingDelay(seconds) },
                        label = {
                            Text(if (seconds == 0) stringResource(R.string.driving_now) else stringResource(R.string.driving_after, seconds))
                        },
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.driving_except_favourites),
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = spareFavourites, onCheckedChange = devices::setDrivingSparesFavourites)
            }
            if (action == DrivingAction.DeclineWithMessage) {
                OutlinedTextField(
                    value = message,
                    onValueChange = {
                        message = it
                        devices.setDrivingMessage(it)
                    },
                    label = { Text(stringResource(R.string.driving_message_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(device: BluetoothDevices.Device, onClick: () -> Unit) {
    val context = LocalContext.current
    val details = listOfNotNull(
        stringResource(kindLabel(device.kind)),
        stringResource(ruleLabel(device.rule)),
        device.lastUsed.takeIf { it > 0 }?.let { dayHeader(context, it) },
        device.seconds.takeIf { it > 0 }?.let(::formatDuration),
    ).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(kindIcon(device.kind), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(device.shownName, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(details, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceDialog(
    device: BluetoothDevices.Device,
    onDismiss: () -> Unit,
    onSave: (String?, DeviceKind?, DeviceRule?) -> Unit,
    onRemove: () -> Unit,
) {
    var nickname by remember { mutableStateOf(device.nickname.orEmpty()) }
    var kind by remember { mutableStateOf(device.kind) }
    var kindChosen by remember { mutableStateOf(device.kindChosen) }
    var rule by remember { mutableStateOf(device.rule) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(device.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = nickname,
                    onValueChange = { nickname = it },
                    label = { Text(stringResource(R.string.device_nickname)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.device_kind), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DeviceKind.entries.forEach { choice ->
                        FilterChip(
                            selected = choice == kind,
                            onClick = {
                                kind = choice
                                kindChosen = true
                            },
                            label = { Text(stringResource(kindLabel(choice))) },
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.device_rule), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (listOf<DeviceRule?>(null) + DeviceRule.entries).forEach { choice ->
                        FilterChip(selected = choice == rule, onClick = { rule = choice }, label = { Text(stringResource(ruleLabel(choice))) })
                    }
                }
                Text(stringResource(ruleHint(rule)), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onRemove) { Text(stringResource(R.string.device_remove)) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(nickname, kind.takeIf { kindChosen }, rule) }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

private val DELAYS = listOf(0, 3, 5, 10)

private fun drivingLabel(action: DrivingAction): Int = when (action) {
    DrivingAction.Nothing -> R.string.driving_title
    DrivingAction.Answer -> R.string.driving_answer
    DrivingAction.DeclineWithMessage -> R.string.driving_decline
    DrivingAction.Silent -> R.string.driving_silent
}

private fun kindLabel(kind: DeviceKind): Int = when (kind) {
    DeviceKind.Car -> R.string.kind_car
    DeviceKind.Headset -> R.string.kind_headset
    DeviceKind.Speaker -> R.string.kind_speaker
    DeviceKind.Watch -> R.string.kind_watch
    DeviceKind.Computer -> R.string.kind_computer
    DeviceKind.Other -> R.string.kind_other
}

private fun kindIcon(kind: DeviceKind): ImageVector = when (kind) {
    DeviceKind.Car -> Icons.Outlined.DirectionsCar
    DeviceKind.Headset -> Icons.Outlined.Headphones
    DeviceKind.Speaker -> Icons.Outlined.Speaker
    DeviceKind.Watch -> Icons.Outlined.Watch
    DeviceKind.Computer -> Icons.Outlined.Computer
    DeviceKind.Other -> Icons.Outlined.Bluetooth
}

private fun ruleLabel(rule: DeviceRule?): Int = when (rule) {
    null -> R.string.rule_general
    DeviceRule.Always -> R.string.rule_always
    DeviceRule.KeepCall -> R.string.rule_keep
    DeviceRule.Never -> R.string.rule_never
}

private fun ruleHint(rule: DeviceRule?): Int = when (rule) {
    null -> R.string.rule_general_hint
    DeviceRule.Always -> R.string.rule_always_hint
    DeviceRule.KeepCall -> R.string.rule_keep_hint
    DeviceRule.Never -> R.string.rule_never_hint
}
