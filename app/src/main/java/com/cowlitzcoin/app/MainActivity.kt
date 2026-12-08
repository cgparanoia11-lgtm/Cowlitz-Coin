package com.cowlitzcoin.app

import android.os.Bundle
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.provider.Settings
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.room.Room
import com.cowlitzcoin.app.data.*
import com.cowlitzcoin.app.scanner.TikTokScanService
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val database = CowlitzDatabase.get(this)
        setContent { MaterialTheme { CowlitzApp(database.dao()) } }
    }
}

private enum class Screen(val label: String) {
    Dashboard("Home"), Inventory("Inventory"), NewSale("Add Sale"), Pending("Review"), History("History"), Sessions("Sessions")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CowlitzApp(dao: CowlitzDao) {
    val context = LocalContext.current
    LaunchedEffect(dao) {
        if (dao.getActiveSession() == null) {
            dao.insertSession(Session(id = "session_initial", name = "First Session"))
        }
    }
    val projectionManager = remember { context.getSystemService(MediaProjectionManager::class.java) }
    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(context, TikTokScanService::class.java).apply {
                action = TikTokScanService.ACTION_START_SCANNING
                putExtra(TikTokScanService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(TikTokScanService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }
    val overlayPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)) {
            captureLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }
    val startTikTokScan = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            val overlayIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            overlayPermissionLauncher.launch(overlayIntent)
        } else {
            captureLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }
    val reopenTikTokOverlay = {
        // A projection cannot be reused if Android has already destroyed the scanner service.
        // In that case, request screen-capture permission again instead of silently doing nothing.
        if (!TikTokScanService.hasActiveProjection()) {
            startTikTokScan()
        } else {
            val tiktokIntent = context.packageManager.getLaunchIntentForPackage("com.zhiliaoapp.musically")
            if (tiktokIntent != null) {
                tiktokIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                context.startActivity(tiktokIntent)
                // Let TikTok reach the foreground before placing the overlay above it.
                Handler(Looper.getMainLooper()).postDelayed({
                    context.startService(Intent(context, TikTokScanService::class.java).apply {
                        action = TikTokScanService.ACTION_SHOW_OVERLAY
                    })
                }, 900L)
            }
        }
    }
    var screen by remember { mutableStateOf(Screen.Dashboard) }
    Scaffold(
        topBar = { TopAppBar(title = { Text("Cowlitz Coin") }) },
        bottomBar = {
            NavigationBar {
                Screen.entries.forEach { item ->
                    NavigationBarItem(
                        selected = screen == item,
                        onClick = { screen = item },
                        icon = { Text(when (item) {
                            Screen.Dashboard -> "⌂"
                            Screen.Inventory -> "▣"
                            Screen.NewSale -> "+"
                            Screen.Pending -> "◷"
                            Screen.History -> "≡"
                            Screen.Sessions -> "◷"
                        }) },
                        label = { Text(item.label) }
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (screen) {
                Screen.Dashboard -> DashboardScreen(
                    dao,
                    onStartTikTokScan = { startTikTokScan() },
                    onReopenTikTokOverlay = { reopenTikTokOverlay() },
                    onStopTikTokScan = { context.stopService(Intent(context, TikTokScanService::class.java)) }
                )
                Screen.Inventory -> InventoryScreen(dao)
                Screen.NewSale -> NewSaleScreen(dao)
                Screen.Pending -> PendingScreen(dao)
                Screen.History -> HistoryScreen(dao)
                Screen.Sessions -> SessionHistoryScreen(dao)
            }
        }
    }
}

private fun money(cents: Long): String =
    NumberFormat.getCurrencyInstance(Locale.US).format(cents / 100.0)

private fun parseCents(value: String): Long? =
    value.trim().replace("$", "").replace(",", "").toBigDecimalOrNull()
        ?.movePointRight(2)?.setScale(0, java.math.RoundingMode.HALF_UP)?.toLong()

@Composable
private fun DashboardScreen(dao: CowlitzDao, onStartTikTokScan: () -> Unit, onReopenTikTokOverlay: () -> Unit, onStopTikTokScan: () -> Unit) {
    val activeSession by dao.observeActiveSession().collectAsState(initial = null)
    val inventory by dao.observeInventory().collectAsState(initial = emptyList())
    val allSales by dao.observeSales().collectAsState(initial = emptyList())
    val allPending by dao.observePendingSales().collectAsState(initial = emptyList())
    val sales = allSales.filter { it.sessionId == activeSession?.id }
    val pending = allPending.filter { it.sessionId == activeSession?.id }
    val revenue = sales.sumOf { it.soldPriceCents }
    val profit = sales.sumOf { it.soldPriceCents - it.costCents }
    val scope = rememberCoroutineScope()
    var showNewSessionConfirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Your sales at a glance", style = MaterialTheme.typography.titleLarge)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Current session", style = MaterialTheme.typography.titleMedium)
                Text(activeSession?.name ?: "Starting session…")
                activeSession?.savedAt?.let { Text("Saved ${SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(it))}", style = MaterialTheme.typography.bodySmall) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { scope.launch { dao.saveActiveSession() } }, enabled = activeSession != null) { Text("Save Session") }
                    Button(onClick = { showNewSessionConfirm = true }) { Text("Start New Session") }
                }
                Text("Starting a new session saves the current sales and pending reviews, then gives you a clean session.", style = MaterialTheme.typography.bodySmall)
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("TikTok live scanner", style = MaterialTheme.typography.titleMedium)
                Text("Tap Start Scanning and select TikTok in the screen-capture prompt. The overlay will open with scanning OFF; use its START and STOP buttons when you're ready.")
                Button(onClick = onStartTikTokScan, modifier = Modifier.fillMaxWidth()) { Text("Start Scanning") }
                OutlinedButton(onClick = onReopenTikTokOverlay, modifier = Modifier.fillMaxWidth()) { Text("Reopen Overlay in TikTok") }
                OutlinedButton(onClick = onStopTikTokScan, modifier = Modifier.fillMaxWidth()) { Text("Stop Scanning") }
            }
        }
        ItemPhotoTuningCard()
        MetricCard("Total sales", money(revenue))
        MetricCard("Realized profit / loss", money(profit))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricCard("Inventory items", inventory.size.toString(), Modifier.weight(1f))
            MetricCard("Pending review", pending.size.toString(), Modifier.weight(1f))
        }
        Text("Recent sales", style = MaterialTheme.typography.titleMedium)
        if (sales.isEmpty()) Text("No completed sales yet. Add a sale or send one to Review first.")
        sales.take(5).forEach { SaleRow(it) }
    }
    if (showNewSessionConfirm) {
        AlertDialog(
            onDismissRequest = { showNewSessionConfirm = false },
            title = { Text("Start a new session?") },
            text = { Text("The current session, including completed sales and pending reviews, will be saved in Sessions. Your new session will start empty.") },
            confirmButton = { Button(onClick = {
                scope.launch {
                    val now = System.currentTimeMillis()
                    val label = "Session " + SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(now))
                    dao.startNewSession(Session(id = UUID.randomUUID().toString(), name = label, startedAt = now))
                    showNewSessionConfirm = false
                }
            }) { Text("Save & Start New") } },
            dismissButton = { TextButton(onClick = { showNewSessionConfirm = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun ItemPhotoTuningCard() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("item_capture", android.content.Context.MODE_PRIVATE) }
    var sensitivity by remember { mutableFloatStateOf(prefs.getFloat("sensitivity", 5f).coerceIn(1f, 10f)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Item photo detection", style = MaterialTheme.typography.titleMedium)
            Text("Adjust how much screen movement is needed before the app treats it as an item being presented.")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Conservative", style = MaterialTheme.typography.bodySmall)
                Text("Sensitive", style = MaterialTheme.typography.bodySmall)
            }
            Slider(value = sensitivity, onValueChange = {
                sensitivity = it
                prefs.edit().putFloat("sensitivity", it).apply()
            }, valueRange = 1f..10f, steps = 8)
            Text("Sensitivity ${sensitivity.toInt()}/10", style = MaterialTheme.typography.labelMedium)
            Text("Higher sensitivity catches smaller movements but may capture unrelated motion. Lower sensitivity waits for a larger change.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun MetricCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(value, style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
private fun InventoryScreen(dao: CowlitzDao) {
    val inventory by dao.observeInventory().collectAsState(initial = emptyList())
    var showAdd by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Inventory & cost lookup", style = MaterialTheme.typography.titleLarge)
            Button(onClick = { showAdd = true }) { Text("Add item") }
        }
        Spacer(Modifier.height(12.dp))
        if (inventory.isEmpty()) Text("Your inventory is empty. Add an item and its purchase cost to start tracking profit.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(inventory, key = { it.id }) { item ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Text(item.name, style = MaterialTheme.typography.titleMedium)
                        if (item.category.isNotBlank()) Text(item.category, style = MaterialTheme.typography.bodySmall)
                        Text("Unit cost: ${money(item.purchaseCostCents)}  •  Qty: ${item.quantity}")
                        if (item.notes.isNotBlank()) Text(item.notes, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    if (showAdd) AddInventoryDialog(dao, onDismiss = { showAdd = false })
}

@Composable
private fun AddInventoryDialog(dao: CowlitzDao, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }
    var cost by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("1") }
    var notes by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add inventory item") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Item name") }, singleLine = true)
                OutlinedTextField(category, { category = it }, label = { Text("Category (optional)") }, singleLine = true)
                OutlinedTextField(cost, { cost = it }, label = { Text("Purchase cost ($)") }, singleLine = true)
                OutlinedTextField(quantity, { quantity = it }, label = { Text("Quantity") }, singleLine = true)
                OutlinedTextField(notes, { notes = it }, label = { Text("Notes (optional)") })
            }
        },
        confirmButton = {
            Button(enabled = name.isNotBlank() && (parseCents(cost) ?: -1) >= 0 && (quantity.toIntOrNull() ?: 0) > 0,
                onClick = {
                    scope.launch {
                        dao.addInventoryItem(InventoryItem(name = name.trim(), category = category.trim(),
                            purchaseCostCents = parseCents(cost) ?: 0, quantity = quantity.toIntOrNull() ?: 1, notes = notes.trim()))
                        onDismiss()
                    }
                }) { Text("Save item") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewSaleScreen(dao: CowlitzDao) {
    val inventory by dao.observeInventory().collectAsState(initial = emptyList())
    val activeSession by dao.observeActiveSession().collectAsState(initial = null)
    var description by remember { mutableStateOf("") }
    var buyer by remember { mutableStateOf("") }
    var price by remember { mutableStateOf("") }
    var cost by remember { mutableStateOf("") }
    var platform by remember { mutableStateOf("Whatnot") }
    var selectedItem by remember { mutableStateOf<Long?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Record a sale", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(description, { description = it }, label = { Text("Item / lot description") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(buyer, { buyer = it }, label = { Text("Buyer (optional)") }, modifier = Modifier.fillMaxWidth())
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            OutlinedTextField(platform, {}, readOnly = true, label = { Text("Platform") }, modifier = Modifier.menuAnchor().fillMaxWidth())
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                listOf("Whatnot", "TikTok", "Other").forEach { option ->
                    DropdownMenuItem(text = { Text(option) }, onClick = { platform = option; expanded = false })
                }
            }
        }
        Text("Match an inventory item (optional)", style = MaterialTheme.typography.titleSmall)
        var itemMenu by remember { mutableStateOf(false) }
        ExposedDropdownMenuBox(expanded = itemMenu, onExpandedChange = { itemMenu = it }) {
            OutlinedTextField(
                inventory.firstOrNull { it.id == selectedItem }?.name ?: "No inventory match",
                {}, readOnly = true, label = { Text("Inventory cost") }, modifier = Modifier.menuAnchor().fillMaxWidth()
            )
            ExposedDropdownMenu(expanded = itemMenu, onDismissRequest = { itemMenu = false }) {
                DropdownMenuItem(text = { Text("No inventory match") }, onClick = { selectedItem = null; cost = ""; itemMenu = false })
                inventory.forEach { item ->
                    DropdownMenuItem(text = { Text("${item.name} — ${money(item.purchaseCostCents)}") }, onClick = {
                        selectedItem = item.id; cost = (item.purchaseCostCents / 100.0).toString(); itemMenu = false
                    })
                }
            }
        }
        OutlinedTextField(price, { price = it }, label = { Text("Sold for ($)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(cost, { cost = it }, label = { Text("Cost ($) — editable") }, modifier = Modifier.fillMaxWidth())
        if (price.isNotBlank() && parseCents(price) != null && parseCents(cost) != null) {
            Text("Estimated profit: ${money((parseCents(price) ?: 0) - (parseCents(cost) ?: 0))}")
        }
        Button(
            enabled = description.isNotBlank() && (parseCents(price) ?: -1) >= 0 && (parseCents(cost) ?: -1) >= 0,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                scope.launch {
                    dao.addSale(Sale(description = description.trim(), buyer = buyer.trim(), platform = platform,
                        soldPriceCents = parseCents(price) ?: 0, costCents = parseCents(cost) ?: 0, inventoryItemId = selectedItem, sessionId = activeSession?.id ?: "session_initial"))
                    description = ""; buyer = ""; price = ""; cost = ""; selectedItem = null
                    message = "Sale saved to history."
                }
            }
        ) { Text("Save completed sale") }
        OutlinedButton(
            enabled = description.isNotBlank() && (parseCents(price) ?: -1) >= 0,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                scope.launch {
                    dao.addPendingSale(PendingSale(description = description.trim(), buyer = buyer.trim(), platform = platform,
                        soldPriceCents = parseCents(price) ?: 0, sessionId = activeSession?.id ?: "session_initial"))
                    description = ""; buyer = ""; price = ""; cost = ""; selectedItem = null
                    message = "Sale sent to Pending Review."
                }
            }
        ) { Text("Send to pending review") }
        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.primary)
        Text("Pending entries are not counted in revenue or profit until confirmed.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PendingScreen(dao: CowlitzDao) {
    val allPending by dao.observePendingSales().collectAsState(initial = emptyList())
    val activeSession by dao.observeActiveSession().collectAsState(initial = null)
    val pending = allPending.filter { it.sessionId == activeSession?.id }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Pending sales review", style = MaterialTheme.typography.titleLarge)
        Text("Review the username, item, and winning price. Confirm or discard each sale.")
        Spacer(Modifier.height(10.dp))
        if (pending.isEmpty()) Text("Nothing waiting for review.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(pending, key = { it.id }) { item ->
                var priceDraft by remember(item.id, item.soldPriceCents) {
                    mutableStateOf(if (item.soldPriceCents > 0) (item.soldPriceCents / 100.0).toString() else "")
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Item: ${item.description}", style = MaterialTheme.typography.titleMedium)
                        EvidenceImage("Transaction screenshot", item.screenshotPath)
                        EvidenceImage("Actual item photo", item.itemScreenshotPath)
                        Text("Username: ${item.buyer.ifBlank { "Not detected" }}")
                        OutlinedTextField(value = priceDraft, onValueChange = { priceDraft = it },
                            label = { Text("Winning price ($)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedButton(enabled = (parseCents(priceDraft) ?: 0L) > 0,
                            onClick = { scope.launch { dao.updatePendingSalePrice(item.id, parseCents(priceDraft) ?: 0L) } }) {
                            Text("Save price")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                scope.launch {
                                    dao.addSale(Sale(description = item.description, buyer = item.buyer, platform = item.platform,
                                        soldPriceCents = item.soldPriceCents, saleType = item.saleType, screenshotPath = item.screenshotPath,
                                        itemScreenshotPath = item.itemScreenshotPath, sessionId = item.sessionId))
                                    dao.deletePendingSale(item.id)
                                }
                            }) { Text("Confirm") }
                            TextButton(onClick = { scope.launch { dao.deletePendingSale(item.id) } }) { Text("Discard") }
                        }
                    }
                }
            }
        }
    }
}
@Composable
private fun HistoryScreen(dao: CowlitzDao) {
    val allSales by dao.observeSales().collectAsState(initial = emptyList())
    val activeSession by dao.observeActiveSession().collectAsState(initial = null)
    val sales = allSales.filter { it.sessionId == activeSession?.id }
    val profit = sales.sumOf { it.soldPriceCents - it.costCents }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Sales history", style = MaterialTheme.typography.titleLarge)
        Text("Total realized profit / loss: ${money(profit)}")
        Spacer(Modifier.height(10.dp))
        if (sales.isEmpty()) Text("Completed sales will appear here.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sales, key = { it.id }) { SaleRow(it) }
        }
    }
}

@Composable
private fun SessionHistoryScreen(dao: CowlitzDao) {
    val sessions by dao.observeSessions().collectAsState(initial = emptyList())
    val sales by dao.observeSales().collectAsState(initial = emptyList())
    val pending by dao.observePendingSales().collectAsState(initial = emptyList())
    var selectedId by remember { mutableStateOf<String?>(null) }
    val selected = sessions.firstOrNull { it.id == selectedId }
    val selectedSales = sales.filter { it.sessionId == selectedId }
    val selectedPending = pending.filter { it.sessionId == selectedId }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Saved sessions", style = MaterialTheme.typography.titleLarge)
        Text("Each session keeps its own completed sales and pending reviews.")
        Spacer(Modifier.height(10.dp))
        if (sessions.isEmpty()) Text("No saved sessions yet.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sessions, key = { it.id }) { session ->
                val sessionSales = sales.filter { it.sessionId == session.id }
                val revenue = sessionSales.sumOf { it.soldPriceCents }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(session.name, style = MaterialTheme.typography.titleMedium)
                        Text("${sessionSales.size} completed sales • ${money(revenue)} • ${pending.count { it.sessionId == session.id }} pending")
                        Text(if (session.isActive) "Current session" else if (session.savedAt != null) "Saved" else "Archived", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { selectedId = if (selectedId == session.id) null else session.id }) {
                            Text(if (selectedId == session.id) "Hide details" else "View session")
                        }
                    }
                }
            }
        }
        if (selected != null) {
            Spacer(Modifier.height(12.dp))
            Text(selected.name, style = MaterialTheme.typography.titleLarge)
            Text("Completed sales")
            if (selectedSales.isEmpty()) Text("No completed sales in this session.")
            selectedSales.forEach { SaleRow(it) }
            Text("Pending review: ${selectedPending.size}", style = MaterialTheme.typography.titleMedium)
            selectedPending.forEach { item ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(item.description, style = MaterialTheme.typography.titleMedium)
                        Text("Buyer: ${item.buyer.ifBlank { "Not detected" }} • Price: ${if (item.soldPriceCents > 0) money(item.soldPriceCents) else "Unknown"}")
                    }
                }
            }
        }
    }
}
@Composable
private fun EvidenceImage(label: String, path: String?) {
    if (path != null) {
        val capture = remember(path) { BitmapFactory.decodeFile(path) }
        if (capture != null) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Image(capture.asImageBitmap(), label,
                Modifier.fillMaxWidth().heightIn(max = 220.dp), contentScale = ContentScale.Fit)
        }
    }
}

@Composable
private fun SaleRow(sale: Sale) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text(sale.description, style = MaterialTheme.typography.titleMedium)
            if (sale.saleType != "MANUAL") Text(if (sale.saleType == "SURPRISE_SET") "Surprise Set" else "Regular auction",
                style = MaterialTheme.typography.labelSmall)
            Text("${sale.platform} • Sold: ${money(sale.soldPriceCents)} • Cost: ${money(sale.costCents)}")
            Text("Profit / loss: ${money(sale.soldPriceCents - sale.costCents)}",
                color = if (sale.soldPriceCents >= sale.costCents) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            if (sale.buyer.isNotBlank()) Text("Buyer: ${sale.buyer}", style = MaterialTheme.typography.bodySmall)
            EvidenceImage("Transaction screenshot", sale.screenshotPath)
            EvidenceImage("Actual item photo", sale.itemScreenshotPath)
        }
    }
}
