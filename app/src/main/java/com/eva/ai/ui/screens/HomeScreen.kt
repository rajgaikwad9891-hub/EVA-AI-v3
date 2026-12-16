package com.eva.ai.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eva.ai.data.SessionEntity
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import java.text.SimpleDateFormat
import java.util.*

private data class QuickActionTile(
    val label: String,
    val icon: ImageVector,
    val tintBg: Color,
    val tintIcon: Color,
    val prompt: String? = null
)

private val quickActionTiles = listOf(
    QuickActionTile("AI Chat", Icons.Rounded.ChatBubble, Color(0xFF6B4BFF), Color.White, prompt = null),
    QuickActionTile("Voice AI", Icons.Rounded.GraphicEq, Color(0xFF9C4BFF), Color.White, prompt = "__VOICE__"),
    QuickActionTile("Summarize\nText", Icons.Rounded.Description, Color(0xFF28B88C), Color.White, prompt = "Summarize a text for me. Ask me to paste or speak it."),
    QuickActionTile("Translate\nLanguage", Icons.Rounded.Translate, Color(0xFF2E9BFF), Color.White, prompt = "Translate something for me. Ask what text and which language."),
    QuickActionTile("Write\nEmail", Icons.Rounded.Email, Color(0xFF5D6BFF), Color.White, prompt = "Help me write an email. Ask who it's for and what it should say."),
    QuickActionTile("Code\nAssistant", Icons.Rounded.Code, Color(0xFF7B4BFF), Color.White, prompt = "I want coding help. Ask me what language and problem I'm working on.")
)

private val extraCategories = listOf(
    Triple("Market", Icons.Rounded.CandlestickChart, "Give me a short overview of how to follow and understand financial markets, with key terms."),
    Triple("Wellness", Icons.Rounded.FavoriteBorder, "Give me a simple daily wellness routine covering sleep, movement and stress."),
    Triple("Business", Icons.Rounded.BusinessCenter, "Help me think through a small business idea. Ask me about it step by step."),
    Triple("Weather", Icons.Rounded.WbSunny, "What's the weather in my city today? Ask me the city if you need it."),
    Triple("News", Icons.Rounded.Newspaper, "Show me the latest top news headlines."),
    Triple("Currency", Icons.Rounded.CurrencyExchange, "Convert 100 USD to INR."),
    Triple("Study", Icons.Rounded.School, "Help me study. Ask what subject and level."),
    Triple("Travel", Icons.Rounded.Flight, "Help me plan a short trip. Ask where I'm going."),
    Triple("Fun", Icons.Rounded.AutoAwesome, "Tell me an interesting fact or a short story.")
)

private val dateFmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

@Composable
fun HomeScreen(
    name: String, online: Boolean, sessions: List<SessionEntity>,
    onChat: () -> Unit, onVoice: () -> Unit, onSettings: () -> Unit, onReminders: () -> Unit, onNotes: () -> Unit,
    onHistory: () -> Unit, onOpenSession: (SessionEntity) -> Unit, onCategory: (String) -> Unit
) {
    var showAll by remember { mutableStateOf(false) }
    val displayName = name.ifBlank { "there" }

    EvaScreen(EvaColors.HomeBg) {
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 104.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Top row: avatar + reminders bell + glowing EVA badge
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(Brush.linearGradient(listOf(EvaColors.Cyan, EvaColors.Purple)))
                                .border(1.5.dp, Color(0x88FFFFFF), CircleShape)
                                .clickable(onClick = onSettings),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                displayName.firstOrNull()?.uppercase() ?: "E",
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        CircleIconButton(Icons.Rounded.Notifications, "Reminders", onReminders, 38.dp)
                        Spacer(Modifier.width(10.dp))
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(EvaColors.CtaBrush)
                                .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(20.dp))
                                .clickable(onClick = onSettings)
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(if (online) "EVA AI" else "Offline", color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                // Greeting header
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Hello $displayName 👋",
                            color = Color.White,
                            style = MaterialTheme.typography.headlineLarge
                        )
                        Text(
                            "How can I help you today?",
                            color = EvaColors.TextDim,
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }

                // Glassmorphic "Ask me anything..." bar with glowing mic button
                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .glass(29.dp, strong = true)
                            .clickable(onClick = onChat)
                            .padding(start = 18.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Ask me anything...",
                            color = EvaColors.TextDim,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            Modifier
                                .size(46.dp)
                                .clip(CircleShape)
                                .background(Brush.linearGradient(listOf(Color(0xFF5D7BFF), Color(0xFF8B5CFF), Color(0xFFC46BFF))))
                                .border(1.2.dp, Color(0x88FFFFFF), CircleShape)
                                .clickable(onClick = onVoice),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Mic, "Speak with EVA", tint = Color.White, modifier = Modifier.size(22.dp))
                        }
                    }
                }

                if (!online) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().glass(16.dp).padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.CloudOff, null, tint = Color(0xFFFFB74D), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Offline — notes, reminders, history and local commands still work.",
                                color = EvaColors.TextDim,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                // Quick Actions 3x2 glassmorphic grid
                item { SectionHeader("Quick Actions", "See all") { showAll = true } }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        quickActionTiles.chunked(3).forEach { rowTiles ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                rowTiles.forEach { tile ->
                                    QuickActionCard(
                                        tile = tile,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            when (tile.prompt) {
                                                null -> onChat()
                                                "__VOICE__" -> onVoice()
                                                else -> onCategory(tile.prompt)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Recent Conversations
                item { SectionHeader("Recent Conversations", "See all", onHistory) }
                if (sessions.isEmpty()) {
                    item {
                        Box(Modifier.fillMaxWidth().glass(18.dp).padding(16.dp)) {
                            Text(
                                "No conversations yet. Tap “Ask me anything...” or the center AI button to start.",
                                color = EvaColors.TextFaint,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                items(sessions.take(4), key = { it.id }) { s ->
                    val badgeColor = if (s.voice) Color(0xFF7B5CFF) else Color(0xFF28B88C)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .glass(18.dp)
                            .clickable { onOpenSession(s) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(badgeColor.copy(alpha = 0.25f))
                                .border(1.dp, badgeColor.copy(alpha = 0.6f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (s.voice) Icons.Rounded.Mic else Icons.Rounded.ChatBubble,
                                null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                s.title,
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (s.voice) "Voice conversation" else "AI Chat session",
                                color = EvaColors.TextFaint,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            dateFmt.format(Date(s.updatedAt)),
                            color = EvaColors.TextFaint,
                            style = MaterialTheme.typography.labelMedium,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            // Floating Frosted Bottom Navigation Bar with glowing center AI button
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                        .clip(RoundedCornerShape(32.dp))
                        .background(EvaColors.NavBarBg)
                        .border(1.dp, EvaColors.GlassBorderBrush, RoundedCornerShape(32.dp))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceAround
                ) {
                    NavTabItem(Icons.Rounded.Home, "Home", active = true, onClick = {})
                    NavTabItem(Icons.Rounded.History, "History", active = false, onClick = onHistory)
                    Spacer(Modifier.width(56.dp))
                    NavTabItem(Icons.Rounded.StickyNote2, "Notes", active = false, onClick = onNotes)
                    NavTabItem(Icons.Rounded.Settings, "Profile", active = false, onClick = onSettings)
                }

                // Elevated glowing circular center AI sparkle button -> opens Voice Mode
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .offset(y = (-6).dp)
                        .size(58.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(listOf(Color(0xFF47C8FF), Color(0xFF7B5CFF), Color(0xFFCC5BFF)))
                        )
                        .border(2.dp, Color(0xAAFFFFFF), CircleShape)
                        .clickable(onClick = onVoice),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.AutoAwesome, "Talk to EVA", tint = Color.White, modifier = Modifier.size(28.dp))
                }
            }
        }
    }

    if (showAll) {
        AlertDialog(
            onDismissRequest = { showAll = false },
            containerColor = EvaColors.Deep,
            title = { Text("All Quick Actions", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    extraCategories.forEach { (label, icon, prompt) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { showAll = false; onCategory(prompt) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(icon, null, tint = EvaColors.Cyan, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(12.dp))
                            Text(label, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = { TextButton({ showAll = false }) { Text("Close", color = EvaColors.Cyan) } }
        )
    }
}

@Composable
private fun QuickActionCard(tile: QuickActionTile, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier
            .height(108.dp)
            .glass(20.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(tile.tintBg.copy(alpha = 0.28f))
                .border(1.dp, tile.tintBg.copy(alpha = 0.65f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(tile.icon, tile.label, tint = tile.tintIcon, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            tile.label,
            color = Color.White,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            lineHeight = 14.sp,
            maxLines = 2
        )
    }
}

@Composable
private fun NavTabItem(icon: ImageVector, label: String, active: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            label,
            tint = if (active) Color.White else EvaColors.TextFaint,
            modifier = Modifier.size(21.dp)
        )
        Spacer(Modifier.height(2.dp))
        Text(
            label,
            color = if (active) Color.White else EvaColors.TextFaint,
            fontSize = 10.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}
