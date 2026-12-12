// molauncher contributors: added or modified for the reading dashboard, 2026-12-03. SPDX-License-Identifier: Apache-2.0
package com.saranomy.nolauncher

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun WeatherPanel(now: ZonedDateTime, refreshToken: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { WeatherRepository(context.applicationContext) }
    var city by remember { mutableStateOf(repository.city()) }
    var data by remember(city.key) { mutableStateOf(repository.cached(city)) }
    var failed by remember(city.key) { mutableStateOf(false) }
    var loading by remember(city.key) { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    val attempts = remember { mutableMapOf<String, Long>() }
    var handledRefresh by remember { mutableIntStateOf(refreshToken) }
    val time = now.toInstant().toEpochMilli()
    // The parent only advances its clock while visible. No worker, alarm, GPS,
    // or background refresh; minute ticks normally just check the local cache.
    LaunchedEffect(city.key, time / 60_000, refreshToken) {
        val force = refreshToken != handledRefresh
        handledRefresh = refreshToken
        val actualNow = System.currentTimeMillis()
        if (WeatherRules.shouldFetch(data, city, actualNow, attempts[city.key] ?: 0L, force)) {
            attempts[city.key] = actualNow
            loading = true
            try {
                data = withContext(Dispatchers.IO) { repository.forecast(city) }
                failed = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { loading = false }
        }
    }
    val today = data?.takeIf { WeatherRules.usable(it, city, time) }
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Text(city.name + " ▾", fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clickable { choosing = true }.semantics { contentDescription = "設定天氣城市：${city.name}" })
        if (today != null) {
            val kind = WeatherRules.kind(today.code)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WeatherIcon(kind, Modifier.size(32.dp))
                Text("${today.temp.roundToInt()}°C", fontSize = 25.sp, fontWeight = FontWeight.Medium)
                Text(kind.label, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        } else Text(if (loading) "讀取天氣…" else "天氣暫無資料", fontSize = 19.sp, modifier = Modifier.padding(vertical = 3.dp))
        val stale = today != null && (failed || time - today.fetchedAt >= WeatherRules.CACHE_MS)
        val updated = today?.let { Instant.ofEpochMilli(it.fetchedAt).atZone(now.zone).format(DateTimeFormatter.ofPattern("HH:mm")) }
        val range = today?.let { "${it.low.roundToInt()}–${it.high.roundToInt()}°" }
        val label = when {
            today != null && stale -> "$range · 快取 $updated"
            today != null -> "$range · 現在天氣 $updated"
            failed -> "更新失敗，稍後重試"
            else -> "現在天氣"
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$label · ", fontSize = 10.sp, color = Color.DarkGray, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Text("Open-Meteo", fontSize = 10.sp, color = Color.DarkGray, maxLines = 1,
                modifier = Modifier.clickable { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://open-meteo.com/"))) } })
        }
    }
    if (choosing) WeatherCityPicker(repository, city, onDismiss = { choosing = false }) { selected ->
        repository.saveCity(selected)
        city = selected
        choosing = false
    }
}

@Composable
private fun WeatherCityPicker(repository: WeatherRepository, selected: WeatherCity, onDismiss: () -> Unit, onSelect: (WeatherCity) -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf(emptyList<WeatherCity>()) }
    var searching by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = onDismiss, title = { Text("天氣城市") }, text = {
        Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState())) {
            Text("目前：${selected.name}。點選城市即可儲存。", fontSize = 14.sp)
            Row {
                WeatherCity.QUICK.forEach { city -> TextButton(onClick = { onSelect(city) }) { Text(city.name, color = Color.Black) } }
            }
            OutlinedTextField(query, onValueChange = { query = it; results = emptyList(); message = "" }, label = { Text("搜尋城市（中文或英文）") },
                singleLine = true, enabled = !searching, modifier = Modifier.fillMaxWidth())
            TextButton(enabled = query.trim().length >= 2 && !searching, onClick = {
                searching = true
                message = ""
                scope.launch {
                    try {
                        results = withContext(Dispatchers.IO) { repository.search(query) }
                        if (results.isEmpty()) message = "找不到城市，請嘗試英文名稱。"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = "搜尋失敗，請檢查網路後再試。" }
                    finally { searching = false }
                }
            }) { Text(if (searching) "搜尋中…" else "搜尋", color = Color.Black) }
            if (message.isNotEmpty()) Text(message, fontSize = 14.sp)
            results.forEach { city ->
                Column(Modifier.fillMaxWidth().clickable { onSelect(city) }.padding(vertical = 10.dp)) {
                    Text(city.name, fontSize = 17.sp)
                    Text(city.region, fontSize = 12.sp, color = Color.DarkGray)
                }
            }
            Text("顯示所選城市的目前天氣與當日高低溫。資料：Open-Meteo；城市：GeoNames。", fontSize = 12.sp, color = Color.DarkGray)
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("關閉", color = Color.Black) } })
}

/** Small monochrome vector symbols, drawn locally for the e-ink screen. */
@Composable
private fun WeatherIcon(kind: WeatherKind, modifier: Modifier = Modifier) {
    Canvas(modifier.semantics { contentDescription = kind.label }) {
        val s = size.minDimension
        val stroke = s * .045f
        fun point(x: Float, y: Float) = Offset(x * s, y * s)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(Color.Black, point(x1,y1), point(x2,y2), stroke, StrokeCap.Round)
        fun sun(cx: Float, cy: Float, r: Float) {
            drawCircle(Color.Black, s * r, point(cx,cy), style = Stroke(stroke))
            repeat(8) { i -> val a = i * Math.PI / 4
                line(cx + cos(a).toFloat() * r * 1.5f, cy + sin(a).toFloat() * r * 1.5f,
                    cx + cos(a).toFloat() * r * 1.9f, cy + sin(a).toFloat() * r * 1.9f)
            }
        }
        fun cloud() {
            val p = Path().apply {
                moveTo(s*.22f,s*.67f)
                cubicTo(s*.02f,s*.67f,s*.02f,s*.35f,s*.25f,s*.36f)
                cubicTo(s*.3f,s*.1f,s*.66f,s*.1f,s*.73f,s*.37f)
                cubicTo(s*.98f,s*.32f,s*1.02f,s*.67f,s*.8f,s*.67f)
                close()
            }
            drawPath(p, Color.White)
            drawPath(p, Color.Black, style = Stroke(stroke))
        }
        when (kind) {
            WeatherKind.SUN -> sun(.5f,.5f,.22f)
            WeatherKind.PARTLY_CLOUDY -> { sun(.28f,.26f,.13f); cloud() }
            WeatherKind.FOG -> { cloud(); line(.14f,.78f,.86f,.78f); line(.24f,.91f,.76f,.91f) }
            WeatherKind.RAIN, WeatherKind.DRIZZLE, WeatherKind.FREEZING_RAIN -> {
                cloud(); for (x in listOf(.3f,.53f,.76f)) line(x,.77f,x-.06f,.93f)
            }
            WeatherKind.SNOW -> { cloud(); for (x in listOf(.3f,.7f)) {
                line(x,.77f,x,.97f); line(x-.08f,.82f,x+.08f,.92f); line(x-.08f,.92f,x+.08f,.82f)
            } }
            WeatherKind.THUNDER -> { cloud(); line(.56f,.7f,.4f,.85f); line(.4f,.85f,.58f,.85f); line(.58f,.85f,.44f,.99f) }
            WeatherKind.CLOUD -> cloud()
            WeatherKind.UNKNOWN -> { drawCircle(Color.Black, s*.34f, point(.5f,.5f), style=Stroke(stroke)); line(.28f,.5f,.72f,.5f) }
        }
    }
}
