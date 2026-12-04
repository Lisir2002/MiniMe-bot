package com.mini.bot.feature.agent.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mini.bot.R
import com.mini.bot.feature.cloud.data.CloudContainer
import com.mini.bot.feature.cloud.data.CloudPendingApproval

/**
 * 云端会话的审批条：云端容器要执行危险命令时停在输入框上方等确认。
 * 提示里带上命令原文，用户能看清要跑什么再决定。
 */
@Composable
fun CloudApprovalBar(
    approval: CloudPendingApproval,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.cloud_session_approval_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.error,
            )
            if (approval.risk.isNotBlank()) {
                Text(
                    text = "  ${approval.risk}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = approval.command,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(vertical = 2.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onApprove) {
                Text(stringResource(R.string.cloud_session_approval_approve))
            }
            TextButton(onClick = onReject) {
                Text(stringResource(R.string.cloud_session_approval_reject))
            }
        }
    }
}

/** 新建会话时选容器来源；云端不可用（未配对/无提供商）时给一行说明，不让用户点进空页面。 */
@Composable
fun NewSessionSourceDialog(
    cloudAvailable: Boolean,
    cloudHint: String?,
    onDismiss: () -> Unit,
    onLocal: () -> Unit,
    onCloud: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cloud_new_session_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SourceRow(
                    title = stringResource(R.string.cloud_new_session_local),
                    desc = stringResource(R.string.cloud_new_session_local_desc),
                    enabled = true,
                    onClick = onLocal,
                )
                SourceRow(
                    title = stringResource(R.string.cloud_new_session_cloud),
                    desc = cloudHint ?: stringResource(R.string.cloud_new_session_cloud_desc),
                    enabled = cloudAvailable,
                    onClick = onCloud,
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cloud_new_session_cancel)) }
        },
    )
}

@Composable
private fun SourceRow(title: String, desc: String, enabled: Boolean, onClick: () -> Unit) {
    val titleColor =
        if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge, color = titleColor)
        Text(
            text = desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 云端容器选择：一台容器一个会话入口，空列表时提示先去部署。 */
@Composable
fun CloudContainerPickerDialog(
    containers: List<CloudContainer>?,
    onDismiss: () -> Unit,
    onPick: (CloudContainer) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cloud_new_session_pick_container)) },
        text = {
            when {
                containers == null -> Text(stringResource(R.string.cloud_session_connecting))
                containers.isEmpty() -> Text(stringResource(R.string.cloud_new_session_no_container))
                else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    containers.forEach { container ->
                        val name = container.profile.name.ifBlank { container.profile.id }
                        SourceRow(
                            title = name,
                            desc = container.instance.phase.ifBlank { container.profile.imageRef },
                            enabled = true,
                            onClick = { onPick(container) },
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cloud_new_session_cancel)) }
        },
    )
}
