package com.ahian.agent.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ahian.agent.data.AppSettings
import com.ahian.agent.data.CursorSpeed
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.ui.theme.Glass
import com.ahian.agent.ui.theme.GlassButton
import com.ahian.agent.ui.theme.GlassCard
import com.ahian.agent.ui.theme.GlassPill
import com.ahian.agent.ui.theme.GlassSection
import com.ahian.agent.ui.theme.GlassToggleRow

/**
 * The Settings tab. Every switch here is saved at once through [AppSettings] or the
 * vault, so nothing needs a Save button.
 */
@Composable
fun SettingsScreen(
    vm: AhianViewModel,
    permissionStatus: List<Pair<String, Boolean>>,
    onOpenSystemSettings: () -> Unit,
    onPreviewCursor: () -> Unit
) {
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(4.dp))

        // ---------------------------------------------------------- Cursor & Overlay
        GlassSection("Cursor & Overlay")
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
        ) {
            GlassToggleRow(
                title = "Virtual cursor",
                subtitle = "Draw the pointer while Ahian works.",
                checked = vm.cursorEnabled,
                onCheckedChange = { vm.useCursor(it) },
                contentDescription = "Virtual cursor"
            )
            GlassToggleRow(
                title = "Curved path",
                subtitle = "A hand-like Bézier arc instead of a straight line.",
                checked = vm.curvedPath,
                onCheckedChange = { vm.useCurvedPath(it) },
                contentDescription = "Curved path"
            )
            GlassToggleRow(
                title = "ahian label",
                subtitle = "Small name above the pointer tip.",
                checked = vm.showLabel,
                onCheckedChange = { vm.useLabel(it) },
                contentDescription = "Cursor label"
            )
            GlassToggleRow(
                title = "Cursor haptics",
                subtitle = "One short tick when the pointer lands and taps.",
                checked = vm.hapticsEnabled,
                onCheckedChange = { vm.setHaptics(it) },
                contentDescription = "Cursor haptics"
            )
            Spacer(Modifier.height(6.dp))
            Text("Cursor speed", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Glass.TextPrimary)
            Text(
                "Fast snaps, Human eases like a hand.",
                fontSize = 11.sp,
                color = Glass.TextSecondary
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CursorSpeed.values().forEach { speed ->
                    GlassPill(
                        label = speed.label,
                        active = vm.cursorSpeed == speed,
                        onClick = { vm.chooseCursorSpeed(speed) },
                        contentDescription = "Cursor speed ${speed.label}"
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            GlassButton(
                label = "Preview Cursor & Ring",
                onClick = onPreviewCursor,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(Modifier.height(18.dp))

        // ---------------------------------------------------------- Agent Behaviour
        GlassSection("Agent Behaviour")
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text("Steps per command", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Glass.TextPrimary)
            Text(
                "At the limit Ahian pauses. Tap Continue on the Agent tab.",
                fontSize = 11.sp,
                color = Glass.TextSecondary
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VaultConfig.STEP_CHOICES.forEach { steps ->
                    GlassPill(
                        label = "$steps",
                        active = vm.maxSteps == steps,
                        onClick = { vm.chooseMaxSteps(steps) },
                        contentDescription = "Step limit $steps"
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            GlassToggleRow(
                title = "Instant spoken ack",
                subtitle = "A short voice line before the cloud reply.",
                checked = vm.instantAcks,
                onCheckedChange = { vm.useAcks(it) },
                contentDescription = "Instant spoken ack"
            )
            GlassToggleRow(
                title = "Safety confirmation",
                subtitle = "Ask before a high-risk tool call.",
                checked = vm.safetyConfirm,
                onCheckedChange = { vm.useSafetyConfirm(it) },
                contentDescription = "Safety confirmation"
            )
        }

        Spacer(Modifier.height(18.dp))

        // ---------------------------------------------------------- Voice & Offline
        GlassSection("Voice & Offline")
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
        ) {
            GlassToggleRow(
                title = "Wake word",
                subtitle = "Listen for \u201cHey Ahian\u201d in the background.",
                checked = vm.wakeWord,
                onCheckedChange = { vm.useWakeWord(it) },
                contentDescription = "Wake word"
            )
            Spacer(Modifier.height(8.dp))
            Text("Speech rate", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Glass.TextPrimary)
            Text(
                text = "${(vm.ttsRate * 100).toInt()}%",
                fontSize = 11.sp,
                color = Glass.TextSecondary,
                fontFamily = FontFamily.Monospace
            )
            Slider(
                value = vm.ttsRate,
                onValueChange = { vm.chooseTtsRate(it) },
                valueRange = AppSettings.MIN_TTS_RATE..AppSettings.MAX_TTS_RATE,
                colors = SliderDefaults.colors(
                    thumbColor = Glass.TextPrimary,
                    activeTrackColor = Glass.TextPrimary,
                    inactiveTrackColor = Glass.Divider
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(32.dp)
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Offline voice models",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = Glass.TextPrimary
            )
            Text(
                "Download once, then the wake word and the command run on the phone. About 70 MB.",
                fontSize = 11.sp,
                color = Glass.TextSecondary
            )
            Spacer(Modifier.height(8.dp))
            vm.modelUi.forEach { model ->
                OfflineModelRow(
                    model = model,
                    onDownload = { vm.downloadModel(model.id) },
                    onDelete = { vm.deleteModel(model.id) }
                )
                Spacer(Modifier.height(8.dp))
            }
        }

        Spacer(Modifier.height(18.dp))

        // ---------------------------------------------------------- Appearance
        GlassSection("Appearance")
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Text("Surface", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Glass.TextPrimary)
            Text(
                "Liquid Glass refracts the canvas. Matte Flat is plain and sharp.",
                fontSize = 11.sp,
                color = Glass.TextSecondary
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassPill(
                    label = "Glass",
                    active = vm.glassEnabled,
                    onClick = { vm.useGlass(true) },
                    contentDescription = "Glass surface"
                )
                GlassPill(
                    label = "Matte Flat",
                    active = !vm.glassEnabled,
                    onClick = { vm.useGlass(false) },
                    contentDescription = "Matte Flat surface"
                )
            }
        }

        Spacer(Modifier.height(18.dp))

        // ---------------------------------------------------------- System
        GlassSection("System")
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Text("Quick Settings tile", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Glass.TextPrimary)
            Text(
                "Add the Ahian tile from the Quick Settings edit screen to start listening in one tap.",
                fontSize = 11.sp,
                color = Glass.TextSecondary
            )
            Spacer(Modifier.height(10.dp))
            permissionStatus.forEach { (name, granted) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        name,
                        fontSize = 13.sp,
                        color = Glass.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        if (granted) "on" else "off",
                        fontSize = 11.sp,
                        color = Glass.TextSecondary,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(Modifier.width(10.dp))
                    TextButton(onClick = onOpenSystemSettings) {
                        Text("Open", fontSize = 12.sp, color = Glass.TextSecondary)
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showDiagnostics = !showDiagnostics },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Diagnostics",
                    fontSize = 13.sp,
                    color = Glass.TextSecondary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    if (showDiagnostics) "\u2212" else "+",
                    fontSize = 15.sp,
                    color = Glass.TextSecondary
                )
            }
            AnimatedVisibility(visible = showDiagnostics) {
                Column(modifier = Modifier.animateContentSize()) {
                    vm.diagnostics().forEach { (name, value) ->
                        Row(modifier = Modifier.padding(vertical = 1.dp)) {
                            Text(
                                name,
                                fontSize = 11.sp,
                                color = Glass.TextSecondary,
                                modifier = Modifier.width(130.dp)
                            )
                            Text(
                                value,
                                fontSize = 11.sp,
                                color = Glass.TextPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onPreviewCursor) {
                            Text("Preview overlay", fontSize = 12.sp, color = Glass.TextSecondary)
                        }
                        TextButton(onClick = { vm.clearLog() }) {
                            Text("Clear log", fontSize = 12.sp, color = Glass.TextSecondary)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(28.dp))
    }
}

/** One offline model with its real size and a thin progress bar. */
@Composable
private fun OfflineModelRow(model: ModelUi, onDownload: () -> Unit, onDelete: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(model.label, fontSize = 13.sp, color = Glass.TextPrimary)
                Text(
                    text = when {
                        model.busy -> "Downloading ${(model.progress * 100).toInt()}%"
                        model.installed -> "Installed \u00b7 ${model.onDisk}"
                        else -> "Not installed \u00b7 about ${model.approxSizeMb} MB"
                    },
                    fontSize = 11.sp,
                    color = Glass.TextSecondary,
                    fontFamily = FontFamily.Monospace
                )
            }
            when {
                model.installed -> TextButton(onClick = onDelete) {
                    Text("Delete", fontSize = 12.sp, color = Glass.TextSecondary)
                }
                !model.busy -> TextButton(onClick = onDownload) {
                    Text("Download", fontSize = 12.sp, color = Glass.TextPrimary)
                }
            }
        }
        if (model.busy) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(Glass.Divider)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(model.progress.coerceIn(0f, 1f))
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Glass.TextPrimary)
                )
            }
        }
    }
}
