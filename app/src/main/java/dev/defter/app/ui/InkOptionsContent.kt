package dev.defter.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.defter.app.DefterViewModel
import dev.defter.app.localization.AppLanguage
import dev.defter.app.localization.tr
import dev.defter.app.model.*
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun InkOptionsContent(
    model: DefterViewModel,
    tool: DrawingTool,
    close: () -> Unit,
    onColor: () -> Unit,
    onWidth: () -> Unit,
    onEraser: () -> Unit,
    onGeometry: () -> Unit
) {
    val context = LocalContext.current
    val actions = LocalEditorColorActions.current
    val erasing = tool == DrawingTool.ERASER
    val isHighlighter = tool == DrawingTool.HIGHLIGHTER
    val label = if (erasing && model.config.eraserMode == EraserMode.PARTIAL) tr("Kısmi silgi") else tool.label
    var paletteId by rememberSaveable { mutableStateOf(CuratedInkPalettes.first().id) }
    var favorites by remember { mutableStateOf(loadFavoriteInkColors(context)) }

    Text(label, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
    if (erasing) {
        Text(tr("Silme biçimi"), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((mode, text) in listOf(EraserMode.STROKE to tr("Çizginin tamamı"), EraserMode.PARTIAL to tr("Yalnız dokunulan bölüm"))) {
            ChoiceMenuItem(text, model.config.eraserMode == mode) { model.config = model.config.copy(eraserMode = mode) }
        }
        Text(tr("Silinecek içerik"), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((filter, text) in listOf(EraserFilter.ALL to tr("Tüm çizimler"), EraserFilter.PEN to tr("Yalnız kalem"), EraserFilter.HIGHLIGHTER to tr("Yalnız fosforlu"), EraserFilter.SHAPES to tr("Yalnız şekiller"))) {
            ChoiceMenuItem(text, model.config.eraserFilter == filter) { model.config = model.config.copy(eraserFilter = filter) }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            listOf(
                6f to tr("İnce"),
                14f to tr("Orta"),
                28f to tr("Kalın")
            ).forEach { (preset, presetLabel) ->
                val isSelected = kotlin.math.abs(model.config.width - preset) < 1.5f
                val ring = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                val dotSize = when (preset) { 6f -> 10.dp; 14f -> 16.dp; else -> 22.dp }
                Column(
                    Modifier.clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.RadioButton) { model.config = model.config.copy(width = preset) }
                        .semantics { this.selected = isSelected; contentDescription = presetLabel }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(Modifier.size(30.dp).border(2.dp, ring, CircleShape), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(dotSize).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f), CircleShape))
                    }
                    Text(presetLabel, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable {
                    val next = !model.config.eraserAutoReturn
                    model.config = model.config.copy(eraserAutoReturn = next)
                    actions?.onToggleEraserAutoReturn?.invoke(next)
                }
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(tr("Sildikten sonra önceki araca dön"), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Switch(
                checked = model.config.eraserAutoReturn,
                onCheckedChange = { next ->
                    model.config = model.config.copy(eraserAutoReturn = next)
                    actions?.onToggleEraserAutoReturn?.invoke(next)
                }
            )
        }
        if (actions != null) {
            DropdownMenuItem(
                text = { Text(tr("Filtreye göre çizimleri temizle"), color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Outlined.DeleteSweep, null, tint = MaterialTheme.colorScheme.error) },
                onClick = { close(); actions.onClearFiltered() }
            )
        }
    } else {
        val color = Color(model.config.color)
        val width = model.config.width.coerceIn(1f, 28f)
        Canvas(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp))
                .background(Color(model.page?.backgroundColor ?: 0xFFFFFEF9.toInt()))
                .semantics { contentDescription = tr("Çizgi önizlemesi") }
        ) {
            drawLine(
                if (isHighlighter) color.copy(alpha = .38f) else color,
                Offset(16.dp.toPx(), size.height / 2),
                Offset(size.width - 16.dp.toPx(), size.height / 2),
                width.dp.toPx(),
                StrokeCap.Round
            )
        }
        val widthPresets = if (isHighlighter) listOf(16f to tr("İnce"), 24f to tr("Orta"), 34f to tr("Kalın"))
        else listOf(2f to tr("İnce"), 3.5f to tr("Orta"), 7f to tr("Kalın"))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            widthPresets.forEachIndexed { index, (preset, presetLabel) ->
                val isSelected = kotlin.math.abs(model.config.width - preset) < 0.7f
                val dotSize = when (index) { 0 -> 7.dp; 1 -> 11.dp; else -> 16.dp }
                val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent
                Box(
                    Modifier.size(40.dp).clip(CircleShape)
                        .border(2.dp, borderColor, CircleShape)
                        .clickable(role = Role.RadioButton) { model.config = model.config.copy(width = preset) }
                        .semantics { this.selected = isSelected; contentDescription = presetLabel },
                    contentAlignment = Alignment.Center
                ) {
                    Box(Modifier.size(dotSize).background(Color(model.config.color), CircleShape))
                }
            }
        }
        if (isHighlighter) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable {
                        val next = !model.config.straightHighlighter
                        model.config = model.config.copy(straightHighlighter = next)
                        actions?.onToggleStraightHighlighter?.invoke(next)
                    }
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(tr("Düz satır vurgusu"), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = model.config.straightHighlighter,
                    onCheckedChange = { next ->
                        model.config = model.config.copy(straightHighlighter = next)
                        actions?.onToggleStraightHighlighter?.invoke(next)
                    }
                )
            }
        }
        ScrollHintRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), edgeColor = MaterialTheme.colorScheme.surfaceContainer) {
            CuratedInkPalettes.forEach { palette ->
                val isSelected = paletteId == palette.id
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                    modifier = Modifier.padding(horizontal = 2.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .selectable(selected = isSelected, role = Role.Tab) { paletteId = palette.id }
                ) {
                    Text(
                        tr(palette.labelKey),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }
        val activePalette = CuratedInkPalettes.firstOrNull { it.id == paletteId } ?: CuratedInkPalettes.first()
        activePalette.colors.chunked(4).forEach { colors ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                colors.forEach { value -> ColorDot(value, model.config.color == value, 24) { model.config = model.config.copy(color = value) } }
            }
        }
        Text(
            tr("Favori renkler"),
            Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        ScrollHintRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), edgeColor = MaterialTheme.colorScheme.surfaceContainer) {
            favorites.forEach { fav ->
                val ring = if (model.config.color == fav) MaterialTheme.colorScheme.primary else Color.Transparent
                Box(
                    Modifier.size(40.dp).clip(CircleShape)
                        .combinedClickable(
                            onClick = { model.config = model.config.copy(color = fav) },
                            onLongClick = {
                                val next = favorites.filterNot { it == fav }
                                favorites = next
                                saveFavoriteInkColors(context, next)
                            }
                        )
                        .semantics { contentDescription = tr("Favori renkler"); this.selected = model.config.color == fav },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier.size(28.dp).border(2.dp, ring, CircleShape).padding(3.dp)
                            .background(Color(fav), CircleShape)
                            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f), CircleShape)
                    )
                }
            }
            if (favorites.size < MaxFavoriteColors) {
                IconButton(
                    onClick = {
                        val currentColor = model.config.color or (0xFF shl 24)
                        if (currentColor !in favorites) {
                            val next = (favorites + currentColor).take(MaxFavoriteColors)
                            favorites = next
                            saveFavoriteInkColors(context, next)
                        }
                    },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(Icons.Outlined.Add, tr("Favoriye ekle"), Modifier.size(18.dp))
                }
            }
        }
        if (actions != null) {
            DropdownMenuItem(
                text = { Text(tr("Sayfadan renk al")) },
                leadingIcon = { Icon(Icons.Outlined.Colorize, null) },
                onClick = { close(); actions.onEyedropper() }
            )
        }
        DropdownMenuItem(
            text = { Text(tr("Özel renk")) },
            leadingIcon = { Icon(Icons.Outlined.Palette, null) },
            onClick = { close(); onColor() }
        )
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr(if (erasing) "Silgi boyutu" else "Kalınlık"), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            Text(String.format(Locale.forLanguageTag(AppLanguage.selectedTag), "%.1f", model.config.width), style = MaterialTheme.typography.labelMedium.tabular())
        }
        Slider(
            model.config.width.coerceIn(.8f, 40f),
            { model.config = model.config.copy(width = it) },
            valueRange = .8f..40f,
            modifier = Modifier.semantics { contentDescription = tr(if (erasing) "Silgi boyutu" else "Çizgi kalınlığı") }
        )
    }
    DropdownMenuItem(text = { Text(tr("Kalınlık ayarı")) }, leadingIcon = { Icon(Icons.Outlined.LineWeight, null) }, onClick = { close(); onWidth() })
    HorizontalDivider()
    DropdownMenuItem(text = { Text(tr("Silgi seçenekleri")) }, leadingIcon = { Icon(Icons.Outlined.AutoFixNormal, null) }, onClick = { close(); onEraser() })
    DropdownMenuItem(text = { Text(tr("Matematik araçları")) }, leadingIcon = { Icon(Icons.Outlined.SquareFoot, null) }, onClick = { close(); onGeometry() })
}

@Composable
private fun ChoiceMenuItem(label: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        onClick = onClick,
        modifier = Modifier.semantics { this.selected = selected },
        trailingIcon = { Icon(Icons.Outlined.Check, null, tint = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent) }
    )
}
