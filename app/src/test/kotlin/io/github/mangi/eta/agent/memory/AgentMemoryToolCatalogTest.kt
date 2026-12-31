package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.agent.model.catalog.AgentMemoryToolCatalog
import io.github.mangi.eta.data.repository.AgentMemoryStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentMemoryToolCatalogTest {
    @Test
    fun schemaBudgetsShareStoreLimitsAndReadOnlyHidesWrite() {
        val writable = JSONArray().also { AgentMemoryToolCatalog.appendTo(it, writable = true) }
        val readProperties = function(writable, "memory_get")
            .getJSONObject("parameters")
            .getJSONObject("properties")
        assertEquals(
            AgentMemoryStore.MAX_QUERY_CHARS,
            readProperties.getJSONObject("query").getInt("maxLength"),
        )
        assertEquals(
            AgentMemoryStore.MAX_READ_CHARS,
            readProperties.getJSONObject("max_chars").getInt("maximum"),
        )
        assertEquals(
            AgentMemoryStore.MIN_READ_CHARS,
            readProperties.getJSONObject("max_chars").getInt("minimum"),
        )

        val writeProperties = function(writable, "memory_write")
            .getJSONObject("parameters")
            .getJSONObject("properties")
        assertEquals(
            AgentMemoryStore.MAX_WRITE_CONTENT_CHARS,
            writeProperties.getJSONObject("content").getInt("maxLength"),
        )
        assertEquals(
            64,
            writeProperties.getJSONObject("revision").getInt("minLength"),
        )
        assertEquals(
            64,
            writeProperties.getJSONObject("revision").getInt("maxLength"),
        )

        val readOnly = JSONArray().also { AgentMemoryToolCatalog.appendTo(it, writable = false) }
        val names = (0 until readOnly.length()).map { index ->
            readOnly.getJSONObject(index).getJSONObject("function").getString("name")
        }
        assertEquals(listOf("memory_get"), names)
    }

    private fun function(tools: JSONArray, name: String): JSONObject {
        for (index in 0 until tools.length()) {
            val function = tools.getJSONObject(index).getJSONObject("function")
            if (function.getString("name") == name) return function
        }
        error("missing tool schema: $name")
    }
}
