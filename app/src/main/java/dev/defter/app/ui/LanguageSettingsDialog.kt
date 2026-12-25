package dev.defter.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.defter.app.localization.AppLanguage
import dev.defter.app.localization.tr

@Composable
fun LanguageSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var selected by rememberSaveable { mutableStateOf(AppLanguage.tag(context)) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(tr("Uygulama dili")) }, text = {
        Column {
            listOf("en" to "English", "tr" to "Türkçe").forEach { (tag, name) ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected = selected == tag, role = Role.RadioButton, onClick = { selected = tag }),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = selected == tag, onClick = null)
                    Text(name, Modifier.padding(start = 8.dp))
                }
            }
        }
    }, confirmButton = { TextButton(onClick = {
        val changed = AppLanguage.tag(context) != selected
        AppLanguage.set(context, selected)
        onDismiss()
        if (changed) context.findActivity()?.recreate()
    }) { Text(tr("Uygula")) } }, dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Vazgeç")) } })
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
