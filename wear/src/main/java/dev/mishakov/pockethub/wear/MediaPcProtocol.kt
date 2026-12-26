package dev.mishakov.pockethub.wear

import org.json.JSONArray
import org.json.JSONObject
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.util.UUID

internal data class MediaPcDevice(val id: String, val name: String)
internal data class MediaPcState(
    val pcId: String, val pcName: String, val instanceId: String, val available: Boolean,
    val sessionId: String, val revision: String, val stateToken: String, val playing: Boolean,
    val title: String, val artist: String, val source: String, val playPause: Boolean,
    val previous: Boolean, val next: Boolean, val status: String
) {
    val ready get() = available && status == "ready"
    override fun toString() = "MediaPcState([redacted])"
}
internal data class MediaPcReply(
    val status: String, val pcs: List<MediaPcDevice> = emptyList(),
    val state: MediaPcState? = null, val result: String? = null
) { override fun toString() = "MediaPcReply([redacted])" }
internal class MediaPcRequest(val id: String, val operation: String, val pcId: String?, val bytes: ByteArray)

internal object MediaPcProtocol {
    const val PATH = "/pockethub-media-pc/v1/rpc"
    const val CAPABILITY = "pockethub_media_pc_v1"
    const val MAX_REQUEST = 4096
    const val MAX_REPLY = 8192
    const val TOKEN_AGE_MS = 5_000L
    private val idPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val decimal = Regex("[1-9][0-9]{0,18}")
    private val token = Regex("[A-Za-z0-9_-]{43}")
    private val relayStatuses = setOf("ok", "disabled", "denied", "offline", "busy", "invalid", "unknown")
    private val stateStatuses = setOf("ready", "noSession", "disabled", "unavailable", "busy")
    private val results = setOf("accepted", "already", "stale", "unavailable", "busy", "denied", "failed")
    fun validId(value: String) = idPattern.matches(value) && value != "00000000-0000-0000-0000-000000000000"
    private fun validToken(value: String): Boolean {
        if (!token.matches(value)) return false
        return runCatching {
            val flags = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            val decoded = Base64.decode(value, flags)
            try { decoded.size == 32 && Base64.encodeToString(decoded, flags) == value }
            finally { decoded.fill(0) }
        }.getOrDefault(false)
    }
    private fun JSONObject.only(required: Set<String>, vararg optional: String) {
        val fields = keys().asSequence().toSet()
        require(fields.containsAll(required) && fields.all { it in required || it in optional })
    }
    private fun safeLabel(value: String, size: Int) = value.take(size).trimEnd { it.isHighSurrogate() }
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim()
    fun deviceLabel(value: String) = safeLabel(value, 64)
    private fun JSONObject.literal(key: String) = get(key) as? String ?: error("invalid text")
    private fun JSONObject.flag(key: String) = get(key) as? Boolean ?: error("invalid flag")
    private fun JSONObject.id(key: String) = literal(key).also { require(validId(it)) }
    private fun JSONObject.label(key: String, limit: Int) = literal(key).also { require(it.length <= limit) }
        .let { safeLabel(it, limit) }

    fun request(op: String, pcId: String? = null, state: MediaPcState? = null, action: String? = null): MediaPcRequest {
        require(op in setOf("list", "state", "command"))
        require((pcId == null) == (op == "list"))
        if (pcId != null) require(validId(pcId))
        val id = UUID.randomUUID().toString()
        val builder = JSONObject().put("v", 1).put("requestId", id).put("op", op)
        if (pcId != null) builder.put("pcId", pcId)
        if (op == "command") {
            val sample = requireNotNull(state)
            require(sample.ready && sample.pcId == pcId)
            require(when (action) {
                "setPlaying" -> sample.playPause
                "previous" -> sample.previous
                "next" -> sample.next
                else -> false
            })
            val command = JSONObject().put("requestId", id).put("pcId", pcId)
                .put("instanceId", sample.instanceId).put("sessionId", sample.sessionId)
                .put("revision", sample.revision).put("stateToken", sample.stateToken).put("action", action)
            if (action == "setPlaying") command.put("playing", !sample.playing)
            builder.put("command", command)
        } else require(state == null && action == null)
        val bytes = builder.toString().encodeToByteArray()
        require(bytes.size <= MAX_REQUEST)
        return MediaPcRequest(id, op, pcId, bytes)
    }

    fun parse(request: MediaPcRequest, bytes: ByteArray): MediaPcReply? = runCatching {
        require(bytes.size in 1..MAX_REPLY)
        val root = JsonReader(StringReader(bytes.decodeToString(throwOnInvalidSequence = true))).use { parser ->
            parser.isLenient = false
            val result = readJson(parser, 0) as? JSONObject ?: error("invalid object")
            require(parser.peek() == JsonToken.END_DOCUMENT)
            result
        }
        require(root.get("v") == 1 && root.literal("requestId") == request.id)
        val status = root.literal("status")
        require(status in relayStatuses)
        val common = setOf("v", "requestId", "status")
        if (status != "ok") {
            root.only(common)
            return@runCatching MediaPcReply(status)
        }
        when (request.operation) {
            "list" -> {
                root.only(common + "pcs")
                val raw = root.get("pcs") as? JSONArray ?: error("invalid device list")
                require(raw.length() <= 32)
                val pcs = List(raw.length()) { i ->
                    val item = raw.getJSONObject(i)
                    item.only(setOf("pcId", "pcName"))
                    MediaPcDevice(item.id("pcId"), item.label("pcName", 64).also { require(it.isNotEmpty()) })
                }
                require(pcs.map { it.id }.toSet().size == pcs.size)
                MediaPcReply(status, pcs)
            }
            "state", "command" -> {
                root.only(common + "state" + if (request.operation == "command") setOf("result") else emptySet())
                val result = if (request.operation == "command")
                    root.literal("result").also { require(it in results) } else null
                val sample = state(root.getJSONObject("state"))
                require(sample.pcId == request.pcId)
                MediaPcReply(status, state = sample, result = result)
            }
            else -> error("invalid operation")
        }
    }.getOrNull()

    // Strict JSON (no duplicate keys, trailing values, comments or permissive coercion).
    private fun readJson(input: JsonReader, depth: Int): Any {
        require(depth <= 8)
        return when (input.peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                input.beginObject()
                while (input.hasNext()) {
                    val name = input.nextName()
                    require(!has(name) && length() < 32)
                    put(name, readJson(input, depth + 1))
                }
                input.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                input.beginArray()
                while (input.hasNext()) {
                    require(length() < 32)
                    put(readJson(input, depth + 1))
                }
                input.endArray()
            }
            JsonToken.STRING -> input.nextString()
            JsonToken.BOOLEAN -> input.nextBoolean()
            JsonToken.NUMBER -> input.nextString().let { require(it == "1"); 1 }
            else -> error("unsupported JSON value")
        }
    }

    private fun state(raw: JSONObject): MediaPcState {
        raw.only(setOf("pcId", "pcName", "instanceId", "available", "sessionId", "revision", "stateToken",
            "playing", "title", "artist", "capabilities", "status"), "source")
        val pcId = raw.id("pcId")
        val name = raw.label("pcName", 64).also { require(it.isNotEmpty()) }
        val instance = raw.id("instanceId")
        val available = raw.flag("available")
        val session = raw.literal("sessionId")
        val revision = raw.literal("revision")
        val tokenValue = raw.literal("stateToken")
        val playing = raw.flag("playing")
        val title = raw.label("title", 128)
        val artist = raw.label("artist", 128)
        val source = if (raw.has("source")) raw.label("source", 128) else ""
        val capabilities = raw.getJSONObject("capabilities")
        capabilities.only(setOf("playPause", "previous", "next"))
        val pp = capabilities.flag("playPause")
        val prev = capabilities.flag("previous")
        val next = capabilities.flag("next")
        val status = raw.literal("status").also { require(it in stateStatuses) }
        if (status == "ready") {
            require(available && validId(session) && decimal.matches(revision) &&
                (revision.toLongOrNull() ?: 0L) > 0 && validToken(tokenValue))
        } else {
            require(!available && !pp && !prev && !next &&
                session.isEmpty() && revision.isEmpty() && tokenValue.isEmpty())
        }
        // A non-ready reply may not reveal obsolete metadata nor enable any mutation.
        return MediaPcState(pcId, name, instance, available, session, revision, tokenValue, playing,
            if (status == "ready") title else "", if (status == "ready") artist else "",
            if (status == "ready") source else "", pp, prev, next, status)
    }
}
