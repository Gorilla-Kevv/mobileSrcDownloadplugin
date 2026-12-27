package com.clipdown.app.ui.components

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.platform.LocalContext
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
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val validIp = ip?.takeIf { it.isNotBlank() }
    val address = validIp?.let { "http://$it:$port" } ?: "未获取到局域网地址"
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
                        Text("手机扫码授权即可自动配对，无需手输 PIN", style = MaterialTheme.typography.labelSmall, color = DarkTextSecondary)
                    }
                    Spacer(Modifier.width(AppTheme.spacing.sm))
                    StatusPill(text = if (isRunning) "可被发现" else "服务未启动", tone = if (isRunning) Tone.Success else Tone.Danger)
                }
                VSpace(AppTheme.spacing.md)
                Text("1. 电脑扩展：设置中心 → 点击「显示二维码，手机扫」", style = MaterialTheme.typography.bodyMedium, color = DarkTextPrimary)
                VSpace(AppTheme.spacing.xs)
                Text("2. 手机点击「连接电脑 · 扫描电脑二维码」扫描电脑上的二维码", style = MaterialTheme.typography.bodyMedium, color = DarkTextPrimary)
                VSpace(AppTheme.spacing.xs)
                Text("3. 扫码授权后，电脑会自动发现本机并完成配对连接", style = MaterialTheme.typography.bodyMedium, color = DarkTextPrimary)
                VSpace(AppTheme.spacing.md)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(controlShape)
                        .background(DarkSurface)
                        .padding(AppTheme.spacing.md)
                ) {
                    Text("手动连接备用信息（若自动发现受阻时使用）", style = MaterialTheme.typography.labelSmall, color = DarkTextSecondary)
                    Text(address, fontFamily = FontFamily.Monospace, color = DarkTextPrimary, style = MaterialTheme.typography.bodyMedium)
                    Text("PIN：$pin", fontFamily = FontFamily.Monospace, color = DarkTextPrimary, style = MaterialTheme.typography.titleMedium)
                }
                VSpace(AppTheme.spacing.sm)
                Text("电脑与手机需在同一 Wi-Fi 局域网；扫码授权仅 5 分钟内有效且单次使用。", style = MaterialTheme.typography.labelSmall, color = DarkTextSecondary)
                VSpace(AppTheme.spacing.md)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(
                        enabled = validIp != null,
                        onClick = {
                            clipboard.setText(AnnotatedString("ClipDown 手机地址：$address\nPIN：$pin"))
                            Toast.makeText(context, "已复制手机连接信息", Toast.LENGTH_SHORT).show()
                        },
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
