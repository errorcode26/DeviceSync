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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Modern obsidian OLED & Android TV dark palette.
internal val BG = Color(0xFF090D12)
internal const val BG_INT = 0xFF090D12.toInt()
internal val SURFACE = Color(0xFF111822)
internal val SURFACE_ALT = Color(0xFF17202C)
internal val SURFACE_SELECTED = Color(0xFF172D47)
internal val BORDER = Color(0xFF223041)
internal val TEXT = Color(0xFFF2F7FC)
internal val MUTED = Color(0xFF8C9FB3)
internal val ACCENT = Color(0xFF4DA3FF)
internal val ON_ACCENT = Color(0xFF061422)
internal val OK = Color(0xFF4ED486)
internal val OK_BG = Color(0xFF11291E)
internal val WARN = Color(0xFFFFBF5E)
internal val WARN_BG = Color(0xFF2A2012)
internal val DANGER = Color(0xFFFF6B6B)
internal val DANGER_TEXT = Color(0xFFFFB4B4)
internal val DANGER_BG = Color(0xFF2B1519)
internal val PILL = Color(0xFF1C2735)
internal val DISABLED_BG = Color(0xFF19212B)
internal val DISABLED_TEXT = Color(0xFF607182)
internal val FOCUS = Color(0xFF9CD6FF)

/**
 * Draws a clear D-pad/keyboard focus ring around interactive controls for Android TV navigation.
 */
@Composable
internal fun Modifier.focusRing(shape: Shape): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, FOCUS, shape) else Modifier)
}

@Composable
internal fun Label(
    text: String,
    size: TextUnit,
    color: Color,
    weight: FontWeight = FontWeight.Normal,
    align: TextAlign = TextAlign.Start,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(
            color = color,
            fontSize = size,
            fontWeight = weight,
            textAlign = align,
            lineHeight = (size.value * 1.35f).sp,
        ),
    )
}

internal fun shorten(value: String, max: Int): String =
    if (value.length <= max) value else value.take(max - 1) + "…"
