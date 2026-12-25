package com.ahian.agent.ui.theme

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Restrained, monochrome Liquid Glass tokens. Deep obsidian canvas, translucent white
 * fills and a razor-thin specular edge. No gradients of colour, no glow.
 */
object Glass {
    val Canvas = Color(0xFF08080A)

    /** 6% white, the quiet card fill. */
    val Fill = Color(0x0FFFFFFF)

    /** 9% white, the raised fill. */
    val FillStrong = Color(0x17FFFFFF)

    /** Fallback fill when the user picks Matte Flat: #18181C at 72%. */
    val Matte = Color(0xB818181C)

    /** Sliding tab indicator behind the active tab. */
    val Indicator = Color(0x1FFFFFFF)

    val TextPrimary = Color(0xFFF4F4F5)
    val TextSecondary = Color(0xFFA1A1AA)
    val Divider = Color(0x14FFFFFF)

    /** Specular top-to-bottom edge: 22% white on the top edge, 5% on the bottom. */
    val EdgeTop = Color(0x38FFFFFF)
    val EdgeBottom = Color(0x0DFFFFFF)
}

/** True while the user has Liquid Glass selected. Read by every glass component. */
val LocalGlassEnabled = compositionLocalOf { true }

/** Supplies the glass switch to the whole tree and paints the ambient canvas. */
@Composable
fun AhianShell(glass: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalGlassEnabled provides glass, content = content)
}

/** Deep obsidian canvas plus two very soft neutral light pools for depth. */
@Composable
fun GlassBackground(content: @Composable BoxScope.() -> Unit) {
    val glass = LocalGlassEnabled.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (glass) Glass.Canvas else Color(0xFF0B0B0C))
    ) {
        if (glass) {
            AmbientPool(
                color = Color(0x0DFFFFFF),
                size = 460.dp,
                modifier = Modifier
                    .offset(x = (-150).dp, y = (-190).dp)
            )
            AmbientPool(
                color = Color(0x0A94A3B8),
                size = 520.dp,
                modifier = Modifier
                    .offset(x = 150.dp, y = 430.dp)
            )
        }
        content()
    }
}

/** One blurred light pool. Blur runs on API 31+, plain soft radial below. */
@Composable
private fun AmbientPool(color: Color, size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    renderEffect = RenderEffect
                        .createBlurEffect(110f, 110f, Shader.TileMode.CLAMP)
                        .asComposeRenderEffect()
                }
            }
            .background(Brush.radialGradient(listOf(color, Color.Transparent)))
    )
}

private fun edgeBrush(glass: Boolean): Brush =
    if (glass) Brush.verticalGradient(listOf(Glass.EdgeTop, Glass.EdgeBottom))
    else SolidColor(Glass.Divider)

/** Tactile press feedback: the surface sinks to 97% while a finger is down. */
@Composable
fun Modifier.pressScale(interaction: MutableInteractionSource): Modifier {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "press"
    )
    return this.scale(scale)
}

/** Frosted card with a 0.75dp specular edge. Matte flat fill when glass is off. */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(20.dp),
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val glass = LocalGlassEnabled.current
    val fill = if (glass) {
        Brush.verticalGradient(listOf(Glass.FillStrong, Glass.Fill))
    } else {
        SolidColor(Glass.Matte)
    }
    Column(
        modifier = modifier
            .clip(shape)
            .background(fill, shape)
            .border(BorderStroke(0.75.dp, edgeBrush(glass)), shape)
            .padding(contentPadding),
        content = content
    )
}

/** Small glass chip or secondary action. */
@Composable
fun GlassPill(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    contentDescription: String? = null
) {
    val glass = LocalGlassEnabled.current
    val interaction = remember { MutableInteractionSource() }
    val shape = CircleShape
    Box(
        modifier = modifier
            .pressScale(interaction)
            .clip(shape)
            .background(
                when {
                    !enabled -> SolidColor(Color(0x08FFFFFF))
                    active -> SolidColor(Color(0x24FFFFFF))
                    glass -> SolidColor(Glass.Fill)
                    else -> SolidColor(Color(0xFF1C1C1F))
                },
                shape
            )
            .border(BorderStroke(0.75.dp, edgeBrush(glass)), shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick
            )
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription }
            .padding(horizontal = 16.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = if (enabled) Glass.TextPrimary else Glass.TextSecondary
        )
    }
}

/** Glass action button. Round by default, for Run, Stop, Continue and Talk. */
@Composable
fun GlassButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false
) {
    val glass = LocalGlassEnabled.current
    val interaction = remember { MutableInteractionSource() }
    val shape = CircleShape
    Box(
        modifier = modifier
            .pressScale(interaction)
            .clip(shape)
            .background(
                when {
                    !enabled -> SolidColor(Color(0x08FFFFFF))
                    primary -> SolidColor(Glass.TextPrimary)
                    glass -> SolidColor(Glass.FillStrong)
                    else -> SolidColor(Color(0xFF202024))
                },
                shape
            )
            .border(BorderStroke(0.75.dp, edgeBrush(glass)), shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick
            )
            .padding(vertical = 13.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            color = when {
                !enabled -> Glass.TextSecondary
                primary -> Glass.Canvas
                else -> Glass.TextPrimary
            },
            textAlign = TextAlign.Center
        )
    }
}

/** Single-line glass text field. Shares the matte look when glass is off. */
@Composable
fun GlassInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    singleLine: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    trailing: (@Composable () -> Unit)? = null
) {
    val glass = LocalGlassEnabled.current
    val shape = RoundedCornerShape(16.dp)
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = placeholder?.let { { Text(it, fontSize = 13.sp, color = Glass.TextSecondary) } },
        singleLine = singleLine,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        trailingIcon = trailing,
        shape = shape,
        modifier = modifier,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = if (glass) Glass.Fill else Glass.Matte,
            unfocusedContainerColor = if (glass) Glass.Fill else Glass.Matte,
            focusedBorderColor = Color(0x40FFFFFF),
            unfocusedBorderColor = Glass.Divider,
            focusedTextColor = Glass.TextPrimary,
            unfocusedTextColor = Glass.TextPrimary,
            focusedLabelColor = Glass.TextSecondary,
            unfocusedLabelColor = Glass.TextSecondary,
            focusedPlaceholderColor = Glass.TextSecondary,
            unfocusedPlaceholderColor = Glass.TextSecondary,
            cursorColor = Glass.TextPrimary
        )
    )
}

/** One settings row: title, quiet subtitle, switch on the right. */
@Composable
fun GlassToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    contentDescription: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Glass.TextPrimary)
            Text(subtitle, fontSize = 11.sp, color = Glass.TextSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { this.contentDescription = contentDescription },
            colors = SwitchDefaults.colors(
                checkedThumbColor = Glass.Canvas,
                checkedTrackColor = Glass.TextPrimary,
                uncheckedThumbColor = Glass.TextSecondary,
                uncheckedTrackColor = Color(0x14FFFFFF),
                uncheckedBorderColor = Glass.Divider
            )
        )
    }
}

/** Section heading above a glass card. */
@Composable
fun GlassSection(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = Glass.TextSecondary,
        modifier = modifier.padding(start = 6.dp, bottom = 6.dp, top = 2.dp)
    )
}

/**
 * Floating glass bottom bar. Detached from the bottom edge, with a spring-driven
 * indicator pill that slides behind the active tab.
 */
@Composable
fun GlassBottomBar(labels: List<String>, current: Int, onSelect: (Int) -> Unit) {
    val glass = LocalGlassEnabled.current
    val shape = RoundedCornerShape(28.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .height(56.dp)
            .clip(shape)
            .background(if (glass) Glass.Fill else Glass.Matte, shape)
            .border(BorderStroke(0.75.dp, edgeBrush(glass)), shape)
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val slot = maxWidth / labels.size
            val indicatorOffset by animateDpAsState(
                targetValue = slot * current,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                ),
                label = "tabIndicator"
            )
            Box(
                modifier = Modifier
                    .offset(x = indicatorOffset)
                    .width(slot)
                    .fillMaxHeight()
                    .padding(5.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Glass.Indicator)
            )
            Row(modifier = Modifier.fillMaxSize()) {
                labels.forEachIndexed { index, label ->
                    val selected = current == index
                    val interaction = remember(label) { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .pressScale(interaction)
                            .clip(RoundedCornerShape(22.dp))
                            .clickable(
                                interactionSource = interaction,
                                indication = null
                            ) { onSelect(index) }
                            .semantics { contentDescription = label },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) Glass.TextPrimary else Glass.TextSecondary
                            )
                            Spacer(Modifier.height(2.dp))
                            Box(
                                modifier = Modifier
                                    .size(if (selected) 3.dp else 0.dp)
                                    .clip(CircleShape)
                                    .background(Glass.TextPrimary)
                                    .animateContentSize()
                            )
                        }
                    }
                }
            }
        }
    }
}
