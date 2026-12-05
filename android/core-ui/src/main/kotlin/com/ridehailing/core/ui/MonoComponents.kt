package com.ridehailing.core.ui

import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.requiredSize

/**
 * Mono component kit (ux-overhaul): the reusable pieces every screen is built from
 * (board-13 "Components" column + boards 02-12). All colors come from MaterialTheme's
 * mono scheme; no accent hues anywhere; status = label + weight + icon.
 */

enum class MonoButtonVariant { PRIMARY, SECONDARY, SOS }

@Composable
fun MonoButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: MonoButtonVariant = MonoButtonVariant.PRIMARY,
    enabled: Boolean = true,
    leading: ImageVector? = null,
    testTag: String? = null,
) {
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(Mono.Radius.button.dp)
    val bg = when (variant) {
        MonoButtonVariant.PRIMARY -> MaterialTheme.colorScheme.primary
        MonoButtonVariant.SECONDARY -> MaterialTheme.colorScheme.surface
        MonoButtonVariant.SOS -> MaterialTheme.colorScheme.surfaceVariant
    }
    val fg = when (variant) {
        MonoButtonVariant.PRIMARY -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurface
    }
    val border = if (variant == MonoButtonVariant.SECONDARY) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape) else Modifier
    Surface(
        shape = shape,
        color = bg,
        contentColor = fg,
        shadowElevation = if (variant == MonoButtonVariant.PRIMARY) 6.dp else 0.dp,
        modifier = modifier
            .then(border)
            .heightIn(min = Mono.Target.min.dp)
            .clip(shape)
            .clickable(enabled = enabled) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            }
            .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Mono.Spacing.lg.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leading != null) {
                Icon(leading, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(Mono.Spacing.sm.dp))
            }
            Text(
                text,
                style = MonoBodyStrong,
                color = if (enabled) LocalContentColor.current else LocalContentColor.current.copy(alpha = 0.45f),
            )
        }
    }
}

@Composable
fun MonoChip(
    text: String,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    val shape = RoundedCornerShape(Mono.Radius.chip.dp)
    Surface(
        shape = shape,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 2.dp,
        modifier = modifier
            .clip(shape)
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
    ) {
        Text(
            text,
            style = MonoBodyStrong,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            maxLines = 1,
        )
    }
}

@Composable
fun StatusChip(text: String, modifier: Modifier = Modifier, leading: ImageVector? = null) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (leading != null) Icon(leading, contentDescription = null, modifier = Modifier.size(13.dp))
            Text(text, style = MonoCaption, fontWeight = FontWeight.W700, maxLines = 1)
        }
    }
}

@Composable
fun SearchPill(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trailing: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
    readOnly: Boolean = false,
    onClick: (() -> Unit)? = null,
    testTag: String? = null,
    focusRequester: androidx.compose.ui.focus.FocusRequester? = null,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 8.dp,
        modifier = modifier
            .heightIn(min = 52.dp)
            .then(if (onClick != null && readOnly) Modifier.clickable { onClick() } else Modifier)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            androidx.compose.foundation.text.BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                enabled = enabled,
                readOnly = readOnly,
                singleLine = true,
                textStyle = MonoBody.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = Brush.verticalGradient(listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.primary)),
                // Tag ON the field node itself: merging boundaries do not absorb each
                // other, so a wrapper-level tag can never expose RequestFocus to the
                // test (run 47122583005 round-5 lesson).
                modifier = Modifier.weight(1f).then(
                    if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier,
                ).then(
                    if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier,
                ),
                decorationBox = { inner ->
                    Box {
                        if (query.isEmpty()) {
                            Text(placeholder, style = MonoBody, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        inner()
                    }
                },
            )
            if (trailing != null) {
                Spacer(Modifier.width(8.dp))
                Row(content = trailing)
            }
        }
    }
}

/** Bottom-sheet surface: 32dp top radius + handle (board rule), used as the card host on map screens. */
@Composable
fun MonoSheet(
    modifier: Modifier = Modifier,
    handle: Boolean = true,
    peekLabel: String? = null,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    // Board-01 motion spec ("spring sheets"): the sheet DRAGS DOWN to a peek bar and
    // springs back up on tap. Starts expanded (nothing changes for existing callers and
    // the instrumented tests, which assert sheet content directly).
    var expanded by rememberSaveable { mutableStateOf(true) }
    var sheetHeight by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    val peekPx = with(density) { Mono.Sheet.peek.dp.toPx() }
    val targetOffset = if (expanded) 0f else (sheetHeight - peekPx).coerceAtLeast(0f)
    val animOffset by animateFloatAsState(
        targetValue = targetOffset,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "sheet-offset",
    )
    var dragAccum by remember { mutableStateOf(0f) }
    Surface(
        shape = RoundedCornerShape(topStart = Mono.Radius.sheet.dp, topEnd = Mono.Radius.sheet.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 18.dp,
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { translationY = animOffset },
    ) {
        Column(
            Modifier
                .padding(bottom = Mono.Spacing.sm.dp)
                .onSizeChanged { sheetHeight = it.height },
        ) {
            if (handle) {
                // Full-width drag strip wrapping the visual bar (48dp+ touch target,
                // board-13): drag down peeks, drag up or tap (while peeked) expands.
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = Mono.Target.min.dp)
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = { dragAccum = 0f },
                                onVerticalDrag = { change, dy ->
                                    dragAccum += dy
                                    change.consume()
                                },
                                onDragEnd = {
                                    if (dragAccum > 60f) expanded = false
                                    else if (dragAccum < -60f) expanded = true
                                },
                            )
                        }
                        .pointerInput(expanded) {
                            detectTapGestures {
                                if (!expanded) expanded = true
                            }
                        },
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(
                        Modifier
                            .padding(top = 10.dp, bottom = 6.dp)
                            .size(width = 44.dp, height = 5.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                }
            }
            if (!expanded && peekLabel != null) {
                Text(
                    text = peekLabel,
                    style = MonoBodyStrong,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                )
            }
            content()
        }
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        style = MonoSectionLabel,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 2.dp),
    )
}

/** The permanent estimate disclaimer — rendered by every price-bearing surface (board-05/13). */
@Composable
fun PermanentPriceNote(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.mono_price_note),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

@Composable
fun MonoBanner(text: String, modifier: Modifier = Modifier, leading: ImageVector? = null, testTag: String? = null) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier
            .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leading != null) Icon(leading, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(text, style = MonoCaption, fontWeight = FontWeight.W700)
        }
    }
}

/** Shimmer placeholder; goes static when the system animator scale is 0 (reduce-motion). */
@Composable
fun SkeletonBox(modifier: Modifier = Modifier, radius: Int = Mono.Radius.control) {
    val shape = RoundedCornerShape(radius.dp)
    if (rememberReducedMotion().value) {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant, shape))
        return
    }
    val transition = rememberInfiniteTransition(label = "skeleton")
    val shift by transition.animateFloat(
        initialValue = -1f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "skeleton-shift",
    )
    val base = MaterialTheme.colorScheme.surfaceVariant
    val hi = MaterialTheme.colorScheme.surface
    Box(
        modifier.background(
            Brush.linearGradient(
                0f to base,
                0.5f to hi.copy(alpha = 0.55f),
                1f to base,
                start = androidx.compose.ui.geometry.Offset(shift * 300f, shift * 300f),
                end = androidx.compose.ui.geometry.Offset(shift * 300f + 300f, shift * 300f + 300f),
            ),
            shape,
        ),
    )
}

@Composable
fun rememberReducedMotion(): State<Boolean> {
    val context = LocalContext.current
    return remember {
        val scale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        mutableStateOf(scale == 0f)
    }
}

@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    trailing: String? = null,
    showChevron: Boolean = false,
    onClick: (() -> Unit)? = null,
    testTag: String? = null,
) {
    val shape = RoundedCornerShape(Mono.Radius.control.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = Mono.Target.min.dp)
            .then(if (onClick != null) Modifier.clip(shape).clickable { onClick() } else Modifier)
            .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier)
            .padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(42.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MonoBodyStrong, maxLines = 1)
            if (subtitle != null) {
                Text(subtitle, style = MonoCaption, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        if (trailing != null) {
            Text(trailing, style = MonoBodyStrong)
        }
        if (showChevron) {
            Icon(
                MonoIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
fun ToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    testTag: String? = null,
) {
    val haptics = LocalHapticFeedback.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = Mono.Target.min.dp)
            .padding(horizontal = 2.dp, vertical = 4.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MonoBodyStrong)
            if (subtitle != null) {
                Text(subtitle, style = MonoCaption, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onCheckedChange(it)
            },
            colors = SwitchDefaults.colors(
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                uncheckedThumbColor = MaterialTheme.colorScheme.surface,
                uncheckedBorderColor = MaterialTheme.colorScheme.outline,
            ),
            modifier = Modifier
                .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
        )
    }
}

@Composable
fun MonoAvatar(initial: String, size: Dp = 48.dp, modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        modifier = modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                initial.take(1).uppercase(),
                style = MonoBodyStrong,
                fontSize = (size.value * 0.36f).sp,
            )
        }
    }
}

@Composable
fun RatingRow(
    stars: Int,
    modifier: Modifier = Modifier,
    maxStars: Int = 5,
    starSize: Dp = 22.dp,
    onStar: ((Int) -> Unit)? = null,
    contentDescription: String? = null,
    testTag: String? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier
            .then(if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier)
            .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
    ) {
        for (i in 1..maxStars) {
            val filled = i <= stars
            Icon(
                Icons.Filled.Star,
                contentDescription = null,
                tint = if (filled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier
                    .size(starSize)
                    .then(
                        if (onStar != null) {
                            Modifier.clickable { onStar(i) }
                        } else {
                            Modifier
                        },
                    ),
            )
        }
    }
}

/** 48dp circular map control (layers, locate) — white surface, 1dp line border, soft shadow (board-02). */
@Composable
fun CircleMapButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 6.dp,
        modifier = modifier
            .requiredSize(Mono.Target.min.dp)
            .clip(CircleShape)
            .clickable { onClick() }
            .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(20.dp))
        }
    }
}

/** White card, 20dp radius, 1dp line border, soft shadow — the standard content container. */
@Composable
fun MonoCard(
    modifier: Modifier = Modifier,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(Mono.Radius.card.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
        shadowElevation = 4.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(Mono.Spacing.lg.dp), content = content)
    }
}

/**
 * Board-08 Account row: title + optional trailing value + chevron; tapping toggles an
 * inline expansion that hosts the section's real content (the settings cards became
 * rows). The row keeps the 48dp+ touch floor; the chevron rotates 180° when open.
 */
@Composable
fun ExpandableSection(
    title: String,
    modifier: Modifier = Modifier,
    trailing: String? = null,
    testTag: String? = null,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(Mono.Radius.card.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = Mono.Target.min.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = Mono.Spacing.lg.dp, vertical = 10.dp)
                    .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
            ) {
                Text(title, style = MonoBodyStrong, modifier = Modifier.weight(1f))
                if (trailing != null) {
                    Text(
                        trailing,
                        style = MonoBody,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Icon(
                    MonoIcons.ChevronDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp).let {
                        if (expanded) it.rotate(180f) else it
                    },
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier.padding(
                        start = Mono.Spacing.lg.dp,
                        end = Mono.Spacing.lg.dp,
                        bottom = Mono.Spacing.lg.dp,
                    ),
                    content = content,
                )
            }
        }
    }
}

/** Mono text input: white surface, 18dp radius, black 2dp border when focused (board-01). */
@Composable
fun MonoInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    enabled: Boolean = true,
    isError: Boolean = false,
    keyboardOptions: androidx.compose.foundation.text.KeyboardOptions =
        androidx.compose.foundation.text.KeyboardOptions.Default,
    testTag: String? = null,
) {
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        enabled = enabled,
        isError = isError,
        label = { Text(label, style = MonoBody, fontWeight = FontWeight.W700) },
        visualTransformation = if (password) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = keyboardOptions,
        shape = RoundedCornerShape(Mono.Radius.button.dp),
        textStyle = MonoBody.copy(color = MaterialTheme.colorScheme.onSurface),
        colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
            focusedBorderColor = MaterialTheme.colorScheme.primary,
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            focusedContainerColor = MaterialTheme.colorScheme.surface,
            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
            cursorColor = MaterialTheme.colorScheme.primary,
            focusedLabelColor = MaterialTheme.colorScheme.primary,
            unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = Mono.Target.min.dp)
            .then(if (testTag != null) Modifier.semantics { this.testTag = testTag } else Modifier),
    )
}
