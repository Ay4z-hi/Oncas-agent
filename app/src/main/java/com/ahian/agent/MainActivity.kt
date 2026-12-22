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
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ahian.agent.access.AhianAccessibilityService
import com.ahian.agent.data.LlmProvider
import com.ahian.agent.data.MemoryFact
import com.ahian.agent.ui.AhianTheme
import com.ahian.agent.ui.AhianViewModel
import com.ahian.agent.ui.RiskRequest
import com.ahian.agent.voice.OnDeviceModelCatalog

class MainActivity : ComponentActivity() {

    private val viewModel: AhianViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AhianTheme {
                AhianApp(viewModel)
            }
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
            viewModel.runCommand(prompt)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AhianApp(vm: AhianViewModel) {
    var tab by rememberSaveable { mutableStateOf(0) }
    var refresh by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Ahian",
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                },
                actions = {
                    Text(
                        text = if (vm.isRunning) "working" else "idle",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 16.dp)
                    )
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Text("◆") },
                    label = { Text("Agent") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Text("◈") },
                    label = { Text("Memory") }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Text("◇") },
                    label = { Text("BYOK") }
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            when (tab) {
                0 -> AgentTab(vm, refresh)
                1 -> MemoryTab(vm)
                else -> ByokTab(vm)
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

// ---------------------------------------------------------------------- Agent tab

@Composable
private fun AgentTab(vm: AhianViewModel, refresh: Int) {
    val context = LocalContext.current
    val micLauncher = rememberPermissionLauncher { granted ->
        vm.logLine("PERMISSION", if (granted) "Microphone granted." else "Microphone denied.")
    }
    val notificationLauncher = rememberPermissionLauncher { granted ->
        vm.logLine("PERMISSION", if (granted) "Notifications granted." else "Notifications denied.")
    }

    val accessibilityOn = remember(refresh) { isAccessibilityEnabled(context) }
    val microphoneOn = remember(refresh) { hasMicrophone(context) }
    val notificationsOn = remember(refresh) { hasNotifications(context) }
    val batteryOn = remember(refresh) { hasBatteryExemption(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Text(
            text = "Permissions",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))

        PermissionRow(
            label = "Accessibility",
            granted = accessibilityOn,
            actionText = if (accessibilityOn) "Open" else "Enable",
            onAction = {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { vm.logLine("ERROR", "Cannot open accessibility settings: ${it.message}") }
            }
        )
        PermissionRow(
            label = "Microphone",
            granted = microphoneOn,
            actionText = if (microphoneOn) "Granted" else "Grant",
            onAction = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        )
        PermissionRow(
            label = "Notifications",
            granted = notificationsOn,
            actionText = if (notificationsOn) "Granted" else "Grant",
            onAction = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        )
        PermissionRow(
            label = "Battery",
            granted = batteryOn,
            actionText = if (batteryOn) "Exempt" else "Exempt",
            onAction = { requestBatteryExemption(context, vm) }
        )

        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Hey Ahian listening", style = MaterialTheme.typography.bodyMedium)
                Text(
                    OnDeviceModelCatalog.budgetSummary(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = vm.isListening,
                onCheckedChange = { enabled ->
                    if (enabled && !microphoneOn) {
                        vm.logLine("PERMISSION", "Grant Microphone before you start listening.")
                        return@Switch
                    }
                    vm.changeListening(enabled)
                }
            )
        }

        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = vm.command,
            onValueChange = { vm.command = it },
            label = { Text("Command for Ahian") },
            placeholder = { Text("Open Firefox and search for the weather") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 1,
            maxLines = 3
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { vm.runCommand() },
                enabled = !vm.isRunning && vm.command.isNotBlank(),
                modifier = Modifier.weight(1f)
            ) {
                Text("Run")
            }
            OutlinedButton(
                onClick = { vm.stopAgent() },
                enabled = vm.isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("Stop")
            }
            if (vm.logs.isNotEmpty()) {
                TextButton(onClick = { vm.clearLog() }) { Text("Clear") }
            }
        }

        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Live action log",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${vm.logs.size} lines",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(vm.logs) { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
private fun rememberPermissionLauncher(onResult: (Boolean) -> Unit) =
    androidx.activity.compose.rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted -> onResult(granted) }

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
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusChip(label = label, ok = granted)
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = onAction) { Text(actionText, fontSize = 13.sp) }
    }
}

@Composable
private fun StatusChip(label: String, ok: Boolean) {
    Surface(
        color = if (ok) Color(0xFF14532D) else Color(0xFF4C1D1D),
        contentColor = Color(0xFFE5E7EB),
        shape = RoundedCornerShape(50)
    ) {
        Text(
            text = "$label · ${if (ok) "on" else "off"}",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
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
        Text(
            text = "Ahian learns habits, app aliases and nicknames. These facts go into the system prompt before every cloud call.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = vm.newFactKey,
                onValueChange = { vm.newFactKey = it },
                label = { Text("Key") },
                placeholder = { Text("Browser") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            OutlinedTextField(
                value = vm.newFactValue,
                onValueChange = { vm.newFactValue = it },
                label = { Text("Value") },
                placeholder = { Text("Firefox") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.addFact() }) { Text("Remember") }
            OutlinedButton(onClick = { vm.refreshFacts() }) { Text("Refresh") }
        }
        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        Spacer(Modifier.height(8.dp))

        if (vm.facts.isEmpty()) {
            Text(
                text = "No facts yet. Try: Key \"Browser\", Value \"Firefox\".",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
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
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(fact.key, fontWeight = FontWeight.SemiBold)
                            Text(
                                fact.value,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { vm.deleteFact(fact.key) }) { Text("Delete") }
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
        Text("Provider", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(LlmProvider.values().toList()) { provider ->
                FilterChip(
                    selected = vm.providerLabel == provider.label,
                    onClick = { vm.selectProvider(provider) },
                    label = { Text(provider.label) }
                )
            }
        }
        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = vm.apiKey,
            onValueChange = { vm.apiKey = it },
            label = { Text("API key") },
            singleLine = true,
            visualTransformation = if (vm.showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(onClick = { vm.showKey = !vm.showKey }) {
                    Text(if (vm.showKey) "Hide" else "Show", fontSize = 12.sp)
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "Stored with EncryptedSharedPreferences (AES-256-GCM).",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = vm.baseUrl,
            onValueChange = { vm.baseUrl = it },
            label = { Text("Base URL") },
            placeholder = { Text("https://api.openai.com/v1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = vm.model,
            onValueChange = { vm.model = it },
            label = { Text("Model name") },
            placeholder = { Text("gpt-4o-mini") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = vm.mcpUrl,
            onValueChange = { vm.mcpUrl = it },
            label = { Text("Remote MCP server URL (optional)") },
            placeholder = { Text("https://example.com/mcp") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.saveConfig() }) { Text("Save") }
            OutlinedButton(onClick = { vm.testConnection() }, enabled = !vm.testing) {
                Text(if (vm.testing) "Testing..." else "Test Connection")
            }
        }
        Spacer(Modifier.height(8.dp))
        if (vm.configStatus.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = vm.configStatus,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(Modifier.height(8.dp))
        Text(
            "Gemini preset uses its OpenAI-compatible endpoint: " +
                LlmProvider.GEMINI.baseUrl,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
    }
}

// ---------------------------------------------------------------------- dialogs

@Composable
private fun ApprovalDialog(request: RiskRequest, onDecision: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onDecision(false) },
        title = { Text("Confirm high-risk action") },
        text = {
            Column {
                Text("Ahian wants to run: ${request.tool}", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text("Reason: ${request.reason}", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text(
                    request.args.take(400),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        },
        confirmButton = {
            Button(onClick = { onDecision(true) }) { Text("Allow") }
        },
        dismissButton = {
            TextButton(onClick = { onDecision(false) }) { Text("Block") }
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
