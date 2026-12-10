package com.syna.assistant.brain

import com.syna.assistant.config.ModelsCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket

class ProviderCatalogManagerTest {
    @Test fun `catalog refresh uses configured endpoint and provider credential then caches exact IDs`() {
        CatalogServer("""{"data":[{"id":"manual/exact-model","name":"Exact Model","context_length":64000}]}""").use { server ->
            val catalog = ModelsCatalog.parse("""
              {"version":2,"providers":{"groq":{"enabled":true,"catalog_endpoint":"http://127.0.0.1:${server.port}/openai/v1/models"}}}
            """)
            var cache = ""
            val manager = ProviderCatalogManager(catalog, { provider -> if (provider == "groq") "test-key" else "" }, { cache }, { cache = it })
            val result = manager.refresh(force = true)

            assertEquals(setOf("groq"), result.refreshedProviders)
            assertTrue(result.failedProviders.isEmpty())
            assertEquals(listOf("manual/exact-model"), result.entries.map { it.modelId })
            assertTrue(server.request.startsWith("get /openai/v1/models"))
            assertTrue(server.request.contains("authorization: bearer test-key"))
            assertTrue(cache.contains("manual/exact-model"))
        }
    }

    @Test fun `failed catalog refresh preserves last known good data`() {
        CatalogServer("{}", status = 503).use { server ->
            val catalog = ModelsCatalog.parse("""
              {"version":2,"providers":{"groq":{"enabled":true,"catalog_endpoint":"http://127.0.0.1:${server.port}/models"}}}
            """)
            var cache = """{"refreshed_at":1,"providers":{"groq":{"refreshed_at":1,"models":[{"id":"known/model","name":"Known"}]}}}"""
            val manager = ProviderCatalogManager(catalog, { "test-key" }, { cache }, { cache = it }, now = { 86_400_000L * 10 })
            val result = manager.refresh(force = true)
            assertEquals(setOf("groq"), result.failedProviders)
            assertEquals(listOf("known/model"), result.entries.map { it.modelId })
            assertTrue(cache.contains("known/model"))
        }
    }

    private class CatalogServer(private val response: String, private val status: Int = 200) : AutoCloseable {
        private val socket = ServerSocket(0)
        val port: Int get() = socket.localPort
        @Volatile var request = ""
            private set
        private val worker = Thread { runCatching { socket.accept().use(::serve) } }.apply { isDaemon = true; start() }

        private fun serve(client: Socket) {
            client.soTimeout = 3_000
            val input = BufferedInputStream(client.getInputStream())
            val headers = mutableListOf<String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                headers += line
            }
            request = headers.joinToString("\n").lowercase()
            val bytes = response.toByteArray()
            val reason = if (status == 200) "OK" else "Service Unavailable"
            client.getOutputStream().apply {
                write("HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes)
                flush()
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.US_ASCII.name())
                if (b == '\n'.code) return bytes.toString(Charsets.US_ASCII.name()).removeSuffix("\r")
                bytes.write(b)
            }
        }

        override fun close() {
            runCatching { socket.close() }
            runCatching { worker.join(2_000) }
        }
    }
}
