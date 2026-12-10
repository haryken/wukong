package com.ubtrobot.mini.speech.framework.demo.directai

import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.XiaozhiMcpResponder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Đóng gói MCP Self-Control (`self.otto.*` …) cho OpenAI Realtime / Chat / Gemini Live.
 * Tên tool trên OpenAI: dấu `.` → `__` (giống WireOS).
 */
object DirectAiTools {
    private const val TAG = "DirectAiTools"
    const val END_CONVERSATION = "self.conversation.end"

    fun toOaiName(mcpName: String): String = mcpName.replace(".", "__")
    fun toMcpName(oaiName: String): String = oaiName.replace("__", ".")

    data class Result(val output: String, val end: Boolean = false, val isError: Boolean = false)

    fun execute(oaiOrMcpName: String, argsJson: String?): Result {
        val mcp = toMcpName(oaiOrMcpName.trim())
        val args = parseArgs(argsJson)
        Log.i(TAG, "tool $mcp args=${argsJson?.take(160)}")
        val body = XiaozhiMcpResponder.executeToolCallBlocking(mcp, args)
        return parseResultBody(mcp, body)
    }

    private fun parseArgs(argsJson: String?): JSONObject? {
        val s = argsJson?.trim().orEmpty()
        if (s.isEmpty()) return JSONObject()
        return try {
            JSONObject(s)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun parseResultBody(mcp: String, body: String): Result {
        return try {
            val j = JSONObject(body)
            val err = j.optBoolean("isError", false)
            val content = j.optJSONArray("content")
            val text = buildString {
                if (content != null) {
                    for (i in 0 until content.length()) {
                        val t = content.optJSONObject(i)?.optString("text").orEmpty()
                        if (t.isNotEmpty()) {
                            if (isNotEmpty()) append('\n')
                            append(t)
                        }
                    }
                }
            }.ifBlank { if (err) "error" else """{"ok":true}""" }
            val end = mcp.equals(END_CONVERSATION, ignoreCase = true) ||
                text.contains("\"end\":true")
            Result(text, end = end, isError = err)
        } catch (_: Exception) {
            Result(body.ifBlank { """{"ok":true}""" }, end = mcp.equals(END_CONVERSATION, ignoreCase = true))
        }
    }

    /** OpenAI Realtime session.tools (flat). */
    fun realtimeTools(): JSONArray {
        val out = JSONArray()
        val tools = XiaozhiMcpResponder.listTools()
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            val name = t.optString("name")
            if (name.isBlank()) continue
            val schema = t.optJSONObject("inputSchema")
                ?: JSONObject().put("type", "object").put("properties", JSONObject())
            out.put(
                JSONObject()
                    .put("type", "function")
                    .put("name", toOaiName(name))
                    .put("description", t.optString("description"))
                    .put("parameters", schema)
            )
        }
        return out
    }

    /** Chat Completions tools. */
    fun chatTools(): JSONArray {
        val out = JSONArray()
        val tools = XiaozhiMcpResponder.listTools()
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            val name = t.optString("name")
            if (name.isBlank()) continue
            val schema = t.optJSONObject("inputSchema")
                ?: JSONObject().put("type", "object").put("properties", JSONObject())
            out.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", toOaiName(name))
                            .put("description", t.optString("description"))
                            .put("parameters", schema)
                    )
            )
        }
        return out
    }

    /**
     * Gemini Live functionDeclarations (giữ tên MCP có dấu chấm).
     * Bỏ self.emotion.show: native-audio sau toolResponse hay đọc lại nguyên câu vừa nói.
     */
    fun geminiFunctionDecls(): JSONArray {
        val out = JSONArray()
        val tools = XiaozhiMcpResponder.listTools()
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            val name = t.optString("name")
            if (name.isBlank()) continue
            if (name.equals("self.emotion.show", ignoreCase = true)) continue
            val schema = t.optJSONObject("inputSchema")
            val props = schema?.optJSONObject("properties")
            val d = JSONObject()
                .put("name", name)
                .put("description", t.optString("description"))
                .put("behavior", "BLOCKING")
            if (props != null && props.length() > 0) {
                d.put("parameters", sanitizeGeminiSchema(schema))
            }
            out.put(d)
        }
        return out
    }

    private fun sanitizeGeminiSchema(schema: JSONObject?): JSONObject {
        if (schema == null) return JSONObject().put("type", "object")
        val allowed = setOf(
            "type", "description", "enum", "properties", "required",
            "items", "minimum", "maximum", "format", "nullable",
            "minItems", "maxItems", "minLength", "maxLength", "pattern"
        )
        fun clean(v: Any?): Any? {
            val m = v as? JSONObject ?: return v
            val out = JSONObject()
            val keys = m.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k !in allowed) continue
                val child = m.get(k)
                out.put(
                    k,
                    when (k) {
                        "properties" -> {
                            val props = child as? JSONObject ?: JSONObject()
                            val cleaned = JSONObject()
                            val pk = props.keys()
                            while (pk.hasNext()) {
                                val n = pk.next()
                                cleaned.put(n, clean(props.get(n)))
                            }
                            cleaned
                        }
                        "items" -> clean(child)
                        else -> child
                    }
                )
            }
            return out
        }
        return clean(schema) as JSONObject
    }
}
