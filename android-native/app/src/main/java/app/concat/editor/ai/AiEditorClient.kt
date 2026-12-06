// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 TernakRejeki (TerKlipCut)

package app.concat.editor.ai

import app.concat.editor.api.ProjectView
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class AiChatMessage(
    val role: String, // "user" or "assistant"
    val text: String,
    val appliedOps: Int = 0,
    val isError: Boolean = false,
)

data class AiPlanResult(
    val reply: String,
    val commands: List<JSONObject>,
)

/**
 * Sends the user's editing prompt + current timeline state to either:
 *  - Google Gemini Developer API directly (BYOK free tier from AI Studio), or
 *  - A custom HTTP server / Local Dev Bridge (e.g. Node.js wrapping local CLI or VPS/Vercel gateway).
 *
 * Both providers return the same JSON contract:
 *   { "reply": "Penjelasan singkat", "commands": [ { "op": "..." }, ... ] }
 */
object AiEditorClient {

    fun buildProjectSnapshot(view: ProjectView?, position: Double, selectedClipId: String?): JSONObject {
        val out = JSONObject()
        out.put("playheadSeconds", position)
        out.put("selectedClipId", selectedClipId ?: JSONObject.NULL)
        if (view == null) return out
        out.put("name", view.name)
        out.put("width", view.width)
        out.put("height", view.height)
        out.put("fps", view.fps)
        out.put("duration", view.duration)
        out.put("canUndo", view.canUndo)
        out.put("canRedo", view.canRedo)

        val tracks = JSONArray()
        view.tracks.forEach { t ->
            tracks.put(
                JSONObject()
                    .put("id", t.id)
                    .put("visible", t.visible)
                    .put("muted", t.muted)
                    .put("isCaptions", t.captions != null),
            )
        }
        out.put("tracks", tracks)

        val clips = JSONArray()
        view.clips.forEach { c ->
            val obj = JSONObject()
                .put("id", c.id)
                .put("trackId", c.trackId)
                .put("mediaId", c.mediaId)
                .put("name", c.name)
                .put("kind", c.kind.name)
                .put("start", c.start)
                .put("duration", c.duration)
                .put("end", c.end)
                .put("volume", c.volume)
                .put("speed", c.speed)
                .put("muted", c.muted)
                .put("opacity", c.opacity)
                .put("scale", c.scale)
                .put("offsetX", c.offsetX)
                .put("offsetY", c.offsetY)
                .put("rotation", c.rotation)
            c.text?.optString("content")?.takeIf { it.isNotEmpty() }?.let { obj.put("textContent", it) }
            clips.put(obj)
        }
        out.put("clips", clips)

        val media = JSONArray()
        view.media.forEach { m ->
            media.put(
                JSONObject()
                    .put("id", m.id)
                    .put("name", m.name)
                    .put("kind", m.kind)
                    .put("duration", m.duration ?: JSONObject.NULL),
            )
        }
        out.put("media", media)
        return out
    }

    suspend fun planEdit(
        settings: AiSettings,
        prompt: String,
        history: List<AiChatMessage>,
        projectSnapshot: JSONObject,
    ): AiPlanResult = withContext(Dispatchers.IO) {
        when (settings.mode) {
            AiMode.GEMINI -> callGemini(settings, prompt, history, projectSnapshot)
            AiMode.BRIDGE -> callBridge(settings, prompt, history, projectSnapshot)
        }
    }

    private fun callGemini(
        settings: AiSettings,
        prompt: String,
        history: List<AiChatMessage>,
        projectSnapshot: JSONObject,
    ): AiPlanResult {
        val model = settings.geminiModel.trim().ifBlank { AiSettings.DEFAULT_GEMINI_MODEL }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${settings.geminiApiKey.trim()}"

        val contents = JSONArray()
        // Include last 6 turns of conversation for step-by-step editing context
        history.takeLast(6).forEach { msg ->
            if (!msg.isError) {
                val geminiRole = if (msg.role == "assistant") "model" else "user"
                contents.put(
                    JSONObject()
                        .put("role", geminiRole)
                        .put("parts", JSONArray().put(JSONObject().put("text", msg.text))),
                )
            }
        }
        val userPayload = "CURRENT_TIMELINE_JSON:\n$projectSnapshot\n\nUSER_REQUEST:\n$prompt"
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userPayload))),
        )

        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))))
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("responseMimeType", "application/json"),
            )

        val responseText = postJson(endpoint, body.toString(), headers = emptyMap())
        val root = JSONObject(responseText)
        val text = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text")
            ?: throw IllegalStateException("Gemini tidak mengembalikan teks respons.")

        return parsePlanJson(text)
    }

    private fun callBridge(
        settings: AiSettings,
        prompt: String,
        history: List<AiChatMessage>,
        projectSnapshot: JSONObject,
    ): AiPlanResult {
        val histJson = JSONArray()
        history.takeLast(8).forEach { msg ->
            if (!msg.isError) {
                histJson.put(JSONObject().put("role", msg.role).put("text", msg.text))
            }
        }
        val body = JSONObject()
            .put("prompt", prompt)
            .put("history", histJson)
            .put("project", projectSnapshot)
            .put("systemPrompt", SYSTEM_PROMPT)

        val headers = LinkedHashMap<String, String>()
        if (settings.bridgeToken.isNotBlank()) {
            headers["Authorization"] = "Bearer ${settings.bridgeToken.trim()}"
        }
        val responseText = postJson(settings.bridgeUrl.trim(), body.toString(), headers = headers)
        return parsePlanJson(responseText)
    }

    private fun postJson(urlStr: String, jsonBody: String, headers: Map<String, String>): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 90_000
            doInput = true
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(jsonBody)
                writer.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
            } ?: ""
            if (code !in 200..299) {
                val hint = try {
                    JSONObject(text).optJSONObject("error")?.optString("message")
                        ?.ifBlank { null }
                        ?: JSONObject(text).optString("error").ifBlank { null }
                } catch (_: Exception) {
                    null
                }
                throw IllegalStateException("HTTP $code: ${hint ?: text.take(240)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun parsePlanJson(raw: String): AiPlanResult {
        val cleaned = extractJsonObject(raw)
        val obj = JSONObject(cleaned)
        val reply = obj.optString("reply").ifBlank { "Perintah selesai diproses." }
        val arr = obj.optJSONArray("commands") ?: JSONArray()
        val commands = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { commands.add(it) }
        }
        return AiPlanResult(reply = reply, commands = commands)
    }

    private fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) return trimmed
        val fenced = Regex("```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```").find(trimmed)?.groupValues?.getOrNull(1)
        if (fenced != null) return fenced
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) return trimmed.substring(start, end + 1)
        throw IllegalStateException("Respons AI bukan JSON valid: ${trimmed.take(180)}")
    }

    const val SYSTEM_PROMPT = """You are TerKlipCut AI, an assistant embedded inside the TerKlipCut Android video editor.
You receive CURRENT_TIMELINE_JSON and a USER_REQUEST (usually in Indonesian or English).
Return ONLY a valid JSON object with this exact shape:
{
  "reply": "Short friendly explanation in the user's language of what you did (or why you couldn't).",
  "commands": [ ... ]
}

Each item in "commands" must be one of the following valid TerKlipCut / concat-api operations (times in seconds, use exact IDs from CURRENT_TIMELINE_JSON):

1. Split clip(s) at time:
   {"op": "splitClips", "clipIds": ["<clipId>"], "time": 2.5}
2. Trim clip edge ("start" or "end") by delta seconds:
   {"op": "trimClip", "clipId": "<clipId>", "edge": "end", "delta": -1.0, "ripple": true}
3. Remove clip(s):
   {"op": "removeClips", "clipIds": ["<clipId>"], "ripple": true}
4. Duplicate clip(s):
   {"op": "duplicateClips", "clipIds": ["<clipId>"]}
5. Change clip speed (e.g. 0.5, 1.5, 2.0):
   {"op": "setClipSpeed", "clipId": "<clipId>", "speed": 1.5, "ripple": true}
6. Update clip properties (volume 0..2, muted bool, opacity 0..1, fadeIn/fadeOut seconds, flipH bool, text style):
   {"op": "updateClip", "clipId": "<clipId>", "patch": {"volume": 0.3, "muted": false, "opacity": 1.0, "fadeIn": 0.5, "fadeOut": 0.5}}
7. Transform clip (scale default 1.0, offsetX/offsetY fraction -0.5..0.5, rotation degrees):
   {"op": "setClipTransform", "clipId": "<clipId>", "scale": 1.15, "offsetX": 0.0, "offsetY": 0.0, "rotation": 0.0}
8. Move clip(s):
   {"op": "moveClips", "moves": [{"clipId": "<clipId>", "start": 0.0, "trackId": "<trackId>"}]}
9. Add text/title overlay (fontSize is fraction of frame height, e.g. 0.06..0.10):
   {"op": "addTextClip", "trackId": null, "above": true, "start": 0.0, "duration": 3.0, "style": {"content": "Judul Hook!", "fontSize": 0.08, "color": "#ffe600", "fontWeight": 700}}
10. Add media clip(s) from project media bin in sequence:
   {"op": "addClipsInSequence", "mediaIds": ["<mediaId>"], "start": 0.0, "trackId": null, "ripple": false}
11. Keyframe a property ("scale", "offsetX", "offsetY", "rotation", "opacity", "volume"), "at" is 0.0..1.0 within clip:
   {"op": "setClipKey", "clipId": "<clipId>", "property": "scale", "at": 0.0, "value": 1.0}
12. Set aspect ratio / resolution (special helper):
   {"op": "_setVideo", "width": 1080, "height": 1920}
13. Undo / Redo / Seek playhead (special helpers):
   {"op": "_undo"}
   {"op": "_redo"}
   {"op": "_seek", "time": 2.0}

Rules:
- Never invent clipId, trackId, or mediaId; use only IDs present in CURRENT_TIMELINE_JSON.
- If the user says "klip ini" / "this clip", use selectedClipId if present, or the clip under playheadSeconds, or the first video clip.
- If the user asks a question or nothing needs editing, return "commands": [] and answer in "reply".
- Keep "reply" concise and natural."""
}
