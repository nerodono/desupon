package moe.desupon.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AppUpdateDialog(manager: AppUpdateManager) {
    val state by manager.state.collectAsStateWithLifecycle()
    when (val current = state) {
        is AppUpdateState.Available -> AvailableUpdateDialog(manager, current)
        is AppUpdateState.Downloading -> DownloadingUpdateDialog(manager, current)
        else -> Unit
    }
}

@Composable
private fun AvailableUpdateDialog(manager: AppUpdateManager, state: AppUpdateState.Available) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = manager::dismiss,
        title = { Text(stringResource(R.string.update_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.update_version, manager.currentVersion, state.release.version))
                Text(
                    text = stringResource(R.string.update_whats_new),
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                    modifier = Modifier.clickable {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(state.release.pageUrl)))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, R.string.update_link_unavailable, Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                if (state.downloadFailed) {
                    Text(stringResource(R.string.update_download_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { manager.download(state.release) }) {
                Text(stringResource(R.string.update_install))
            }
        },
        dismissButton = {
            TextButton(onClick = manager::dismiss) { Text(stringResource(R.string.update_later)) }
        },
    )
}

@Composable
private fun DownloadingUpdateDialog(manager: AppUpdateManager, state: AppUpdateState.Downloading) {
    val progress = if (state.totalBytes > 0) {
        (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)
    } else {
        0f
    }
    AlertDialog(
        onDismissRequest = manager::dismiss,
        title = { Text(stringResource(R.string.update_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.update_downloading, state.release.version))
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.update_progress, (progress * 100).toInt()))
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = manager::dismiss) { Text(stringResource(R.string.update_cancel)) }
        },
    )
}
