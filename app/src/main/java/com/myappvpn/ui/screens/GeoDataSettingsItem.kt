package com.myappvpn.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.myappvpn.R
import com.myappvpn.data.geo.GeoDataSource
import com.myappvpn.data.geo.GeoDataStore
import com.myappvpn.data.geo.GeoInfo
import com.myappvpn.data.geo.GeoUpdateOutcome
import com.myappvpn.data.geo.GeoUpdateStage
import com.myappvpn.data.geo.GeoUpdateState
import com.myappvpn.ui.theme.AetherCyan
import com.myappvpn.ui.theme.AetherPurple
import com.myappvpn.ui.theme.AetherTextPrimary
import com.myappvpn.ui.theme.AetherTextSecondary
import com.myappvpn.ui.viewmodel.GeoDataViewModel
import java.text.DateFormat
import java.util.Date

/**
 * "Базы маршрутизации" row: which geoip/geosite set is active (bundled or downloaded + date and
 * short hash), the state of a running update, and a tap to update now. Lives in its own file so
 * SettingsScreen only needs one call.
 */
@Composable
fun GeoDataSettingsItem(viewModel: GeoDataViewModel = hiltViewModel()) {
    val info by viewModel.info.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val waiting by viewModel.waiting.collectAsStateWithLifecycle()
    val running = state is GeoUpdateState.Running

    val status: String? = when {
        state is GeoUpdateState.Running -> stringResource(stageRes((state as GeoUpdateState.Running).stage))
        waiting -> stringResource(R.string.geo_state_waiting)
        state is GeoUpdateState.Finished -> stringResource(outcomeRes((state as GeoUpdateState.Finished).report.outcome))
        else -> null
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, enabled = !running, onClick = viewModel::updateNow)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(Icons.Default.Public, contentDescription = null, tint = AetherPurple, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.geo_update_title), color = AetherTextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(currentText(info), color = AetherTextSecondary, fontSize = 11.sp, lineHeight = 15.sp)
            if (status != null) {
                Text(status, color = AetherCyan, fontSize = 11.sp, lineHeight = 15.sp)
            }
            Text(stringResource(R.string.geo_update_hint), color = AetherTextSecondary, fontSize = 11.sp, lineHeight = 15.sp)
        }
        if (running) {
            CircularProgressIndicator(color = AetherCyan, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
        } else {
            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.geo_update_button), tint = AetherCyan)
        }
    }
}

@Composable
private fun currentText(info: GeoInfo?): String {
    val meta = info?.meta ?: return ""
    val base = if (meta.source == GeoDataStore.SOURCE_DOWNLOAD && meta.updatedAt > 0) {
        val version = meta.sha256[GeoDataSource.GEOSITE].orEmpty().take(8)
        stringResource(R.string.geo_current_downloaded, formatDate(meta.updatedAt), version)
    } else {
        stringResource(R.string.geo_current_bundled)
    }
    val checked = info.lastCheckAt.takeIf { it > 0 }?.let { stringResource(R.string.geo_last_check, formatDate(it)) }
    return if (checked != null) "$base\n$checked" else base
}

private fun formatDate(ms: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

private fun stageRes(stage: GeoUpdateStage): Int = when (stage) {
    GeoUpdateStage.CHECKING -> R.string.geo_state_checking
    GeoUpdateStage.DOWNLOADING -> R.string.geo_state_downloading
    GeoUpdateStage.VALIDATING -> R.string.geo_state_validating
    GeoUpdateStage.INSTALLING -> R.string.geo_state_installing
}

private fun outcomeRes(outcome: GeoUpdateOutcome): Int = when (outcome) {
    GeoUpdateOutcome.UPDATED -> R.string.geo_result_updated
    GeoUpdateOutcome.UP_TO_DATE -> R.string.geo_result_up_to_date
    GeoUpdateOutcome.UNREACHABLE -> R.string.geo_result_unreachable
    GeoUpdateOutcome.DOWNLOAD_FAILED -> R.string.geo_result_download_failed
    GeoUpdateOutcome.INVALID -> R.string.geo_result_invalid
    GeoUpdateOutcome.NO_SPACE -> R.string.geo_result_no_space
    GeoUpdateOutcome.INSTALL_FAILED -> R.string.geo_result_install_failed
}
