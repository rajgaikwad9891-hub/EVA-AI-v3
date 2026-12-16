package com.eva.ai.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors

private data class Page(val badge: String, val title: String, val body: String)

private val pages = listOf(
    Page("Smart Voice Assistant", "Seamless Control,\nPowered by EVA", "At EVA AI, we harness intelligent voice technology to simplify and elevate your everyday workflow."),
    Page("Speak Any Language", "Talk Naturally,\nIn Your Language", "Hindi, Marathi, Gujarati, English, Russian, Spanish — EVA replies in the language you speak."),
    Page("Does Real Things", "Calls, Alarms,\nReminders & More", "Open apps, set alarms, write notes and get live weather, news and currency — with your confirmation.")
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OnboardingScreen(onCreate: () -> Unit, onLogin: () -> Unit) {
    val pager = rememberPagerState(pageCount = { pages.size })
    EvaScreen {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(24.dp))
            GlowMicOrb(Modifier.fillMaxWidth(0.72f).aspectRatio(1f))
            HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth()) { i ->
                val p = pages[i]
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center, modifier = Modifier.fillMaxSize()) {
                    StatusPill(p.badge)
                    Spacer(Modifier.height(18.dp))
                    Text(p.title, style = MaterialTheme.typography.headlineLarge, color = Color.White, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(10.dp))
                    Text(p.body, style = MaterialTheme.typography.bodyMedium, color = EvaColors.TextDim, textAlign = TextAlign.Center)
                }
            }
            Row(Modifier.padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(pages.size) { i ->
                    Box(Modifier.size(if (i == pager.currentPage) 8.dp else 6.dp).background(if (i == pager.currentPage) Color.White else Color(0x55FFFFFF), CircleShape))
                }
            }
            GradientButton("Create account", onCreate)
            Spacer(Modifier.height(10.dp))
            DarkButton("Log in", onLogin)
            Spacer(Modifier.height(16.dp))
        }
    }
}

/**
 * EVA has no cloud accounts: "Create account" / "Log in" create or restore a local profile on this device.
 * Nothing is uploaded.
 */
@Composable
fun ProfileScreen(existingName: String, creating: Boolean, onDone: (String) -> Unit, onBack: () -> Unit) {
    var name by remember { mutableStateOf(if (creating) "" else existingName) }
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar(if (creating) "Create your profile" else "Welcome back", onBack)
            Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                GlowMicOrb(Modifier.fillMaxWidth(0.45f).aspectRatio(1f))
                Spacer(Modifier.height(20.dp))
                Text(
                    if (!creating && existingName.isBlank()) "No profile on this device yet — enter your name to create one."
                    else "EVA keeps your profile, chats and notes only on this phone. No account or password is uploaded anywhere.",
                    color = EvaColors.TextDim, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(20.dp))
                OutlinedTextField(
                    name, { name = it }, label = { Text("Your name") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    colors = evaFieldColors()
                )
                Spacer(Modifier.height(20.dp))
                GradientButton(if (creating || existingName.isBlank()) "Continue" else "Continue as ${existingName}", { onDone(name.ifBlank { existingName }) }, enabled = name.isNotBlank() || existingName.isNotBlank())
            }
        }
    }
}

@Composable
fun evaFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White, unfocusedTextColor = Color.White,
    focusedBorderColor = EvaColors.Purple, unfocusedBorderColor = EvaColors.Border,
    focusedLabelColor = EvaColors.Purple, unfocusedLabelColor = EvaColors.TextDim, cursorColor = EvaColors.Purple
)
