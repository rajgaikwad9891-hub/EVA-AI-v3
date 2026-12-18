package com.eva.ai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.eva.ai.service.EvaFloatingOverlayService
import com.eva.ai.service.WakeBus
import com.eva.ai.service.WakeWordService
import com.eva.ai.ui.screens.*
import com.eva.ai.ui.theme.EvaTheme
import com.eva.ai.vm.AssistantViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: AssistantViewModel by viewModels()
    private val openVoiceRequests = kotlinx.coroutines.flow.MutableStateFlow(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val ramInfo = com.eva.ai.device.DeviceRamGate.inspect(this)
        if (ramInfo.tier == com.eva.ai.device.RamTier.UNSUPPORTED) {
            setContent { EvaTheme { com.eva.ai.device.UnsupportedRamScreen(ramInfo) { finishAffinity() } } }
            return
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_VOICE, false) == true) openVoiceRequests.value++
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WakeBus.appVisible.value = true
                launch { WakeBus.triggers.collect { openVoiceRequests.value++ } }
                launch { WakeBus.stepAside.collect { moveTaskToBack(true) } }
                // Floating orb: follows its Settings toggle. start() does nothing unless "Display over other apps" is granted.
                launch {
                    vm.ready.first { it }
                    vm.settings.map { it.overlayEnabled }.distinctUntilChanged().collect { on ->
                        if (on) EvaFloatingOverlayService.start(this@MainActivity) else EvaFloatingOverlayService.stop(this@MainActivity)
                    }
                }
                // (Re)start the wake-word service while the app is visible, as Android requires for
                // microphone foreground services. Waits for real settings, then follows the toggle.
                vm.ready.first { it }
                vm.settings.map { it.wakeWord }.distinctUntilChanged().collect { on ->
                    val hasMic = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (on && hasMic) WakeWordService.start(this@MainActivity) else WakeWordService.stop(this@MainActivity)
                }
            }
        }
        setContent { EvaTheme { EvaRoot(vm, openVoiceRequests) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_VOICE, false)) openVoiceRequests.value++
    }

    override fun onStop() { super.onStop(); WakeBus.appVisible.value = false }

    companion object { const val EXTRA_OPEN_VOICE = "open_voice" }
}

@Composable
private fun EvaRoot(vm: AssistantViewModel, openVoice: kotlinx.coroutines.flow.StateFlow<Int>) {
    val nav = rememberNavController()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val online by vm.online.collectAsStateWithLifecycle()
    val keyState by vm.keyState.collectAsStateWithLifecycle()
    val groqKeyState by vm.groqKeyState.collectAsStateWithLifecycle()
    val sessions by vm.sessions.collectAsStateWithLifecycle(initialValue = emptyList())
    val notes by vm.notes.collectAsStateWithLifecycle(initialValue = emptyList())
    val reminders by vm.reminders.collectAsStateWithLifecycle(initialValue = emptyList())
    val memories by vm.memories.collectAsStateWithLifecycle(initialValue = emptyList())

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Phone permissions (answer / reject incoming calls) are requested on demand by DeviceActions via PhonePermissions.
    val phonePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        com.eva.ai.device.PhonePermissions.requests.collect { perms -> phonePerm.launch(perms) }
    }

    val wakeCount by openVoice.collectAsState()
    var handled by remember { mutableIntStateOf(0) }
    var autoStart by remember { mutableStateOf(false) }
    LaunchedEffect(wakeCount) {
        if (wakeCount > handled && settings.onboarded) {
            handled = wakeCount; autoStart = true
            nav.navigate("voice") { launchSingleTop = true }
        }
    }

    val ready by vm.ready.collectAsStateWithLifecycle()
    if (!ready) {
        androidx.compose.foundation.layout.Box(
            androidx.compose.ui.Modifier.fillMaxSize().background(com.eva.ai.ui.theme.EvaColors.Black)
        )
    } else {
        // Start destination is fixed once, after the first real settings value has loaded.
        val start = remember { if (settings.onboarded) "home" else "onboarding" }
        NavHost(nav, startDestination = start) {
            composable("onboarding") { OnboardingScreen({ nav.navigate("profile/true") }, { nav.navigate("profile/false") }) }
            composable("profile/{creating}") { entry ->
                val creating = entry.arguments?.getString("creating") == "true"
                ProfileScreen(settings.userName, creating, { n -> vm.setProfile(n); nav.navigate("home") { popUpTo("onboarding") { inclusive = true } } }, { nav.popBackStack() })
            }
            composable("home") {
                HomeScreen(
                    name = settings.userName, online = online, sessions = sessions,
                    onChat = { vm.newSession(); nav.navigate("chat") }, onVoice = { autoStart = false; vm.newSession(); nav.navigate("voice") },
                    onSettings = { nav.navigate("settings") }, onReminders = { nav.navigate("reminders") }, onNotes = { nav.navigate("notes") },
                    onHistory = { nav.navigate("history") },
                    onOpenSession = { s -> vm.openSession(s.id); nav.navigate("chat") },
                    onCategory = { p -> vm.startWithPrompt(p); nav.navigate("chat") }
                )
            }
            composable("chat") {
                ChatScreen(
                    ui, online, keyState.hasKey || groqKeyState.hasKey,
                    { nav.popBackStack() }, { vm.send(it) }, { vm.newSession() },
                    { nav.navigate("voice") { launchSingleTop = true } },
                    { vm.attachImage(it) }, { vm.attachDocument(it) }, { vm.clearAttachment() },
                    { vm.confirmPending() }, { vm.dismissPending() }, { vm.dismissNotice() }
                )
            }
            composable("voice") {
                VoiceScreen(
                    ui, online, settings.model, autoStart,
                    onEnter = { vm.enterVoiceMode() }, onLeave = { vm.leaveVoiceMode() }, onMic = { vm.micTapped() },
                    onSettings = { nav.navigate("settings") }, onChat = { nav.navigate("chat") }, onNewChat = { vm.newSession() },
                    onClose = { nav.popBackStack() }, onConfirm = { vm.confirmPending() }, onCancelAction = { vm.dismissPending() },
                    onToggleHandsFree = { vm.toggleHandsFree() }
                )
            }
            composable("settings") {
                SettingsScreen(
                    settings, { nav.popBackStack() }, { nav.navigate("api") }, { nav.navigate("language") }, { nav.navigate("history") },
                    { nav.navigate("notes") }, { nav.navigate("reminders") }, { nav.navigate("memory") }, { nav.navigate("calibration") }, { nav.navigate("about") },
                    { vm.setSpeak(it) }, { vm.setWake(it) }, { vm.setOverlay(it) },
                    { en, h, m, c -> vm.setBriefing(en, h, m, c) }, { vm.runBriefingNow() }
                )
            }
            composable("calibration") { com.eva.ai.calibration.CalibrationScreen(settings) { nav.popBackStack() } }
            composable("api") { ApiScreen(vm, settings) { nav.popBackStack() } }
            composable("memory") { MemoryScreen(memories, { vm.addMemory(it) }, { vm.deleteMemory(it) }, { vm.deleteAllMemories() }) { nav.popBackStack() } }
            composable("language") { LanguageScreen(settings.langHint, { vm.setLangHint(it) }, { nav.popBackStack() }) }
            composable("history") {
                HistoryScreen({ vm.searchSessions(it) }, { s -> vm.openSession(s.id); nav.navigate("chat") }, { vm.deleteSession(it) }, { vm.deleteAllHistory() }, { nav.popBackStack() })
            }
            composable("notes") { NotesScreen(notes, { vm.saveNote(it) }, { vm.deleteNote(it) }, { nav.popBackStack() }) }
            composable("reminders") { RemindersScreen(reminders, { t, at -> vm.addReminder(t, at) }, { vm.deleteReminder(it) }, { nav.popBackStack() }) }
            composable("about") { AboutScreen { nav.popBackStack() } }
        }
    }
}
