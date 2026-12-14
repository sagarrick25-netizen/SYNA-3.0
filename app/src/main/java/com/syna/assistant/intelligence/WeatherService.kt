package com.syna.assistant.intelligence

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Current-weather retrieval with honest failure reporting.
 *
 * Weather is never inferred from the model or from the clock. A value is
 * returned only after a successful geocode/forecast response. If a location is
 * unavailable (permission denied, no last-known fix, unknown city), the tool
 * says so and asks for a city instead of inventing data.
 */
class WeatherService(
    private val context: Context,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
) {

    data class Place(val name: String, val latitude: Double, val longitude: Double)

    fun currentWeather(locationQuery: String = ""): JSONObject {
        val placeResult = resolvePlace(locationQuery)
        if (placeResult.first == null) return placeResult.second!!
        val place = placeResult.first!!
        val url = WeatherParsing.buildForecastUrl(place.latitude, place.longitude)
        val payload = try {
            getJson(url)
        } catch (error: Exception) {
            return JSONObject().put("ok", false).put("state", "weather_unavailable")
                .put("error", "Weather data could not be retrieved: ${error.message ?: error.javaClass.simpleName}")
        }
        val weather = WeatherParsing.parseForecast(payload, place.name)
        return weather ?: JSONObject().put("ok", false).put("state", "weather_unavailable")
            .put("error", "The weather service returned no current observation for ${place.name}.")
    }

    /** @return a resolved place, or null plus the honest failure object. */
    private fun resolvePlace(locationQuery: String): Pair<Place?, JSONObject?> {
        val query = locationQuery.trim()
        if (query.isNotEmpty()) {
            val url = WeatherParsing.buildGeocodeUrl(query)
            val payload = try {
                getJson(url)
            } catch (error: Exception) {
                return null to JSONObject().put("ok", false).put("state", "geocode_unavailable")
                    .put("error", "Could not look up '$query': ${error.message ?: error.javaClass.simpleName}")
            }
            val place = WeatherParsing.parseGeocode(payload)
                ?: return null to JSONObject().put("ok", false).put("state", "location_not_found")
                    .put("error", "No place matched '$query'. Ask the user for a more specific city name.")
            return place to null
        }

        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            return null to JSONObject().put("ok", false).put("state", "location_permission_required")
                .put("needsLocation", true)
                .put("error", "Location permission is not granted. Ask the user which city they mean.")
        }
        val location = lastKnownLocation() ?: return null to JSONObject().put("ok", false)
            .put("state", "location_unavailable").put("needsLocation", true)
            .put("error", "No recent device location is available. Ask the user which city they mean.")
        return Place("your current location", location.latitude, location.longitude) to null
    }

    private fun lastKnownLocation(): Location? {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        return providers.mapNotNull { provider ->
            try {
                manager.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }.maxByOrNull { it.time }
    }

    private fun getJson(url: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "SYNA-Android/3.1 (weather)")
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) error("empty response")
            return JSONObject(body)
        }
    }
}

/** Pure URL builders and parsers, unit-tested without Android or network. */
internal object WeatherParsing {

    fun buildGeocodeUrl(query: String): String =
        "https://geocoding-api.open-meteo.com/v1/search?name=${URLEncoder.encode(query, "UTF-8")}" +
            "&count=1&language=en&format=json"

    fun buildForecastUrl(latitude: Double, longitude: Double): String {
        val lat = String.format(java.util.Locale.US, "%.4f", latitude)
        val lon = String.format(java.util.Locale.US, "%.4f", longitude)
        val fields = "temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m"
        return "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=$fields&timezone=auto"
    }

    fun parseGeocode(payload: JSONObject): WeatherService.Place? {
        val results = payload.optJSONArray("results") ?: return null
        if (results.length() == 0) return null
        val first = results.optJSONObject(0) ?: return null
        val name = first.optString("name").trim()
        if (name.isEmpty()) return null
        val latitude = first.optDouble("latitude", Double.NaN)
        val longitude = first.optDouble("longitude", Double.NaN)
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        val region = first.optString("admin1").trim()
        val country = first.optString("country").trim()
        val display = listOf(name, region, country)
            .filter { it.isNotBlank() && !it.equals(name, ignoreCase = true) }
            .distinct()
            .fold(name) { acc, part -> "$acc, $part" }
        return WeatherService.Place(display, latitude, longitude)
    }

    fun parseForecast(payload: JSONObject, placeName: String): JSONObject? {
        val current = payload.optJSONObject("current") ?: return null
        val temperature = current.optDouble("temperature_2m", Double.NaN)
        if (!temperature.isFinite()) return null
        val code = current.optInt("weather_code", -1)
        return JSONObject().apply {
            put("ok", true)
            put("verified", true)
            put("state", "observed")
            put("location", placeName)
            put("condition", describeWeatherCode(code))
            put("weatherCode", code)
            put("temperatureC", temperature)
            put("apparentTemperatureC", current.optDouble("apparent_temperature", Double.NaN))
            put("humidityPercent", current.optDouble("relative_humidity_2m", Double.NaN))
            put("precipitationMm", current.optDouble("precipitation", Double.NaN))
            put("windKph", current.optDouble("wind_speed_10m", Double.NaN))
            put("observedAt", current.optString("time", ""))
            put("source", "Open-Meteo")
        }
    }

    /** WMO weather interpretation codes used by Open-Meteo. */
    fun describeWeatherCode(code: Int): String = when (code) {
        0 -> "Clear sky"
        1 -> "Mainly clear"
        2 -> "Partly cloudy"
        3 -> "Overcast"
        45, 48 -> "Fog"
        51, 53, 55 -> "Drizzle"
        56, 57 -> "Freezing drizzle"
        61, 63, 65 -> "Rain"
        66, 67 -> "Freezing rain"
        71, 73, 75 -> "Snow"
        77 -> "Snow grains"
        80, 81, 82 -> "Rain showers"
        85, 86 -> "Snow showers"
        95 -> "Thunderstorm"
        96, 99 -> "Thunderstorm with hail"
        else -> "Unknown conditions"
    }
}
