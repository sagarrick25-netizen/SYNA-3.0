package com.syna.assistant.intelligence

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeatherParsingTest {

    @Test
    fun `geocode url encodes the place name`() {
        val url = WeatherParsing.buildGeocodeUrl("New York")
        assertTrue(url.startsWith("https://geocoding-api.open-meteo.com/v1/search?"))
        assertTrue(url.contains("name=New+York"))
        assertTrue(url.contains("count=1"))
    }

    @Test
    fun `forecast url uses fixed precision coordinates`() {
        val url = WeatherParsing.buildForecastUrl(28.6139, 77.2090)
        assertTrue(url.contains("latitude=28.6139"))
        assertTrue(url.contains("longitude=77.2090"))
        assertTrue(url.contains("current=temperature_2m"))
    }

    @Test
    fun `geocode response resolves the first named place`() {
        val payload = JSONObject(
            """{"results":[{"name":"Delhi","latitude":28.65,"longitude":77.23,"country":"India","admin1":"Delhi"}]}"""
        )
        val place = WeatherParsing.parseGeocode(payload)
        assertEquals("Delhi, India", place?.name)
        assertEquals(28.65, place?.latitude ?: 0.0, 0.0001)
    }

    @Test
    fun `missing or malformed geocode results stay unresolved`() {
        assertNull(WeatherParsing.parseGeocode(JSONObject("{}")))
        assertNull(WeatherParsing.parseGeocode(JSONObject("""{"results":[]}""")))
        assertNull(WeatherParsing.parseGeocode(JSONObject("""{"results":[{"name":"X"}]}""")))
    }

    @Test
    fun `forecast observation is reported with real values only`() {
        val payload = JSONObject(
            """{"current":{"time":"2026-12-14T09:00","temperature_2m":21.4,"apparent_temperature":20.9,
               "relative_humidity_2m":54,"precipitation":0.0,"weather_code":2,"wind_speed_10m":8.3}}"""
        )
        val result = WeatherParsing.parseForecast(payload, "Delhi, India")
        assertEquals(true, result?.optBoolean("ok"))
        assertEquals(true, result?.optBoolean("verified"))
        assertEquals("observed", result?.optString("state"))
        assertEquals("Partly cloudy", result?.optString("condition"))
        assertEquals(21.4, result?.optDouble("temperatureC") ?: 0.0, 0.0001)
        assertEquals("Delhi, India", result?.optString("location"))
    }

    @Test
    fun `forecast without a current temperature is unavailable`() {
        assertNull(WeatherParsing.parseForecast(JSONObject("{}"), "Delhi"))
        assertNull(WeatherParsing.parseForecast(JSONObject("""{"current":{"time":"2026-12-14T09:00"}}"""), "Delhi"))
    }

    @Test
    fun `weather codes map to readable conditions`() {
        assertEquals("Clear sky", WeatherParsing.describeWeatherCode(0))
        assertEquals("Rain", WeatherParsing.describeWeatherCode(63))
        assertEquals("Thunderstorm", WeatherParsing.describeWeatherCode(95))
        assertEquals("Unknown conditions", WeatherParsing.describeWeatherCode(1234))
    }
}
