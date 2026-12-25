package dev.defter.app.ui

import android.content.Context
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.defter.app.localization.tr
import java.util.Locale

internal data class InkPalette(val id: String, val labelKey: String, val colors: List<Int>)

internal val CuratedInkPalettes: List<InkPalette> = listOf(
    InkPalette(
        id = "classic",
        labelKey = "Klasik",
        colors = listOf(
            0xFF24344B.toInt(), 0xFF356859.toInt(), 0xFF397AC6.toInt(), 0xFFC34E54.toInt(),
            0xFF9566B5.toInt(), 0xFFDF933C.toInt(), 0xFFF4CD4C.toInt(), 0xFF1C1C1E.toInt()
        )
    ),
    InkPalette(
        id = "pastel",
        labelKey = "Pastel",
        colors = listOf(
            0xFF8AB4F8.toInt(), 0xFF81C995.toInt(), 0xFFF28B82.toInt(), 0xFFFDD663.toInt(),
            0xFFC58AF9.toInt(), 0xFFFFB4A2.toInt(), 0xFF78D9EC.toInt(), 0xFFD2E3FC.toInt()
        )
    ),
    InkPalette(
        id = "dark_paper",
        labelKey = "Koyu kâğıt",
        colors = listOf(
            0xFFFFFFFF.toInt(), 0xFFF7E7CE.toInt(), 0xFF9BD4FF.toInt(), 0xFFA6E3A1.toInt(),
            0xFFF9E2AF.toInt(), 0xFFF38BA8.toInt(), 0xFFCBA6F7.toInt(), 0xFF94E2D5.toInt()
        )
    )
)

internal const val EditorPreferencesName = "editor_preferences"
private const val FavoriteColorsKey = "favorite_ink_colors"
internal const val EraserAutoReturnPrefKey = "eraser_auto_return"
internal const val HoldToShapePrefKey = "hold_to_shape"
internal const val StraightHighlighterPrefKey = "straight_highlighter"
internal const val MaxFavoriteColors = 6

internal data class EditorColorActions(
    val onEyedropper: () -> Unit,
    val onClearFiltered: () -> Unit,
    val onColorPicked: (Int) -> Unit = {},
    val onToggleStraightHighlighter: (Boolean) -> Unit = {},
    val onToggleEraserAutoReturn: (Boolean) -> Unit = {}
)

internal val LocalEditorColorActions = staticCompositionLocalOf<EditorColorActions?> { null }

internal fun loadFavoriteInkColors(context: Context): List<Int> {
    val raw = context.getSharedPreferences(EditorPreferencesName, Context.MODE_PRIVATE)
        .getString(FavoriteColorsKey, null)
        .orEmpty()
    if (raw.isBlank()) return emptyList()
    return raw.split(',')
        .mapNotNull { token -> token.trim().takeIf { it.matches(Regex("[0-9a-fA-F]{6}")) }?.toLong(16)?.let { (0xFF000000L or it).toInt() } }
        .distinct()
        .take(MaxFavoriteColors)
}

internal fun saveFavoriteInkColors(context: Context, colors: List<Int>) {
    val encoded = colors.distinct().take(MaxFavoriteColors)
        .joinToString(",") { String.format(Locale.ROOT, "%06X", it and 0xFFFFFF) }
    context.getSharedPreferences(EditorPreferencesName, Context.MODE_PRIVATE)
        .edit()
        .putString(FavoriteColorsKey, encoded)
        .apply()
}

internal fun saveEditorBooleanPref(context: Context, key: String, value: Boolean) {
    context.getSharedPreferences(EditorPreferencesName, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(key, value)
        .apply()
}

internal fun loadEditorBooleanPref(context: Context, key: String, default: Boolean): Boolean =
    context.getSharedPreferences(EditorPreferencesName, Context.MODE_PRIVATE)
        .getBoolean(key, default)

@Composable
internal fun HsvColorPickerDialog(
    initial: Int,
    paperColor: Int,
    strokeWidth: Float,
    isHighlighter: Boolean,
    onDismiss: () -> Unit,
    onColor: (Int) -> Unit
) {
    val initialHsv = remember(initial) {
        FloatArray(3).also { AndroidColor.colorToHSV(initial or (0xFF shl 24), it) }
    }
    var hue by rememberSaveable(initial) { mutableFloatStateOf(initialHsv[0]) }
    var sat by rememberSaveable(initial) { mutableFloatStateOf(initialHsv[1]) }
    var value by rememberSaveable(initial) { mutableFloatStateOf(initialHsv[2]) }
    var hex by rememberSaveable(initial) { mutableStateOf(String.format(Locale.ROOT, "%06X", initial and 0xFFFFFF)) }
    var paletteId by rememberSaveable { mutableStateOf(CuratedInkPalettes.first().id) }
    val selectedColor = remember(hue, sat, value) {
        AndroidColor.HSVToColor(floatArrayOf(hue.coerceIn(0f, 360f), sat.coerceIn(0f, 1f), value.coerceIn(0f, 1f)))
    }
    val hexValid = hex.matches(Regex("[0-9a-fA-F]{6}"))

    fun syncHexFromHsv(h: Float, s: Float, v: Float) {
        val c = AndroidColor.HSVToColor(floatArrayOf(h.coerceIn(0f, 360f), s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))
        hex = String.format(Locale.ROOT, "%06X", c and 0xFFFFFF)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Özel renk")) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(12.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                ) {
                    Box(Modifier.weight(1f).fillMaxHeight().background(Color(initial or (0xFF shl 24))))
                    Box(Modifier.weight(1f).fillMaxHeight().background(Color(selectedColor)))
                }

                Canvas(
                    Modifier.fillMaxWidth().height(38.dp).clip(RoundedCornerShape(10.dp))
                        .background(Color(paperColor))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                        .semantics { contentDescription = tr("Çizgi önizlemesi") }
                ) {
                    val c = Color(selectedColor)
                    drawLine(
                        color = if (isHighlighter) c.copy(alpha = 0.38f) else c,
                        start = Offset(20.dp.toPx(), size.height / 2f),
                        end = Offset(size.width - 20.dp.toPx(), size.height / 2f),
                        strokeWidth = strokeWidth.coerceIn(1f, 28f).dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                val satValDesc = tr("Doygunluk ve parlaklık")
                val pureHue = remember(hue) { AndroidColor.HSVToColor(floatArrayOf(hue.coerceIn(0f, 360f), 1f, 1f)) }
                Box(
                    Modifier.fillMaxWidth().height(172.dp).clip(RoundedCornerShape(14.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                        .semantics { contentDescription = satValDesc }
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                sat = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                value = (1f - offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                                syncHexFromHsv(hue, sat, value)
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                sat = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                                value = (1f - change.position.y / size.height.toFloat()).coerceIn(0f, 1f)
                                syncHexFromHsv(hue, sat, value)
                            }
                        }
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawRect(Brush.horizontalGradient(listOf(Color.White, Color(pureHue))))
                        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                        val cx = sat * size.width
                        val cy = (1f - value) * size.height
                        drawCircle(Color.Black.copy(alpha = 0.4f), radius = 10.dp.toPx(), center = Offset(cx, cy), style = Stroke(3.dp.toPx()))
                        drawCircle(Color.White, radius = 9.dp.toPx(), center = Offset(cx, cy), style = Stroke(2.dp.toPx()))
                    }
                }

                val hueDesc = tr("Ton")
                val rainbow = remember {
                    listOf(
                        Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red
                    )
                }
                Box(
                    Modifier.fillMaxWidth().height(28.dp).clip(CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                        .semantics { contentDescription = hueDesc }
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                hue = ((offset.x / size.width.toFloat()).coerceIn(0f, 1f)) * 360f
                                syncHexFromHsv(hue, sat, value)
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                hue = ((change.position.x / size.width.toFloat()).coerceIn(0f, 1f)) * 360f
                                syncHexFromHsv(hue, sat, value)
                            }
                        }
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawRect(Brush.horizontalGradient(rainbow))
                        val cx = (hue / 360f).coerceIn(0f, 1f) * size.width
                        drawCircle(Color.Black.copy(alpha = 0.4f), radius = 11.dp.toPx(), center = Offset(cx, size.height / 2f), style = Stroke(3.dp.toPx()))
                        drawCircle(Color.White, radius = 10.dp.toPx(), center = Offset(cx, size.height / 2f), style = Stroke(2.dp.toPx()))
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CuratedInkPalettes.forEach { palette ->
                        val isSelected = paletteId == palette.id
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            modifier = Modifier.weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(selected = isSelected, role = Role.Tab) { paletteId = palette.id }
                        ) {
                            Box(Modifier.padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    tr(palette.labelKey),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
                val activePalette = CuratedInkPalettes.firstOrNull { it.id == paletteId } ?: CuratedInkPalettes.first()
                activePalette.colors.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        row.forEach { swatch ->
                            val isSelected = (selectedColor and 0xFFFFFF) == (swatch and 0xFFFFFF)
                            Box(
                                Modifier.size(36.dp).clip(CircleShape)
                                    .border(2.dp, if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape)
                                    .clickable {
                                        val hsv = FloatArray(3)
                                        AndroidColor.colorToHSV(swatch or (0xFF shl 24), hsv)
                                        hue = hsv[0]; sat = hsv[1]; value = hsv[2]
                                        syncHexFromHsv(hue, sat, value)
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    Modifier.size(26.dp)
                                        .background(Color(swatch or (0xFF shl 24)), CircleShape)
                                        .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f), CircleShape)
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = hex,
                    onValueChange = { raw ->
                        val cleaned = raw.removePrefix("#").filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }.take(6).uppercase(Locale.ROOT)
                        hex = cleaned
                        if (cleaned.length == 6) {
                            val parsed = (0xFF000000L or cleaned.toLong(16)).toInt()
                            val hsv = FloatArray(3)
                            AndroidColor.colorToHSV(parsed, hsv)
                            hue = hsv[0]
                            sat = hsv[1]
                            value = hsv[2]
                        }
                    },
                    label = { Text(tr("HEX renk kodu")) },
                    prefix = { Text("#") },
                    singleLine = true,
                    isError = !hexValid,
                    supportingText = { Text(tr("Örneğin 356859 · 6 karakter")) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onColor(selectedColor or (0xFF shl 24)) },
                enabled = hexValid
            ) { Text(tr("Seç")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("Vazgeç")) }
        }
    )
}
