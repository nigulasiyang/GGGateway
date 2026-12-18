package com.gggateway.app.extensions

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gggateway.gateway.extensions.MeowssiahProfile
import com.gggateway.gateway.extensions.MeowssiahStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/**
 * Self-contained Jetpack Compose settings screen for the Meowssiah protocol plugin.
 * Deliberately depends only on standard Material 3 APIs and MeowssiahStore so upstream
 * UI refactors in GGGateway never break this screen.
 */
@Composable
fun MeowssiahSettingsScreen(
    store: MeowssiahStore,
    onToast: (String) -> Unit,
) {
    val state by store.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var editorText by remember { mutableStateOf(state.rawProfileJson) }
    var dirty by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(state.rawProfileJson) {
        if (!dirty) {
            editorText = state.rawProfileJson
        }
    }

    val validationError = remember(editorText) {
        runCatching { MeowssiahProfile.fromRawJson(editorText) }.exceptionOrNull()?.message
    }

    fun runStoreAction(successMsg: String, action: () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(action) }
            saving = false
            result.onSuccess { onToast(successMsg) }
                .onFailure { onToast(it.message ?: "保存失败") }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            ExtensionCard(title = "总开关") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "启用 Meowssiah 协议层",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "开启后所有 OpenAI /v1/chat/completions 请求走协议改写与解包；Gemini 原生接口不受影响。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.enabled,
                        enabled = !saving,
                        onCheckedChange = { want ->
                            runStoreAction(if (want) "已开启 Meowssiah 协议层" else "已关闭 Meowssiah 协议层") {
                                store.setEnabled(want)
                            }
                        },
                    )
                }
            }
        }

        item {
            ExtensionCard(title = "当前档案状态") {
                InfoRow("档案来源", if (state.customProfileActive) "自定义 profile.json" else "内置默认模板")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                InfoRow("版本", "v${state.profileVersion}", mono = true)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                InfoRow("虚拟工具", "${state.replyToolName} / ${state.stateToolName}", mono = true)
            }
        }

        item {
            ExtensionCard(title = "快捷策略") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "思考压制（EFFORT LEVEL: 0）",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "默认同步将 thinkingConfig 压至最低；若模型名显式带思考后缀（如 -high）则尊重后缀。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.effortLevelZero,
                        enabled = !saving,
                        onCheckedChange = { want ->
                            dirty = false
                            runStoreAction(if (want) "已开启思考压制" else "已关闭思考压制") {
                                store.updateProfileField("features.effort_level_zero", JsonPrimitive(want))
                            }
                        },
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "拒答前置吸收（refusal_absorb.when）",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = "always 每轮注入；auto 仅在近期检测到拒答时注入；off 关闭。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("always", "auto", "off").forEach { option ->
                            FilterChip(
                                selected = state.refusalAbsorbWhen == option,
                                enabled = !saving,
                                onClick = {
                                    dirty = false
                                    runStoreAction("已切换 refusal_absorb = $option") {
                                        store.updateProfileField("refusal_absorb.when", JsonPrimitive(option))
                                    }
                                },
                                label = { Text(option) },
                            )
                        }
                    }
                }
            }
        }

        item {
            ExtensionCard(title = "协议档案（profile.json）") {
                Text(
                    text = "可直接粘贴新版 profile.json，保存后立即对下一次请求生效，无需重启服务。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = editorText,
                    onValueChange = {
                        editorText = it
                        dirty = true
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 380.dp),
                    isError = validationError != null,
                    enabled = !saving,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    label = { Text("profile.json") },
                )
                if (validationError != null) {
                    Text(
                        text = "JSON 校验失败：$validationError",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        enabled = !saving && validationError == null,
                        onClick = {
                            val toSave = editorText
                            runStoreAction("已保存 profile.json 并即时生效") {
                                store.saveCustomProfile(toSave)
                                dirty = false
                            }
                        },
                    ) { Text("保存生效") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = !saving,
                        onClick = {
                            val clip = readClipboard(context)
                            if (clip.isNullOrBlank()) {
                                onToast("剪贴板为空")
                            } else {
                                editorText = clip
                                dirty = true
                                onToast("已从剪贴板载入，请点击保存生效")
                            }
                        },
                    ) { Text("粘贴导入") }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        enabled = !saving,
                        onClick = {
                            writeClipboard(context, editorText)
                            onToast("已复制当前 profile.json")
                        },
                    ) { Text("复制当前 JSON") }
                    TextButton(
                        modifier = Modifier.weight(1f),
                        enabled = !saving && state.customProfileActive,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = { showResetDialog = true },
                    ) { Text("恢复默认档案") }
                }
            }
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("恢复内置默认档案？") },
            text = { Text("将删除自定义的 profile.json，并恢复为内置 v1.1.0 默认档案。") },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        dirty = false
                        runStoreAction("已恢复内置默认档案") {
                            store.resetProfileToDefault()
                        }
                    },
                ) {
                    Text("恢复", color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

@Composable
private fun ExtensionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                content()
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, mono: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = if (mono) {
                MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyMedium
            },
            fontWeight = FontWeight.Medium,
        )
    }
}

private fun readClipboard(context: Context): String? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

private fun writeClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("profile.json", text))
}
