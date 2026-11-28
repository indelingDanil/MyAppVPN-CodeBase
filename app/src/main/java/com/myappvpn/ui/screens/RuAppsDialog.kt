package com.myappvpn.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.myappvpn.R
import com.myappvpn.ui.theme.*
import com.myappvpn.ui.viewmodel.AppInfo
import com.myappvpn.util.RussianApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Installed apps the "Российские приложения без VPN" toggle can route outside. Each has a
 * checkbox: ticked ([AppInfo.isExcluded]) = without VPN, unticked = stays in the VPN; [onToggle]
 * persists the choice. Browsers start unticked (Russian sites in them go direct via the Xray
 * RU-sites rule anyway).
 */
@Composable
fun RuAppsDialog(apps: List<AppInfo>?, onToggle: (String, Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AetherSurface,
        title = { Text(stringResource(R.string.ru_bypass_dialog_title), color = AetherTextPrimary) },
        text = {
            when {
                apps == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = AetherCyan)
                }
                apps.isEmpty() -> Text(
                    stringResource(R.string.ru_bypass_none_found),
                    color = AetherTextSecondary,
                    fontSize = 13.sp
                )
                else -> Column {
                    Text(
                        stringResource(R.string.ru_bypass_dialog_hint),
                        color = AetherTextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(apps, key = { it.packageName }) { app ->
                            RuAppRow(app, onCheckedChange = { onToggle(app.packageName, it) })
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ru_bypass_dialog_close), color = AetherCyan)
            }
        }
    )
}

@Composable
private fun RuAppRow(app: AppInfo, onCheckedChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(initialValue = null, app.packageName) {
        value = withContext(Dispatchers.IO) {
            try {
                context.packageManager.getApplicationIcon(app.packageName)
                    .toBitmap(96, 96).asImageBitmap()
            } catch (e: Exception) {
                null
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(32.dp)) {
            icon?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
        }
        Column(Modifier.weight(1f)) {
            Text(
                app.appName,
                color = AetherTextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                app.packageName,
                color = AetherTextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (RussianApps.isBrowser(app.packageName)) {
                Text(
                    stringResource(R.string.ru_bypass_browser_note),
                    color = AetherTextSecondary,
                    fontSize = 11.sp
                )
            }
        }
        Checkbox(
            checked = app.isExcluded,
            onCheckedChange = onCheckedChange,
            colors = CheckboxDefaults.colors(checkedColor = AetherCyan)
        )
    }
}
