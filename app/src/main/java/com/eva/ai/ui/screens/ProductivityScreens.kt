package com.eva.ai.ui.screens

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.eva.ai.data.NoteEntity
import com.eva.ai.data.ReminderEntity
import com.eva.ai.data.SessionEntity
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import kotlinx.coroutines.flow.Flow
import java.text.SimpleDateFormat
import java.util.*

private val dtFmt = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())

@Composable
fun HistoryScreen(
    search: (String) -> Flow<List<SessionEntity>>, onOpen: (SessionEntity) -> Unit,
    onDelete: (Long) -> Unit, onDeleteAll: () -> Unit, onBack: () -> Unit
) {
    var q by remember { mutableStateOf("") }
    var confirmAll by remember { mutableStateOf(false) }
    val items by remember(q) { search(q) }.collectAsState(initial = emptyList())
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("Chat history", onBack) { CircleIconButton(Icons.Rounded.DeleteSweep, "Delete all", { confirmAll = true }, 40.dp) }
            OutlinedTextField(
                q, { q = it }, singleLine = true, placeholder = { Text("Search conversations", color = EvaColors.TextFaint) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Color.White) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), colors = evaFieldColors()
            )
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (items.isEmpty()) item { Text(if (q.isBlank()) "No saved conversations." else "No matches.", color = EvaColors.TextFaint) }
                items(items, key = { it.id }) { s ->
                    Row(Modifier.fillMaxWidth().glass(16.dp).clickable { onOpen(s) }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.title, color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                            Text(dtFmt.format(Date(s.updatedAt)), color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton({ onDelete(s.id) }) { Icon(Icons.Rounded.Delete, "Delete", tint = EvaColors.TextDim) }
                    }
                }
            }
        }
    }
    if (confirmAll) AlertDialog(
        onDismissRequest = { confirmAll = false }, containerColor = EvaColors.Deep,
        title = { Text("Delete all history?", color = Color.White) },
        text = { Text("This permanently removes every conversation from this phone.", color = EvaColors.TextDim) },
        confirmButton = { TextButton({ confirmAll = false; onDeleteAll() }) { Text("Delete all") } },
        dismissButton = { TextButton({ confirmAll = false }) { Text("Cancel") } }
    )
}

@Composable
fun NotesScreen(notes: List<NoteEntity>, onSave: (NoteEntity) -> Unit, onDelete: (Long) -> Unit, onBack: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<NoteEntity?>(null) }
    val shown = notes.filter { it.isTodo == (tab == 1) }
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("Notes & To-do", onBack) {
                CircleIconButton(Icons.Rounded.Add, "Add", { editing = NoteEntity(title = "", body = "", isTodo = tab == 1, updatedAt = 0) }, 40.dp)
            }
            TabRow(tab, containerColor = Color.Transparent, contentColor = Color.White) {
                Tab(tab == 0, { tab = 0 }, text = { Text("Notes") }); Tab(tab == 1, { tab = 1 }, text = { Text("To-do") })
            }
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (shown.isEmpty()) item { Text("Nothing here yet. Tap + or tell EVA: “note down …”.", color = EvaColors.TextFaint) }
                items(shown, key = { it.id }) { n ->
                    Row(Modifier.fillMaxWidth().glass(16.dp).clickable { editing = n }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (n.isTodo) Checkbox(n.done, { onSave(n.copy(done = it)) })
                        Column(Modifier.weight(1f)) {
                            Text(n.title.ifBlank { "(untitled)" }, color = Color.White, style = MaterialTheme.typography.bodyLarge)
                            if (n.body.isNotBlank()) Text(n.body, color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall, maxLines = 3)
                        }
                        IconButton({ onDelete(n.id) }) { Icon(Icons.Rounded.Delete, "Delete", tint = EvaColors.TextDim) }
                    }
                }
            }
        }
    }
    editing?.let { n ->
        var title by remember(n.id) { mutableStateOf(n.title) }
        var body by remember(n.id) { mutableStateOf(n.body) }
        AlertDialog(
            onDismissRequest = { editing = null }, containerColor = EvaColors.Deep,
            title = { Text(if (n.isTodo) "To-do" else "Note", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(title, { title = it }, label = { Text("Title") }, singleLine = true, colors = evaFieldColors())
                    OutlinedTextField(body, { body = it }, label = { Text("Details") }, colors = evaFieldColors())
                }
            },
            confirmButton = { TextButton({ onSave(n.copy(title = title, body = body)); editing = null }, enabled = title.isNotBlank() || body.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton({ editing = null }) { Text("Cancel") } }
        )
    }
}

@Composable
fun RemindersScreen(items: List<ReminderEntity>, onAdd: (String, Long) -> Unit, onDelete: (Long) -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var adding by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var whenMs by remember { mutableStateOf<Long?>(null) }
    fun pickTime() {
        val c = Calendar.getInstance()
        DatePickerDialog(ctx, { _, y, m, d ->
            TimePickerDialog(ctx, { _, h, min ->
                whenMs = Calendar.getInstance().apply { set(y, m, d, h, min, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
            }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), false).show()
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show()
    }
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("Reminders", onBack) { CircleIconButton(Icons.Rounded.Add, "Add", { adding = true; text = ""; whenMs = null }, 40.dp) }
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (items.isEmpty()) item { Text("No reminders. They are stored on this phone and fire even when offline.", color = EvaColors.TextFaint) }
                items(items, key = { it.id }) { r ->
                    Row(Modifier.fillMaxWidth().glass(16.dp).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (r.done) Icons.Rounded.CheckCircle else Icons.Rounded.Alarm, null, tint = EvaColors.Purple)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(r.text, color = Color.White, style = MaterialTheme.typography.bodyLarge)
                            Text(dtFmt.format(Date(r.triggerAt)) + if (r.done) " · done" else "", color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton({ onDelete(r.id) }) { Icon(Icons.Rounded.Delete, "Delete", tint = EvaColors.TextDim) }
                    }
                }
            }
        }
    }
    if (adding) AlertDialog(
        onDismissRequest = { adding = false }, containerColor = EvaColors.Deep,
        title = { Text("New reminder", color = Color.White) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, label = { Text("What should I remind you about?") }, colors = evaFieldColors())
                OutlinedButton({ pickTime() }) { Text(whenMs?.let { dtFmt.format(Date(it)) } ?: "Pick date & time") }
                Text("Reminders may arrive a few minutes late when battery saver is on.", color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton({ onAdd(text, whenMs!!); adding = false }, enabled = text.isNotBlank() && (whenMs ?: 0) > System.currentTimeMillis()) { Text("Set") }
        },
        dismissButton = { TextButton({ adding = false }) { Text("Cancel") } }
    )
}
