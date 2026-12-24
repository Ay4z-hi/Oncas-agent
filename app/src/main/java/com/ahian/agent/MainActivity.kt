package com.ahian.agent

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ahian.agent.access.AhianAccessibilityService
import com.ahian.agent.data.LlmProvider
import com.ahian.agent.data.MemoryFact
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.ui.AhianColors
import com.ahian.agent.ui.AhianOverlayService
import com.ahian.agent.ui.AhianTheme
import com.ahian.agent.ui.AhianViewModel
import com.ahian.agent.ui.CommandRecord
import com.ahian.agent.ui.ModelUi
import com.ahian.agent.ui.RiskRequest

class MainActivity : ComponentActivity() {

    private val viewModel: AhianViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AhianTheme {
                AhianApp(viewModel)
            }
        }
        // Warm the overlay so the first tap already shows the cursor.
        if (AhianOverlayService.canDrawOverlays(this)) {
            runCatching { startService(Intent(this, AhianOverlayService::class.java)) }
        }
        handleVoiceIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleVoiceIntent(intent)
    }

    private fun handleVoiceIntent(intent: Intent?) {
        val prompt = intent?.getStringExtra("voice_prompt")?.trim().orEmpty()
        if (prompt.isNotEmpty()) {
            viewModel.command = prompt
            viewModel.runCommand(prompt, spoken = true)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AhianApp(vm: AhianViewModel) {
    var tab by rememberSaveable { mutableStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        containerColor = AhianColors.Background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = AhianColors.Background,
                    titleContentColor = AhianColors.TextPrimary
                ),
                title = {
                    Column {
                        Text("Ahian", fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                        Text(
                            text = when {
                                vm.isListening && vm.isRunning -> "Listening · working"
                                vm.isListening -> "Listening"
                                vm.isRunning -> "Working"
                                else -> "Idle"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = AhianColors.TextSecondary
                        )
                    }
                },
                actions = {
                    if (vm.isListening || vm.isRunning) BreathingDot()
                    Spacer(Modifier.width(16.dp))
                }
            )
        },
        bottomBar = {
            NavigationBarFlat(current = tab, onSelect = { tab = it })
        }
    ) { padding ->
        Crossfade(
            targetState = tab,
            animationSpec = tween(220),
            label = "tabs"
        ) { current ->
            Box(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
            ) {
                when (current) {
                    0 -> AgentTab(vm, refresh)
                    1 -> MemoryTab(vm)
                    else -> ByokTab(vm)
                }
            }
        }
    }

    if (vm.showModelSheet) {
        ModalBottomSheet(
            onDismissRequest = { vm.showModelSheet = false },
            sheetState = sheetState,
            containerColor = AhianColors.Surface,
            dragHandle = null
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp)
                    .heightIn(max = 520.dp)
            ) {
                Text("Pick a model", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(
                    "${vm.models.size} models from ${vm.providerLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AhianColors.TextSecondary
                )
                Spacer(Modifier.height(10.dp))
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(vm.models) { name ->
                        Surface(
                            color = if (name == vm.model) AhianColors.Input else Color.Transparent,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp)
                                .toggleable(value = name == vm.model) { vm.applyModel(name) }
                        ) {
                            Text(
                                text = name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { vm.showModelSheet = false }) { Text("Close") }
            }
        }
    }

    vm.pendingRisk?.let { request ->
        ApprovalDialog(
            request = request,
            onDecision = { approved -> vm.answerApproval(approved) }
        )
    }
}

// ---------------------------------------------------------------------- navigation

@Composable
private fun NavigationBarFlat(current: Int, onSelect: (Int) -> Unit) {
    val labels = listOf("Agent", "Memory", "BYOK")
    Column {
        HorizontalDivider(color = AhianColors.Border)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AhianColors.Background)
                .padding(vertical = 6.dp, horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            labels.forEachIndexed { index, label ->
                val selected = current == index
                Surface(
                    color = if (selected) AhianColors.Input else Color.Transparent,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .toggleable(value = selected) { onSelect(index) }
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.padding(vertical = 10.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) AhianColors.TextPrimary else AhianColors.TextSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun BreathingDot() {
    val transition = rememberInfiniteTransition(label = "breath")
    val alpha by transition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathAlpha"
    )
    Box(
        modifier = Modifier
            .size(8.dp)
            .background(AhianColors.TextPrimary.copy(alpha = alpha), CircleShape)
    )
}

// ---------------------------------------------------------------------- Agent tab

@Composable
private fun AgentTab(vm: AhianViewModel, refresh: Int) {
    val context = LocalContext.current
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.logLine("PERMISSION", if (granted) "Microphone granted." else "Microphone denied.")
    }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.logLine("PERMISSION", if (granted) "Notifications granted." else "Notifications denied.")
    }

    val accessibilityOn = remember(refresh) { isAccessibilityEnabled(context) }
    val microphoneOn = remember(refresh) { hasMicrophone(context) }
    val notificationsOn = remember(refresh) { hasNotifications(context) }
    val batteryOn = remember(refresh) { hasBatteryExemption(context) }
    val overlayOn = remember(refresh) { AhianOverlayService.canDrawOverlays(context) }
    val allGranted = accessibilityOn && microphoneOn && notificationsOn && batteryOn && overlayOn

    var showPermissions by rememberSaveable { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var showHistory by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(8.dp))

        // Always-On Listening: one clean row with a quiet status dot.
        Surface(
            color = AhianColors.Surface,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, AhianColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Always-On Listening",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = AhianColors.TextPrimary
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(active = vm.isListening)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = when {
                                vm.isListening && vm.isRunning -> "Listening · working"
                                vm.isListening -> "Listening for \u201cHey Ahian\u201d"
                                else -> "Off"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = AhianColors.TextSecondary
                        )
                    }
                }
                Switch(
                    checked = vm.isListening,
                    onCheckedChange = { enabled ->
                        if (enabled && !microphoneOn) {
                            vm.logLine("PERMISSION", "Grant Microphone before you start listening.")
                            return@Switch
                        }
                        vm.changeListening(enabled)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = AhianColors.Background,
                        checkedTrackColor = AhianColors.Accent,
                        uncheckedThumbColor = AhianColors.TextSecondary,
                        uncheckedTrackColor = AhianColors.Input,
                        uncheckedBorderColor = AhianColors.Border
                    )
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Minimal command bar.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FlatField(
                value = vm.command,
                onValueChange = { vm.command = it },
                label = "Ask Ahian",
                placeholder = "Open Gemini",
                modifier = Modifier.weight(1f)
            )
            HoldToTalkButton(vm)
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { vm.runCommand() },
                enabled = !vm.isRunning && vm.command.isNotBlank(),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AhianColors.Accent,
                    contentColor = AhianColors.Background
                ),
                modifier = Modifier.weight(1f)
            ) { Text("Run") }

            OutlinedButton(
                onClick = { vm.stopAgent() },
                enabled = vm.isRunning,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AhianColors.Border),
                modifier = Modifier.weight(1f)
            ) { Text("Stop", color = AhianColors.TextPrimary) }
        }

        // Shows only after a pause, so the next tap continues the same task.
        if (vm.canContinue) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { vm.continueAgent() },
                enabled = !vm.isRunning,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AhianColors.Border),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Continue" }
            ) { Text("Continue", color = AhianColors.TextPrimary) }
        }

        AnimatedVisibility(visible = vm.isPushingToTalk) {
            Column(modifier = Modifier.animateContentSize()) {
                Text(
                    "Listening...",
                    style = MaterialTheme.typography.labelMedium,
                    color = AhianColors.Accent,
                    modifier = Modifier.padding(top = 8.dp)
                )
                if (vm.liveTranscript.isNotBlank()) {
                    Text(
                        text = vm.liveTranscript,
                        style = MaterialTheme.typography.bodySmall,
                        color = AhianColors.TextSecondary,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .animateContentSize()
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Setup: granted rows disappear, so the tab stays clean.
        if (allGranted && !showPermissions) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusDot(active = true)
                Spacer(Modifier.width(6.dp))
                Text(
                    "Permissions ready",
                    style = MaterialTheme.typography.labelSmall,
                    color = AhianColors.TextSecondary,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { showPermissions = true }) {
                    Text("Review", fontSize = 12.sp, color = AhianColors.TextSecondary)
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SectionTitle("Setup", modifier = Modifier.weight(1f))
                if (allGranted) {
                    TextButton(onClick = { showPermissions = false }) {
                        Text("Hide", fontSize = 12.sp, color = AhianColors.TextSecondary)
                    }
                }
            }
            if (showPermissions || !accessibilityOn) {
                PermissionRow(
                    label = "Accessibility",
                    granted = accessibilityOn,
                    actionText = if (accessibilityOn) "Open" else "Enable",
                    onAction = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure { vm.logLine("ERROR", "Cannot open accessibility settings: ${it.message}") }
                    }
                )
            }
            if (showPermissions || !microphoneOn) {
                PermissionRow(
                    label = "Microphone",
                    granted = microphoneOn,
                    actionText = if (microphoneOn) "Granted" else "Grant",
                    onAction = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                )
            }
            if (showPermissions || !notificationsOn) {
                PermissionRow(
                    label = "Notifications",
                    granted = notificationsOn,
                    actionText = if (notificationsOn) "Granted" else "Grant",
                    onAction = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                )
            }
            if (showPermissions || !batteryOn) {
                PermissionRow(
                    label = "Battery",
                    granted = batteryOn,
                    actionText = "Exempt",
                    onAction = { requestBatteryExemption(context, vm) }
                )
            }
            if (showPermissions || !overlayOn) {
                PermissionRow(
                    label = "Display over other apps",
                    granted = overlayOn,
                    actionText = if (overlayOn) "Allowed" else "Allow",
                    onAction = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure { vm.logLine("ERROR", "Cannot open overlay settings: ${it.message}") }
                    }
                )
            }
        }

        // Diagnostics: collapsed by default, exact voice state inside.
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(value = showDiagnostics) { showDiagnostics = !showDiagnostics },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Diagnostics",
                style = MaterialTheme.typography.labelMedium,
                color = AhianColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            Text(
                if (showDiagnostics) "\u2212" else "+",
                fontSize = 15.sp,
                color = AhianColors.TextSecondary
            )
        }
        AnimatedVisibility(visible = showDiagnostics) {
            Column(modifier = Modifier.animateContentSize()) {
                vm.diagnostics().forEach { (name, value) ->
                    Row(modifier = Modifier.padding(vertical = 1.dp)) {
                        Text(
                            name,
                            style = MaterialTheme.typography.labelSmall,
                            color = AhianColors.TextSecondary,
                            modifier = Modifier.width(126.dp)
                        )
                        Text(
                            value,
                            style = MaterialTheme.typography.labelSmall,
                            color = AhianColors.TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Row(
                    modifier = Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextButton(onClick = { vm.previewOverlay() }) {
                        Text("Preview overlay", fontSize = 12.sp, color = AhianColors.TextSecondary)
                    }
                    TextButton(onClick = { vm.clearLog() }) {
                        Text("Clear log", fontSize = 12.sp, color = AhianColors.TextSecondary)
                    }
                }
            }
        }

        // History: the last 10 commands with their exact speed. Collapsed by default.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(value = showHistory) { showHistory = !showHistory }
                .padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "History",
                style = MaterialTheme.typography.labelMedium,
                color = AhianColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            Text(
                if (vm.history.isEmpty()) "none" else "${vm.history.size}",
                style = MaterialTheme.typography.labelSmall,
                color = AhianColors.TextSecondary,
                modifier = Modifier.padding(end = 8.dp)
            )
            Text(
                if (showHistory) "\u2212" else "+",
                fontSize = 15.sp,
                color = AhianColors.TextSecondary
            )
        }
        AnimatedVisibility(visible = showHistory) {
            Column(modifier = Modifier.animateContentSize()) {
                if (vm.history.isEmpty()) {
                    Text(
                        "No commands yet. Run one to see its speed.",
                        style = MaterialTheme.typography.labelSmall,
                        color = AhianColors.TextSecondary,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
                vm.history.forEach { record ->
                    HistoryRow(record = record, onRerun = { vm.rerun(record) })
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            items(vm.logs) { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (line.contains("ERROR") || line.contains("blocked")) AhianColors.Danger
                    else AhianColors.TextSecondary
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun HistoryRow(record: CommandRecord, onRerun: () -> Unit) {
    Surface(
        color = AhianColors.Surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, AhianColors.Border),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    record.command,
                    style = MaterialTheme.typography.bodySmall,
                    color = AhianColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${record.durationMs} ms \u00b7 ${record.source}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AhianColors.TextSecondary
                )
            }
            TextButton(onClick = onRerun) {
                Text("Re-run", fontSize = 12.sp, color = AhianColors.TextPrimary)
            }
        }
    }
}

@Composable
private fun StatusDot(active: Boolean) {
    Box(
        modifier = Modifier
            .size(7.dp)
            .background(
                if (active) AhianColors.Accent else AhianColors.Border,
                CircleShape
            )
    )
}


@Composable
private fun HoldToTalkButton(vm: AhianViewModel) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (vm.isPushingToTalk) AhianColors.Accent else AhianColors.Input,
        border = BorderStroke(1.dp, AhianColors.Border),
        modifier = Modifier
            .height(56.dp)
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    vm.startPushToTalk()
                    // Release ends the listen window; the transcript still arrives.
                    tryAwaitRelease()
                    vm.stopPushToTalk()
                })
            }
    ) {
        Text(
            text = if (vm.isPushingToTalk) "Listening..." else "Talk",
            fontSize = 13.sp,
            color = if (vm.isPushingToTalk) AhianColors.Background else AhianColors.TextPrimary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp)
        )
    }
}

// ---------------------------------------------------------------------- Memory tab

@Composable
private fun MemoryTab(vm: AhianViewModel) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            "Ahian learns app aliases, nicknames and habits. These facts go into the system prompt before every cloud call.",
            style = MaterialTheme.typography.bodySmall,
            color = AhianColors.TextSecondary
        )
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FlatField(
                value = vm.newFactKey,
                onValueChange = { vm.newFactKey = it },
                label = "Key",
                placeholder = "Browser",
                modifier = Modifier.weight(1f)
            )
            FlatField(
                value = vm.newFactValue,
                onValueChange = { vm.newFactValue = it },
                label = "Value",
                placeholder = "Firefox",
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.addFact() },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AhianColors.Accent,
                    contentColor = AhianColors.Background
                )
            ) { Text("Remember") }
            OutlinedButton(
                onClick = { vm.refreshFacts() },
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AhianColors.Border)
            ) { Text("Refresh", color = AhianColors.TextPrimary) }
        }
        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = AhianColors.Border)
        Spacer(Modifier.height(10.dp))

        // Instant routines: local macros that cost no API call.
        Text(
            "Instant routines",
            style = MaterialTheme.typography.labelMedium,
            color = AhianColors.TextSecondary
        )
        Text(
            "A trigger phrase runs its actions on the phone in under 200 ms, with no cloud call. Separate the actions with commas.",
            style = MaterialTheme.typography.bodySmall,
            color = AhianColors.TextSecondary,
            modifier = Modifier.padding(top = 2.dp)
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FlatField(
                value = vm.newRoutineTrigger,
                onValueChange = { vm.newRoutineTrigger = it },
                label = "Trigger",
                placeholder = "night mode",
                modifier = Modifier.weight(1f)
            )
            FlatField(
                value = vm.newRoutineActions,
                onValueChange = { vm.newRoutineActions = it },
                label = "Actions",
                placeholder = "flashlight off, volume down, go home",
                modifier = Modifier.weight(1.4f)
            )
        }
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { vm.addRoutine() },
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = AhianColors.Accent,
                contentColor = AhianColors.Background
            )
        ) { Text("Save routine") }
        Spacer(Modifier.height(8.dp))
        vm.routines.forEach { routine ->
            Surface(
                color = AhianColors.Surface,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AhianColors.Border),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(routine.trigger, fontWeight = FontWeight.Medium, color = AhianColors.TextPrimary)
                        Text(
                            routine.actionsCsv,
                            style = MaterialTheme.typography.labelSmall,
                            color = AhianColors.TextSecondary
                        )
                    }
                    TextButton(onClick = { vm.deleteRoutine(routine.trigger) }) {
                        Text("Delete", color = AhianColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = AhianColors.Border)
        Spacer(Modifier.height(10.dp))

        if (vm.facts.isEmpty()) {
            Text(
                "No facts yet. Try key \"Browser\" and value \"Firefox\".",
                style = MaterialTheme.typography.bodyMedium,
                color = AhianColors.TextSecondary
            )
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(vm.facts, key = { it.key }) { fact: MemoryFact ->
                Surface(
                    color = AhianColors.Surface,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, AhianColors.Border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(fact.key, fontWeight = FontWeight.Medium, color = AhianColors.TextPrimary)
                            Text(
                                fact.value,
                                style = MaterialTheme.typography.bodySmall,
                                color = AhianColors.TextSecondary
                            )
                        }
                        TextButton(onClick = { vm.deleteFact(fact.key) }) {
                            Text("Delete", color = AhianColors.TextSecondary, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- BYOK tab

@Composable
private fun ByokTab(vm: AhianViewModel) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(10.dp))
        SectionTitle("Provider")
        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(LlmProvider.values().toList()) { provider ->
                FilterChip(
                    selected = vm.providerLabel == provider.label,
                    onClick = { vm.selectProvider(provider) },
                    label = { Text(provider.label, fontSize = 13.sp) },
                    shape = RoundedCornerShape(10.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = AhianColors.Input,
                        labelColor = AhianColors.TextSecondary,
                        selectedContainerColor = AhianColors.Accent,
                        selectedLabelColor = AhianColors.Background
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = vm.providerLabel == provider.label,
                        borderColor = AhianColors.Border,
                        selectedBorderColor = AhianColors.Accent
                    )
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        FlatField(
            value = vm.apiKey,
            onValueChange = { vm.apiKey = it },
            label = "API key",
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = if (vm.showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailing = {
                TextButton(onClick = { vm.showKey = !vm.showKey }) {
                    Text(if (vm.showKey) "Hide" else "Show", fontSize = 12.sp, color = AhianColors.TextSecondary)
                }
            }
        )
        Text(
            "Stored with EncryptedSharedPreferences (AES-256-GCM).",
            style = MaterialTheme.typography.labelSmall,
            color = AhianColors.TextSecondary,
            modifier = Modifier.padding(top = 4.dp)
        )

        Spacer(Modifier.height(10.dp))
        FlatField(
            value = vm.baseUrl,
            onValueChange = { vm.baseUrl = it },
            label = "Base URL",
            placeholder = "https://api.openai.com/v1",
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FlatField(
                value = vm.model,
                onValueChange = { vm.model = it },
                label = "Model name",
                placeholder = "gpt-4o-mini",
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = { vm.fetchModels() },
                enabled = !vm.fetchingModels,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AhianColors.Border),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Text(
                    if (vm.fetchingModels) "Fetching" else "Fetch models",
                    fontSize = 12.sp,
                    color = AhianColors.TextPrimary
                )
            }
        }
        if (vm.models.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { vm.showModelSheet = true }) {
                Text(
                    "${vm.models.size} models loaded. Choose one",
                    fontSize = 12.sp,
                    color = AhianColors.TextSecondary
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        FlatField(
            value = vm.mcpUrl,
            onValueChange = { vm.mcpUrl = it },
            label = "Remote MCP server URL (optional)",
            placeholder = "https://example.com/mcp",
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.saveConfig() },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AhianColors.Accent,
                    contentColor = AhianColors.Background
                )
            ) { Text("Save") }
            OutlinedButton(
                onClick = { vm.testConnection() },
                enabled = !vm.testing,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AhianColors.Border)
            ) {
                Text(
                    if (vm.testing) "Testing..." else "Test connection",
                    color = AhianColors.TextPrimary
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        SectionTitle("Steps per command")
        Text(
            "Ahian pauses at the limit. Tap Continue on the Agent tab to keep going.",
            style = MaterialTheme.typography.bodySmall,
            color = AhianColors.TextSecondary,
            modifier = Modifier.padding(top = 4.dp)
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VaultConfig.STEP_CHOICES.forEach { steps ->
                FilterChip(
                    selected = vm.maxSteps == steps,
                    onClick = { vm.chooseMaxSteps(steps) },
                    label = { Text("$steps", fontSize = 13.sp) },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.semantics { contentDescription = "Step limit $steps" },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = AhianColors.Input,
                        labelColor = AhianColors.TextSecondary,
                        selectedContainerColor = AhianColors.Accent,
                        selectedLabelColor = AhianColors.Background
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = vm.maxSteps == steps,
                        borderColor = AhianColors.Border,
                        selectedBorderColor = AhianColors.Accent
                    )
                )
            }
        }

        if (vm.configStatus.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Surface(
                color = AhianColors.Surface,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, AhianColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = vm.configStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = AhianColors.TextSecondary,
                    modifier = Modifier
                        .padding(12.dp)
                        .animateContentSize()
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = AhianColors.Border)
        Spacer(Modifier.height(10.dp))

        // Quiet toggle for the crisp tick when the cursor lands on a tap.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Cursor haptics",
                    style = MaterialTheme.typography.bodyMedium,
                    color = AhianColors.TextPrimary
                )
                Text(
                    "A short tick each time the pointer lands and taps.",
                    style = MaterialTheme.typography.labelSmall,
                    color = AhianColors.TextSecondary
                )
            }
            Switch(
                checked = vm.hapticsEnabled,
                onCheckedChange = { vm.setHaptics(it) },
                modifier = Modifier.semantics { contentDescription = "Cursor haptics" },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = AhianColors.Background,
                    checkedTrackColor = AhianColors.Accent,
                    uncheckedThumbColor = AhianColors.TextSecondary,
                    uncheckedTrackColor = AhianColors.Input,
                    uncheckedBorderColor = AhianColors.Border
                )
            )
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = AhianColors.Border)
        Spacer(Modifier.height(10.dp))
        SectionTitle("Offline voice models")
        Text(
            "Optional. Download once, then the wake word and the command run on the phone with no network and no Google speech beeps. Total about 70 MB.",
            style = MaterialTheme.typography.bodySmall,
            color = AhianColors.TextSecondary,
            modifier = Modifier.padding(top = 4.dp)
        )
        Spacer(Modifier.height(8.dp))
        vm.modelUi.forEach { model ->
            ModelRow(
                model = model,
                onDownload = { vm.downloadModel(model.id) },
                onDelete = { vm.deleteModel(model.id) }
            )
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = AhianColors.Border)
        Spacer(Modifier.height(10.dp))
        Text(
            "Gemini uses its OpenAI-compatible endpoint: ${LlmProvider.GEMINI.baseUrl}",
            style = MaterialTheme.typography.labelSmall,
            color = AhianColors.TextSecondary
        )
        Spacer(Modifier.height(24.dp))
    }
}

// ---------------------------------------------------------------------- model manager

@Composable
private fun ModelRow(model: ModelUi, onDownload: () -> Unit, onDelete: () -> Unit) {
    Surface(
        color = AhianColors.Surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, AhianColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        model.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = AhianColors.TextPrimary
                    )
                    Text(
                        text = when {
                            model.busy -> "Downloading ${(model.progress * 100).toInt()}%"
                            model.installed -> "Installed · ${model.onDisk}"
                            else -> "Not installed · about ${model.approxSizeMb} MB"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = AhianColors.TextSecondary
                    )
                }
                if (model.installed) {
                    TextButton(onClick = onDelete) {
                        Text("Delete", fontSize = 12.sp, color = AhianColors.TextSecondary)
                    }
                } else if (!model.busy) {
                    TextButton(onClick = onDownload) {
                        Text("Download", fontSize = 12.sp, color = AhianColors.TextPrimary)
                    }
                }
            }
            if (model.busy) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { model.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = AhianColors.Accent,
                    trackColor = AhianColors.Input
                )
            }
        }
    }
}

// ---------------------------------------------------------------------- building blocks

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = AhianColors.TextSecondary,
        modifier = modifier
    )
}

@Composable
private fun FlatField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = placeholder?.let { { Text(it, fontSize = 13.sp, color = AhianColors.TextSecondary) } },
        singleLine = true,
        visualTransformation = visualTransformation,
        trailingIcon = trailing,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = AhianColors.Input,
            unfocusedContainerColor = AhianColors.Input,
            focusedBorderColor = AhianColors.Accent.copy(alpha = 0.6f),
            unfocusedBorderColor = AhianColors.Border,
            focusedTextColor = AhianColors.TextPrimary,
            unfocusedTextColor = AhianColors.TextPrimary,
            focusedLabelColor = AhianColors.TextSecondary,
            unfocusedLabelColor = AhianColors.TextSecondary,
            cursorColor = AhianColors.Accent
        )
    )
}

@Composable
private fun PermissionRow(
    label: String,
    granted: Boolean,
    actionText: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = AhianColors.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = if (granted) "on" else "off",
            style = MaterialTheme.typography.labelSmall,
            color = AhianColors.TextSecondary,
            modifier = Modifier.padding(end = 10.dp)
        )
        TextButton(onClick = onAction) {
            Text(actionText, fontSize = 13.sp, color = AhianColors.TextPrimary)
        }
    }
}

// ---------------------------------------------------------------------- dialogs

@Composable
private fun ApprovalDialog(request: RiskRequest, onDecision: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onDecision(false) },
        containerColor = AhianColors.Surface,
        titleContentColor = AhianColors.TextPrimary,
        textContentColor = AhianColors.TextSecondary,
        shape = RoundedCornerShape(12.dp),
        title = { Text("Confirm high-risk action") },
        text = {
            Column {
                Text("Ahian wants to run: ${request.tool}", color = AhianColors.TextPrimary, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text("Reason: ${request.reason}", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    request.args.take(400),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onDecision(true) },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AhianColors.Accent,
                    contentColor = AhianColors.Background
                )
            ) { Text("Allow") }
        },
        dismissButton = {
            TextButton(onClick = { onDecision(false) }) {
                Text("Block", color = AhianColors.TextSecondary)
            }
        }
    )
}

// ---------------------------------------------------------------------- permission helpers

private fun isAccessibilityEnabled(context: Context): Boolean {
    if (AhianAccessibilityService.isConnected()) return true
    val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        ?: return false
    val enabled = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
    return enabled.any { info ->
        info.resolveInfo?.serviceInfo?.packageName == context.packageName
    }
}

private fun hasMicrophone(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun hasNotifications(context: Context): Boolean =
    NotificationManagerCompat.from(context).areNotificationsEnabled()

private fun hasBatteryExemption(context: Context): Boolean {
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestBatteryExemption(context: Context, vm: AhianViewModel) {
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    )
    try {
        context.startActivity(direct)
    } catch (t: Throwable) {
        vm.logLine("PERMISSION", "Direct request failed, opening battery settings.")
        runCatching {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.onFailure { vm.logLine("ERROR", "Cannot open battery settings: ${it.message}") }
    }
}
