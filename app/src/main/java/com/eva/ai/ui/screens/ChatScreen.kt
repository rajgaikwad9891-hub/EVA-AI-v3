package com.eva.ai.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import com.eva.ai.vm.AssistantUi
import com.eva.ai.vm.UiMessage

@Composable
fun ChatScreen(
    ui: AssistantUi, online: Boolean, hasKey: Boolean,
    onBack: () -> Unit, onSend: (String) -> Unit, onNew: () -> Unit, onVoice: () -> Unit,
    onAttach: (android.net.Uri) -> Unit, onConfirm: () -> Unit, onCancelAction: () -> Unit, onDismissNotice: () -> Unit
) {
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(onAttach) }
    LaunchedEffect(ui.messages.size, ui.messages.lastOrNull()?.text?.length) {
        if (ui.messages.isNotEmpty()) list.animateScrollToItem(ui.messages.lastIndex)
    }
    EvaScreen {
        Column(Modifier.fillMaxSize().imePadding()) {
            TopBar(ui.title, onBack) {
                CircleIconButton(Icons.Rounded.AddComment, "New chat", onNew, 40.dp)
            }
            if (!online || !hasKey) {
                Text(
                    if (!hasKey) "No API key — add it in Settings → API Configuration." else "Offline — AI replies need internet. Basic commands still work.",
                    color = Color(0xFFFFCC80), style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().background(Color(0x33FFB74D)).padding(8.dp)
                )
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (ui.messages.isEmpty()) item {
                    Text("Ask EVA anything — type here or tap the mic. EVA answers in the language you write in.", color = EvaColors.TextFaint, style = MaterialTheme.typography.bodyMedium)
                }
                items(ui.messages, key = { it.id }) { Bubble(it) }
                if (ui.busy && ui.messages.lastOrNull()?.text.isNullOrEmpty()) item {
                    Text("EVA is thinking…", color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall)
                }
            }
            ui.notice?.let {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(it, color = Color(0xFFFFB4C8), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onDismissNotice) { Text("OK") }
                }
            }
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                CircleIconButton(Icons.Rounded.Image, "Attach image", { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, 42.dp)
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(
                    input, { input = it }, modifier = Modifier.weight(1f), placeholder = { Text("Message EVA", color = EvaColors.TextFaint) },
                    shape = RoundedCornerShape(24.dp), maxLines = 4, colors = evaFieldColors()
                )
                Spacer(Modifier.width(8.dp))
                CircleIconButton(Icons.Rounded.Mic, "Voice mode", onVoice, 42.dp)
                Spacer(Modifier.width(8.dp))
                CircleIconButton(Icons.Rounded.Send, "Send", { onSend(input); input = "" }, 42.dp)
            }
        }
    }
    ui.pending?.let { ConfirmDialog(it.label, onConfirm, onCancelAction) }
}

@Composable
private fun Bubble(m: UiMessage) {
    val mine = m.role == "user"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Column(
            Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(18.dp))
                .background(if (mine) EvaColors.Violet else EvaColors.GlassStrong).padding(12.dp)
        ) {
            if (m.live) Text("📡 Live data", color = EvaColors.Pink, style = MaterialTheme.typography.labelMedium)
            if (m.hasImage) Text("🖼 Image attached", color = EvaColors.TextDim, style = MaterialTheme.typography.labelMedium)
            Text(m.text.ifEmpty { "…" }, color = Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
