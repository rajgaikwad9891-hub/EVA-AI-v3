package com.eva.ai.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.IOException
import java.io.StringReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Real-time sources: Open-Meteo (weather), Frankfurter/ECB (currency), Google News RSS (headlines). */
class LiveData {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    private fun get(url: String): String {
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) throw GeminiException("The service returned HTTP ${r.code}.")
                return r.body?.string().orEmpty()
            }
        } catch (e: IOException) {
            throw GeminiException("No internet connection or the service is unreachable.")
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    suspend fun weather(city: String): String = withContext(Dispatchers.IO) {
        val geo = JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?count=1&name=${enc(city)}"))
        val place = geo.optJSONArray("results")?.optJSONObject(0)
            ?: throw GeminiException("Could not find a place called \"$city\".")
        val lat = place.getDouble("latitude"); val lon = place.getDouble("longitude")
        val label = place.optString("name") + (place.optString("country").takeIf { it.isNotEmpty() }?.let { ", $it" } ?: "")
        val w = JSONObject(
            get(
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
                    "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&forecast_days=1&timezone=auto"
            )
        )
        val c = w.getJSONObject("current")
        val d = w.getJSONObject("daily")
        "Weather in $label: ${c.getDouble("temperature_2m")}°C (feels ${c.getDouble("apparent_temperature")}°C), " +
            "${wmo(c.getInt("weather_code"))}, humidity ${c.getInt("relative_humidity_2m")}%, " +
            "wind ${c.getDouble("wind_speed_10m")} km/h. Today: ${d.getJSONArray("temperature_2m_min").getDouble(0)}–" +
            "${d.getJSONArray("temperature_2m_max").getDouble(0)}°C, rain chance " +
            "${d.getJSONArray("precipitation_probability_max").optInt(0)}%. (Source: Open-Meteo)"
    }

    suspend fun currency(amount: Double, from: String, to: String): String = withContext(Dispatchers.IO) {
        val f = from.uppercase().trim(); val t = to.uppercase().trim()
        val j = JSONObject(get("https://api.frankfurter.dev/v1/latest?amount=$amount&base=$f&symbols=$t"))
        val v = j.getJSONObject("rates").optDouble(t, Double.NaN)
        if (v.isNaN()) throw GeminiException("No rate available for $f → $t.")
        "$amount $f = ${"%.2f".format(v)} $t (rate date ${j.optString("date")}; Source: Frankfurter / ECB reference rates)"
    }

    suspend fun news(topic: String?): String = withContext(Dispatchers.IO) {
        val url = if (topic.isNullOrBlank()) "https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en"
        else "https://news.google.com/rss/search?q=${enc(topic)}&hl=en-IN&gl=IN&ceid=IN:en"
        val xml = get(url)
        val p = XmlPullParserFactory.newInstance().newPullParser()
        p.setInput(StringReader(xml))
        val titles = mutableListOf<String>()
        var inItem = false
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT && titles.size < 6) {
            when (ev) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "item" -> inItem = true
                    "title" -> if (inItem) titles.add(p.nextText())
                }
                XmlPullParser.END_TAG -> if (p.name == "item") inItem = false
            }
            ev = p.next()
        }
        if (titles.isEmpty()) throw GeminiException("No headlines found.")
        "Latest headlines${if (topic.isNullOrBlank()) "" else " on \"$topic\""}:\n" +
            titles.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n") + "\n(Source: Google News RSS)"
    }

    private fun wmo(code: Int) = when (code) {
        0 -> "clear sky"; 1, 2 -> "partly cloudy"; 3 -> "overcast"; 45, 48 -> "fog"
        51, 53, 55 -> "drizzle"; 61, 63, 65 -> "rain"; 71, 73, 75 -> "snow"
        80, 81, 82 -> "rain showers"; 95, 96, 99 -> "thunderstorm"; else -> "mixed conditions"
    }
}
