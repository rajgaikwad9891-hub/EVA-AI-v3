package com.eva.ai.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.eva.ai.data.SessionEntity
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import java.text.SimpleDateFormat
import java.util.*

private data class Category(val label: String, val icon: ImageVector, val prompt: String)

private val mainCategories = listOf(
    Category("Market", Icons.Rounded.CandlestickChart, "Give me a short overview of how to follow and understand financial markets, with key terms."),
    Category("Wellness", Icons.Rounded.FavoriteBorder, "Give me a simple daily wellness routine covering sleep, movement and stress."),
    Category("Coding", Icons.Rounded.Code, "I want coding help. Ask me what language and problem I'm working on."),
    Category("Business", Icons.Rounded.BusinessCenter, "Help me think through a small business idea. Ask me about it step by step.")
)
private val moreCategories = listOf(
    Category("Weather", Icons.Rounded.WbSunny, "What's the weather in my city today? Ask me the city if you need it."),
    Category("News", Icons.Rounded.Newspaper, "Show me the latest top news headlines."),
    Category("Currency", Icons.Rounded.CurrencyExchange, "Convert 100 USD to INR."),
    Category("Study", Icons.Rounded.School, "Help me study. Ask what subject and level."),
    Category("Writing", Icons.Rounded.EditNote, "Help me write an email. Ask who it's for and what it should say."),
    Category("Travel", Icons.Rounded.Flight, "Help me plan a short trip. Ask where I'm going."),
    Category("Translate", Icons.Rounded.Translate, "Translate something for me. Ask what text and which language."),
    Category("Fun", Icons.Rounded.AutoAwesome, "Tell me an interesting fact or a short story.")
)

private val dateFmt = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())

@Composable
fun HomeScreen(
    name: String, online: Boolean, sessions: List<SessionEntity>,
    onChat: () -> Unit, onVoice: () -> Unit, onSettings: () -> Unit, onReminders: () -> Unit, onNotes: () -> Unit,
    onHistory: () -> Unit, onOpenSession: (SessionEntity) -> Unit, onCategory: (String) -> Unit
) {
    var showAll by remember { mutableStateOf(false) }
    EvaScreen(EvaColors.HomeBg) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(46.dp).clip(CircleShape).background(Brush.linearGradient(listOf(EvaColors.Purple, EvaColors.Pink))),
                        contentAlignment = Alignment.Center
                    ) { Text(name.firstOrNull()?.uppercase() ?: "E", color = Color.White, style = MaterialTheme.typography.titleLarge) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Good Day", color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
                        Text(name.ifBlank { "there" }, color = Color.White, style = MaterialTheme.typography.titleLarge)
                    }
                    CircleIconButton(Icons.Rounded.Notifications, "Reminders", onReminders)
                    Spacer(Modifier.width(8.dp))
                    CircleIconButton(Icons.Rounded.Settings, "Settings", onSettings)
                }
            }
            if (!online) item {
                Row(Modifier.fillMaxWidth().glass(14.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.CloudOff, null, tint = Color(0xFFFFB74D)); Spacer(Modifier.width(10.dp))
                    Text("Offline — notes, reminders, history and basic commands still work. AI chat needs internet.", color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    BigCard("Chat With", "EVA AI", Icons.Rounded.ChatBubble, onChat, Modifier.weight(1f))
                    BigCard("Speak with", "EVA AI", Icons.Rounded.Mic, onVoice, Modifier.weight(1f))
                }
            }
            item { SectionHeader("Categories", "Browse All") { showAll = true } }
            item {
                Row(Modifier.fillMaxWidth().glass(20.dp).padding(vertical = 14.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    mainCategories.forEach { c ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { onCategory(c.prompt) }) {
                            Box(Modifier.size(46.dp).clip(CircleShape).background(Color(0xFF241238)), contentAlignment = Alignment.Center) {
                                Icon(c.icon, c.label, tint = EvaColors.Purple)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(c.label, color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    QuickChip("Notes", Icons.Rounded.StickyNote2, onNotes, Modifier.weight(1f))
                    QuickChip("Reminders", Icons.Rounded.Alarm, onReminders, Modifier.weight(1f))
                    QuickChip("History", Icons.Rounded.History, onHistory, Modifier.weight(1f))
                }
            }
            item { SectionHeader("Recent Activity", "See All", onHistory) }
            if (sessions.isEmpty()) item {
                Text("No conversations yet. Tap “Chat With EVA AI” or “Speak with EVA AI” to start.", color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall)
            }
            items(sessions.take(4), key = { it.id }) { s ->
                Row(
                    Modifier.fillMaxWidth().glass(18.dp).clickable { onOpenSession(s) }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(Color(0xFF1B0F2B)), contentAlignment = Alignment.Center) {
                        Icon(if (s.voice) Icons.Rounded.Mic else Icons.Rounded.ChatBubble, null, tint = EvaColors.Purple, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(s.title, color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(dateFmt.format(Date(s.updatedAt)), color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
    if (showAll) {
        AlertDialog(
            onDismissRequest = { showAll = false },
            containerColor = EvaColors.Deep,
            title = { Text("All categories", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    (mainCategories + moreCategories).forEach { c ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { showAll = false; onCategory(c.prompt) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(c.icon, null, tint = EvaColors.Purple); Spacer(Modifier.width(12.dp)); Text(c.label, color = Color.White)
                        }
                    }
                }
            },
            confirmButton = { TextButton({ showAll = false }) { Text("Close") } }
        )
    }
}

@Composable
private fun BigCard(l1: String, l2: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier) {
    Column(modifier.glass(24.dp, strong = true).clickable(onClick = onClick).padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.25f).clip(RoundedCornerShape(16.dp)).background(Color(0x33000000)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = EvaColors.Pink, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(10.dp))
        Text(l1, color = Color.White, style = MaterialTheme.typography.bodySmall)
        Text(l2, color = Color.White, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun QuickChip(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier) {
    Row(modifier.glass(16.dp).clickable(onClick = onClick).padding(vertical = 12.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = EvaColors.Purple, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
        Text(label, color = Color.White, style = MaterialTheme.typography.bodySmall)
    }
}
