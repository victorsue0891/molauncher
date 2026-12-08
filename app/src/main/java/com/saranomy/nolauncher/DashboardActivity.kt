// molauncher contributors: added or modified for the reading dashboard, 2026-12-03. SPDX-License-Identifier: Apache-2.0
package com.saranomy.nolauncher

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.*
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.*
import android.provider.CalendarContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

data class DeskApp(val packageName: String, val label: String, val icon: android.graphics.Bitmap)

class DashboardActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var moon: MoonWidget
    private val prefs by lazy { getSharedPreferences("dashboard", MODE_PRIVATE) }
    private var snapshot by mutableStateOf(AgendaSnapshot())
    private var permission by mutableStateOf(false)
    private var now by mutableStateOf(ZonedDateTime.now())
    private var apps by mutableStateOf(emptyList<DeskApp>())
    private var widgetId by mutableIntStateOf(-1)
    private var chooseCalendars by mutableStateOf(false)
    private var chooseApps by mutableStateOf(false)
    private var selectedCalendars by mutableStateOf<Set<String>?>(null)
    private var favorites by mutableStateOf(emptyList<String>())
    private var loading by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var weatherRefresh by mutableIntStateOf(0)
    private var readJob: Job? = null
    private var clockJob: Job? = null
    private var observerRegistered = false
    private var lastReadDay: LocalDate? = null
    private val defaultFavorites = listOf(MoonWidget.PACKAGE, "com.google.android.calendar", "com.moan.momoeinkreader", "com.google.android.keep", "com.android.vending", "com.android.settings")
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission = granted
        if (granted) { registerCalendarObserver(); reloadAgenda() }
        else { snapshot = AgendaSnapshot(); message("未授權行事曆，其他桌面功能仍可使用。") }
    }
    private val calendarObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { reloadAgenda(debounce = true) }
    }
    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { now = ZonedDateTime.now(); reloadAgenda() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        moon = MoonWidget(this)
        if (savedInstanceState == null) moon.cancel()
        selectedCalendars = if (prefs.contains("calendars")) prefs.getStringSet("calendars", emptySet())?.toSet() else null
        favorites = prefs.getString("favorites", null)?.split("|")?.filter { it.isNotBlank() } ?: defaultFavorites
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { chooseCalendars = false; chooseApps = false }
        })
        setContent { NoLauncherTheme { Desk() } }
    }

    override fun onStart() {
        super.onStart()
        try { moon.host.startListening() } catch (_: Exception) { status = "閱讀小工具暫時無法連線，請重新整理。" }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED); addAction(Intent.ACTION_DATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, timeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        clockJob = scope.launch {
            while (isActive) {
                now = ZonedDateTime.now()
                if (lastReadDay != now.toLocalDate()) reloadAgenda()
                delay(60_000 - System.currentTimeMillis() % 60_000)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        now = ZonedDateTime.now()
        permission = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
        if (permission) registerCalendarObserver() else snapshot = AgendaSnapshot()
        reloadAgenda()
        widgetId = if (moon.valid()) moon.id else -1
        refreshWidget()
        scope.launch {
            apps = withContext(Dispatchers.IO) {
                packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .filter { it.activityInfo.packageName !in setOf(packageName, "com.saranomy.nolauncher", "com.saranomy.nolauncher.wave") }
                    .distinctBy { it.activityInfo.packageName }
                    .mapNotNull { ri -> runCatching { DeskApp(ri.activityInfo.packageName, ri.loadLabel(packageManager).toString(), ri.loadIcon(packageManager).toBitmap(96, 96)) }.getOrNull() }
                    .sortedBy { it.label }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); chooseApps = false; chooseCalendars = false }
    override fun onStop() {
        clockJob?.cancel(); readJob?.cancel()
        loading = false
        if (observerRegistered) { contentResolver.unregisterContentObserver(calendarObserver); observerRegistered = false }
        unregisterReceiver(timeReceiver)
        runCatching { moon.host.stopListening() }
        super.onStop()
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun registerCalendarObserver() {
        if (!observerRegistered && permission) {
            contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, calendarObserver)
            observerRegistered = true
        }
    }
    private fun reloadAgenda(debounce: Boolean = false) {
        if (!permission) return
        readJob?.cancel()
        val selection = selectedCalendars
        val day = LocalDate.now()
        val zone = ZoneId.systemDefault()
        readJob = scope.launch {
            if (debounce) delay(450)
            loading = true
            try {
                val result = withContext(Dispatchers.IO) { AgendaRepository(contentResolver).read(selection, day, zone) }
                snapshot = result
                lastReadDay = day
            } catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { permission = false; snapshot = AgendaSnapshot() }
            catch (_: Exception) { snapshot = snapshot.copy(error = "行事曆暫時無法讀取，請重新整理。") }
            finally { loading = false }
        }
    }

    private fun message(text: String) { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    private fun openApp(pkg: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) { message("尚未安裝這個應用程式。"); return }
        try { startActivity(intent) } catch (_: Exception) { message("暫時無法開啟應用程式。") }
    }
    private fun openCalendar() {
        if (packageManager.getLaunchIntentForPackage("com.google.android.calendar") != null) openApp("com.google.android.calendar")
        else try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.calendar"))) }
        catch (_: Exception) { message("請先從 Play 商店安裝 Google 日曆並完成同步。") }
    }
    private fun openEvent(event: AgendaEvent) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.id)).apply {
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.begin)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.end)
            })
        } catch (_: Exception) { openCalendar() }
    }
    private fun addWidget() {
        if (!moon.available()) { message("請先安裝並開啟靜讀天下專業版。"); return }
        try {
            moon.allocate()
            if (moon.bindAllowed()) configureWidget() else startActivityForResult(moon.bindIntent(), 701)
        } catch (_: Exception) { moon.cancel(); message("無法加入閱讀小工具，請稍後重試。") }
    }
    private fun configureWidget() {
        val info = moon.manager.getAppWidgetInfo(moon.pending)
        if (info?.provider != MoonWidget.PROVIDER) { moon.cancel(); return }
        if (info.configure == null) finishWidget()
        else try { moon.host.startAppWidgetConfigureActivityForResult(this, moon.pending, 0, 702, null) }
        catch (_: Exception) { moon.cancel(); message("無法開啟靜讀天下的小工具設定。") }
    }
    private fun finishWidget() { moon.accept(); widgetId = moon.id; refreshWidget() }
    @Deprecated("Activity result bridge for provider-owned widget configuration")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode !in setOf(701, 702)) return
        if (resultCode != Activity.RESULT_OK) { moon.cancel(); return }
        try { if (requestCode == 701) configureWidget() else finishWidget() }
        catch (_: Exception) { moon.cancel(); message("小工具尚未完成設定，可重新加入。") }
    }
    private fun refreshWidget() {
        status = ""
        try { moon.refresh() } catch (_: Exception) { status = "進度未更新時，請先開啟靜讀天下再返回。" }
    }

    @Composable private fun Desk() {
        Surface(color = Color.White, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("閱讀桌面", fontSize = 19.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Action("重新整理") { now = ZonedDateTime.now(); reloadAgenda(); refreshWidget(); weatherRefresh++ }
                    Action("全部 App") { startActivity(Intent(this@DashboardActivity, NoLauncher::class.java)) }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Hero()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AgendaCard(Modifier.weight(1f).heightIn(min = 360.dp))
                        ReadingCard(Modifier.weight(1f).heightIn(min = 360.dp))
                    }
                    FavoritesCard()
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
        if (chooseCalendars) CalendarPicker()
        if (chooseApps) AppPicker()
    }

    @Composable private fun Hero() {
        Box(Modifier.fillMaxWidth().height(88.dp).border(Dp.Hairline, Color(0xFFCCCCCC), RoundedCornerShape(12.dp)).clip(RoundedCornerShape(12.dp))) {
            Row(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(now.format(DateTimeFormatter.ofPattern("M月d日　EEEE", Locale.TAIWAN)), fontSize = 15.sp)
                    Text(now.format(DateTimeFormatter.ofPattern("HH:mm")), fontFamily = FontFamily.SansSerif, fontSize = 38.sp, fontWeight = FontWeight.Light, lineHeight = 40.sp)
                }
                Box(Modifier.width(0.5.dp).height(60.dp).background(Color(0xFFDDDDDD)))
                WeatherPanel(now, weatherRefresh, Modifier.weight(1f).padding(start = 16.dp))
            }
        }
    }

    @Composable private fun Card(title: String, subtitle: String, action: @Composable RowScope.() -> Unit, modifier: Modifier = Modifier, actionsBelow: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
        Column(modifier.fillMaxWidth().border(Dp.Hairline, Color(0xFFCCCCCC), RoundedCornerShape(12.dp)).padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                    if (subtitle.isNotEmpty()) Text(subtitle, fontSize = 12.sp, color = Color.DarkGray)
                }
                if (!actionsBelow) action()
            }
            if (actionsBelow) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically, content = action)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }

    @Composable private fun AgendaCard(modifier: Modifier = Modifier) {
        val events = AgendaRules.upcoming(snapshot.events, now.toInstant().toEpochMilli())
        val selectedCount = snapshot.calendars.count { selectedCalendars?.contains(it.id.toString()) ?: it.google }
        val label = if (loading) "正在讀取裝置行事曆…" else if (snapshot.checkedAt > 0) "本機資料 · ${Instant.ofEpochMilli(snapshot.checkedAt).atZone(now.zone).format(DateTimeFormatter.ofPattern("HH:mm"))} 讀取" else "Google 行事曆"
        Card("今日行程", label, {
            if (permission) Action("選擇") { chooseCalendars = true }
            Action("日曆") { openCalendar() }
        }, modifier = modifier, actionsBelow = true) {
            when {
                !permission -> {
                    Text("允許讀取行事曆，即可在首頁查看今天的安排。", fontSize = 16.sp)
                    Row {
                        Action("允許讀取") { permissionRequest.launch(Manifest.permission.READ_CALENDAR) }
                        Action("權限設定") { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
                    }
                }
                snapshot.error != null -> Text(snapshot.error!!, fontSize = 16.sp)
                loading && snapshot.checkedAt == 0L -> Text("正在讀取…", fontSize = 16.sp)
                snapshot.calendars.isEmpty() -> {
                    Text("尚未找到已同步的行事曆。", fontSize = 17.sp)
                    Text("請開啟 Google 日曆，確認帳號與同步設定。", fontSize = 14.sp, color = Color.DarkGray)
                }
                selectedCount == 0 -> Text("請選擇要顯示的行事曆。", fontSize = 17.sp)
                events.isEmpty() -> Text(if (snapshot.events.isEmpty()) "今天沒有已同步的行程。" else "今天的行程已結束。", fontSize = 18.sp)
                else -> {
                    events.take(3).forEach { event ->
                        Row(Modifier.fillMaxWidth().clickable { openEvent(event) }.padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
                            val started = !event.allDay && event.begin <= now.toInstant().toEpochMilli()
                            Text(if (event.allDay) "全天" else Instant.ofEpochMilli(event.begin).atZone(now.zone).format(DateTimeFormatter.ofPattern("HH:mm")), fontSize = 17.sp, modifier = Modifier.width(60.dp))
                            Column(Modifier.weight(1f)) {
                                Text((if (started) "進行中 · " else "") + event.title, fontSize = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (event.location.isNotBlank()) Text(event.location, fontSize = 13.sp, maxLines = 1, color = Color.DarkGray, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (events.size > 3) Text("另有 ${events.size - 3} 筆 · 開啟日曆查看", fontSize = 13.sp)
                }
            }
        }
    }

    @Composable private fun ReadingCard(modifier: Modifier = Modifier) {
        Card("繼續閱讀", "靜讀天下專業版", {
            Action(if (widgetId < 0) "開啟" else "設定") { if (widgetId < 0) openApp(MoonWidget.PACKAGE) else addWidget() }
        }, modifier = modifier) {
            if (widgetId < 0) {
                Text("把最近閱讀的書，留在首頁。", fontSize = 18.sp)
                Text("加入書架後可顯示封面、書名與進度；請選「最近閱讀」。", fontSize = 14.sp, color = Color.DarkGray)
                Action("加入閱讀書架") { addWidget() }
            } else key(widgetId) {
                AndroidView(factory = {
                    moon.view().apply {
                        setPadding(0, 0, 0, 0)
                        addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                            if (right-left != oldRight-oldLeft || bottom-top != oldBottom-oldTop) {
                                val density = resources.displayMetrics.density
                                val w = ((right-left)/density).toInt().coerceAtLeast(1)
                                val h = ((bottom-top)/density).toInt().coerceAtLeast(1)
                                updateAppWidgetSize(null, w, h, w, h)
                            }
                        }
                    }
                }, modifier = Modifier.fillMaxWidth().height(224.dp))
                if (status.isNotEmpty()) Text(status, fontSize = 12.sp)
            }
        }
    }

    @Composable private fun FavoritesCard() {
        val chosen = favorites.mapNotNull { pkg -> apps.find { it.packageName == pkg } }.take(6)
        Card("我的 APP", "", { Action("編輯") { chooseApps = true } }) {
            chosen.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { app ->
                        Column(Modifier.weight(1f).clickable { openApp(app.packageName) }.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Image(app.icon.asImageBitmap(), contentDescription = null, modifier = Modifier.size(47.5.dp), colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }))
                            Spacer(Modifier.height(5.dp))
                            Text(app.label, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    repeat(3-row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }

    @Composable private fun Action(label: String, action: () -> Unit) {
        TextButton(onClick = action, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text(label, fontSize = 15.sp, color = Color.Black) }
    }
    @Composable private fun CalendarPicker() {
        var chosen by remember { mutableStateOf(selectedCalendars ?: snapshot.calendars.filter { it.google }.map { it.id.toString() }.toSet()) }
        AlertDialog(onDismissRequest = { chooseCalendars = false }, title = { Text("顯示哪些行事曆") },
            text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                if (snapshot.calendars.isEmpty()) Text("請先在 Google 日曆完成同步。")
                snapshot.calendars.forEach { cal ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = cal.id.toString() in chosen, onCheckedChange = { yes -> chosen = if (yes) chosen + cal.id.toString() else chosen - cal.id.toString() })
                        Text(cal.name + if (cal.google) " · Google" else "", fontSize = 16.sp)
                    }
                }
            } }, confirmButton = { Action("儲存") {
                selectedCalendars = chosen.toSet(); prefs.edit().putStringSet("calendars", chosen.toSet()).apply()
                chooseCalendars = false; reloadAgenda()
            } }, dismissButton = { Action("取消") { chooseCalendars = false } })
    }
    @Composable private fun AppPicker() {
        val installedPkgs = remember(apps) { apps.map { it.packageName }.toSet() }
        var chosen by remember(favorites, installedPkgs) { mutableStateOf(favorites.filter { it in installedPkgs }) }
        AlertDialog(onDismissRequest = { chooseApps = false }, title = { Text("我的 APP（最多六個）") },
            text = { Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState())) {
                apps.forEach { app -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = app.packageName in chosen, onCheckedChange = { yes ->
                        if (!yes) chosen = chosen - app.packageName
                        else if (chosen.size < 6) chosen = chosen + app.packageName
                        else message("請先取消一個 App，再加入新的。")
                    })
                    Text(app.label, fontSize = 16.sp)
                } }
            } }, confirmButton = { Action("儲存") { favorites = chosen; prefs.edit().putString("favorites", chosen.joinToString("|")).apply(); chooseApps = false } },
            dismissButton = { Action("取消") { chooseApps = false } })
    }
}
