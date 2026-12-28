package pl.lunatracker.app.firmware

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import pl.lunatracker.app.R
import pl.lunatracker.app.ui.CardBlock

private val SetupStep.title get() = when (this) {
    SetupStep.INFO -> R.string.setup_title
    SetupStep.FACTORY -> R.string.setup_factory
    SetupStep.UPDATE -> R.string.setup_update
    SetupStep.PASSWORD -> R.string.setup_password
    SetupStep.CHECK_R -> R.string.setup_check_r
    SetupStep.STAGE_T -> R.string.setup_stage_t
    SetupStep.STAGE_R -> R.string.setup_stage_r
    SetupStep.ARM_R -> R.string.setup_arm_r
    SetupStep.ARM_T -> R.string.setup_arm_t
    SetupStep.VERIFY_T -> R.string.setup_verify_t
    SetupStep.VERIFY_R -> R.string.setup_verify_r
    SetupStep.RESTART -> R.string.setup_restart
}

@Composable
private fun UsbInfo.label(): String {
    val name = stringResource(when (role) {
        'T' -> R.string.ota_transmitter
        'R' -> R.string.ota_receiver
        else -> R.string.setup_new
    })
    return stringResource(R.string.setup_board, name, state, firmwareVersion(build),
        stringResource(if (ota) R.string.setup_keyed else R.string.setup_unkeyed))
}

@Composable
internal fun SetupPage(state: SetupState) {
    var leaving by remember { mutableStateOf(false) }
    fun back() {
        when {
            state.busy -> return
            state.stopped || state.step == SetupStep.INFO -> PhoneSetup.exit()
            state.step.partialPair || state.step == SetupStep.RESTART -> leaving = true
            else -> PhoneSetup.choose(SetupStep.INFO)
        }
    }
    BackHandler { back() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { PhoneSetup.checkExpiry() }
    val view = LocalView.current
    DisposableEffect(view, state.busy) {
        val previous = view.keepScreenOn
        if (state.busy) view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            key(state.step) {
                Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = ::back, enabled = !state.busy) {
                        Text(stringResource(if (state.step == SetupStep.INFO || state.stopped)
                            R.string.setup_exit else R.string.setup_back))
                    }
                    CardBlock(state.step.title) {
                        if (!state.stopped && !state.busy) {
                            when (state.step) {
                                SetupStep.INFO -> Text(stringResource(R.string.setup_precautions), style = MaterialTheme.typography.bodyMedium)
                                SetupStep.FACTORY, SetupStep.UPDATE -> SelectPackage(state)
                                SetupStep.CHECK_R -> Text(stringResource(R.string.setup_pair_intro))
                                SetupStep.STAGE_T -> Text(stringResource(R.string.setup_connect_t))
                                SetupStep.ARM_R, SetupStep.ARM_T -> Text(stringResource(R.string.setup_rf))
                                SetupStep.PASSWORD -> Text(stringResource(R.string.setup_wifi_hint))
                                else -> Unit
                            }
                        }
                        state.expected?.let { Text(stringResource(R.string.setup_expected, it.label())) }
                        state.message?.let { message ->
                            if (message == R.string.setup_writing) {
                                if (state.step == SetupStep.UPDATE) state.inspection?.radio?.let { Text(it.label()) }
                                val target = when (state.step) {
                                    SetupStep.FACTORY -> state.factory?.build
                                    SetupStep.UPDATE -> state.update?.build
                                    else -> null
                                }
                                target?.let { Text(stringResource(R.string.setup_firmware_target, firmwareVersion(it))) }
                            }
                            Text(stringResource(message), style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                        if (state.busy) {
                            val progress = state.progress
                            if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else if (progress == 0 && state.step == SetupStep.UPDATE) {
                                Text(stringResource(R.string.setup_press_boot))
                            } else {
                                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                                Text(stringResource(R.string.setup_percent, progress))
                            }
                        } else if (!state.stopped) {
                            state.inspection?.radio?.let { Text(it.label(), style = MaterialTheme.typography.titleSmall) }
                            if (state.step == SetupStep.INFO) {
                                if (state.inspection?.radio?.canUpdate == false) {
                                    Text(stringResource(R.string.firmware_unsupported))
                                }
                                PhoneSetup.bundle?.let {
                                    Text(stringResource(R.string.bundle_build, firmwareVersion(it.update.build)))
                                    state.comparison(it.update)?.let { status -> VersionComparison(status) }
                                }
                            } else if (state.step == SetupStep.UPDATE) {
                                state.comparison(state.update)?.let { VersionComparison(it) }
                            }
                            if ((state.step != SetupStep.FACTORY || state.factory != null) &&
                                (state.step != SetupStep.UPDATE || state.update != null)) {
                                OutlinedButton(onClick = PhoneSetup::inspect, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(if (state.step == SetupStep.FACTORY)
                                        R.string.setup_rom_test else R.string.setup_probe))
                                }
                            }
                            if (state.canWrite) ConfirmWrite(state)
                        }
                    }
                    if (!state.busy && !state.stopped && state.step == SetupStep.INFO) {
                        CardBlock(R.string.setup_actions) {
                            listOf(SetupStep.UPDATE to R.string.setup_update, SetupStep.CHECK_R to R.string.setup_pair,
                                SetupStep.VERIFY_T to R.string.setup_verify, SetupStep.PASSWORD to R.string.setup_password,
                                SetupStep.FACTORY to R.string.setup_factory).forEach { (step, text) ->
                                OutlinedButton(onClick = { PhoneSetup.choose(step) }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(text))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (leaving) AlertDialog(onDismissRequest = { leaving = false },
        title = { Text(stringResource(R.string.setup_leave)) },
        text = { Text(stringResource(if (state.step == SetupStep.RESTART)
            R.string.setup_unconfirmed else R.string.setup_partial)) },
        confirmButton = { TextButton(onClick = PhoneSetup::exit) { Text(stringResource(R.string.setup_exit)) } },
        dismissButton = { TextButton(onClick = { leaving = false }) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun SelectPackage(state: SetupState) {
    val initial = state.step == SetupStep.FACTORY
    var pin by remember { mutableStateOf("") }
    var pickerFailed by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { PhoneSetup.load(state, it, pin.trim()) }
    }
    val bundle = PhoneSetup.bundle
    val embedded = bundle != null && (state.factory === bundle.factory || state.update === bundle.update)
    Text(stringResource(if (initial) R.string.setup_factory_intro else R.string.setup_update_intro))
    if (initial && state.factory == null) {
        Text(stringResource(R.string.manual_factory_hint))
        OutlinedTextField(value = pin, onValueChange = { if (it.length <= 70) pin = it },
            enabled = !state.busy, label = { Text(stringResource(R.string.setup_pin)) },
            modifier = Modifier.fillMaxWidth(), maxLines = 3)
    }
    val build = state.factory?.build ?: state.update?.build
    if (build != null) {
        Text(stringResource(if (embedded) R.string.bundle_build else R.string.ota_selected, firmwareVersion(build)),
            style = MaterialTheme.typography.titleMedium)
        if (initial) Text(stringResource(R.string.setup_rom_hint))
    } else {
        OutlinedButton(onClick = {
            try {
                pickerFailed = false
                picker.launch(arrayOf("*/*"))
            } catch (_: RuntimeException) { pickerFailed = true }
        }, enabled = !state.busy && (!initial || validPin(pin.trim())), modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (initial) R.string.setup_choose_factory else R.string.ota_choose))
        }
        if (pickerFailed) Text(stringResource(R.string.ota_no_picker))
    }
    if (bundle != null) {
        TextButton(onClick = { PhoneSetup.choose(state.step, useBundle = !embedded) }) {
            Text(stringResource(if (embedded) R.string.bundle_manual else R.string.bundle_use))
        }
    }
}

@Composable
private fun ConfirmWrite(state: SetupState) {
    // Never use saveable state for approval, password or the wipe challenge.
    var open by remember(state) { mutableStateOf(false) }
    val wifi = state.step == SetupStep.PASSWORD
    Button(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (wifi) R.string.setup_enter_password else R.string.setup_review))
    }
    if (!open) return
    val factory = state.step == SetupStep.FACTORY
    var entry by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    val allowed = when {
        factory -> entry == "LUNA"
        wifi -> entry == repeated && entry.toCharArray().let { chars ->
            try { Pairing.validPassword(chars) } finally { chars.fill('\u0000') }
        }
        else -> true
    }
    AlertDialog(onDismissRequest = { open = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(state.step.title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.inspection?.radio?.let { Text(it.label()) }
                (state.factory?.build ?: state.update?.build)?.let { Text(stringResource(R.string.ota_selected, firmwareVersion(it))) }
                Text(stringResource(when {
                    factory -> R.string.setup_erase
                    wifi -> R.string.setup_wifi_hint
                    state.step == SetupStep.UPDATE -> R.string.setup_update_confirm
                    state.step == SetupStep.ARM_R || state.step == SetupStep.ARM_T -> R.string.setup_rf
                    else -> R.string.setup_stage_confirm
                }))
                if (wifi) {
                    PasswordField(R.string.setup_wifi_first, entry) { entry = it }
                    PasswordField(R.string.setup_wifi_repeat, repeated) { repeated = it }
                } else if (factory) {
                    OutlinedTextField(entry, { entry = it.take(5) }, singleLine = true,
                        label = { Text(stringResource(R.string.setup_type)) })
                }
            }
        },
        confirmButton = {
            Button(enabled = allowed, onClick = {
                open = false
                PhoneSetup.confirm(state, if (wifi) entry.toCharArray() else null)
            }) { Text(stringResource(if (factory) R.string.setup_erase_action else R.string.setup_confirm)) }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
private fun PasswordField(label: Int, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, { if (it.length <= 63) change(it) }, label = { Text(stringResource(label)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        visualTransformation = PasswordVisualTransformation(), singleLine = true)
}
