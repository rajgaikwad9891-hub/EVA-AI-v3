package com.eva.ai.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import com.eva.ai.vm.AssistantUi
import com.eva.ai.vm.UiMessage

@Composable
fun ChatScreen(
    ui: AssistantUi, online: Boolean, hasKey: Boolean,
    onBack: () -> Unit, onSend: (String) -> Unit, onNew: () -> Unit, onVoice: () -> Unit,
    onAttach: (android.net.Uri) -> Unit, onAttachDoc: (android.net.Uri) -> Unit, onClearAttach: () -> Unit,
    onConfirm: () -> Unit, onCancelAction: () -> Unit, onDismissNotice: () -> Unit
) {
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(onAttach) }
    val docPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(onAttachDoc) }
    LaunchedEffect(ui.messages.size, ui.messages.lastOrNull()?.text?.length) {
        if (ui.messages.isNotEmpty()) list.animateScrollToItem(ui.messages.lastIndex)
    }

    EvaScreen {
        Column(Modifier.fillMaxSize().imePadding()) {
            // Top bar matching right reference phone: back | sparkle + AI Chat | new chat
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircleIconButton(Icons.Rounded.ChevronLeft, "Back", onBack, 40.dp)
                Row(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.AutoAwesome, null, tint = EvaColors.Cyan, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        ui.title.ifBlank { "AI Chat" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1
                    )
                }
                CircleIconButton(Icons.Rounded.AddComment, "New chat", onNew, 40.dp)
            }

            if (!online || !hasKey) {
                Text(
                    if (!hasKey) "No API key — add it in Settings → API Configuration." else "Offline — AI replies need internet. Basic commands still work.",
                    color = Color(0xFFFFCC80),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().background(Color(0x33FFB74D)).padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }

            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = list,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (ui.messages.isEmpty()) item {
                    Box(Modifier.fillMaxWidth().glass(18.dp).padding(16.dp)) {
                        Text(
                            "Ask EVA anything — type below, attach an image or PDF/doc, or tap the mic. EVA answers in the language you write in.",
                            color = EvaColors.TextDim,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
                items(ui.messages, key = { it.id }) { Bubble(it) }
                if (ui.busy && ui.messages.lastOrNull()?.text.isNullOrEmpty()) item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BotAvatar()
                        Box(Modifier.glass(16.dp).padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Text("EVA is thinking…", color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            ui.attachmentLabel?.let { label ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .glass(14.dp)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(label, color = EvaColors.Cyan, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    IconButton(onClick = onClearAttach, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Rounded.Close, "Remove attachment", tint = EvaColors.TextDim, modifier = Modifier.size(16.dp))
                    }
                }
            }

            ui.notice?.let {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(it, color = Color(0xFFFFB4C8), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onDismissNotice) { Text("OK", color = EvaColors.Cyan) }
                }
            }

            // Unified Frosted Glass Composer Pill matching right reference phone
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .heightIn(min = 54.dp)
                    .glass(27.dp, strong = true)
                    .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Rounded.Image, "Attach image", tint = EvaColors.TextDim, modifier = Modifier.size(19.dp))
                }
                IconButton(
                    onClick = { docPicker.launch(arrayOf("application/pdf", "text/*", "application/json")) },
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Rounded.AttachFile, "Attach PDF or document", tint = EvaColors.TextDim, modifier = Modifier.size(19.dp))
                }
                Box(
                    Modifier.weight(1f).padding(horizontal = 6.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (input.isEmpty()) {
                        Text("Type your message...", color = EvaColors.TextFaint, style = MaterialTheme.typography.bodyMedium)
                    }
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.White),
                        cursorBrush = SolidColor(EvaColors.Cyan),
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                IconButton(onClick = onVoice, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Rounded.Mic, "Voice mode", tint = EvaColors.TextDim, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(4.dp))
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(listOf(Color(0xFF5D7BFF), Color(0xFF8A5CFF))))
                        .border(1.dp, Color(0x88FFFFFF), CircleShape)
                        .clickable {
                            if (input.isNotBlank() || ui.attachmentLabel != null) {
                                onSend(input)
                                input = ""
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Send, "Send", tint = Color.White, modifier = Modifier.size(19.dp))
                }
            }
        }
    }
    ui.pending?.let { ConfirmDialog(it.label, onConfirm, onCancelAction) }
}

@Composable
private fun BotAvatar() {
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(Color(0xFF1F2A5E), Color(0xFF3E2978))))
            .border(1.4.dp, Brush.linearGradient(listOf(EvaColors.Cyan, EvaColors.Pink)), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(Icons.Rounded.SmartToy, null, tint = Color.White, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun Bubble(m: UiMessage) {
    val mine = m.role == "user"
    val clipboard = LocalClipboardManager.current

    if (mine) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Column(
                Modifier
                    .widthIn(max = 290.dp)
                    .clip(RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp))
                    .background(EvaColors.UserBubbleBrush)
                    .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                if (m.hasImage) {
                    Text("🖼 Image attached", color = Color(0xFFE2E6FF), style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.height(4.dp))
                }
                Text(m.text.ifEmpty { "…" }, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.DoneAll, null, tint = Color(0xCCFFFFFF), modifier = Modifier.size(13.dp))
                }
            }
        }
    } else {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.Top
        ) {
            BotAvatar()
            Spacer(Modifier.width(8.dp))
            Column(Modifier.widthIn(max = 285.dp)) {
                Column(
                    Modifier
                        .clip(RoundedCornerShape(20.dp, 20.dp, 20.dp, 4.dp))
                        .background(EvaColors.Glass)
                        .border(1.dp, EvaColors.GlassBorderBrush, RoundedCornerShape(20.dp, 20.dp, 20.dp, 4.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    if (m.live) {
                        Text("📡 Live data", color = EvaColors.Cyan, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.height(4.dp))
                    }
                    Text(m.text.ifEmpty { "…" }, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                }
                if (m.text.isNotBlank()) {
                    Row(
                        Modifier.padding(start = 4.dp, top = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.ContentCopy,
                            "Copy reply",
                            tint = EvaColors.TextFaint,
                            modifier = Modifier
                                .size(15.dp)
                                .clickable { clipboard.setText(AnnotatedString(m.text)) }
                        )
                    }
                }
            }
        }
    }
}
