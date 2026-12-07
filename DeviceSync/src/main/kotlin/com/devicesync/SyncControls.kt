package com.devicesync

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun CheckRow(
    label: String,
    detail: String = "",
    checked: Boolean,
    enabled: Boolean = true,
    onToggle: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(vertical = 10.dp, horizontal = 10.dp),
    ) {
        Column(Modifier.align(Alignment.CenterStart).padding(end = 56.dp)) {
            Label(label, 14.sp, if (enabled) TEXT else MUTED, FontWeight.Medium)
            if (detail.isNotBlank()) {
                Label(detail, 12.sp, MUTED)
            }
        }
        ToggleSwitch(
            checked = checked,
            enabled = enabled,
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}

@Composable
internal fun ToggleSwitch(
    checked: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val trackBg = when {
        !enabled && checked -> DISABLED_BG
        !enabled -> Color(0xFF151C25)
        checked -> ACCENT
        else -> SURFACE_ALT
    }
    val trackBorder = when {
        checked && enabled -> ACCENT
        else -> BORDER
    }
    val thumbColor = when {
        !enabled -> DISABLED_TEXT
        checked -> ON_ACCENT
        else -> MUTED
    }
    Box(
        modifier
            .size(width = 44.dp, height = 24.dp)
            .clip(CircleShape)
            .background(trackBg)
            .border(1.dp, trackBorder, CircleShape)
            .padding(horizontal = 3.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(Modifier.size(18.dp).clip(CircleShape).background(thumbColor))
    }
}

@Composable
internal fun ActionCard(
    title: String,
    subtitle: String,
    badge: String? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE)
            .border(1.dp, BORDER, shape)
            .focusRing(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
    ) {
        if (badge != null) {
            StatusPill(badge, ACCENT, SURFACE_SELECTED)
            Spacer(Modifier.height(6.dp))
        }
        Label(title, 17.sp, TEXT, FontWeight.SemiBold)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Label(subtitle, 13.sp, MUTED)
        }
    }
}

@Composable
internal fun BigButton(
    text: String,
    primary: Boolean = true,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        !enabled -> DISABLED_BG
        primary -> ACCENT
        else -> SURFACE_ALT
    }
    val fg = when {
        !enabled -> DISABLED_TEXT
        primary -> ON_ACCENT
        else -> TEXT
    }
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(bg)
            .then(if (primary && enabled) Modifier else Modifier.border(1.dp, BORDER, shape))
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 15.sp, fg, FontWeight.SemiBold, TextAlign.Center)
    }
}

@Composable
internal fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = CircleShape
    Box(
        modifier
            .heightIn(min = 36.dp)
            .clip(shape)
            .background(SURFACE_ALT)
            .border(1.dp, BORDER, shape)
            .focusRing(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 13.sp, TEXT, FontWeight.SemiBold)
    }
}

@Composable
internal fun TextAction(
    text: String,
    color: Color = ACCENT,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .heightIn(min = 38.dp)
            .clip(shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 13.sp, if (enabled) color else DISABLED_TEXT, FontWeight.SemiBold)
    }
}

@Composable
internal fun StatusPill(text: String, color: Color, background: Color) {
    Box(
        Modifier
            .clip(CircleShape)
            .background(background)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        Label(text, 11.sp, color, FontWeight.SemiBold)
    }
}

@Composable
internal fun ProgressBarCard(fraction: Float, text: String) {
    SurfaceCard {
        Box(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
                .background(BORDER),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(ACCENT),
            )
        }
        if (text.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Label(text, 13.sp, TEXT, FontWeight.Medium)
        }
    }
}

@Composable
internal fun CodeField(
    value: String,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE)
            .border(if (focused) 3.dp else 1.dp, if (focused) FOCUS else BORDER, shape)
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            modifier = modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
            textStyle = TextStyle(
                color = TEXT,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                letterSpacing = 6.sp,
            ),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            cursorBrush = SolidColor(ACCENT),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (value.isEmpty()) {
                        Label("000000", 30.sp, Color(0xFF3E4B59), FontWeight.Bold)
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
internal fun TextInputField(
    value: String,
    placeholder: String,
    keyboardType: KeyboardType,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    password: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE_ALT)
            .border(if (focused) 2.5.dp else 1.dp, if (focused) FOCUS else BORDER, shape)
            .padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
            textStyle = TextStyle(color = TEXT, fontSize = 14.sp),
            visualTransformation = if (password) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            cursorBrush = SolidColor(ACCENT),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth()) {
                    if (value.isEmpty()) {
                        Label(placeholder, 14.sp, Color(0xFF4F5E6E))
                    }
                    inner()
                }
            },
        )
    }
}

