package com.clipdown.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.clipdown.app.ui.theme.AppTheme
import com.clipdown.app.ui.theme.Brand600
import com.clipdown.app.ui.theme.DarkBg
import com.clipdown.app.ui.theme.DarkOutline
import com.clipdown.app.ui.theme.DarkSurface
import com.clipdown.app.ui.theme.DarkTextPrimary
import com.clipdown.app.ui.theme.DarkTextSecondary

@Composable
fun SyncPairingDialog(
    ip: String?,
    port: Int,
    pin: String,
    isRunning: Boolean,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val address = ip?.takeIf { it.isNotBlank() }?.let { "http://$it:$port" } ?: "未获取到局域网地址"
    val cardShape = RoundedCornerShape(AppTheme.radius.card)
    val controlShape = RoundedCornerShape(AppTheme.radius.control)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.92f).clip(cardShape),
            shape = cardShape,
            color = DarkBg,
            border = androidx.compose.foundation.BorderStroke(1.dp, DarkOutline)
        ) {
            Column(modifier = Modifier.padding(AppTheme.spacing.lg)) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("连接电脑", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = DarkTextPrimary)
                        Text("手机只负责扫码，不需要显示二维码", style = MaterialTheme.typography.labelSmall, color = DarkTextSecondary)
                    }
                    Spacer(Modifier.width(AppTheme.spacing.sm))
                    StatusPill(text = if (isRunning) "可被发现" else "服务未启动", tone = if (isRunning) Tone.Success else Tone.Danger)
                }
                VSpace(AppTheme.spacing.md)
                Text("1. 电脑扩展：设置中心 → 手机连接", style = MaterialTheme.typography.bodyMedium, color = DarkTextPrimary)
                VSpace(AppTheme.spacing.xs)
                Text("2. 电脑先发现手机，再点「显示二维码」", style = MaterialTheme.typography.bodyMedium, color = DarkTextPrimary)
                VSpace(AppTheme.spacing.xs)
                Text("3. 手机点「扫描电脑二维码」完成确认", style = MaterialTheme.typography.bodyMedium, color = DarkTextPrimary)
                VSpace(AppTheme.spacing.md)
                Column(modifier = Modifier.fillMaxWidth().clip(controlShape).padding(AppTheme.spacing.md)) {
                    Text("本机连接信息（供电脑发现或手动填写）", style = MaterialTheme.typography.labelSmall, color = DarkTextSecondary)
                    Text(address, fontFamily = FontFamily.Monospace, color = DarkTextPrimary, style = MaterialTheme.typography.bodyMedium)
                    Text("PIN：$pin", fontFamily = FontFamily.Monospace, color = DarkTextPrimary, style = MaterialTheme.typography.titleMedium)
                }
                VSpace(AppTheme.spacing.sm)
                Text("电脑与手机需在同一局域网；扫码确认后，电脑会主动连接本机服务。", style = MaterialTheme.typography.labelSmall, color = DarkTextSecondary)
                VSpace(AppTheme.spacing.md)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) {
                    OutlinedButton(
                        onClick = { clipboard.setText(AnnotatedString("ClipDown 手机地址：$address\nPIN：$pin")) },
                        shape = controlShape
                    ) { Text("复制手动连接信息") }
                    Spacer(Modifier.width(AppTheme.spacing.sm))
                    Button(
                        onClick = onDismiss,
                        shape = controlShape,
                        colors = ButtonDefaults.buttonColors(containerColor = Brand600, contentColor = DarkTextPrimary)
                    ) { Text("知道了") }
                }
            }
        }
    }
}
