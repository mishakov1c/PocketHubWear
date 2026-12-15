package dev.mishakov.pockethub.wear

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.util.UUID

internal enum class CardFormat { QR, EAN13, EAN8, UPCA, CODE128 }

/** Only a title and an opaque selection handle go into the list, never the code. */
internal class FavoriteRow(val title: String) {
    override fun toString() = "FavoriteRow([redacted])"
}

/** Not a data class: code values must not appear in debug output, including exceptions. */
private class Favorite(val id: UUID, name: String, val format: CardFormat, val payload: String) {
    val row = FavoriteRow(name)
    override fun toString() = "Favorite([redacted])"
}

/**
 * One already-authenticated phone binding, in memory. No receiver, persistence, URI handling,
 * image download, notification or logging. A new binding must use a fresh inbox.
 */
internal class FavoritesInbox {
    private var revision = 0L
    private var cards: List<Favorite> = emptyList()

    @Synchronized
    fun currentRevision(): Long = revision

    @Synchronized
    fun accept(snapshot: ByteArray, expectedRevision: Long? = null): Boolean {
        if (snapshot.size !in 1..65_536) return false
        try {
            val text = snapshot.decodeToString(throwOnInvalidSequence = true)
            var version = 0L
            var nextRevision = 0L
            val incoming = mutableListOf<Favorite>()
            val ids = mutableSetOf<UUID>()
            JsonReader(StringReader(text)).use { json ->
                json.objectFields(setOf("schemaVersion", "revision", "cards")) { field ->
                    when (field) {
                        "schemaVersion" -> version = json.positiveLong()
                        "revision" -> nextRevision = json.positiveLong()
                        "cards" -> {
                            json.beginArray()
                            while (json.hasNext()) {
                                require(incoming.size < 24)
                                val card = json.readFavorite()
                                require(ids.add(card.id))
                                incoming.add(card)
                            }
                            json.endArray()
                        }
                    }
                }
                require(json.peek() == JsonToken.END_DOCUMENT)
            }
            if (version != 1L || nextRevision <= revision) return false
            if (expectedRevision != null && nextRevision != expectedRevision) return false
            // Replace, do not merge. A valid newer empty array removes all local cards.
            cards = incoming
            revision = nextRevision
            return true
        } catch (_: Exception) {
            // Parser errors can include raw input. Do not retain, forward or print them.
            return false
        }
    }

    @Synchronized
    fun rows(): List<FavoriteRow> = cards.map { it.row }

    /** For an explicit tap only. A stale selection must never open another snapshot's code. */
    @Synchronized
    fun showOnTap(row: FavoriteRow, render: (CardFormat, String) -> Unit): Boolean {
        val card = cards.firstOrNull { it.row === row } ?: return false
        render(card.format, card.payload)
        return true
    }
}

private fun JsonReader.objectFields(expected: Set<String>, read: (String) -> Unit) {
    val seen = mutableSetOf<String>()
    beginObject()
    while (hasNext()) {
        val key = nextName()
        require(key in expected && seen.add(key))
        read(key)
    }
    endObject()
    require(seen == expected)
}

private fun JsonReader.positiveLong(): Long {
    require(peek() == JsonToken.NUMBER)
    val raw = nextString()
    require(raw.length in 1..19 && raw.first() in '1'..'9' && raw.all { it in '0'..'9' })
    return raw.toLong()
}

private fun JsonReader.literal(): String {
    require(peek() == JsonToken.STRING)
    return nextString().also { it.encodeToByteArray(throwOnInvalidSequence = true) }
}

private fun JsonReader.readFavorite(): Favorite {
    val fields = mutableMapOf<String, String>()
    objectFields(setOf("id", "name", "format", "payload")) { fields[it] = literal() }
    val rawId = fields.getValue("id")
    val id = UUID.fromString(rawId)
    require(id.toString() == rawId)
    val name = fields.getValue("name")
    require(name.isNotBlank() && name.length <= 60 && name.none { it.isISOControl() })
    val format = CardFormat.valueOf(fields.getValue("format"))
    val payload = fields.getValue("payload")
    require(format.accepts(payload))
    return Favorite(id, name, format, payload)
}

private fun CardFormat.accepts(value: String): Boolean = when (this) {
    CardFormat.QR -> value.isNotEmpty() && value.length <= 2_048 &&
        value.encodeToByteArray().size <= 2_048 && '\uFFFD' !in value &&
        value.none { it.isISOControl() && it !in "\r\n\t" } && !looksSensitive(value)
    CardFormat.EAN8 -> validGtin(value, 8)
    CardFormat.EAN13 -> validGtin(value, 13)
    CardFormat.UPCA -> validGtin(value, 12)
    CardFormat.CODE128 -> value.length in 1..48 && value.all { it in ' '..'~' }
}

private fun validGtin(value: String, digits: Int): Boolean {
    if (value.length != digits || value.any { it !in '0'..'9' }) return false
    return value.reversed().mapIndexed { i, c -> (c - '0') * if (i % 2 == 0) 1 else 3 }.sum() % 10 == 0
}

// Same defensive filter as PocketHub. Opaque rotating tokens cannot be identified reliably.
private fun looksSensitive(text: String): Boolean {
    val value = text.trimStart().lowercase()
    return listOf("st0001", "000201", "otpauth:", "otpauth-migration:", "upi:", "bitcoin:", "ethereum:",
        "bank:", "sbp:", "sberpay:", "pay:", "payto:").any { value.startsWith(it) } ||
        listOf("qr.nspk.ru", "sub.nspk.ru", "qr.sberbank.ru", "pay.yandex.ru", "pay.google.com")
            .any { value.contains(it) }
}
