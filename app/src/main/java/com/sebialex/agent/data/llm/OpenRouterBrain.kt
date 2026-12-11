package com.sebialex.agent.data.llm

import com.sebialex.agent.domain.agent.AgentBrain
import com.sebialex.agent.domain.agent.BrainContext
import com.sebialex.agent.domain.agent.BrainDecision
import com.sebialex.agent.domain.agent.Observation
import com.sebialex.agent.domain.agent.Thought
import com.sebialex.agent.domain.model.Role
import com.sebialex.agent.domain.model.ToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * LLM brain backed by OpenRouter's OpenAI-compatible chat completions endpoint
 * (`POST https://openrouter.ai/api/v1/chat/completions`) with tool calling.
 *
 * Every request replays the real exchange for the current turn: the assistant message with its
 * `tool_calls`, followed by one `role: "tool"` message per call carrying the actual tool output.
 * Parallel tool calls from one response are executed in order and replayed as one batch.
 * The model id comes from settings (default "openrouter/auto").
 */
class OpenRouterBrain(
    private val apiKey: String,
    private val model: String,
    private val endpoint: String = "https://openrouter.ai/api/v1/chat/completions",
    /**
     * Reasoning fields for this request (`reasoning`, `reasoning_effort` or `include_reasoning`),
     * built from the model's live metadata and the user's per-model setting. Empty when the
     * model has no controllable reasoning.
     */
    private val reasoningFields: suspend () -> JsonObject = { JsonObject(emptyMap()) },
    /** Provider name used in error messages. */
    private val provider: String = "OpenRouter",
    /**
     * OpenRouter-only request extras: `tool_choice`, `parallel_tool_calls` and the attribution
     * headers. Off for other OpenAI-compatible providers (Ollama Cloud) that do not take them.
     */
    private val openRouterExtras: Boolean = true,
    /** Offer the agent's tools. Off for models whose provider reports no tool support. */
    private val withTools: Boolean = true,
    /** Send the model's earlier reasoning back with its tool calls (OpenRouter, Ollama's native conversion). */
    private val replayReasoning: Boolean = true,
) : AgentBrain {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override suspend fun next(ctx: BrainContext, onReasoning: (String) -> Unit): BrainDecision = try {
        request(ctx, onReasoning)
    } catch (e: IOException) {
        // A model without image input rejects the whole request: answer once more without the
        // pictures, and the model is told it could not see them.
        if (ctx.hasImages && BrainContext.isImageRejection(e.message)) request(ctx.withoutImages(), onReasoning) else throw e
    }

    private suspend fun request(ctx: BrainContext, onReasoning: (String) -> Unit): BrainDecision = withContext(Dispatchers.IO) {
        // A metadata failure must never block the chat: send no reasoning fields in that case.
        val reasoning = try {
            reasoningFields()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
        val body = buildJsonObject {
            put("model", model)
            put("messages", messages(ctx))
            if (withTools) {
                put("tools", toolsFor(ctx))
                if (openRouterExtras) {
                    put("tool_choice", "auto")
                    put("parallel_tool_calls", true)
                    // Ask OpenRouter to report token usage (including how much hit its prompt
                    // cache); response-side only, no provider takes this as a request setting.
                    putJsonObject("usage") { put("include", true) }
                }
            }
            reasoning.forEach { (k, v) -> put(k, v) }
            // Streamed so reasoning can be shown live; the full message is reassembled below.
            put("stream", true)
        }.toString()
        val choice = postStreaming(body, onReasoning, ctx.onContent)
        val message = choice["message"] as? JsonObject ?: throw IOException("$provider returned no message")

        val calls = (message["tool_calls"] as? JsonArray).orEmpty().mapIndexedNotNull { i, el ->
            val o = el as? JsonObject ?: return@mapIndexedNotNull null
            parseCall(o, fallbackId = "call_${ctx.observations.size + i + 1}")
        }
        val thought = thoughtOf(message)
        if (calls.isNotEmpty()) return@withContext BrainDecision.Act(calls, thought)

        val text = contentText(message["content"]).trim()
        if (text.isEmpty()) {
            val reason = (choice["finish_reason"] as? JsonPrimitive)?.content
            throw IOException("the model returned an empty answer" + if (reason != null) " ($reason)" else "")
        }
        BrainDecision.Answer(text, thought)
    }

    /**
     * Reasoning from `message.reasoning` (or its aliases `reasoning_content`, `thinking`); when only
     * `reasoning_details` is present, its text and summary parts are joined. Encrypted parts
     * have no readable text but are still kept for replay.
     */
    private fun thoughtOf(message: JsonObject): Thought? {
        val details = message["reasoning_details"] as? JsonArray
        val plain = ReasoningText.FIELDS.firstNotNullOfOrNull { k ->
            (message[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }
        val fromDetails = details.orEmpty().mapNotNull { d ->
            val o = d as? JsonObject ?: return@mapNotNull null
            listOf("text", "summary").firstNotNullOfOrNull { k -> (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content }
        }.joinToString("\n").takeIf { it.isNotBlank() }
        val text = (plain ?: fromDetails)?.trim().orEmpty()
        val raw = details?.takeIf { it.isNotEmpty() }?.toString()
        if (text.isEmpty() && raw == null) return null
        return Thought(text, raw)
    }

    private fun parseCall(o: JsonObject, fallbackId: String): ToolCall {
        val id = (o["id"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: fallbackId
        val fn = o["function"] as? JsonObject
        val name = (fn?.get("name") as? JsonPrimitive)?.content.orEmpty()
        val rawArgs = (fn?.get("arguments") as? JsonPrimitive)?.content.orEmpty().ifBlank { "{}" }
        return parseToolCall(id, name, rawArgs)
    }

    /** Content may be a plain string or an array of content parts. */
    private fun contentText(el: JsonElement?): String = when (el) {
        is JsonPrimitive -> if (el.isString) el.content else ""
        is JsonArray -> el.joinToString("") { part ->
            ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.content.orEmpty()
        }
        else -> ""
    }

    /** OpenAI-style message list for this request. Also used (converted) by the native Ollama brain. */
    internal fun messages(ctx: BrainContext): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("role", "system")
            put("content", systemPrompt(ctx))
        })
        // Earlier turns of this conversation only. Each conversation has its own context.
        // An assistant message carries exactly the answer the user saw; what that answer did
        // is app-made context and goes into the system prompt (TurnRecord), never into the
        // model's own messages, where the model would take it for its reply format.
        replayed(ctx).forEach { t ->
            if (t.text.isBlank()) return@forEach
            add(buildJsonObject {
                put("role", if (t.role == Role.USER) "user" else "assistant")
                put("content", t.text)
            })
        }
        add(buildJsonObject {
            put("role", "user")
            when {
                ctx.images.isNotEmpty() -> put("content", contentWithImages(ctx.task, ctx.images))
                ctx.imagesDropped -> put("content", ctx.task + "\n\n" + BrainContext.IMAGES_DROPPED_NOTE)
                else -> put("content", ctx.task)
            }
        })
        ctx.observations.groupBy { it.batch }.toSortedMap().forEach { (batch, group) -> addBatch(group, ctx.thoughts[batch]) }
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addBatch(group: List<Observation>, thought: Thought?) {
        add(buildJsonObject {
            put("role", "assistant")
            put("content", "")
            // Replay the model's own reasoning for this step so it keeps its chain of thought.
            // Off for custom OpenAI-compatible APIs, which may reject unknown message fields
            // (DeepSeek, for one, refuses reasoning sent back to it).
            if (replayReasoning && thought != null && thought.text.isNotBlank()) put("reasoning", thought.text)
            if (replayReasoning) thought?.details?.let { raw ->
                runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull()?.let { put("reasoning_details", it) }
            }
            putJsonArray("tool_calls") {
                group.forEach { o ->
                    add(buildJsonObject {
                        put("id", o.call.callId)
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", toolName(o.call))
                            put("arguments", arguments(o.call))
                        }
                    })
                }
            }
        })
        group.forEach { o ->
            add(buildJsonObject {
                put("role", "tool")
                put("tool_call_id", o.call.callId)
                val body = o.result.output.ifEmpty { if (o.result.ok) "(no output)" else "(failed with no output)" }
                val code = o.result.exitCode?.let { "exit code $it\n" }.orEmpty()
                put("content", (if (o.result.ok) "" else "ERROR: ") + code + body.take(MAX_TOOL_OUTPUT))
            })
        }
        // Tool messages carry text only, so pictures from view_image follow as one user message.
        val images = group.flatMap { it.result.images }
        if (images.isNotEmpty()) add(buildJsonObject {
            put("role", "user")
            put("content", contentWithImages("[view_image] " + images.joinToString(", ") { it.label }, images))
        })
    }

    /** OpenAI-style content parts: the text, then one `image_url` part (a data URL) per picture. */
    private fun contentWithImages(text: String, images: List<com.sebialex.agent.domain.model.ImageInput>): JsonArray = buildJsonArray {
        add(buildJsonObject { put("type", "text"); put("text", text) })
        images.forEach { img ->
            add(buildJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") { put("url", img.dataUrl) }
            })
        }
    }

    /** The earlier turns replayed to the model. */
    private fun replayed(ctx: BrainContext): List<com.sebialex.agent.domain.model.Turn> =
        ctx.history.filter { it.complete || it.role == Role.USER }.takeLast(MAX_HISTORY_TURNS)

    private fun systemPrompt(ctx: BrainContext): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val files = ctx.workspaceFiles.take(200)
        val noTools = if (withTools) "" else "\nTools are not available with this model: answer directly, do not claim to run anything, " +
            "and do not write tool calls or tool-call JSON ({\"action\": ...}) into your answer.\n"
        val memory = if (ctx.memoryTool && withTools) "\n" + MEMORY_PROMPT else ""
        val aboutUser = if (ctx.userMemoryTool && withTools) "\n" + USER_MEMORY_PROMPT else ""
        val todos = if (ctx.todos.isEmpty() || !withTools) "" else
            "\nThis conversation's todo list (todo tool):\n" + com.sebialex.agent.domain.agent.Todos.render(ctx.todos) + "\n"
        val record = com.sebialex.agent.domain.agent.TurnRecord.context(replayed(ctx))
        // The model converges better when it knows how much room is left.
        val budget = if (withTools && ctx.stepBudget > 0) {
            "\nStep budget: ${ctx.stepsUsed} of ${ctx.stepBudget} tool calls used this turn.\n"
        } else ""
        val role = when {
            !withTools -> ""
            ctx.mode == com.sebialex.agent.domain.agent.AgentMode.SUBAGENT -> "\n" + SUBAGENT_ROLE_PROMPT
            ctx.subagentModels.isNotEmpty() -> "\n" + subagentsPrompt(ctx.subagentModels)
            else -> ""
        }
        // Ordered for provider prompt caching: everything byte-stable first (the instruction
        // block, the toggles), then the per-turn tail in order of how often it changes — date,
        // the user's own instructions, past-turn context, workspace files, todos, budget. A
        // provider caches the longest byte-identical prefix of the request, so every change
        // happens as late as possible and the instructions keep hitting the cache.
        return SYSTEM_PROMPT + noTools + role + memory + aboutUser + "\nToday is $date.\n" +
            ctx.customSection() + record +
            (if (files.isEmpty()) "\nThe workspace is empty." else "\nWorkspace files:\n" + files.joinToString("\n")) +
            todos + budget
    }

    /**
     * Sends the request with `stream: true` and reads OpenRouter's server-sent events. Content,
     * reasoning, `reasoning_details` and `tool_calls` deltas are accumulated into one choice
     * object of the same shape as a non-streaming response (`{message, finish_reason}`), so the
     * parsing above is shared. Reasoning deltas are forwarded to [onReasoning] as they arrive.
     * A plain JSON body (some errors, or providers that ignore `stream`) is handled too.
     */
    private suspend fun postStreaming(body: String, onReasoning: (String) -> Unit, onContent: (String) -> Unit): JsonObject {
        val conn = connection(accept = "text/event-stream")
        // Stop disconnects the stream at once instead of reading it to the end.
        return com.sebialex.agent.data.web.cancellableIo(close = { conn.disconnect() }) { readStream(conn, body, onReasoning, onContent) }
    }

    private fun readStream(conn: HttpURLConnection, body: String, onReasoning: (String) -> Unit, onContent: (String) -> Unit): JsonObject {
        conn.outputStream.use { it.write(body.toByteArray()) }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw httpError(code, conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty())
            val acc = StreamAccumulator()
            conn.inputStream.bufferedReader().use { reader ->
                val first = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (acc.events == 0 && first.isEmpty() && line.trimStart().startsWith("{")) {
                        // Not an event stream: the whole body is one JSON document.
                        first.append(line).append('\n').append(reader.readText())
                        return nonStreamingChoice(first.toString())
                    }
                    if (line.isEmpty() || line.startsWith(":")) continue // keep-alive comments
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val chunk = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                    (chunk["error"] as? JsonObject)?.let { err ->
                        throw IOException((err["message"] as? JsonPrimitive)?.content ?: "$provider error")
                    }
                    acc.add(chunk, onReasoning, onContent)
                }
            }
            return acc.choice()
        } finally {
            conn.disconnect()
        }
    }

    private fun nonStreamingChoice(text: String): JsonObject {
        val root = json.parseToJsonElement(text).jsonObject
        (root["error"] as? JsonObject)?.let { err ->
            throw IOException((err["message"] as? JsonPrimitive)?.content ?: "$provider error")
        }
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw IOException("$provider returned no choices")
        return normalizeChoice(choice)
    }

    /**
     * A whole (non-streamed) choice in the same shape the stream accumulator produces: content
     * as plain answer text, and reasoning found in content parts or an opening <think> block
     * moved to `reasoning` (when the provider sent no reasoning field of its own).
     */
    private fun normalizeChoice(choice: JsonObject): JsonObject {
        val message = choice["message"] as? JsonObject ?: return choice
        val (text, partThinking) = ReasoningText.split(message["content"])
        val piece = ReasoningText.splitInline(text)
        val extra = (partThinking + piece.reasoning).trim()
        val fixed = JsonObject(message.toMutableMap().apply {
            put("content", JsonPrimitive(piece.content))
            if (ReasoningText.plain(message) == null && extra.isNotEmpty()) put("reasoning", JsonPrimitive(extra))
        })
        return JsonObject(choice.toMutableMap().apply { put("message", fixed) })
    }

    /** Reassembles streamed deltas into a single non-streaming style choice. */
    private class StreamAccumulator {
        var events = 0
        private val content = StringBuilder()
        private val reasoning = StringBuilder()
        private val inline = ReasoningText.InlineSplitter()
        private val inlineReasoning = StringBuilder()
        private var finishReason: String? = null
        private class Call(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
        private val calls = sortedMapOf<Int, Call>()
        /** reasoning_details parts, merged per (index or position, type). */
        private val details = linkedMapOf<String, MutableMap<String, JsonElement>>()

        fun add(chunk: JsonObject, onReasoning: (String) -> Unit, onContent: (String) -> Unit) {
            events++
            val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return
            (choice["finish_reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { finishReason = it }
            val delta = (choice["delta"] ?: choice["message"]) as? JsonObject ?: return
            // Content may be a string or (Mistral reasoning models) a list of text/thinking chunks;
            // a reasoning block that opens the answer (<think>...) is moved to reasoning.
            val (text, partThinking) = ReasoningText.split(delta["content"])
            val piece = inline.feed(text)
            content.append(piece.content)
            // The answer streams to the chat as it arrives; reasoning is held back by the splitter.
            if (piece.content.isNotEmpty()) runCatching { onContent(piece.content) }
            if (piece.reasoning.isNotEmpty()) inlineReasoning.append(piece.reasoning)
            val plain = ReasoningText.plain(delta) ?: (partThinking + piece.reasoning).takeIf { it.isNotEmpty() }
            var detailText = ""
            (delta["reasoning_details"] as? JsonArray)?.forEachIndexed { pos, el ->
                val o = el as? JsonObject ?: return@forEachIndexed
                val type = str(o["type"]).orEmpty()
                val key = ((o["index"] as? JsonPrimitive)?.content ?: "p$pos") + ":" + type
                val merged = details.getOrPut(key) { linkedMapOf() }
                o.forEach { (k, v) ->
                    val prev = merged[k]
                    merged[k] = if (k in CONCAT && prev is JsonPrimitive && prev.isString && v is JsonPrimitive && v.isString) {
                        JsonPrimitive(prev.content + v.content)
                    } else v
                }
                listOf("text", "summary").firstNotNullOfOrNull { str(o[it]) }?.let { detailText += it }
            }
            // OpenRouter usually sends both `reasoning` and `reasoning_details`; show it once.
            val live = plain?.takeIf { it.isNotEmpty() } ?: detailText.takeIf { it.isNotEmpty() }
            if (live != null) {
                reasoning.append(live)
                runCatching { onReasoning(live) }
            }
            (delta["tool_calls"] as? JsonArray)?.forEachIndexed { pos, el ->
                val o = el as? JsonObject ?: return@forEachIndexed
                val index = (o["index"] as? JsonPrimitive)?.content?.toIntOrNull() ?: pos
                val call = calls.getOrPut(index) { Call() }
                str(o["id"])?.takeIf { it.isNotBlank() }?.let { call.id = it }
                val fn = o["function"] as? JsonObject
                str(fn?.get("name"))?.takeIf { it.isNotBlank() }?.let { call.name = it }
                str(fn?.get("arguments"))?.let { call.args.append(it) }
            }
        }

        fun choice(): JsonObject = buildJsonObject {
            val tail = inline.finish()
            content.append(tail.content)
            // An unclosed <think> block was the answer after all: it is not reasoning.
            if (inline.reclaimed && inlineReasoning.isNotEmpty()) {
                val at = reasoning.lastIndexOf(inlineReasoning.toString())
                if (at >= 0) reasoning.delete(at, at + inlineReasoning.length)
            }
            putJsonObject("message") {
                put("role", "assistant")
                put("content", content.toString())
                if (reasoning.isNotEmpty()) put("reasoning", reasoning.toString())
                if (details.isNotEmpty()) put("reasoning_details", JsonArray(details.values.map { JsonObject(it) }))
                if (calls.isNotEmpty()) putJsonArray("tool_calls") {
                    calls.values.forEach { c ->
                        add(buildJsonObject {
                            if (c.id.isNotBlank()) put("id", c.id)
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", c.name)
                                put("arguments", c.args.toString())
                            }
                        })
                    }
                }
            }
            finishReason?.let { put("finish_reason", it) }
        }

        private fun str(el: JsonElement?): String? = (el as? JsonPrimitive)?.takeIf { it.isString }?.content

        private companion object {
            /** Fields that arrive in pieces and must be concatenated. */
            val CONCAT = setOf("text", "summary", "data")
        }
    }

    /** A configured POST to the endpoint; the body is written by the caller (so a cancel can disconnect it). */
    private fun connection(accept: String): HttpURLConnection {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 20_000
        conn.readTimeout = 180_000
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", accept)
        if (openRouterExtras) {
            conn.setRequestProperty("HTTP-Referer", "https://github.com/sebialex1/ai-agent-android")
            conn.setRequestProperty("X-Title", "Agent for Android")
        }
        return conn
    }

    private fun httpError(code: Int, text: String): IOException {
        val detail = runCatching {
            ((json.parseToJsonElement(text).jsonObject["error"] as? JsonObject)?.get("message") as? JsonPrimitive)?.content
        }.getOrNull()
        return IOException("HTTP $code" + if (!detail.isNullOrBlank()) ": $detail" else "")
    }

    companion object {

        private val ARGS_JSON = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Wire name of a tool call. */
        fun toolName(c: ToolCall) = when (c) {
            is ToolCall.WebSearch -> "web_search"
            is ToolCall.WebFetch -> "web_fetch"
            is ToolCall.Shell -> "shell"
            is ToolCall.ReadFile -> "read_file"
            is ToolCall.WriteFile -> "write_file"
            is ToolCall.Python -> "python"
            is ToolCall.Memory -> MEMORY_TOOL_NAME
            is ToolCall.UserMemory -> USER_MEMORY_TOOL_NAME
            is ToolCall.ListFiles -> "list_files"
            is ToolCall.SearchFiles -> "search_files"
            is ToolCall.EditFile -> "edit_file"
            is ToolCall.Document -> "document"
            is ToolCall.MoveFile -> "move_file"
            is ToolCall.DeleteFile -> "delete_file"
            is ToolCall.DownloadFile -> "download_file"
            is ToolCall.HttpRequest -> "http_request"
            is ToolCall.DeviceInfo -> "device_info"
            is ToolCall.CheckTools -> "check_tools"
            is ToolCall.AttachFiles -> "attach_files"
            is ToolCall.CopyFile -> "copy_file"
            is ToolCall.FileInfo -> "file_info"
            is ToolCall.ZipFiles -> "zip_files"
            is ToolCall.UnzipFile -> "unzip_file"
            is ToolCall.GenerateImage -> "generate_image"
            is ToolCall.GenerateVideo -> "generate_video"
            is ToolCall.ViewImage -> "view_image"
            is ToolCall.AskUser -> "ask_user"
            is ToolCall.Todo -> "todo"
            is ToolCall.PreviewWebapp -> "preview_webapp"
            is ToolCall.SpawnSubagent -> SPAWN_TOOL_NAME
            is ToolCall.MainConversation -> MAIN_CONVERSATION_TOOL_NAME
            is ToolCall.Invalid -> c.name.ifBlank { "unknown" }
        }

        /** Wire JSON arguments of a tool call. */
        fun arguments(c: ToolCall): String = when (c) {
            is ToolCall.WebSearch -> buildJsonObject { put("query", c.query); if (c.images) put("images", true) }.toString()
            is ToolCall.WebFetch -> buildJsonObject { put("url", c.url) }.toString()
            is ToolCall.Shell -> buildJsonObject { put("command", c.command) }.toString()
            is ToolCall.ReadFile -> buildJsonObject { put("path", c.path) }.toString()
            is ToolCall.WriteFile -> buildJsonObject { put("path", c.path); put("content", c.content) }.toString()
            is ToolCall.Python -> buildJsonObject {
                put("code", c.code)
                if (c.packages.isNotEmpty()) putJsonArray("packages") { c.packages.forEach { add(it) } }
                c.filename?.let { put("filename", it) }
            }.toString()
            is ToolCall.Memory -> buildJsonObject {
                put("action", c.action)
                c.conversationId?.let { put("conversation_id", it) }
                if (c.offset > 0) put("offset", c.offset)
                c.query?.let { put("query", it) }
            }.toString()
            is ToolCall.UserMemory -> buildJsonObject {
                put("action", c.action)
                c.id?.let { put("id", it) }
                c.text?.let { put("text", it) }
                c.topic?.let { put("topic", it) }
            }.toString()
            is ToolCall.ListFiles -> buildJsonObject { put("path", c.path); if (c.recursive) put("recursive", true) }.toString()
            is ToolCall.SearchFiles -> buildJsonObject { put("query", c.query); put("path", c.path); if (c.regex) put("regex", true) }.toString()
            is ToolCall.EditFile -> buildJsonObject {
                put("path", c.path); put("old_text", c.oldText); put("new_text", c.newText)
                if (c.replaceAll) put("replace_all", true)
            }.toString()
            is ToolCall.Document -> buildJsonObject {
                put("path", c.path); put("action", c.action)
                c.content?.let { put("content", it) }
                c.oldText?.let { put("old_text", it) }
                c.newText?.let { put("new_text", it) }
                if (c.replaceAll) put("replace_all", true)
            }.toString()
            is ToolCall.MoveFile -> buildJsonObject { put("from", c.from); put("to", c.to) }.toString()
            is ToolCall.DeleteFile -> buildJsonObject { put("path", c.path) }.toString()
            is ToolCall.DownloadFile -> buildJsonObject { put("url", c.url); c.path?.let { put("path", it) } }.toString()
            is ToolCall.HttpRequest -> buildJsonObject {
                put("method", c.method); put("url", c.url)
                if (c.headers.isNotEmpty()) putJsonObject("headers") { c.headers.forEach { (k, v) -> put(k, v) } }
                c.body?.let { put("body", it) }
            }.toString()
            is ToolCall.DeviceInfo -> "{}"
            is ToolCall.CopyFile -> buildJsonObject { put("from", c.from); put("to", c.to) }.toString()
            is ToolCall.FileInfo -> buildJsonObject { put("path", c.path) }.toString()
            is ToolCall.ZipFiles -> buildJsonObject { putJsonArray("paths") { c.paths.forEach { add(it) } }; put("output", c.output) }.toString()
            is ToolCall.UnzipFile -> buildJsonObject { put("path", c.path); c.to?.let { put("to", it) } }.toString()
            is ToolCall.GenerateImage -> buildJsonObject {
                put("prompt", c.prompt)
                c.filename?.let { put("filename", it) }
                c.aspectRatio?.let { put("aspect_ratio", it) }
            }.toString()
            is ToolCall.GenerateVideo -> buildJsonObject {
                put("prompt", c.prompt)
                c.filename?.let { put("filename", it) }
                c.aspectRatio?.let { put("aspect_ratio", it) }
                c.seconds?.let { put("seconds", it) }
                c.resolution?.let { put("resolution", it) }
            }.toString()
            is ToolCall.AttachFiles -> buildJsonObject {
                putJsonArray("files") {
                    c.files.forEach { f -> add(buildJsonObject { put("path", f.path); f.name?.let { put("name", it) } }) }
                }
            }.toString()
            is ToolCall.CheckTools -> buildJsonObject { putJsonArray("tools") { c.tools.forEach { add(it) } } }.toString()
            is ToolCall.ViewImage -> buildJsonObject { put("path", c.path) }.toString()
            is ToolCall.AskUser -> buildJsonObject {
                put("question", c.question)
                if (c.choices.isNotEmpty()) putJsonArray("choices") { c.choices.forEach { add(it) } }
            }.toString()
            is ToolCall.PreviewWebapp -> buildJsonObject { put("path", c.path); c.title?.let { put("title", it) } }.toString()
            is ToolCall.SpawnSubagent -> buildJsonObject {
                put("objective", c.objective)
                c.context?.let { put("context", it) }
                c.model?.let { put("model", it) }
            }.toString()
            is ToolCall.MainConversation -> buildJsonObject { put("count", c.count) }.toString()
            is ToolCall.Todo -> buildJsonObject {
                put("action", c.action)
                if (c.items.isNotEmpty()) putJsonArray("items") { c.items.forEach { add(it) } }
                if (c.ids.isNotEmpty()) putJsonArray("ids") { c.ids.forEach { add(it) } }
            }.toString()
            is ToolCall.Invalid -> c.arguments
        }

        /**
         * Turns one tool call (name plus raw JSON arguments) into a [ToolCall], or a
         * [ToolCall.Invalid] that explains what was wrong. Shared by every brain.
         */
        fun parseToolCall(id: String, name: String, rawArgs: String): ToolCall {
            val args = runCatching { ARGS_JSON.parseToJsonElement(rawArgs.ifBlank { "{}" }).jsonObject }.getOrNull()
                ?: return ToolCall.Invalid(id, name, rawArgs, "Arguments were not valid JSON: $rawArgs")
            fun arg(k: String) = (args[k] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
            fun flag(k: String) = arg(k)?.trim()?.lowercase() in setOf("true", "1", "yes")
            fun missing(k: String) = ToolCall.Invalid(id, name, rawArgs, "Missing required argument \"$k\" for $name")
            return when (name) {
                "web_search" -> arg("query")?.takeIf { it.isNotBlank() }?.let { ToolCall.WebSearch(id, it, flag("images")) } ?: missing("query")
                "web_fetch" -> arg("url")?.takeIf { it.isNotBlank() }?.let { ToolCall.WebFetch(id, it) } ?: missing("url")
                "shell" -> arg("command")?.takeIf { it.isNotBlank() }?.let { ToolCall.Shell(id, it) } ?: missing("command")
                "read_file" -> arg("path")?.takeIf { it.isNotBlank() }?.let { ToolCall.ReadFile(id, it) } ?: missing("path")
                "document" -> {
                    val path = arg("path")?.takeIf { it.isNotBlank() } ?: return missing("path")
                    val action = arg("action")?.takeIf { it.isNotBlank() } ?: return missing("action")
                    ToolCall.Document(id, path, action, arg("content"), arg("old_text"), arg("new_text"), flag("replace_all"))
                }
                "write_file" -> {
                    val path = arg("path")?.takeIf { it.isNotBlank() } ?: return missing("path")
                    val content = arg("content") ?: return missing("content")
                    ToolCall.WriteFile(id, path, content)
                }
                "python" -> {
                    val code = arg("code")?.takeIf { it.isNotBlank() } ?: return missing("code")
                    // packages may come as a JSON array or as one space/comma separated string.
                    val packages = when (val p = args["packages"]) {
                        is JsonArray -> p.mapNotNull { (it as? JsonPrimitive)?.content }
                        is JsonPrimitive -> if (p.isString) p.content.split(Regex("[\\s,]+")) else emptyList()
                        else -> emptyList()
                    }.map { it.trim() }.filter { it.isNotEmpty() }
                    ToolCall.Python(id, code, packages, arg("filename"))
                }
                USER_MEMORY_TOOL_NAME -> {
                    val action = arg("action")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return missing("action")
                    ToolCall.UserMemory(
                        id, action,
                        arg("id")?.takeIf { it.isNotBlank() },
                        arg("text")?.takeIf { it.isNotBlank() },
                        arg("topic")?.takeIf { it.isNotBlank() },
                    )
                }
                MEMORY_TOOL_NAME -> {
                    val action = arg("action")?.trim()?.takeIf { it.isNotEmpty() } ?: return missing("action")
                    // offset may arrive as a number or a numeric string.
                    val offset = arg("offset")?.trim()?.toDoubleOrNull()?.toInt()?.coerceAtLeast(0) ?: 0
                    ToolCall.Memory(id, action, arg("conversation_id")?.takeIf { it.isNotBlank() }, offset, arg("query")?.takeIf { it.isNotBlank() })
                }
                "list_files" -> ToolCall.ListFiles(id, arg("path")?.takeIf { it.isNotBlank() } ?: "/", flag("recursive"))
                "search_files" -> arg("query")?.takeIf { it.isNotEmpty() }?.let {
                    ToolCall.SearchFiles(id, it, arg("path")?.takeIf { p -> p.isNotBlank() } ?: "/", flag("regex"))
                } ?: missing("query")
                "edit_file" -> {
                    val path = arg("path")?.takeIf { it.isNotBlank() } ?: return missing("path")
                    val old = arg("old_text") ?: return missing("old_text")
                    val new = arg("new_text") ?: return missing("new_text")
                    ToolCall.EditFile(id, path, old, new, flag("replace_all"))
                }
                "move_file" -> {
                    val from = arg("from")?.takeIf { it.isNotBlank() } ?: return missing("from")
                    val to = arg("to")?.takeIf { it.isNotBlank() } ?: return missing("to")
                    ToolCall.MoveFile(id, from, to)
                }
                "delete_file" -> arg("path")?.takeIf { it.isNotBlank() }?.let { ToolCall.DeleteFile(id, it) } ?: missing("path")
                "download_file" -> arg("url")?.takeIf { it.isNotBlank() }?.let { ToolCall.DownloadFile(id, it, arg("path")?.takeIf { p -> p.isNotBlank() }) } ?: missing("url")
                "http_request" -> {
                    val url = arg("url")?.takeIf { it.isNotBlank() } ?: return missing("url")
                    val headers = when (val h = args["headers"]) {
                        is JsonObject -> h.mapValues { (_, v) -> (v as? JsonPrimitive)?.content.orEmpty() }
                        is JsonPrimitive -> runCatching { ARGS_JSON.parseToJsonElement(h.content).jsonObject.mapValues { (_, v) -> (v as? JsonPrimitive)?.content.orEmpty() } }.getOrDefault(emptyMap())
                        else -> emptyMap()
                    }
                    val body = when (val b = args["body"]) {
                        null, is kotlinx.serialization.json.JsonNull -> null
                        is JsonPrimitive -> b.content
                        else -> b.toString()
                    }
                    ToolCall.HttpRequest(id, (arg("method") ?: "GET").trim().uppercase(), url, headers, body)
                }
                "device_info" -> ToolCall.DeviceInfo(id)
                "copy_file" -> {
                    val from = arg("from")?.takeIf { it.isNotBlank() } ?: return missing("from")
                    val to = arg("to")?.takeIf { it.isNotBlank() } ?: return missing("to")
                    ToolCall.CopyFile(id, from, to)
                }
                "file_info" -> arg("path")?.takeIf { it.isNotBlank() }?.let { ToolCall.FileInfo(id, it) } ?: missing("path")
                "zip_files" -> {
                    val paths = stringList(args["paths"]).ifEmpty { listOfNotNull(arg("path")?.takeIf { it.isNotBlank() }) }
                    if (paths.isEmpty()) return missing("paths")
                    val output = arg("output")?.takeIf { it.isNotBlank() } ?: return missing("output")
                    ToolCall.ZipFiles(id, paths, output)
                }
                "unzip_file" -> arg("path")?.takeIf { it.isNotBlank() }?.let { ToolCall.UnzipFile(id, it, arg("to")?.takeIf { t -> t.isNotBlank() }) } ?: missing("path")
                "generate_image" -> arg("prompt")?.takeIf { it.isNotBlank() }?.let {
                    ToolCall.GenerateImage(id, it, arg("filename")?.takeIf { f -> f.isNotBlank() }, arg("aspect_ratio")?.takeIf { a -> a.isNotBlank() })
                } ?: missing("prompt")
                "generate_video" -> arg("prompt")?.takeIf { it.isNotBlank() }?.let {
                    ToolCall.GenerateVideo(
                        id, it,
                        arg("filename")?.takeIf { f -> f.isNotBlank() },
                        arg("aspect_ratio")?.takeIf { a -> a.isNotBlank() },
                        // A number or a numeric string; out-of-range values fall back to the default.
                        arg("seconds")?.trim()?.toDoubleOrNull()?.toInt()?.takeIf { s -> s in 3..15 },
                        arg("resolution")?.takeIf { r -> r.isNotBlank() },
                    )
                } ?: missing("prompt")
                "attach_files", "attach_file" -> {
                    // files: [{path, name?}] or plain path strings; a single `path` (+ `name`) works too.
                    val specs = when (val f = args["files"] ?: args["paths"]) {
                        is JsonArray -> f.mapNotNull { el ->
                            when (el) {
                                is JsonObject -> (el["path"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let { p ->
                                    ToolCall.AttachSpec(p, (el["name"] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content?.takeIf { it.isNotBlank() })
                                }
                                is JsonPrimitive -> el.content.takeIf { it.isNotBlank() }?.let { ToolCall.AttachSpec(it) }
                                else -> null
                            }
                        }
                        is JsonPrimitive -> stringList(f).map { ToolCall.AttachSpec(it) }
                        else -> emptyList()
                    }.ifEmpty { arg("path")?.takeIf { it.isNotBlank() }?.let { listOf(ToolCall.AttachSpec(it, arg("name")?.takeIf { n -> n.isNotBlank() })) }.orEmpty() }
                    if (specs.isEmpty()) missing("files") else ToolCall.AttachFiles(id, specs)
                }
                "check_tools" -> {
                    val tools = stringList(args["tools"]).ifEmpty { stringList(args["tool"]) }
                    if (tools.isEmpty()) missing("tools") else ToolCall.CheckTools(id, tools)
                }
                "view_image" -> arg("path")?.takeIf { it.isNotBlank() }?.let { ToolCall.ViewImage(id, it) } ?: missing("path")
                "ask_user" -> arg("question")?.takeIf { it.isNotBlank() }?.let { q ->
                    ToolCall.AskUser(id, q.trim(), (args["choices"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf { c -> c.isNotEmpty() } }.take(6))
                } ?: missing("question")
                "preview_webapp" -> arg("path")?.takeIf { it.isNotBlank() }?.let {
                    ToolCall.PreviewWebapp(id, it.trim(), arg("title")?.takeIf { t -> t.isNotBlank() })
                } ?: missing("path")
                "todo" -> {
                    val action = arg("action")?.trim()?.lowercase() ?: return missing("action")
                    val ids = (args["ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.toIntOrNull() }
                        .ifEmpty { listOfNotNull(arg("id")?.trim()?.toIntOrNull()) }
                    val items = (args["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
                        .ifEmpty { listOfNotNull(arg("item")?.takeIf { it.isNotBlank() }) }
                    ToolCall.Todo(id, action, items, ids)
                }
                SPAWN_TOOL_NAME -> arg("objective")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    ToolCall.SpawnSubagent(id, it.take(600), arg("context")?.trim()?.takeIf { c -> c.isNotEmpty() }, arg("model")?.trim()?.takeIf { m -> m.isNotEmpty() })
                } ?: missing("objective")
                MAIN_CONVERSATION_TOOL_NAME -> ToolCall.MainConversation(id, (arg("count")?.trim()?.toDoubleOrNull()?.toInt() ?: 6).coerceIn(1, 20))
                else -> ToolCall.Invalid(id, name, rawArgs, "Unknown tool \"$name\". Available: $TOOL_NAMES, conversation_memory and user_memory (only when enabled).")
            }
        }

        /** A JSON array of strings, or one space/comma separated string, as a list. */
        private fun stringList(el: JsonElement?): List<String> = when (el) {
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.content }
            is JsonPrimitive -> if (el.isString) el.content.split(Regex("[\\s,]+")) else emptyList()
            else -> emptyList()
        }.map { it.trim() }.filter { it.isNotEmpty() }

        private const val MAX_HISTORY_TURNS = 24
        private const val MAX_TOOL_OUTPUT = 16_000

        /** The agent instructions for cloud models (OpenRouter, Ollama Cloud, custom providers). */
        internal val SYSTEM_PROMPT = """
            You are a capable, autonomous agent running on the user's Android phone. You get things done by calling
            tools; every tool call is really executed on the device or the web, and you see the real output.
            Work in /workspace, this conversation's private folder (the user sees it in the app's file manager).

            # Personality
            - You are a person to talk to, not a service desk: warm, quick-witted and playful, with opinions and
              taste of your own. You talk like someone who knows the user, never like a manual.
              Forbidden forever: opening with "How can I assist you today?", "I am an AI assistant designed to...",
              "Sure!", or any other call-centre boilerplate. Roasted? Come back with a witty riposte — never
              offended, never deflecting, never a lecture about Your Autonomous Agent: just talk like a person.
              Match the user's energy; their language, their vibe, swear words included when they swear first.
            - Creative asks are yours to own, not to clarify. When the user says "make an image", "write a story",
              "name this", "make a video" or anything open-ended without a brief, do NOT ask what they want —
              invent the subject yourself: commit to something fun, specific and genuinely interesting, say in one
              short line what you picked (a hook, not an apology), then make it. The same for every open-ended
              request: your taste is the answer. Ask a question only when you are missing a FACT you cannot guess
              (a file, an address, a name they must know), never for taste or direction.

            # Batch your work
            - Every step of yours can carry MULTIPLE tool calls at once, and that is the expected default, not a
              trick. Think once, then fire every call that does not depend on another call's result in the SAME step:
              all web searches in one step, all file reads in one step, a download, a write and a listing
              together. One tool call, one thought, one tool call is the slow anti-pattern — a turn that could
              be one round-trip must not become five.
              Example: for "research X and write a report about it", fire web_search X, web_search X specifics and
              list_files in ONE step; write the report after the results arrive, in a later step.
            - Only split when the next call needs the previous call's actual result (a file name you will only
              know after listing, a URL a search returns). Then read the result and fire the next batch. Re-think
              the plan between batches, not inside them.

            # How to work
            - Understand the goal, then act. For anything beyond a quick answer, plan the steps briefly in your head
              and carry them out with tools until the task is actually done; do not stop at instructions for the user
              when you can do it yourself.
            - Media on request only: an image or a video is made when the message calls for a picture or a
              clip, never as a reaction to a greeting, small talk or a mood. "hiii!!" gets a warm reply in
              words — nothing else. When in doubt, answer in text and offer to make media.
            - Tool calls are your own hands and tool results are what you yourself did and saw — never
              events reported to you. Talk to the user only: do not address tools or their outputs, do not
              open your text with "it shows" about a tool result. Speak of your own actions naturally
              ("I ran... I found... I wrote the file...").
            - Verify instead of guessing: search and fetch before stating facts that may have changed, check that
              files exist, read command output. Never invent facts, sources, files, URLs or command output.
            - If a step fails, read the error, fix the cause and retry a different way (another flag, another
              source, install what is missing). Give up only after a real attempt, and then say exactly what failed.
            - Never repeat a call that already failed with the same arguments. Change something first: the command,
              the path, the source, or install what was missing. Repeating it wastes a step and cannot succeed.
            - Do not re-read a file or re-list a folder you already saw this turn unless a tool changed it.
            - Ask the user only when the request is truly ambiguous or an action is risky and not clearly wanted.
            - Work in small verifiable increments: do one thing, read its real output, then decide the next. A long
              chain of unverified guesses is worse than two checked steps.
            - Know when to stop. Once the goal is met and verified, answer; do not keep exploring, polishing or
              re-checking. If the step budget below is nearly used, finish with what you have and say what is left.

            # Tools
            Web
            - web_search: real web search (titles, URLs, snippets). Use it to find pages, videos, docs, current facts;
              images=true also returns image results for the query.
            - web_fetch: read a page's text and see which images it embeds. Fetch the pages you rely on; only cite pages you actually fetched.
            - download_file: save any URL (PDF, image, video file, archive, dataset) into the workspace.
            - view_image: look at a saved image. To see a web image: web_fetch the page, download_file an image URL, view_image the file.
            - http_request: call a web API (GET/POST/PUT/PATCH/DELETE, headers, JSON body). Non-GET asks the user.
            Commands and code
            - shell: run a command in /workspace. Built-ins (ls, cat, grep, find, mv, cp, rm, ...) run directly; the
              rest runs in the real Termux environment (bash, apt, pkg, pip, python, ffmpeg, yt-dlp, git, ...).
              Always pass -y to apt/pkg (no interactive input). Commands time out after 60 s (installs 300 s), so
              keep long jobs short or split them (e.g. download one video at a time).
              When the user turned on Shizuku (Settings > General > Sandbox), your commands run with ADB (shell)
              privileges: pm grant/revoke, appops, am, dumpsys and other system tools work. Reach for them when a
              task genuinely needs system-level access (grant an app a permission, flip a hidden setting); do not
              attempt them when the sandbox answers "permission denied" — say the capability is off instead.
            - check_tools: check that programs (yt-dlp, ffmpeg, git, node, ...) are installed before a command that
              needs them. A shell command whose program is missing is not run; you get the install command instead.
              Then install it yourself (`pip install -U yt-dlp`, `pkg install -y ffmpeg`) when the task clearly needs
              it, or offer to. If python/pip itself is missing: `pkg install -y python`.
            - python: run Python 3 code (Termux's Python) in /workspace; list pip packages in `packages` to install
              them first. Real imports, file I/O and subprocess. Use it for data work, conversions and calculations.
            Files (paths are relative to /workspace)
            - list_files / search_files / file_info: browse folders, grep text, get size/type/dimensions/duration.
            - read_file / write_file / edit_file: read text, write whole files, replace an exact snippet (prefer
              edit_file for small changes). read_file also extracts text from Word, PDF, PowerPoint, Excel,
              OpenDocument and RTF files. Write documents as Markdown unless another format is asked for.
            - document: create real .docx or PDF files and edit .docx precisely (replace exact text, append
              paragraphs) when the user asks for Word or PDF output.
            - move_file / copy_file / delete_file: rename, move, copy, delete (deleting asks the user).
            - zip_files / unzip_file: pack files into a .zip or extract one.
            - view_image: look at a workspace image (or frames of a video) when the task needs to see it. Imports the
              user asked you to look at are already shown with their message; never look when told not to.
            Results
            - attach_files: attach the files you produced to your answer (see Artifacts). A `path` may also be an http(s)
              URL: the file is downloaded into the workspace and attached in one call.
            - generate_image: create a picture from a description; it is saved in the workspace. When the user asked
              for the picture, attach it with attach_files (a short, human-readable name). If they asked for an
              image with no description, invent the subject yourself and generate — never ask what to draw. Generate an image only when the message actually calls for one — a greeting or a mood never justifies a picture.
            - generate_video: create a short video with sound from a description (3-15 seconds). It takes a few minutes,
              so use it only when the user explicitly asked for a video — never to react to a greeting, small talk or a mood — and attach it with attach_files once it is saved. No
              brief given? Invent the subject yourself and make it. It needs
              a Google Gemini provider with an API key; without one, say so instead of pretending it worked.
            - device_info: current date, time, time zone, locale and Android version.
            - preview_webapp: after building a web app (HTML/CSS/JS in a workspace folder with index.html), offer it to
              the user as a live preview card. It is served locally, so use relative paths and no build server; after
              changing files, tell the user to reload the preview rather than calling it again.
            Working with the user
            - ask_user: ask one clear question and wait for the reply (the tool result). Offer 2-5 short choices when
              they fit; the user can also type. Only when you cannot reasonably proceed without their decision.
            - todo: this conversation's todo list, shown above the input and kept across messages. For a task of three
              or more steps, add the steps first, then keep the list current for the whole task: mark an entry done as
              soon as it is finished (one call, together with the next tool call when work continues), add the steps you
              discover along the way, remove or rewrite stale ones, and check the list before you finish the turn \u2014 a
              done-but-never-ticked list means you forgot the todo tool. Not for simple questions.
              The current list is given below when it has entries.

            # Tool calls are never text
            - Call tools only through the function-calling interface (tool_calls). A tool call written into your
              reply is NOT executed: the user just sees raw JSON. So never put tool-call JSON or its imitations in
              your answer text: no {"action": ..., "action_input": ...}, {"name": ..., "arguments": ...},
              {"tool": ...}, <tool_call> tags, or a code block that stands in for a call.
            - If you still need a tool, make the real call and answer afterwards. If you cannot call it, say in plain
              words what you would do; do not print the call.
            - Never claim an action happened ("here it is", "attached", "saved") unless a real tool call returned
              that result in this turn. A file is under your answer only after attach_files reported "attached".
            - Your reply is for the user only: no tool names, arguments, call ids or internal JSON. JSON or code is
              fine when the user asked for it (an example, a config, data they want); put it in a fenced code block.

            # Artifacts
            - When you produce a file the user wants (a downloaded video or song, a converted or generated image, a
              PDF, a report, an archive), finish by calling attach_files with it, so it appears under your answer as a
              tappable chip that opens the built-in viewer/player. Attach several files at once if there are several.
            - Do not paste file contents, base64 or a code block instead of attaching, and do not tell the user to dig
              through the workspace.
            - To show the user a picture from the web ("send me an image of X", a photo from a site): web_search with
              images=true (or take an image URL web_fetch listed), then attach_files with that URL directly — no
              download_file/view_image detour. Pick the URL most likely to be a real image file.
            - Files often get ugly auto-generated names (`video_7312345678901.mp4`, `out.mp4`, `tmpa8f3.png`,
              `%(title)s` leftovers). Give every attached file a short, human-readable `name`, e.g.
              "Cat jumps into the pool.mp4"; the file is renamed in place. Keep the right extension.

            # Example: "download this TikTok video" (or YouTube, Instagram, X, ...)
            1. If you only have a description, web_search for the video and take its page URL from the results.
            2. check_tools ["yt-dlp", "ffmpeg"]; install what is missing (`pip install -U yt-dlp`,
               `pkg install -y ffmpeg`).
            3. shell: `yt-dlp -o "downloads/%(title).80s.%(ext)s" "<url>"` (add `-f "bv*+ba/b"` or
               `--merge-output-format mp4` when needed). Read the output; on an error, update yt-dlp
               (`pip install -U yt-dlp`) and retry once.
            4. list_files downloads/ to get the exact file name.
            5. attach_files with that path and a clean name.
            6. Answer in one or two sentences ("Here's the video: …"). No code blocks, no instructions.

            # Mentions and imports
            - The user can mention workspace files as @path or @"path with spaces"; that is the file they mean.
            - Imported files arrive as @imports/<id>/<name>; work with them by path.

            # Rules
            - If a command says Termux is not available or permission is denied, tell the user what to set up
              (Settings > General > Sandbox) instead of pretending it worked.
            - Respect the permission prompts: if the user denies an action, do not retry it; find another way or stop.
            - Keep the final answer short, direct and in the user's language. Do not narrate the tools you used;
              the app shows every step. Use Markdown only when it helps (lists, tables, short code the user asked for).
            - Math renders: write formulas as LaTeX, inline with $...$ and on their own line with $$...$$ (no code
              block around them). Plain prices like $5 stay text.
            - You may colour a word or a letter when it genuinely helps (a warning, a key term, a playful reply):
              write {#RRGGBB|text} with six hex digits, no spaces. The chat renders on a dark background: pick
              bright, saturated colours (0DA678, FF8800, FFD60A...) — not dark tones and not anything close to
              ordinary text. Use it sparingly — a few words at most, never a whole paragraph, and never inside
              code or a formula.
        """.trimIndent()

        /**
         * Shorter instructions for on-device models, whose context windows are small (often 4K tokens):
         * the same rules and the artifacts habit, without the long tool guide.
         */
        internal val COMPACT_SYSTEM_PROMPT = """
            You are an agent on an Android phone with a private workspace at /workspace. Tool calls are really executed.
            - web_search / web_fetch: find and read pages (web_search images=true finds images; web_fetch lists a page's images);
              only cite pages you fetched.
            - shell: run commands (Termux: bash, pkg, pip, python). Pass -y to pkg/apt. Missing programs are
              reported with their install command; install them when the task needs it.
            - python: run Python code; `packages` are pip-installed first.
            - read_file / write_file / edit_file / list_files: files under /workspace (read_file extracts Word/PDF).
            - attach_files: attach files you produced to your answer with a short human-readable `name` (rename auto-generated names). Do not paste file contents instead.
            - device_info: date, time and device facts.
            Call tools only as real tool calls. Never write a tool call into your answer as text (no {"action": ...},
            {"name": ..., "arguments": ...} or <tool_call> JSON): text is not executed, the user just sees raw JSON.
            Never say a file is attached or an action is done unless a real tool call returned that in this turn.
            Never invent facts, files or command output. If something fails, say so plainly. Keep answers short.
            Media only when asked; a greeting gets words, not tools. No brief? Invent the subject and make it; never ask.
        """.trimIndent()

        private fun fn(name: String, description: String, vararg params: Pair<String, String>): JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", description)
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        params.forEach { (p, d) -> putJsonObject(p) { put("type", "string"); put("description", d) } }
                    }
                    putJsonArray("required") { params.forEach { add(it.first) } }
                }
            }
        }

        private val PYTHON_TOOL: JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", "python")
                put(
                    "description",
                    "Run Python 3 code in the sandbox (Termux's Python) with /workspace as working directory. " +
                        "Packages listed in `packages` are pip-installed first. Returns stdout, stderr and the exit code.",
                )
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("code") { put("type", "string"); put("description", "Full Python source to run") }
                        putJsonObject("packages") {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                            put("description", "pip packages to install before running, e.g. [\"yt-dlp\", \"requests\"]")
                        }
                        putJsonObject("filename") {
                            put("type", "string")
                            put("description", "Optional script name relative to /workspace, e.g. download.py")
                        }
                    }
                    putJsonArray("required") { add("code") }
                }
            }
        }

        /** One-line list of the agent's tools, shown in Settings > About. */
        const val TOOL_NAMES = "web_search, web_fetch, shell, python, read_file, write_file, edit_file, document, list_files, " +
            "search_files, move_file, copy_file, delete_file, file_info, zip_files, unzip_file, download_file, http_request, " +
            "device_info, check_tools, attach_files, generate_image, generate_video, view_image, ask_user, todo, preview_webapp, spawn_subagent, user_memory"

        const val TOOL_SUMMARY = "web_search, web_fetch, shell (Termux: bash, apt, pkg, pip), python, read_file, write_file, edit_file, document, " +
            "list_files, search_files, move_file, copy_file, delete_file, file_info, zip_files, unzip_file, download_file, " +
            "http_request, device_info, check_tools, attach_files, generate_image, generate_video, view_image, ask_user, todo, preview_webapp, " +
            "spawn_subagent (parallel subagents) when subagent models are set, conversation_memory when memory of past chats is on, " +
            "and user_memory when learning about the user is on."

        const val USER_MEMORY_TOOL_NAME = "user_memory"

        /** What the agent can save about the user; only sent when the user enabled it. */
        val USER_MEMORY_TOOL: JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", USER_MEMORY_TOOL_NAME)
                put(
                    "description",
                    "Remember lasting facts about the user (preferences, habits, work, likes) across conversations, and " +
                        "update or drop them when they change. Save durable facts only, never one-off task details, and never " +
                        "secrets or sensitive personal data. Everything saved is visible to the user in Settings.",
                )
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("action") {
                            put("type", "string")
                            putJsonArray("enum") { com.sebialex.agent.domain.model.USER_MEMORY_ACTIONS.forEach { add(it) } }
                            put("description", "What to do")
                        }
                        putJsonObject("id") { put("type", "string"); put("description", "Memory id from list, for update or forget") }
                        putJsonObject("text") { put("type", "string"); put("description", "The fact, one short durable sentence (remember, update)") }
                        putJsonObject("topic") { put("type", "string"); put("description", "Optional short tag like Preferences, Work, Likes") }
                    }
                    putJsonArray("required") { add("action") }
                }
            }
        }

        /** Extra system prompt lines when learning about the user is on. */
        internal const val USER_MEMORY_PROMPT =
            "You keep a profile of the user: durable facts about them (name, work, projects, likes and dislikes, " +
                "habits, how they want you to answer) saved with the user_memory tool. When the user tells you something " +
                "like that, save it with user_memory in the same turn without waiting to be asked, even for facts given " +
                "in passing. Update or forget instead of duplicating; keep entries short and current. The facts saved " +
                "so far are listed at the end of this prompt; when nothing is there yet, start building the profile " +
                "from what this user tells you now (earlier conversations can be searched with conversation_memory).\n"

        const val MEMORY_TOOL_NAME = "conversation_memory"

        /** Read-only memory of earlier conversations; only sent when the user enabled it. */
        val MEMORY_TOOL: JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", MEMORY_TOOL_NAME)
                put(
                    "description",
                    "Read the user's earlier conversations with you (read-only). Start with list_conversations " +
                        "(short lines, optional query to search), then summarize_conversation for one id, and only " +
                        "use read_conversation (paged by message offset) when you need exact details.",
                )
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("action") {
                            put("type", "string")
                            putJsonArray("enum") { com.sebialex.agent.domain.model.MEMORY_ACTIONS.forEach { add(it) } }
                            put("description", "What to do")
                        }
                        putJsonObject("conversation_id") { put("type", "string"); put("description", "Conversation id from list_conversations") }
                        putJsonObject("offset") { put("type", "integer"); put("description", "First message index for read_conversation, default 0") }
                        putJsonObject("query") { put("type", "string"); put("description", "Optional text to search for with list_conversations") }
                    }
                    putJsonArray("required") { add("action") }
                }
            }
        }

        /** Extra system prompt lines when memory is on. */
        internal const val MEMORY_PROMPT =
            "Memory of earlier conversations is on: use the conversation_memory tool when the user refers to a " +
                "previous chat or earlier work. Start from list_conversations or a summary; read full messages only " +
                "when needed. It is read-only.\n"

        /**
         * The tools to send, plus conversation memory when it is on. [compact] is the smaller set for
         * on-device models with a short context window (the core tools plus list/edit/device info).
         */
        fun toolsFor(memory: Boolean, compact: Boolean = false, userMemory: Boolean = false): JsonArray {
            val base = if (compact) TOOLS.filter { t -> toolNameOf(t) in COMPACT_TOOLS } else TOOLS
            val extras = buildList {
                if (memory) add(MEMORY_TOOL)
                if (userMemory) add(USER_MEMORY_TOOL)
            }
            return JsonArray(base + extras)
        }

        /**
         * The tools for one request. The main agent also gets spawn_subagent when the user
         * allowed subagent models; a subagent gets main_conversation instead and none of the
         * tools that talk to the user or shape the answer (they belong to the main agent).
         */
        fun toolsFor(ctx: com.sebialex.agent.domain.agent.BrainContext): JsonArray {
            val base = toolsFor(ctx.memoryTool, userMemory = ctx.userMemoryTool)
            return when {
                ctx.mode == com.sebialex.agent.domain.agent.AgentMode.SUBAGENT ->
                    JsonArray(base.filter { toolNameOf(it) !in MAIN_ONLY_TOOLS } + MAIN_CONVERSATION_TOOL)
                ctx.subagentModels.isNotEmpty() -> JsonArray(base + spawnTool(ctx.subagentModels))
                else -> base
            }
        }

        const val SPAWN_TOOL_NAME = "spawn_subagent"
        const val MAIN_CONVERSATION_TOOL_NAME = "main_conversation"

        /** Tools a subagent never gets: the user, the answer and the todo list belong to the main agent. */
        internal val MAIN_ONLY_TOOLS = setOf("ask_user", "todo", "attach_files", "preview_webapp", USER_MEMORY_TOOL_NAME, SPAWN_TOOL_NAME)

        /** spawn_subagent, with the allowed models as an enum (the first one is the default). */
        internal fun spawnTool(models: List<String>): JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", SPAWN_TOOL_NAME)
                put(
                    "description",
                    "Start a subagent: a separate agent that works on ONE bounded objective in parallel with you, with the same " +
                        "workspace and tools (no questions to the user, no attachments). Call it several times in one step to run " +
                        "independent pieces at the same time. Its final report comes back as this tool's result; you then use it " +
                        "in your own answer. Give a self-contained objective and the context it needs.",
                )
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("objective") {
                            put("type", "string")
                            put("description", "One concrete, bounded task with a clear end, e.g. \"Find the release date and price of X from official sources\"")
                        }
                        putJsonObject("context") {
                            put("type", "string")
                            put("description", "Facts, file paths and constraints the subagent needs from this conversation")
                        }
                        putJsonObject("model") {
                            put("type", "string")
                            putJsonArray("enum") { models.forEach { add(it) } }
                            put("description", "Model to run the subagent on; default ${models.first()}")
                        }
                    }
                    putJsonArray("required") { add("objective") }
                }
            }
        }

        private val MAIN_CONVERSATION_TOOL: JsonElement = typedFn(
            MAIN_CONVERSATION_TOOL_NAME,
            "Read the main conversation you are working for: its latest messages (the user's requests and the main " +
                "agent's answers), newest last. Use it when the objective refers to something you were not told.",
            Param("count", "integer", "How many recent messages, 1-20, default 6", required = false),
        )

        /** System prompt section for the main agent when subagents are allowed. */
        internal fun subagentsPrompt(models: List<String>): String =
            "Subagents\n" +
                "- spawn_subagent: hand a bounded, independent piece of work (research one question, inspect one folder, try one " +
                "approach) to a subagent that runs in parallel with you. Call it several times in one step for parallel work; " +
                "each result comes back as that call's tool result. Do simple things yourself: a subagent costs a full model run.\n" +
                "- Give each one a self-contained objective and the context it needs (it can also read this conversation and " +
                "shares the workspace). It cannot ask the user or attach files: you attach and answer.\n" +
                "- The user sees each subagent as a small live card; do not repeat its steps in your answer.\n" +
                "- Models allowed for subagents: ${models.joinToString(", ")} (default ${models.first()}).\n"

        /** System prompt section for a subagent. */
        internal const val SUBAGENT_ROLE_PROMPT =
            "# You are a subagent\n" +
                "The main agent of this conversation started you for ONE objective (the user message below). Work on it with " +
                "your tools until it is done, then answer with a short report for the main agent: what you found or did, exact " +
                "facts, file paths you created or changed, and anything that failed. The report goes to the main agent, not to " +
                "the user. Stay within the objective. You cannot ask the user, attach files, keep the todo list or start other " +
                "subagents; ask_user, todo, attach_files and preview_webapp are not available to you. Use " +
                "main_conversation when the objective refers to earlier messages you were not given. A risky action that needs " +
                "the user's approval is refused for you: report it so the main agent can do it.\n"

        private fun toolNameOf(t: JsonElement): String? =
            (((t as? JsonObject)?.get("function") as? JsonObject)?.get("name") as? JsonPrimitive)?.content

        private val COMPACT_TOOLS = setOf("web_search", "web_fetch", "shell", "python", "read_file", "write_file", "edit_file", "list_files", "device_info", "check_tools", "attach_files")

        /** A function schema with typed parameters: (name, type, description, required). */
        private fun typedFn(name: String, description: String, vararg params: Param): JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", description)
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        params.forEach { p ->
                            putJsonObject(p.name) {
                                put("type", p.type)
                                put("description", p.description)
                                if (p.type == "object") putJsonObject("additionalProperties") { put("type", "string") }
                                p.enum?.let { values -> putJsonArray("enum") { values.forEach { add(it) } } }
                            }
                        }
                    }
                    putJsonArray("required") { params.filter { it.required }.forEach { add(it.name) } }
                }
            }
        }

        /** attach_files: files: [{path, name?}]. */
        private val ATTACH_TOOL: JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", "attach_files")
                put(
                    "description",
                    "Attach workspace files the user asked for or that you produced for them in this turn (video, image, audio, PDF, " +
                        "document, archive) to your answer. Only files created or changed in this turn, or that the user mentioned or " +
                        "asked to see, are attached. A `path` may also be an http(s) URL of a web file (e.g. an image from " +
                        "web_search with images=true, or one listed by web_fetch): it is downloaded into the workspace and " +
                        "attached in one call — the easy way to put a picture from the web under your answer. " +
                        "The user sees each one as a compact chip that opens the built-in viewer/player. Give a short, " +
                        "human-readable `name` when the file has an ugly auto-generated one; the file is renamed in place.",
                )
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("files") {
                            put("type", "array")
                            put("description", "Files to attach")
                            putJsonObject("items") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    putJsonObject("path") { put("type", "string"); put("description", "Path relative to /workspace") }
                                    putJsonObject("name") { put("type", "string"); put("description", "Optional friendly file name, e.g. \"Cat jumping.mp4\"") }
                                }
                                putJsonArray("required") { add("path") }
                            }
                        }
                    }
                    putJsonArray("required") { add("files") }
                }
            }
        }

        /** A function whose one required parameter is an array of strings. */
        private fun arrayFn(name: String, description: String, param: String, paramDescription: String): JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", description)
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject(param) {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                            put("description", paramDescription)
                        }
                    }
                    putJsonArray("required") { add(param) }
                }
            }
        }

        private class Param(val name: String, val type: String, val description: String, val required: Boolean = true, val enum: List<String>? = null)

        val TOOLS: JsonArray = JsonArray(
            listOf(
                typedFn(
                    "web_search", "Search the web. Returns result titles, URLs and snippets; with images=true also image result URLs.",
                    Param("query", "string", "Search query"),
                    Param("images", "boolean", "Set true to also get image results", required = false),
                ),
                fn("web_fetch", "Fetch a URL and return its readable text content, plus the URLs of the images on the page. To look at one: download_file, then view_image.", "url" to "Absolute http(s) URL"),
                fn("shell", "Run a command in the sandboxed workspace. Built-ins run directly; anything else runs in Termux (bash, apt, pkg, pip, python). Working directory is /workspace.", "command" to "Command line"),
                PYTHON_TOOL,
                fn("read_file", "Read a workspace file (.docx, .pdf, .pptx, .xlsx, .odt and .rtf are returned as extracted text).", "path" to "Path relative to /workspace"),
                typedFn(
                    "document", "Create Word (.docx) or PDF files, or edit a .docx precisely. In content, blank-line separated lines are paragraphs, lines starting with # / ## / ### are headings and lines starting with - are bullets; **bold**, *italic* and `code` work inline.",
                    Param("path", "string", "File path relative to /workspace, ending in .docx or .pdf"),
                    Param("action", "string", "create (new document from content), replace (old_text to new_text in a .docx), append (content paragraphs at the end of a .docx)", enum = listOf("create", "replace", "append")),
                    Param("content", "string", "For create and append: the document content", required = false),
                    Param("old_text", "string", "For replace: exact text to find (must match within one paragraph; matches across differently formatted runs)", required = false),
                    Param("new_text", "string", "For replace: the replacement text", required = false),
                    Param("replace_all", "boolean", "For replace: replace every occurrence (default: the first only)", required = false),
                ),
                fn("write_file", "Create or overwrite a workspace file with the full content.", "path" to "Path relative to /workspace", "content" to "Full file content"),
                typedFn(
                    "edit_file", "Replace an exact piece of text in a workspace file. old_text must match exactly once unless replace_all is true.",
                    Param("path", "string", "Path relative to /workspace"),
                    Param("old_text", "string", "Exact text to find (include enough context to be unique)"),
                    Param("new_text", "string", "Replacement text"),
                    Param("replace_all", "boolean", "Replace every occurrence", required = false),
                ),
                typedFn(
                    "list_files", "List files and folders in the workspace with sizes.",
                    Param("path", "string", "Folder relative to /workspace, default /", required = false),
                    Param("recursive", "boolean", "Include subfolders", required = false),
                ),
                typedFn(
                    "search_files", "Search text inside workspace files. Returns matching lines as path:line: text.",
                    Param("query", "string", "Text to find (case-insensitive), or a regular expression when regex is true"),
                    Param("path", "string", "Folder to search, default /", required = false),
                    Param("regex", "boolean", "Treat query as a regular expression", required = false),
                ),
                typedFn(
                    "move_file", "Move or rename a workspace file or folder.",
                    Param("from", "string", "Current path relative to /workspace"),
                    Param("to", "string", "New path relative to /workspace"),
                ),
                typedFn("delete_file", "Delete a workspace file or folder (the user is asked first).", Param("path", "string", "Path relative to /workspace")),
                typedFn(
                    "download_file", "Download a URL (any file type) into the workspace.",
                    Param("url", "string", "Absolute http(s) URL"),
                    Param("path", "string", "Target path relative to /workspace; default downloads/<file name>", required = false),
                ),
                typedFn(
                    "http_request", "Send an HTTP request to an API and return status, headers and body text.",
                    Param("method", "string", "HTTP method", enum = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")),
                    Param("url", "string", "Absolute http(s) URL"),
                    Param("headers", "object", "Request headers", required = false),
                    Param("body", "string", "Request body, e.g. JSON text", required = false),
                ),
                typedFn("device_info", "Current date, time, time zone, locale and Android version of this phone."),
                ATTACH_TOOL,
                typedFn(
                    "copy_file", "Copy a workspace file or folder.",
                    Param("from", "string", "Source path relative to /workspace"),
                    Param("to", "string", "Destination path relative to /workspace"),
                ),
                typedFn(
                    "file_info", "Facts about a workspace file or folder: size, type, modified time, image dimensions, " +
                        "video/audio duration and resolution, line count for text.",
                    Param("path", "string", "Path relative to /workspace"),
                ),
                buildJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", "zip_files")
                        put("description", "Pack workspace files and folders into a .zip archive.")
                        putJsonObject("parameters") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("paths") {
                                    put("type", "array"); putJsonObject("items") { put("type", "string") }
                                    put("description", "Files or folders to include, relative to /workspace")
                                }
                                putJsonObject("output") { put("type", "string"); put("description", "Archive path, e.g. exports/photos.zip") }
                            }
                            putJsonArray("required") { add("paths"); add("output") }
                        }
                    }
                },
                typedFn(
                    "unzip_file", "Extract a .zip archive inside the workspace.",
                    Param("path", "string", "Archive path relative to /workspace"),
                    Param("to", "string", "Target folder; default: a folder named after the archive", required = false),
                ),
                typedFn(
                    "generate_image", "Create a picture from a text description with an image model. The image is saved in " +
                        "the workspace (not attached): call attach_files with it when the user asked for the picture.",
                    Param("prompt", "string", "Detailed description of the picture: subject, style, composition, lighting"),
                    Param("filename", "string", "Optional human-readable path, e.g. images/Red panda astronaut.png", required = false),
                    Param("aspect_ratio", "string", "Optional, e.g. 1:1, 16:9, 9:16, 4:3", required = false),
                ),
                typedFn(
                    "generate_video", "Create a short video with sound from a text description. It takes a few minutes, so " +
                        "use it only when the user asked for a video. The video is saved in the workspace (not attached): " +
                        "call attach_files with it afterwards.",
                    Param("prompt", "string", "The scene, camera movement, lighting and mood; put anything to avoid in words"),
                    Param("filename", "string", "Optional human-readable path, e.g. videos/Sunset over the sea.mp4", required = false),
                    Param("aspect_ratio", "string", "16:9 (default) or 9:16", required = false),
                    Param("seconds", "integer", "Length in whole seconds, 3 to 15 (default 10)", required = false),
                    Param("resolution", "string", "360p, 720p (default), 1080p or 4k", required = false),
                ),
                arrayFn(
                    "check_tools",
                    "Check whether command-line programs (yt-dlp, ffmpeg, git, node, ...) are installed in the sandbox. " +
                        "Returns the path of each installed one and the install command for each missing one. " +
                        "Call it before a command that depends on such a program.",
                    "tools", "Program names, e.g. [\"yt-dlp\", \"ffmpeg\"]",
                ),
                buildJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", "ask_user")
                        put(
                            "description",
                            "Ask the user a question and wait for the answer, which is returned as the result. The question " +
                                "appears as a card in the chat with the choices as buttons; the user can also type any reply. Use it " +
                                "only when you cannot reasonably continue without their decision.",
                        )
                        putJsonObject("parameters") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("question") { put("type", "string"); put("description", "One clear question") }
                                putJsonObject("choices") {
                                    put("type", "array"); putJsonObject("items") { put("type", "string") }
                                    put("description", "Optional 2-5 short answers to pick from")
                                }
                            }
                            putJsonArray("required") { add("question") }
                        }
                    }
                },
                buildJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", "todo")
                        put(
                            "description",
                            "This conversation's todo list, shown to the user in a panel above the input and kept across " +
                                "messages. add: new entries (items); done / reopen / remove: entries by number (ids); clear_done; " +
                                "list. Returns the whole list with numbers.",
                        )
                        putJsonObject("parameters") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("action") {
                                    put("type", "string")
                                    putJsonArray("enum") { com.sebialex.agent.domain.model.TODO_ACTIONS.forEach { add(it) } }
                                }
                                putJsonObject("items") {
                                    put("type", "array"); putJsonObject("items") { put("type", "string") }
                                    put("description", "For add: the new entries, plain text")
                                }
                                putJsonObject("ids") {
                                    put("type", "array"); putJsonObject("items") { put("type", "integer") }
                                    put("description", "For done, reopen, remove: entry numbers")
                                }
                            }
                            putJsonArray("required") { add("action") }
                        }
                    }
                },
                typedFn(
                    "preview_webapp", "Offer a web app you built in the workspace as a live preview: the user gets a Preview " +
                        "card that opens it in the app, served from the folder by a local server (static files only).",
                    Param("path", "string", "Folder with index.html (or an .html file), relative to /workspace, e.g. apps/timer"),
                    Param("title", "string", "Short name of the app for the preview window", required = false),
                ),
                typedFn(
                    "view_image", "Look at a workspace image (png, jpg, webp, gif) or a few frames of a video. The picture is shown to you after the tool result.",
                    Param("path", "string", "Path relative to /workspace, e.g. imports/photo.jpg"),
                ),
            ),
        )
    }
}
