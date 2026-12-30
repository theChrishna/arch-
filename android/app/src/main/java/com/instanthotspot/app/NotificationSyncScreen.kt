package com.instanthotspot.app

import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class LaunchableAppEntry(
    val packageName: String,
    val label: String,
)

@Composable
fun NotificationSyncScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val status by NotificationSyncStore.status.collectAsState()
    val bleState by com.instanthotspot.ble.BleStateBus.state.collectAsState()

    var enabled by remember { mutableStateOf(NotificationSyncStore.isEnabled(context)) }
    var accessGranted by remember { mutableStateOf(NotificationSyncStore.isNotificationAccessGranted(context)) }
    var host by remember { mutableStateOf(NotificationSyncStore.loadHost(context)) }
    var portText by remember { mutableStateOf(NotificationSyncStore.loadPort(context).toString()) }
    var allowlist by remember { mutableStateOf(NotificationSyncStore.loadAllowlist(context)) }
    var hideTextSet by remember { mutableStateOf(NotificationSyncStore.loadHideTextSet(context)) }
    var searchQuery by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf<List<LaunchableAppEntry>>(emptyList()) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessGranted = NotificationSyncStore.isNotificationAccessGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(bleState.macEndpointHost) {
        val h = bleState.macEndpointHost?.trim().orEmpty()
        if (h.isNotEmpty() && h != host.trim()) {
            host = h
            val p = portText.toIntOrNull() ?: NotificationSyncStore.DEFAULT_PORT
            NotificationSyncStore.saveEndpoint(context, h, p)
        }
    }

    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            val seen = HashSet<String>()
            resolved.mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName || !seen.add(pkg)) return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                LaunchableAppEntry(pkg, label)
            }.sortedBy { it.label.lowercase() }
        }
    }

    val filteredApps = remember(installedApps, searchQuery, allowlist) {
        val q = searchQuery.trim().lowercase()
        val matches = if (q.isEmpty()) installedApps else installedApps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
        // Keep allowed apps sorted cleanly at the top for quick review.
        matches.sortedWith(
            compareByDescending<LaunchableAppEntry> { allowlist.contains(it.packageName) }
                .thenBy { it.label.lowercase() },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Notification Sync",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(onClick = onBack) {
                Text("Back")
            }
        }

        if (!accessGranted) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Notification access required",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Allow Instant Hotspot in Android Notification Access so it can mirror only the apps you pick.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open Notification Access Settings")
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Sync notifications to Mac", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "Status: $status · Allowed apps: ${allowlist.size}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = { checked ->
                    enabled = checked
                    NotificationSyncStore.setEnabled(context, checked)
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("Mac IP") },
                singleLine = true,
                modifier = Modifier.weight(1.5f),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.9f),
            )
            Button(
                onClick = {
                    val p = portText.toIntOrNull() ?: NotificationSyncStore.DEFAULT_PORT
                    NotificationSyncStore.saveEndpoint(context, host, p)
                },
            ) {
                Text("Save", maxLines = 1)
            }
        }

        Text(
            text = "Allowlist only: nothing syncs until you pick an app below. VISIBILITY_SECRET notifications are never sent; notifications received or dismissed while sync is off are skipped.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = { Text("Search apps") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            items(filteredApps, key = { it.packageName }) { app ->
                val isAllowed = allowlist.contains(app.packageName)
                val hideText = hideTextSet.contains(app.packageName)
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = isAllowed,
                            onCheckedChange = { checked ->
                                NotificationSyncStore.setAppAllowed(context, app.packageName, checked)
                                allowlist = NotificationSyncStore.loadAllowlist(context)
                            },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = app.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isAllowed) FontWeight.SemiBold else FontWeight.Normal,
                            )
                            Text(
                                text = app.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isAllowed) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "Hide text",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                Switch(
                                    checked = hideText,
                                    onCheckedChange = { checked ->
                                        NotificationSyncStore.setHideTextForApp(context, app.packageName, checked)
                                        hideTextSet = NotificationSyncStore.loadHideTextSet(context)
                                    },
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
