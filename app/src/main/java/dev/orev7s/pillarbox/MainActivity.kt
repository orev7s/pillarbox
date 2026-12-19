package dev.orev7s.pillarbox

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import dev.orev7s.pillarbox.ui.HomeScreen
import dev.orev7s.pillarbox.ui.Ink
import dev.orev7s.pillarbox.ui.PickerScreen
import dev.orev7s.pillarbox.ui.PillarBoxTheme

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            PillarBoxTheme {
                App(vm.editor)
            }
        }
    }
}

@Composable
private fun App(vm: RuleEditor) {
    val state by vm.state.collectAsStateWithLifecycle()
    var picking by rememberSaveable { mutableStateOf(false) }
    val configured = remember(state.rules) { state.rules.mapTo(hashSetOf()) { it.pkg } }
    var pending by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val drafts = rememberSaveableStateHolder()
    val closePicker = {
        pending = null
        picking = false
        drafts.removeState("picker")
    }
    // Dismiss from observed persisted state, not a callback into an Activity that
    // might have been recreated while the root command was still running.
    LaunchedEffect(configured, pending) {
        if (pending?.all { it in configured } == true) closePicker()
    }
    BackHandler(enabled = picking, onBack = closePicker)
    Box(Modifier.fillMaxSize().background(Ink)) {
        if (picking && state.moduleState.canStart && state.root) {
            drafts.SaveableStateProvider("picker") {
                PickerScreen(
                    apps = state.apps,
                    configured = configured,
                    busy = state.busy,
                    onBack = closePicker,
                    onConfirm = { packages, ratio ->
                        pending = packages.toTypedArray()
                        vm.addApps(packages, ratio)
                    }
                )
            }
        } else {
            HomeScreen(
                state = state,
                onEngineToggle = vm::setEngine,
                onRefresh = vm::refresh,
                onAdd = { picking = true },
                onReset = vm::resetDisplay,
                onRatio = vm::setRatio,
                onRemove = vm::removeApp
            )
        }
    }
}
