// molauncher contributors: added or modified for the reading dashboard, 2026-12-03. SPDX-License-Identifier: Apache-2.0
package com.saranomy.nolauncher

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class WeatherCity(val name: String, val latitude: Double, val longitude: Double, val zone: String, val region: String = "") {
    val key: String get() = "$latitude,$longitude,$zone"
    fun today(now: Long): LocalDate = Instant.ofEpochMilli(now).atZone(ZoneId.of(zone)).toLocalDate()
    companion object {
        val TAIPEI = WeatherCity("台北市", 25.05306, 121.52639, "Asia/Taipei", "台灣")
        val QUICK = listOf(TAIPEI,
            WeatherCity("台中市", 24.1469, 120.6839, "Asia/Taipei", "台灣"),
            WeatherCity("高雄市", 22.61626, 120.31333, "Asia/Taipei", "台灣"))
    }
}

data class WeatherForecast(
    val cityKey: String,
    val date: LocalDate,
    val temp: Double,
    val low: Double,
    val high: Double,
    val code: Int,
    val fetchedAt: Long
)
enum class WeatherKind(val label: String) {
    SUN("晴"), PARTLY_CLOUDY("晴時多雲"), CLOUD("陰"), FOG("霧"), DRIZZLE("毛毛雨"),
    RAIN("雨"), FREEZING_RAIN("凍雨"), SNOW("雪"), THUNDER("雷雨"), UNKNOWN("未知")
}
object WeatherRules {
    const val CACHE_MS = 30 * 60 * 1000L
    fun kind(code: Int): WeatherKind = when (code) {
        0, 1 -> WeatherKind.SUN
        2 -> WeatherKind.PARTLY_CLOUDY
        3 -> WeatherKind.CLOUD
        45, 48 -> WeatherKind.FOG
        51, 53, 55 -> WeatherKind.DRIZZLE
        56, 57, 66, 67 -> WeatherKind.FREEZING_RAIN
        61, 63, 65, 80, 81, 82 -> WeatherKind.RAIN
        71, 73, 75, 77, 85, 86 -> WeatherKind.SNOW
        95, 96, 97, 99 -> WeatherKind.THUNDER
        else -> WeatherKind.UNKNOWN
    }
    fun usable(data: WeatherForecast?, city: WeatherCity, now: Long): Boolean = data != null &&
        data.cityKey == city.key && data.date == city.today(now) &&
        data.temp.isFinite() && data.low.isFinite() && data.high.isFinite() && data.low <= data.high
    fun shouldFetch(data: WeatherForecast?, city: WeatherCity, now: Long, lastAttempt: Long, force: Boolean): Boolean {
        val sinceAttempt = now - lastAttempt
        if (lastAttempt != 0L && sinceAttempt >= 0 && sinceAttempt < if (force) 10_000 else 15 * 60_000) return false
        return force || !usable(data, city, now) || now - data!!.fetchedAt !in 0 until CACHE_MS
    }
}

class WeatherRepository(context: Context) {
    private val prefs = context.getSharedPreferences("weather", Context.MODE_PRIVATE)
    fun city(): WeatherCity = runCatching { decodeCity(JSONObject(prefs.getString("city", "")!!)) }.getOrDefault(WeatherCity.TAIPEI)
    fun saveCity(city: WeatherCity) { prefs.edit().putString("city", encodeCity(city).toString()).apply() }
    fun cached(city: WeatherCity): WeatherForecast? = runCatching {
        val j = JSONObject(prefs.getString("forecast:${city.key}", "")!!)
        WeatherForecast(
            city.key,
            LocalDate.parse(j.getString("date")),
            j.getDouble("temp"),
            j.getDouble("low"),
            j.getDouble("high"),
            j.getInt("code"),
            j.getLong("fetchedAt")
        )
    }.getOrNull()

    fun forecast(city: WeatherCity): WeatherForecast {
        // Query Open-Meteo `current` weather rather than `daily.weather_code`,
        // because Open-Meteo's daily weather_code reports max(hourly) across 24h
        // and turns the entire day rainy if any single nocturnal hour has drizzle.
        val json = get("https://api.open-meteo.com/v1/forecast?latitude=${city.latitude}&longitude=${city.longitude}" +
            "&current=temperature_2m,weather_code&daily=temperature_2m_min,temperature_2m_max&temperature_unit=celsius&timezone=${encode(city.zone)}&forecast_days=2")
        val current = json.getJSONObject("current")
        val temp = current.getDouble("temperature_2m")
        val code = current.getInt("weather_code")
        val daily = json.getJSONObject("daily")
        val dates = daily.getJSONArray("time")
        val now = System.currentTimeMillis()
        val today = city.today(now)
        val index = (0 until dates.length()).firstOrNull { dates.getString(it) == today.toString() }
            ?: throw IOException("Missing forecast for selected city's current day")
        val low = daily.getJSONArray("temperature_2m_min").getDouble(index)
        val high = daily.getJSONArray("temperature_2m_max").getDouble(index)
        val data = WeatherForecast(city.key, today, temp, low, high, code, now)
        if (!WeatherRules.usable(data, city, now)) throw IOException("Invalid weather data")
        prefs.edit().putString("forecast:${city.key}", JSONObject().put("date", today.toString()).put("temp", temp)
            .put("low", low).put("high", high).put("code", data.code).put("fetchedAt", now).toString()).apply()
        return data
    }

    fun search(query: String): List<WeatherCity> {
        val json = get("https://geocoding-api.open-meteo.com/v1/search?name=${encode(query.trim())}&count=8&language=zh&format=json")
        val rows = json.optJSONArray("results") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i -> runCatching {
            val j = rows.getJSONObject(i)
            decodeCity(j).copy(region = listOf(j.optString("admin1"), j.optString("country")).filter { it.isNotBlank() }.distinct().joinToString(" · "))
        }.getOrNull() }.distinctBy { it.key }
    }

    private fun decodeCity(j: JSONObject): WeatherCity {
        val city = WeatherCity(j.getString("name"), j.getDouble("latitude"), j.getDouble("longitude"), j.getString("timezone"), j.optString("region"))
        require(city.name.isNotBlank() && city.latitude in -90.0..90.0 && city.longitude in -180.0..180.0)
        ZoneId.of(city.zone)
        return city
    }
    private fun encodeCity(city: WeatherCity) = JSONObject().put("name", city.name).put("latitude", city.latitude)
        .put("longitude", city.longitude).put("timezone", city.zone).put("region", city.region)
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun get(url: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode != 200) throw IOException("Weather service unavailable (${conn.responseCode})")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally { conn.disconnect() }
    }
}
