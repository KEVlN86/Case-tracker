package one.burts.casetracker

import android.Manifest
import android.app.Application
import android.app.DatePickerDialog
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

// ---------- colours ----------
private val Navy = Color(0xFF14213D)
private val Teal = Color(0xFF1F7A8C)
private val TealSoft = Color(0xFFE3F1F4)
private val Red = Color(0xFFC0392B)
private val RedSoft = Color(0xFFFDECEA)
private val Amber = Color(0xFFB7791F)
private val AmberSoft = Color(0xFFFDF4E3)
private val Green = Color(0xFF2F7D4F)
private val GreenSoft = Color(0xFFE6F4EC)
private val Grey = Color(0xFF5D6779)
private val GreySoft = Color(0xFFEEF0F3)
private val ClaudeBrown = Color(0xFF8A5A2B)
private val ClaudeSoft = Color(0xFFF7EFE6)

class MainActivity : ComponentActivity() {
    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Alerts.createChannel(this)
        SyncWorker.schedule(this)
        if (Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Teal, secondary = Navy, background = Color(0xFFF5F7FA), surface = Color.White)) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App() }
            }
        }
    }
}

// ---------- state ----------
class Vm(app: Application) : AndroidViewModel(app) {
    val store = Store(app)
    var data by mutableStateOf(store.loadCache())
    var loggedIn by mutableStateOf(store.token != null)
    var busy by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)

    init {
        if (loggedIn) refresh()
    }

    fun refresh() = viewModelScope.launch {
        busy = true
        try {
            val raw = withContext(Dispatchers.IO) { store.api().all().also { store.saveCache(it) } }
            val d = AllData.parse(raw)
            data = d
            withContext(Dispatchers.IO) { Alerts.check(getApplication<Application>(), store, d) }
        } catch (e: AuthException) {
            store.token = null
            loggedIn = false
        } catch (e: Exception) {
            message = e.message ?: "Sync failed"
        } finally {
            busy = false
        }
    }

    fun login(url: String, password: String) = viewModelScope.launch {
        busy = true
        try {
            store.url = url.trim()
            val token = withContext(Dispatchers.IO) { Api(store.url, null).login(password) }
            store.token = token
            loggedIn = true
            refresh()
        } catch (e: Exception) {
            message = e.message ?: "Sign-in failed"
        } finally {
            busy = false
        }
    }

    fun signOut() {
        store.signOut()
        data = null
        loggedIn = false
    }

    private fun write(done: String, block: (Api) -> Unit) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) { block(store.api()) }
            message = done
            refresh()
        } catch (e: AuthException) {
            store.token = null
            loggedIn = false
        } catch (e: Exception) {
            message = e.message ?: "Couldn't save"
        }
    }

    fun toggle(item: Item) = when (item) {
        is Item.D -> toggleDeadline(item.d)
        is Item.T -> toggleTodo(item.t)
    }

    fun toggleDeadline(d: Deadline) = write(if (d.done) "Reopened" else "Done") { it.patch("deadlines", d.id, jsonOf("done" to if (d.done) 0 else 1)) }
    fun toggleTodo(t: Todo) = write(if (t.done) "Reopened" else "Done") { it.patch("todos", t.id, jsonOf("done" to if (t.done) 0 else 1)) }
    fun markChecked(c: Case) = write("Marked checked") { it.patch("cases", c.id, jsonOf("needs_check" to "")) }
    fun setStage(c: Case, stage: String) = write("Stage updated") { it.patch("cases", c.id, jsonOf("stage" to stage)) }
    fun addTodo(caseId: Int?, text: String, due: String?) =
        write("To-do added") { it.create("todos", jsonOf("case_id" to caseId, "text" to text, "due" to due)) }
    fun addDeadline(caseId: Int?, label: String, date: String, time: String?) =
        write("Deadline added") { it.create("deadlines", jsonOf("case_id" to caseId, "label" to label, "date" to date, "time" to time, "kind" to "other")) }
}

// ---------- shell ----------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: Vm = viewModel()) {
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(vm.message) {
        vm.message?.let { snack.showSnackbar(it); vm.message = null }
    }
    if (!vm.loggedIn) {
        Scaffold(snackbarHost = { SnackbarHost(snack) }) { pad -> Box(Modifier.padding(pad)) { LoginScreen(vm) } }
        return
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var openCase by rememberSaveable { mutableStateOf<Int?>(null) }
    var adding by remember { mutableStateOf<String?>(null) }
    BackHandler(openCase != null) { openCase = null }
    val data = vm.data
    val titles = listOf("Today", "Cases", "To-dos", "Settings")

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(openCase?.let { data?.caseName(it) } ?: titles[tab], maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (openCase != null) IconButton(onClick = { openCase = null }) { Icon(Icons.Filled.ArrowBack, "Back") }
                },
                actions = {
                    if (vm.busy) CircularProgressIndicator(Modifier.size(22.dp).padding(end = 4.dp), color = Color.White, strokeWidth = 2.dp)
                    IconButton(onClick = { vm.refresh() }) { Icon(Icons.Filled.Refresh, "Sync") }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Navy, titleContentColor = Color.White,
                    navigationIconContentColor = Color.White, actionIconContentColor = Color.White,
                ),
            )
        },
        bottomBar = {
            NavigationBar {
                val icons = listOf(Icons.Filled.Home, Icons.Filled.List, Icons.Filled.CheckCircle, Icons.Filled.Settings)
                titles.forEachIndexed { i, t ->
                    NavigationBarItem(selected = tab == i && openCase == null, onClick = { tab = i; openCase = null },
                        icon = { Icon(icons[i], t) }, label = { Text(t) })
                }
            }
        },
        floatingActionButton = {
            if (tab != 3 || openCase != null) {
                var menu by remember { mutableStateOf(false) }
                Box {
                    FloatingActionButton(onClick = { menu = true }, containerColor = Teal, contentColor = Color.White) { Icon(Icons.Filled.Add, "Add") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("To-do") }, onClick = { menu = false; adding = "todo" })
                        DropdownMenuItem(text = { Text("Deadline") }, onClick = { menu = false; adding = "deadline" })
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            if (data == null) {
                Column(Modifier.padding(24.dp)) {
                    Text(if (vm.busy) "Loading…" else "No data yet. Tap sync (top right). Tailscale needs to be connected.")
                }
            } else if (openCase != null) {
                CaseScreen(vm, data, openCase!!)
            } else when (tab) {
                0 -> TodayScreen(vm, data) { openCase = it }
                1 -> CasesScreen(data) { openCase = it }
                2 -> TodosScreen(vm, data) { openCase = it }
                else -> SettingsScreen(vm)
            }
        }
    }
    adding?.let { kind ->
        AddDialog(kind, data, openCase, onDismiss = { adding = null }) { caseId, text, date, time ->
            if (kind == "todo") vm.addTodo(caseId, text, date) else vm.addDeadline(caseId, text, date!!, time)
            adding = null
        }
    }
}

// ---------- shared bits ----------
@Composable
fun Pill(text: String, fg: Color, bg: Color) {
    Surface(color = bg, shape = RoundedCornerShape(50)) {
        Text(text, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
    }
}

@Composable
fun DueChip(iso: String, done: Boolean = false) {
    if (done) return Pill("Done", Green, GreenSoft)
    val n = daysUntil(iso)
    when {
        n <= 0 -> Pill(dueText(iso), Color.White, Red)
        n <= 14 -> Pill(dueText(iso), Red, RedSoft)
        n <= 30 -> Pill(dueText(iso), Amber, AmberSoft)
        else -> Pill(dueText(iso), Grey, GreySoft)
    }
}

@Composable
fun SectionCard(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(0.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE3E7EE)),
    ) {
        Column(Modifier.padding(14.dp)) {
            if (title != null) Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.padding(bottom = 6.dp))
            content()
        }
    }
}

@Composable
fun ItemRow(item: Item, data: AllData, showCase: Boolean, onTick: () -> Unit, onCase: ((Int) -> Unit)?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = item.done, onCheckedChange = { onTick() })
        Column(Modifier.weight(1f)) {
            Text(item.label, fontWeight = FontWeight.SemiBold, textDecoration = if (item.done) TextDecoration.LineThrough else null)
            val parts = listOfNotNull(
                if (item is Item.T) "To-do" else null,
                if (showCase) data.caseName(item.caseId) else null,
                ord(item.date, day = true),
            )
            Text(parts.joinToString(" · "), color = Grey, fontSize = 13.sp,
                modifier = if (showCase && item.caseId != null && onCase != null) Modifier.clickable { onCase(item.caseId!!) } else Modifier)
        }
        Spacer(Modifier.width(6.dp))
        DueChip(item.date, item.done)
    }
}

@Composable
fun Empty(text: String) = Text(text, color = Grey, modifier = Modifier.padding(vertical = 4.dp))

// ---------- screens ----------
@Composable
fun TodayScreen(vm: Vm, data: AllData, onCase: (Int) -> Unit) {
    val up = data.upcoming(30)
    val overdue = up.count { daysUntil(it.date) < 0 }
    val soon = up.count { daysUntil(it.date) in 0L..14L }
    val checks = data.cases.filter { it.needsCheck != null }
    val undated = data.todos.filter { !it.done && it.due == null }
    LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
        item {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat("Overdue", "$overdue", if (overdue > 0) Red else Navy, Modifier.weight(1f))
                Stat("Due in 14 days", "$soon", Navy, Modifier.weight(1f))
                Stat("Active", "${data.cases.count { !it.closed }}", Navy, Modifier.weight(1f))
            }
            Text("Updated " + SimpleDateFormat("HH:mm", Locale.UK).format(Date(vm.store.lastSync)) + ", ${ord(LocalDate.now().toString(), day = true)}",
                color = Grey, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        }
        item {
            SectionCard("Coming up (next 30 days)") {
                if (up.isEmpty()) Empty("Nothing due in the next 30 days.")
                up.forEach { ItemRow(it, data, true, { vm.toggle(it) }, onCase) }
            }
        }
        if (checks.isNotEmpty()) item {
            SectionCard("Needs checking") {
                checks.forEach { c ->
                    Column(Modifier.fillMaxWidth().clickable { onCase(c.id) }.padding(vertical = 6.dp)) {
                        Text(c.name, fontWeight = FontWeight.SemiBold)
                        Text(c.needsCheck ?: "", color = Grey, fontSize = 13.sp)
                    }
                }
            }
        }
        if (undated.isNotEmpty()) item {
            SectionCard("To-dos with no date") {
                undated.forEach { t ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = false, onCheckedChange = { vm.toggleTodo(t) })
                        Column(Modifier.weight(1f)) {
                            Text(t.text, fontWeight = FontWeight.SemiBold)
                            Text(data.caseName(t.caseId), color = Grey, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(80.dp)) }
    }
}

@Composable
fun Stat(label: String, value: String, colour: Color, modifier: Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Color.White), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE3E7EE))) {
        Column(Modifier.padding(12.dp)) {
            Text(value, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = colour)
            Text(label, fontSize = 12.sp, color = Grey)
        }
    }
}

@Composable
fun CasesScreen(data: AllData, onCase: (Int) -> Unit) {
    var filter by rememberSaveable { mutableStateOf("Active") }
    var q by rememberSaveable { mutableStateOf("") }
    val cs = data.cases
        .filter { filter == "All" || (filter == "Active") == !it.closed }
        .filter { q.isBlank() || listOf(it.name, it.opponent, it.ref, it.opponentRep).joinToString(" ").contains(q, ignoreCase = true) }
        .sortedWith(compareBy<Case>({ data.nextDeadline(it.id)?.date ?: "9999" }, { it.name.lowercase() }))
    LazyColumn(contentPadding = PaddingValues(bottom = 80.dp)) {
        item {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Active", "Closed", "All").forEach { f ->
                    FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f) })
                }
            }
            OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp), placeholder = { Text("Search name, opponent, ref") }, singleLine = true)
        }
        items(cs, key = { it.id }) { c ->
            val nd = data.nextDeadline(c.id)
            SectionCard(null) {
                Row(Modifier.fillMaxWidth().clickable { onCase(c.id) }, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(c.name, fontWeight = FontWeight.Bold)
                            if (c.needsCheck != null) { Spacer(Modifier.width(6.dp)); Pill("Check", Amber, AmberSoft) }
                        }
                        Text(listOfNotNull(c.opponent, c.ref).joinToString(" · "), color = Grey, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(c.stage + (nd?.let { " · ${it.label}, ${ord(it.date, short = true)}" } ?: ""), color = Grey, fontSize = 13.sp, maxLines = 2)
                    }
                    if (nd != null) DueChip(nd.date)
                }
            }
        }
        if (cs.isEmpty()) item { Text("No cases.", color = Grey, modifier = Modifier.padding(16.dp)) }
    }
}

@Composable
fun TodosScreen(vm: Vm, data: AllData, onCase: (Int) -> Unit) {
    val groups = data.todos.filter { !it.done }.groupBy { it.caseId }
    LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
        if (groups.isEmpty()) item { Text("Nothing to do. Nice.", color = Grey, modifier = Modifier.padding(16.dp)) }
        groups.entries.sortedBy { data.caseName(it.key) }.forEach { (cid, list) ->
            item {
                SectionCard(data.caseName(cid)) {
                    if (cid != null) Text("Open case", color = Teal, fontSize = 13.sp, modifier = Modifier.clickable { onCase(cid) }.padding(bottom = 4.dp))
                    list.sortedBy { it.due ?: "9999" }.forEach { t ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = false, onCheckedChange = { vm.toggleTodo(t) })
                            Column(Modifier.weight(1f)) {
                                Text(t.text, fontWeight = FontWeight.SemiBold)
                                if (t.due != null) Text(ord(t.due, day = true), color = Grey, fontSize = 13.sp)
                            }
                            if (t.due != null) DueChip(t.due)
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(80.dp)) }
    }
}

@Composable
fun CaseScreen(vm: Vm, data: AllData, id: Int) {
    val c = data.case(id) ?: return Text("Case not found", Modifier.padding(16.dp))
    val dls = data.deadlines.filter { it.caseId == id }.sortedWith(compareBy({ it.done }, { it.date }))
    val tds = data.todos.filter { it.caseId == id }.sortedWith(compareBy({ it.done }, { it.due ?: "9999" }))
    val cor = data.correspondence.filter { it.caseId == id }.sortedWith(compareByDescending<Corr> { it.date }.thenByDescending { it.id })
    val mon = data.money.filter { it.caseId == id }.sortedByDescending { it.date }
    var stageMenu by remember { mutableStateOf(false) }
    LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
        item {
            SectionCard(null) {
                Text(listOfNotNull(c.opponent, c.opponentRep).joinToString(" · "), color = Grey)
                if (c.ref != null) Text("Ref: ${c.ref}", color = Grey)
                Spacer(Modifier.height(8.dp))
                Box {
                    OutlinedButton(onClick = { stageMenu = true }) { Text(c.stage) }
                    DropdownMenu(expanded = stageMenu, onDismissRequest = { stageMenu = false }) {
                        data.stages.forEach { s -> DropdownMenuItem(text = { Text(s) }, onClick = { stageMenu = false; if (s != c.stage) vm.setStage(c, s) }) }
                    }
                }
                if (c.nextStep != null) { Spacer(Modifier.height(8.dp)); Text("Next step", color = Grey, fontSize = 12.sp); Text(c.nextStep) }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Labelled("Estimated", money(c.estValue)); Labelled("Offer", money(c.offer)); Labelled("Paid", money(c.paid))
                }
            }
        }
        if (c.needsCheck != null) item {
            Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), colors = CardDefaults.cardColors(containerColor = AmberSoft)) {
                Column(Modifier.padding(14.dp)) {
                    Text("Needs checking", fontWeight = FontWeight.Bold, color = Color(0xFF7A4F10))
                    Text(c.needsCheck, color = Color(0xFF7A4F10))
                    TextButton(onClick = { vm.markChecked(c) }) { Text("Mark checked") }
                }
            }
        }
        item {
            SectionCard("Deadlines") {
                if (dls.isEmpty()) Empty("None.")
                dls.forEach { d -> ItemRow(Item.D(d), data, false, { vm.toggleDeadline(d) }, null) }
            }
        }
        item {
            SectionCard("To-dos") {
                if (tds.isEmpty()) Empty("None.")
                tds.forEach { t ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = t.done, onCheckedChange = { vm.toggleTodo(t) })
                        Column(Modifier.weight(1f)) {
                            Text(t.text, fontWeight = FontWeight.SemiBold, textDecoration = if (t.done) TextDecoration.LineThrough else null)
                            if (t.due != null) Text(ord(t.due, day = true), color = Grey, fontSize = 13.sp)
                        }
                        if (t.due != null) DueChip(t.due, t.done)
                    }
                }
            }
        }
        item {
            SectionCard("Correspondence") {
                if (cor.isEmpty()) Empty("Nothing logged yet.")
                cor.forEach { x ->
                    Row(Modifier.padding(vertical = 6.dp)) {
                        val (fg, bg, label) = when (x.direction) {
                            "out" -> Triple(Green, GreenSoft, "OUT")
                            "note" -> Triple(Grey, GreySoft, "NOTE")
                            else -> Triple(Teal, TealSoft, "IN")
                        }
                        Pill(label, fg, bg)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(listOfNotNull(ord(x.date, day = true), x.party, x.method).joinToString(" · "), color = Grey, fontSize = 12.sp)
                            Text(x.summary)
                            if (x.fileName != null) Text("📎 ${x.fileName} (open on PC)", color = Teal, fontSize = 13.sp)
                            if (x.source == "claude") Pill("Claude", ClaudeBrown, ClaudeSoft)
                        }
                    }
                }
            }
        }
        if (mon.isNotEmpty()) item {
            SectionCard("Money log") {
                mon.forEach { m ->
                    Row(Modifier.padding(vertical = 4.dp)) {
                        Text(ord(m.date, short = true), Modifier.width(80.dp), color = Grey, fontSize = 13.sp)
                        Column(Modifier.weight(1f)) {
                            Text(m.kind)
                            if (m.note != null) Text(m.note, color = Grey, fontSize = 12.sp)
                        }
                        Text(money(m.amount), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        if (c.notes != null) item { SectionCard("Notes") { Text(c.notes) } }
        item { Spacer(Modifier.height(80.dp)) }
    }
}

@Composable
fun Labelled(label: String, value: String) {
    Column {
        Text(label, color = Grey, fontSize = 12.sp)
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun SettingsScreen(vm: Vm) {
    val ctx = LocalContext.current
    Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState())) {
        SectionCard("Server") {
            Text(vm.store.url)
            Text("Last synced " + if (vm.store.lastSync == 0L) "never" else SimpleDateFormat("EEE d MMM, HH:mm", Locale.UK).format(Date(vm.store.lastSync)), color = Grey, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            Button(onClick = { vm.refresh() }) { Text("Sync now") }
        }
        SectionCard("Alerts") {
            Text("You get a notification when a deadline or dated to-do comes within 30, 14, 7, 3 and 1 days, on the day, and once if it goes overdue. The app checks every few hours, even with no signal.", fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = {
                vm.data?.let { d -> d.upcoming().firstOrNull()?.let { Alerts.notify(ctx, d, it) } }
            }) { Text("Send a test notification") }
        }
        SectionCard(null) {
            OutlinedButton(onClick = { vm.signOut() }, colors = ButtonDefaults.outlinedButtonColors(contentColor = Red)) { Text("Sign out") }
        }
    }
}

@Composable
fun LoginScreen(vm: Vm) {
    var url by rememberSaveable { mutableStateOf(vm.store.url) }
    var pw by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Case Tracker", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Navy)
        Text("Sign in with the same password as the PC app. Tailscale needs to be connected.", color = Grey)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("Server address") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(pw, { pw = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        Spacer(Modifier.height(16.dp))
        Button(onClick = { vm.login(url, pw) }, enabled = !vm.busy && pw.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
            Text(if (vm.busy) "Signing in…" else "Sign in")
        }
    }
}

@Composable
fun AddDialog(kind: String, data: AllData?, presetCase: Int?, onDismiss: () -> Unit, onSave: (Int?, String, String?, String?) -> Unit) {
    val ctx = LocalContext.current
    var caseId by remember { mutableStateOf(presetCase) }
    var text by remember { mutableStateOf("") }
    var date by remember { mutableStateOf<String?>(null) }
    var time by remember { mutableStateOf("") }
    var caseMenu by remember { mutableStateOf(false) }
    val needsDate = kind == "deadline"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (needsDate) "New deadline" else "New to-do") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    OutlinedButton(onClick = { caseMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(data?.caseName(caseId) ?: "General", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    DropdownMenu(expanded = caseMenu, onDismissRequest = { caseMenu = false }) {
                        DropdownMenuItem(text = { Text("General (no case)") }, onClick = { caseId = null; caseMenu = false })
                        data?.cases?.filter { !it.closed }?.sortedBy { it.name.lowercase() }?.forEach { c ->
                            DropdownMenuItem(text = { Text(c.name) }, onClick = { caseId = c.id; caseMenu = false })
                        }
                    }
                }
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text(if (needsDate) "What's due" else "To-do") })
                OutlinedButton(onClick = {
                    val d = date?.let { parseDate(it) } ?: LocalDate.now()
                    DatePickerDialog(ctx, { _, y, m, day -> date = "%04d-%02d-%02d".format(y, m + 1, day) }, d.year, d.monthValue - 1, d.dayOfMonth).show()
                }, modifier = Modifier.fillMaxWidth()) {
                    Text(date?.let { ord(it, day = true) } ?: if (needsDate) "Pick date" else "Due date (optional)")
                }
                if (needsDate) OutlinedTextField(time, { time = it }, Modifier.fillMaxWidth(), label = { Text("Time, e.g. 10:00 (optional)") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(caseId, text.trim(), date, time.trim().ifBlank { null }) },
                enabled = text.isNotBlank() && (!needsDate || date != null)) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
