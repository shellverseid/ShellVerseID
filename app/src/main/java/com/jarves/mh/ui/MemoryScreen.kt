package com.jarves.mh.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarves.mh.R
import com.jarves.mh.model.Project
import com.jarves.mh.runtime.AgentMemoryStore
import com.jarves.mh.runtime.MemoryEntry
import com.jarves.mh.runtime.MemoryScope
import com.jarves.mh.runtime.Reminder
import com.jarves.mh.runtime.ReminderRepeat
import com.jarves.mh.runtime.ReminderScheduler
import com.jarves.mh.runtime.ReminderStore
import com.jarves.mh.runtime.formatReminderTime
import com.jarves.mh.runtime.looksLikeCredential
import com.jarves.mh.runtime.parseReminderTime
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class MemoryFilter { ALL, GLOBAL, PROJECT }

/**
 * Full transparency over long-term agent memory: every entry the agents
 * saved is listed here, and the user can add, edit, or delete entries.
 * Data comes straight from the on-device store; nothing leaves the phone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryScreen(projects: List<Project>, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { AgentMemoryStore(context) }
    val reminderStore = remember(context) { ReminderStore(context) }
    var reminders by remember { mutableStateOf<List<Reminder>>(emptyList()) }
    var addingReminder by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<MemoryEntry>?>(null) }
    var filter by remember { mutableStateOf(MemoryFilter.ALL) }
    var query by remember { mutableStateOf("") }
    var editor by remember { mutableStateOf<MemoryEntry?>(null) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<MemoryEntry?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val failure = stringResource(R.string.memory_operation_failed)

    fun reload() {
        scope.launch {
            entries = withContext(Dispatchers.IO) {
                store.list().sortedByDescending { it.updatedAtMillis }
            }
            reminders = withContext(Dispatchers.IO) { reminderStore.list() }
        }
    }

    LaunchedEffect(Unit) { reload() }
    BackHandler(onBack = onBack)

    fun operation(action: suspend () -> Unit) {
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                reload()
            } catch (failed: Exception) {
                error = failed.localizedMessage ?: failure
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.memory_title), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    IconButton(onClick = { adding = true }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.memory_add))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        val all = entries.orEmpty()
        val visible = all.filter { entry ->
            val scopeMatches = when (filter) {
                MemoryFilter.ALL -> true
                MemoryFilter.GLOBAL -> entry.scope == MemoryScope.GLOBAL
                MemoryFilter.PROJECT -> entry.scope == MemoryScope.PROJECT
            }
            scopeMatches && (query.isBlank() || entry.text.contains(query.trim(), ignoreCase = true))
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.reminder_title),
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { addingReminder = true }) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = stringResource(R.string.reminder_add),
                        )
                    }
                }
            }
            if (reminders.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.reminder_empty),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(reminders, key = { "reminder-" + it.id }) { reminder ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(reminder.text, style = MaterialTheme.typography.bodyMedium)
                            val repeatLabel = stringResource(
                                when (reminder.repeat) {
                                    ReminderRepeat.NONE -> R.string.reminder_repeat_none
                                    ReminderRepeat.DAILY -> R.string.reminder_repeat_daily
                                    ReminderRepeat.WEEKLY -> R.string.reminder_repeat_weekly
                                },
                            )
                            Text(
                                formatReminderTime(reminder.triggerAtMillis) + " · " + repeatLabel,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = {
                                operation {
                                    ReminderScheduler.cancel(context, reminder.id)
                                    reminderStore.delete(reminder.id)
                                }
                            },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = stringResource(R.string.reminder_delete),
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    stringResource(R.string.memory_description),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    placeholder = { Text(stringResource(R.string.memory_search_hint)) },
                    shape = RoundedCornerShape(14.dp),
                )
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = filter == MemoryFilter.ALL,
                        onClick = { filter = MemoryFilter.ALL },
                        label = { Text(stringResource(R.string.memory_filter_all)) },
                    )
                    FilterChip(
                        selected = filter == MemoryFilter.GLOBAL,
                        onClick = { filter = MemoryFilter.GLOBAL },
                        label = { Text(stringResource(R.string.memory_scope_global)) },
                    )
                    FilterChip(
                        selected = filter == MemoryFilter.PROJECT,
                        onClick = { filter = MemoryFilter.PROJECT },
                        label = { Text(stringResource(R.string.memory_scope_project)) },
                    )
                }
            }
            error?.let { message ->
                item { Text(message, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
            }
            if (entries != null && visible.isEmpty()) {
                item {
                    Text(
                        stringResource(
                            if (all.isEmpty()) R.string.memory_empty else R.string.memory_no_results,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(visible, key = { it.id }) { entry ->
                MemoryEntryCard(
                    entry = entry,
                    projectName = projects.firstOrNull { it.id == entry.projectId }?.name,
                    onEdit = { editor = entry },
                    onDelete = { removing = entry },
                )
            }
        }
    }

    if (addingReminder) {
        ReminderEditorDialog(
            onDismiss = { addingReminder = false },
            onSave = { text, at, repeat ->
                addingReminder = false
                operation {
                    val trigger = parseReminderTime(at, 0, System.currentTimeMillis())
                    val reminder = reminderStore.add(text, trigger, repeat, projectId = "")
                    ReminderScheduler.schedule(context, reminder)
                }
            },
        )
    }
    if (adding) {
        MemoryEditorDialog(
            title = stringResource(R.string.memory_add),
            initialText = "",
            projects = projects,
            onDismiss = { adding = false },
            onSave = { text, scopeChoice, projectId ->
                adding = false
                operation { store.add(scopeChoice, projectId, text, source = "user") }
            },
        )
    }
    editor?.let { entry ->
        MemoryEditorDialog(
            title = stringResource(R.string.memory_edit),
            initialText = entry.text,
            projects = emptyList(),
            onDismiss = { editor = null },
            onSave = { text, _, _ ->
                editor = null
                operation { store.update(entry.id, text) }
            },
        )
    }
    removing?.let { entry ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.memory_delete)) },
            text = { Text(stringResource(R.string.memory_delete_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    operation { store.delete(entry.id) }
                }) {
                    Text(stringResource(R.string.memory_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun MemoryEntryCard(
    entry: MemoryEntry,
    projectName: String?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(entry.text, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.padding(top = 6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val scopeLabel = if (entry.scope == MemoryScope.GLOBAL) {
                    stringResource(R.string.memory_scope_global)
                } else {
                    projectName ?: stringResource(R.string.memory_unknown_project)
                }
                val sourceLabel = stringResource(
                    if (entry.source == "user") R.string.memory_source_user
                    else R.string.memory_source_agent,
                )
                val date = remember(entry.updatedAtMillis) {
                    SimpleDateFormat("d MMM yyyy", Locale.getDefault())
                        .format(Date(entry.updatedAtMillis))
                }
                Text(
                    "$scopeLabel · $sourceLabel · $date",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = stringResource(R.string.memory_edit),
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.memory_delete),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MemoryEditorDialog(
    title: String,
    initialText: String,
    projects: List<Project>,
    onDismiss: () -> Unit,
    onSave: (text: String, scope: MemoryScope, projectId: String?) -> Unit,
) {
    var text by remember { mutableStateOf(initialText) }
    var scopeChoice by remember { mutableStateOf(MemoryScope.GLOBAL) }
    var projectId by remember { mutableStateOf(projects.firstOrNull()?.id) }
    var projectMenu by remember { mutableStateOf(false) }
    val credential = text.isNotBlank() && looksLikeCredential(text)
    val canSave = text.isNotBlank() && !credential &&
        (scopeChoice == MemoryScope.GLOBAL || projectId != null || projects.isEmpty())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.memory_text_hint)) },
                    minLines = 2,
                    shape = RoundedCornerShape(14.dp),
                )
                if (credential) {
                    Text(
                        stringResource(R.string.memory_credential_refused),
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                    )
                }
                if (projects.isNotEmpty()) {
                    Text(
                        stringResource(R.string.memory_scope_label),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = scopeChoice == MemoryScope.GLOBAL,
                            onClick = { scopeChoice = MemoryScope.GLOBAL },
                            label = { Text(stringResource(R.string.memory_scope_global)) },
                        )
                        FilterChip(
                            selected = scopeChoice == MemoryScope.PROJECT,
                            onClick = { scopeChoice = MemoryScope.PROJECT },
                            label = { Text(stringResource(R.string.memory_scope_project)) },
                        )
                    }
                    if (scopeChoice == MemoryScope.PROJECT) {
                        Column {
                            OutlinedButton(onClick = { projectMenu = true }) {
                                Text(
                                    projects.firstOrNull { it.id == projectId }?.name
                                        ?: stringResource(R.string.memory_choose_project),
                                )
                            }
                            DropdownMenu(expanded = projectMenu, onDismissRequest = { projectMenu = false }) {
                                projects.forEach { project ->
                                    DropdownMenuItem(
                                        text = { Text(project.name) },
                                        onClick = {
                                            projectId = project.id
                                            projectMenu = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canSave,
                onClick = { onSave(text, scopeChoice, projectId) },
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderEditorDialog(
    onDismiss: () -> Unit,
    onSave: (text: String, at: String, repeat: ReminderRepeat) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var at by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf(ReminderRepeat.NONE) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reminder_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.reminder_text_hint)) },
                    shape = RoundedCornerShape(14.dp),
                )
                OutlinedTextField(
                    value = at,
                    onValueChange = { at = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.reminder_time_hint)) },
                    shape = RoundedCornerShape(14.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = repeat == ReminderRepeat.NONE,
                        onClick = { repeat = ReminderRepeat.NONE },
                        label = { Text(stringResource(R.string.reminder_repeat_none)) },
                    )
                    FilterChip(
                        selected = repeat == ReminderRepeat.DAILY,
                        onClick = { repeat = ReminderRepeat.DAILY },
                        label = { Text(stringResource(R.string.reminder_repeat_daily)) },
                    )
                    FilterChip(
                        selected = repeat == ReminderRepeat.WEEKLY,
                        onClick = { repeat = ReminderRepeat.WEEKLY },
                        label = { Text(stringResource(R.string.reminder_repeat_weekly)) },
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = text.isNotBlank() && at.isNotBlank(),
                onClick = { onSave(text, at, repeat) },
            ) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
