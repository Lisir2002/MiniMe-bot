package com.mini.bot.feature.agreement.presentation

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mini.bot.R
import com.mini.bot.core.theme.Radius
import com.mini.bot.core.theme.Spacing
import com.mini.bot.core.theme.semanticColors
import com.mini.bot.feature.manual.presentation.ManualActivity
import compose.icons.FeatherIcons
import compose.icons.feathericons.Shield
import kotlinx.coroutines.delay

/** 同意前必须停留的阅读时长（秒）。 */
private const val REQUIRED_READ_SECONDS = 5

/**
 * 首次使用前的协议确认弹窗。
 *
 * 两份文件都要单独勾选，且需要停留满 [REQUIRED_READ_SECONDS] 秒才能点"同意"，
 * 避免用户未看清就一路点过。不同意将直接退出应用，不写入任何同意标记。
 */
@Composable
fun AgreementDialog(onAccept: () -> Unit, onDecline: () -> Unit) {
    val context = LocalContext.current
    var termsChecked by remember { mutableStateOf(false) }
    var privacyChecked by remember { mutableStateOf(false) }
    var remaining by remember { mutableIntStateOf(REQUIRED_READ_SECONDS) }

    LaunchedEffect(Unit) {
        while (remaining > 0) {
            delay(1_000)
            remaining -= 1
        }
    }

    val canAccept = remaining <= 0 && termsChecked && privacyChecked
    val linkStyles = TextLinkStyles(
        style = SpanStyle(
            color = MaterialTheme.semanticColors.info,
            textDecoration = TextDecoration.Underline
        )
    )

    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = Spacing.xl)
                .fillMaxWidth()
                .widthIn(max = 420.dp),
            shape = RoundedCornerShape(Radius.xl),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 24.dp
        ) {
            Column(modifier = Modifier.padding(Spacing.xl)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = FeatherIcons.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.semanticColors.info,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(Spacing.md))
                    Column {
                        Text(
                            text = stringResource(R.string.agreement_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.agreement_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(Spacing.lg))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stringResource(R.string.agreement_intro),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Spacing.sm))
                    Text(
                        text = stringResource(R.string.agreement_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(Spacing.lg))

                ConsentRow(
                    checked = termsChecked,
                    onCheckedChange = { termsChecked = it },
                    label = consentLabel(
                        prefix = stringResource(R.string.agreement_consent_prefix),
                        linkText = stringResource(R.string.agreement_terms_link),
                        linkStyles = linkStyles,
                        onOpen = { runCatching { openManual(context, ManualActivity.PAGE_TERMS) } }
                    )
                )
                Spacer(Modifier.height(Spacing.xs))
                ConsentRow(
                    checked = privacyChecked,
                    onCheckedChange = { privacyChecked = it },
                    label = consentLabel(
                        prefix = stringResource(R.string.agreement_consent_prefix),
                        linkText = stringResource(R.string.agreement_privacy_link),
                        linkStyles = linkStyles,
                        onOpen = { runCatching { openManual(context, ManualActivity.PAGE_PRIVACY) } }
                    )
                )

                Spacer(Modifier.height(Spacing.md))

                Text(
                    text = if (remaining > 0) {
                        stringResource(R.string.agreement_read_hint, remaining)
                    } else {
                        stringResource(R.string.agreement_ready_hint)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (canAccept) {
                        MaterialTheme.semanticColors.success
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )

                Spacer(Modifier.height(Spacing.sm))

                Button(
                    onClick = onAccept,
                    enabled = canAccept,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(Radius.md)
                ) {
                    Text(
                        text = if (remaining > 0) {
                            stringResource(R.string.agreement_accept_wait, remaining)
                        } else {
                            stringResource(R.string.agreement_accept_now)
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
                TextButton(
                    onClick = onDecline,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                ) {
                    Text(
                        text = stringResource(R.string.agreement_decline_exit),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun ConsentRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: AnnotatedString
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = CheckboxDefaults.colors(
                checkedColor = MaterialTheme.colorScheme.primary,
                uncheckedColor = MaterialTheme.colorScheme.outline
            )
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private fun consentLabel(
    prefix: String,
    linkText: String,
    linkStyles: TextLinkStyles,
    onOpen: () -> Unit
): AnnotatedString = buildAnnotatedString {
    append(prefix)
    withLink(LinkAnnotation.Clickable("doc", linkStyles) { onOpen() }) {
        append(linkText)
    }
}

private fun openManual(context: android.content.Context, page: String) {
    context.startActivity(
        Intent(context, ManualActivity::class.java).putExtra(ManualActivity.EXTRA_PAGE, page)
    )
}
