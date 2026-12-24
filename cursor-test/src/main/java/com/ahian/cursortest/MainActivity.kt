package com.ahian.cursortest

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CursorTestTheme {
                CursorTestScreen()
            }
        }
    }
}

private const val STAGE_START = 0
private const val STAGE_TARGETS = 1
private const val STAGE_CODE = 2
private const val STAGE_BOOST = 3
private const val STAGE_SCROLL = 4
private const val STAGE_SCORE = 5

private const val FILLER_ROWS = 14

private fun seconds(ms: Long): String = String.format(Locale.US, "%.2fs", ms / 1000.0)

private fun grade(ms: Long): String = when {
    ms < 5_000L -> "S"
    ms < 10_000L -> "A"
    ms < 18_000L -> "B"
    else -> "C"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CursorTestScreen() {
    var stage by rememberSaveable { mutableIntStateOf(STAGE_START) }
    var taps by rememberSaveable { mutableIntStateOf(0) }
    var running by rememberSaveable { mutableStateOf(false) }
    var startMs by rememberSaveable { mutableLongStateOf(0L) }
    var elapsedMs by rememberSaveable { mutableLongStateOf(0L) }
    var finalMs by rememberSaveable { mutableLongStateOf(0L) }
    var unlocked by rememberSaveable { mutableIntStateOf(1) }
    var code by rememberSaveable { mutableStateOf("") }
    var boost by rememberSaveable { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf("") }

    // Live timer: starts with Start Test, freezes the instant Finish Test is tapped.
    LaunchedEffect(running) {
        while (running) {
            elapsedMs = SystemClock.elapsedRealtime() - startMs
            delay(30)
        }
    }

    Scaffold(
        containerColor = CursorTestColors.Background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CursorTestColors.Background,
                    titleContentColor = CursorTestColors.TextPrimary
                ),
                title = {
                    Column {
                        Text("Cursor Test", fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                        Text(
                            "Cursor benchmark",
                            style = MaterialTheme.typography.labelSmall,
                            color = CursorTestColors.TextSecondary
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = seconds(if (stage == STAGE_SCORE) finalMs else elapsedMs),
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        color = CursorTestColors.TextPrimary
                    )
                    Text(
                        "Elapsed time",
                        style = MaterialTheme.typography.labelSmall,
                        color = CursorTestColors.TextSecondary
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        "$taps",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        color = CursorTestColors.TextPrimary
                    )
                    Text(
                        "Taps",
                        style = MaterialTheme.typography.labelSmall,
                        color = CursorTestColors.TextSecondary
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = when (stage) {
                    STAGE_START -> "Stage 0 of 5 · Start the timer"
                    STAGE_TARGETS -> "Stage 1 of 5 · Tap targets"
                    STAGE_CODE -> "Stage 2 of 5 · Text input"
                    STAGE_BOOST -> "Stage 3 of 5 · Toggle and confirm"
                    STAGE_SCROLL -> "Stage 4 of 5 · Scroll hunt"
                    else -> "Stage 5 of 5 · Scorecard"
                },
                style = MaterialTheme.typography.labelMedium,
                color = CursorTestColors.TextSecondary
            )
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = CursorTestColors.Border)
            Spacer(Modifier.height(10.dp))

            if (message.isNotEmpty()) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = CursorTestColors.TextSecondary
                )
                Spacer(Modifier.height(8.dp))
            }

            Box(modifier = Modifier.fillMaxSize()) {
                when (stage) {
                    STAGE_START -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        FlatButton(
                            label = "Start Test",
                            enabled = true,
                            modifier = Modifier.semantics { contentDescription = "Start Test" }
                        ) {
                            taps += 1
                            message = ""
                            finalMs = 0L
                            elapsedMs = 0L
                            startMs = SystemClock.elapsedRealtime()
                            running = true
                            stage = STAGE_TARGETS
                        }
                    }

                    STAGE_TARGETS -> Box(modifier = Modifier.fillMaxSize()) {
                        // Three targets in three different corners, unlocked in sequence.
                        TargetButton(
                            index = 1,
                            unlocked = unlocked,
                            modifier = Modifier.align(Alignment.TopStart)
                        ) { unlocked = advanceTarget(unlocked) { stage = STAGE_CODE }; taps += 1 }
                        TargetButton(
                            index = 2,
                            unlocked = unlocked,
                            modifier = Modifier.align(Alignment.CenterEnd)
                        ) { unlocked = advanceTarget(unlocked) { stage = STAGE_CODE }; taps += 1 }
                        TargetButton(
                            index = 3,
                            unlocked = unlocked,
                            modifier = Modifier.align(Alignment.BottomCenter)
                        ) { unlocked = advanceTarget(unlocked) { stage = STAGE_CODE }; taps += 1 }
                    }

                    STAGE_CODE -> Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "Tap the field and type the code:",
                            style = MaterialTheme.typography.bodySmall,
                            color = CursorTestColors.TextSecondary
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it },
                            singleLine = true,
                            label = { Text("Type code", fontSize = 12.sp) },
                            placeholder = {
                                Text("ahian", fontSize = 13.sp, color = CursorTestColors.TextSecondary)
                            },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "Type code" },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = CursorTestColors.Input,
                                unfocusedContainerColor = CursorTestColors.Input,
                                focusedBorderColor = CursorTestColors.Accent,
                                unfocusedBorderColor = CursorTestColors.Border,
                                focusedTextColor = CursorTestColors.TextPrimary,
                                unfocusedTextColor = CursorTestColors.TextPrimary,
                                focusedLabelColor = CursorTestColors.TextSecondary,
                                unfocusedLabelColor = CursorTestColors.TextSecondary,
                                cursorColor = CursorTestColors.Accent
                            )
                        )
                        Spacer(Modifier.height(10.dp))
                        FlatButton(
                            label = "Verify",
                            enabled = true,
                            modifier = Modifier.semantics { contentDescription = "Verify" }
                        ) {
                            taps += 1
                            if (code.trim() == "ahian") {
                                message = ""
                                stage = STAGE_BOOST
                            } else {
                                message = "Wrong code. Type ahian and tap Verify."
                            }
                        }
                    }

                    STAGE_BOOST -> Column(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            color = CursorTestColors.Surface,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, CursorTestColors.Border),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "Enable Boost",
                                        fontSize = 14.sp,
                                        color = CursorTestColors.TextPrimary
                                    )
                                    Text(
                                        if (boost) "Boost on" else "Boost off",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = CursorTestColors.TextSecondary
                                    )
                                }
                                Switch(
                                    checked = boost,
                                    onCheckedChange = { on ->
                                        boost = on
                                        taps += 1
                                    },
                                    modifier = Modifier.semantics {
                                        contentDescription = "Enable Boost"
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = CursorTestColors.Background,
                                        checkedTrackColor = CursorTestColors.Accent,
                                        uncheckedThumbColor = CursorTestColors.TextSecondary,
                                        uncheckedTrackColor = CursorTestColors.Input,
                                        uncheckedBorderColor = CursorTestColors.Border
                                    )
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        FlatButton(
                            label = "Continue",
                            enabled = boost,
                            modifier = Modifier.semantics { contentDescription = "Continue" }
                        ) {
                            taps += 1
                            if (boost) {
                                message = ""
                                stage = STAGE_SCROLL
                            }
                        }
                        if (!boost) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Turn Enable Boost on to unlock Continue.",
                                style = MaterialTheme.typography.labelSmall,
                                color = CursorTestColors.TextSecondary
                            )
                        }
                    }

                    STAGE_SCROLL -> LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics { contentDescription = "Scroll hunt list" },
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items((1..FILLER_ROWS).toList()) { index ->
                            Surface(
                                color = CursorTestColors.Surface,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, CursorTestColors.Border),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "Row $index of $FILLER_ROWS",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CursorTestColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                )
                            }
                        }
                        item {
                            Spacer(Modifier.height(6.dp))
                            FlatButton(
                                label = "Finish Test",
                                enabled = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics { contentDescription = "Finish Test" }
                            ) {
                                taps += 1
                                running = false
                                finalMs = SystemClock.elapsedRealtime() - startMs
                                elapsedMs = finalMs
                                stage = STAGE_SCORE
                            }
                        }
                    }

                    else -> Scorecard(
                        totalMs = finalMs,
                        taps = taps,
                        onRunAgain = {
                            stage = STAGE_START
                            taps = 0
                            running = false
                            startMs = 0L
                            elapsedMs = 0L
                            finalMs = 0L
                            unlocked = 1
                            code = ""
                            boost = false
                            message = ""
                        }
                    )
                }
            }
        }
    }
}

/** Unlocks the next target and moves to the code stage after the third one. */
private fun advanceTarget(current: Int, done: () -> Unit): Int {
    if (current >= 3) {
        done()
        return 3
    }
    return current + 1
}

@Composable
private fun TargetButton(
    index: Int,
    unlocked: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    FlatButton(
        label = "Target $index",
        enabled = unlocked == index,
        modifier = modifier.semantics { contentDescription = "Target $index" },
        onClick = onClick
    )
}

@Composable
private fun Scorecard(totalMs: Long, taps: Int, onRunAgain: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Surface(
            color = CursorTestColors.Surface,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, CursorTestColors.Border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "Scorecard",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = CursorTestColors.TextPrimary
                )
                Spacer(Modifier.height(10.dp))
                ScoreRow("Total time", "$totalMs ms · ${seconds(totalMs)}")
                ScoreRow("Taps", "$taps")
                ScoreRow("Grade", grade(totalMs))
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Grade S under 5s · A under 10s · B under 18s · C 18s or more.",
            style = MaterialTheme.typography.labelSmall,
            color = CursorTestColors.TextSecondary
        )
        Spacer(Modifier.height(12.dp))
        FlatButton(
            label = "Run Again",
            enabled = true,
            modifier = Modifier.semantics { contentDescription = "Run Again" },
            onClick = onRunAgain
        )
    }
}

@Composable
private fun ScoreRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = CursorTestColors.TextSecondary,
            modifier = Modifier.width(110.dp)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = CursorTestColors.TextPrimary
        )
    }
}

@Composable
private fun FlatButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    if (enabled) {
        Button(
            onClick = onClick,
            shape = shape,
            colors = ButtonDefaults.buttonColors(
                containerColor = CursorTestColors.Accent,
                contentColor = CursorTestColors.Background
            ),
            modifier = modifier.height(48.dp)
        ) { Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = false,
            shape = shape,
            border = BorderStroke(1.dp, CursorTestColors.Border),
            modifier = modifier.height(48.dp)
        ) { Text(label, fontSize = 13.sp, color = CursorTestColors.TextSecondary) }
    }
}
