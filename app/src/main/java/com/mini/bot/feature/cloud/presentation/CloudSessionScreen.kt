package com.mini.bot.feature.cloud.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.mini.bot.R
import com.mini.bot.core.theme.Radius
import com.mini.bot.core.theme.Spacing
import com.mini.bot.core.theme.semanticColors
import com.mini.bot.feature.cloud.data.CloudChatItem
import com.mini.bot.feature.cloud.data.CloudChatReducer
import com.mini.bot.feature.cloud.data.CloudContainer
import com.mini.bot.feature.cloud.data.CloudEvent
import com.mini.bot.feature.cloud.data.CloudSessionApi
import com.mini.bot.feature.cloud.data.CloudSessionPrefs
import com.mini.bot.feature.settings.domain.model.AIProviderConfig
import com.mini.bot.feature.settings.domain.model.ProviderType
import com.mini.bot.feature.settings.presentation.component.settingsPageBackground
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val RECONNECT_DELAY_MS = 3_000L
private const val SESSION_TITLE = "云端会话"

/**
 * 单个云容器里的会话页。
 *
 * 模型来自 App 本地配置：进入时先把本地提供商同步成云端凭据 + 定义 + 绑定，再复用它开会话。
 * 会话内容以控制面事件流为准，刷新或重开都从快照与事件重建。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudSessionScreen(
    container: CloudContainer,
    providers: List<AIProviderConfig>,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val applicationContext = context.applicationContext
    val api = remember(applicationContext) { CloudSessionApi(applicationContext) }
    val prefs = remember(applicationContext) { CloudSessionPrefs(applicationContext) }
    val reducer = remember { CloudChatReducer() }
    val scope = rememberCoroutineScope()

    val usableProviders = remember(providers) {
        providers.filter {
            it.isEnabled && it.type == ProviderType.OPENAI && it.apiKey.isNotBlank() && it.baseUrl.isNotBlank()
        }
    }

    var provider by remember(usableProviders) { mutableStateOf(usableProviders.firstOrNull()) }
    var showProviderPicker by remember { mutableStateOf(false) }
    var epoch by remember { mutableStateOf(0) }
    var forceNewSession by remember { mutableStateOf(false) }

    var items by remember { mutableStateOf<List<CloudChatItem>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    var connected by remember { mutableStateOf(false) }
    var sessionId by remember { mutableStateOf<String?>(null) }
    var lastSeq by remember { mutableStateOf(0L) }
    var input by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var approvingId by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(provider?.id, epoch) {
        val selected = provider ?: return@LaunchedEffect
        items = emptyList()
        lastSeq = 0
        connected = false
        actionError = null
        status = context.getString(R.string.cloud_session_syncing)
        val binding = runCatching { api.syncModel(selected, container.profile.id) }
            .getOrElse {
                status = ""
                actionError = it.message ?: it.javaClass.simpleName
                return@LaunchedEffect
            }

        val stored = prefs.sessionId(container.profile.id, binding.id).takeUnless { forceNewSession }
        forceNewSession = false
        val snapshot = stored?.let { runCatching { api.snapshot(it) }.getOrNull() }
        val sid = if (snapshot != null && snapshot.modelBindingId == binding.id) {
            stored
        } else {
            runCatching { api.createSession(container.profile.id, SESSION_TITLE, binding.id) }
                .getOrElse {
                    status = ""
                    actionError = it.message ?: it.javaClass.simpleName
                    return@LaunchedEffect
                }
                .id
        }
        prefs.saveSessionId(container.profile.id, binding.id, sid)
        sessionId = sid
        status = context.getString(R.string.cloud_session_connecting)

        // 先补齐历史事件，重开页面时能直接看到之前的对话与审批结果。
        runCatching { api.events(sid, 0) }.onSuccess { history ->
            history.forEach { event ->
                if (event.seq > lastSeq) {
                    lastSeq = event.seq
                    items = reducer.apply(items, event)
                }
            }
        }

        while (true) {
            try {
                api.stream(sid, lastSeq).collect { event ->
                    if (event.seq > lastSeq) {
                        lastSeq = event.seq
                        items = reducer.apply(items, event)
                    }
                    connected = true
                    status = context.getString(R.string.cloud_session_connected)
                }
                connected = false
                status = context.getString(R.string.cloud_session_reconnecting)
            } catch (error: Exception) {
                connected = false
                status = context.getString(R.string.cloud_session_reconnecting)
            }
            delay(RECONNECT_DELAY_MS)
        }
    }

    LaunchedEffect(items.size, items.lastOrNull()?.text) {
        if (items.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(items.lastIndex) }
        }
    }

    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(container.profile.name)
                        Text(
                            text = status.ifBlank { api.serverUrl },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.semanticColors.subtleText,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TextButton(onClick = { showProviderPicker = true }, enabled = usableProviders.isNotEmpty()) {
                        Text(stringResource(R.string.cloud_workspace_change_model))
                    }
                    TextButton(
                        enabled = sessionId != null && !sending,
                        onClick = {
                            forceNewSession = true
                            epoch += 1
                        },
                    ) {
                        Text(stringResource(R.string.cloud_workspace_new_session))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
        ) {
            provider?.let {
                Text(
                    text = stringResource(R.string.cloud_workspace_model, "${it.name} · ${it.selectedModel.ifBlank { it.defaultModel }}"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                )
            }

            actionError?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                items(items, key = { it.id }) { item ->
                    when (item.kind) {
                        CloudChatItem.Kind.User -> MessageBubble(text = item.text, mine = true, streaming = false)
                        CloudChatItem.Kind.Assistant -> MessageBubble(text = item.text, mine = false, streaming = item.streaming)
                        CloudChatItem.Kind.Tool -> ToolCard(item)
                        CloudChatItem.Kind.Approval -> ApprovalCard(
                            item = item,
                            busy = approvingId == item.approvalId,
                            onDecide = { approve ->
                                val turnId = item.turnId
                                if (turnId.isBlank()) return@ApprovalCard
                                approvingId = item.approvalId
                                scope.launch {
                                    runCatching { api.decideApproval(turnId, item.approvalId, approve) }
                                        .onFailure { actionError = it.message ?: it.javaClass.simpleName }
                                    approvingId = null
                                }
                            },
                        )
                        CloudChatItem.Kind.Notice -> Text(
                            text = item.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                verticalAlignment = Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.cloud_session_input_hint)) },
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
                Spacer(Modifier.width(Spacing.sm))
                Button(
                    enabled = input.isNotBlank() && !sending && sessionId != null,
                    onClick = {
                        val sid = sessionId ?: return@Button
                        val text = input.trim()
                        if (text.isEmpty()) return@Button
                        sending = true
                        actionError = null
                        scope.launch {
                            runCatching { api.createTurn(sid, text) }
                                .onSuccess { input = "" }
                                .onFailure {
                                    actionError = context.getString(
                                        R.string.cloud_session_send_failed,
                                        it.message ?: it.javaClass.simpleName,
                                    )
                                }
                            sending = false
                        }
                    },
                ) {
                    Text(stringResource(R.string.cloud_session_send))
                }
            }
        }
    }

    if (showProviderPicker) {
        ProviderPickerDialog(
            providers = usableProviders,
            selected = provider,
            onDismiss = { showProviderPicker = false },
            onSelect = {
                provider = it
                showProviderPicker = false
                epoch += 1
            },
        )
    }
}

@Composable
private fun MessageBubble(text: String, mine: Boolean, streaming: Boolean) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = if (mine) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = if (text.isBlank() && streaming) "…" else text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(Spacing.md),
        )
    }
}

@Composable
private fun ToolCard(item: CloudChatItem) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(Spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.text.ifBlank { "shell" },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = when (item.status) {
                        "RUNNING" -> "运行中"
                        "FAILED" -> "失败"
                        else -> "完成"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.status == "FAILED") MaterialTheme.colorScheme.error
                    else MaterialTheme.semanticColors.subtleText,
                )
            }
            if (item.command.isNotBlank()) {
                Text(
                    text = "$ ${item.command}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = Spacing.xs),
                )
            }
            if (item.output.isNotBlank()) {
                Text(
                    text = item.output.takeLast(2_000).trim(),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.padding(top = Spacing.xs),
                )
            }
            if (item.risk == "DANGER") {
                Text(
                    text = "高风险命令",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun ApprovalCard(item: CloudChatItem, busy: Boolean, onDecide: (Boolean) -> Unit) {
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(Spacing.md)) {
            Text(
                text = stringResource(R.string.cloud_session_approval_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "$ ${item.text}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(vertical = Spacing.xs),
            )
            Text(
                text = "风险：${item.risk.ifBlank { "DANGER" }}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            when (item.status) {
                "PENDING" -> Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    modifier = Modifier.padding(top = Spacing.sm),
                ) {
                    Button(onClick = { onDecide(true) }, enabled = !busy) {
                        Text(stringResource(R.string.cloud_session_approval_approve))
                    }
                    TextButton(onClick = { onDecide(false) }, enabled = !busy) {
                        Text(stringResource(R.string.cloud_session_approval_reject))
                    }
                }
                "APPROVED" -> Text(
                    text = "已同意",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                "REJECTED" -> Text(
                    text = "已拒绝",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.semanticColors.subtleText,
                )
            }
        }
    }
}


@Composable
private fun ProviderPickerDialog(
    providers: List<AIProviderConfig>,
    selected: AIProviderConfig?,
    onDismiss: () -> Unit,
    onSelect: (AIProviderConfig) -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cloud_workspace_change_model)) },
        text = {
            Column {
                providers.forEach { provider ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(provider) }
                            .padding(vertical = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = provider.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (provider.id == selected?.id) FontWeight.SemiBold else FontWeight.Normal,
                            )
                            Text(
                                text = provider.selectedModel.ifBlank { provider.defaultModel },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.semanticColors.subtleText,
                            )
                        }
                        if (provider.id == selected?.id) {
                            Text(
                                text = "当前",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_back)) } },
    )
}
