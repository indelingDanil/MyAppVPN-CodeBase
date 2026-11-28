package com.myappvpn.ui.components

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.myappvpn.R
import com.myappvpn.ui.theme.AetherCyan
import com.myappvpn.ui.theme.AetherSurface
import com.myappvpn.ui.theme.AetherTextPrimary
import com.myappvpn.ui.theme.AetherTextSecondary
import com.myappvpn.ui.viewmodel.DevReportViewModel

/** Shows the finished developer report (if any) with Copy / Share — host once per screen. */
@Composable
fun DevReportDialogHost(viewModel: DevReportViewModel = hiltViewModel()) {
    val report by viewModel.report.collectAsStateWithLifecycle()
    report?.let { DevReportDialog(report = it, onDismiss = { viewModel.dismiss() }) }
}

/** Compact "No internet? Report for the developer" link for Home (shown while connected). */
@Composable
fun DevReportHomeButton(modifier: Modifier = Modifier, viewModel: DevReportViewModel = hiltViewModel()) {
    val running by viewModel.running.collectAsStateWithLifecycle()
    TextButton(
        onClick = { viewModel.run() },
        enabled = !running,
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        if (running) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AetherCyan)
                Text(stringResource(R.string.dev_report_running), color = AetherTextSecondary, fontSize = 12.sp)
            }
        } else {
            Text(stringResource(R.string.dev_report_home_button), color = AetherTextSecondary, fontSize = 12.sp)
        }
    }
}

@Composable
fun DevReportDialog(report: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val copiedMsg = stringResource(R.string.openflux_diag_copied)
    val shareTitle = stringResource(R.string.openflux_diag_share_title)
    val subject = stringResource(R.string.dev_report_title)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AetherSurface,
        title = { Text(subject, color = AetherTextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            SelectionContainer {
                Text(
                    report,
                    color = AetherTextPrimary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState())
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText(subject, report))
                        // Android 13+ shows its own "copied" confirmation.
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.openflux_diag_copy), color = AetherCyan, fontWeight = FontWeight.SemiBold)
                }
                TextButton(
                    onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, subject)
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        try {
                            context.startActivity(Intent.createChooser(send, shareTitle))
                        } catch (_: ActivityNotFoundException) { }
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.openflux_diag_share), color = AetherCyan, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.openflux_diag_close), color = AetherTextSecondary)
            }
        }
    )
}
