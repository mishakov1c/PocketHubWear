package dev.mishakov.pockethub.wear

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FavoritesInboxTest {
    private val inbox = FavoritesInbox()

    private fun card(
        id: Long = 1L,
        format: String = "QR",
        payload: String = "synthetic",
        name: String = "Карточка"
    ) = JSONObject()
        .put("id", UUID(0, id).toString()).put("name", name)
        .put("format", format).put("payload", payload)

    private fun snapshot(revision: Long, vararg cards: JSONObject): ByteArray = JSONObject()
        .put("schemaVersion", 1).put("revision", revision)
        .put("cards", JSONArray().apply { cards.forEach { put(it) } })
        .toString().encodeToByteArray()

    @Test fun orderIsPreservedAndPayloadAvailableOnlyForCurrentSelection() {
        val literal = "  Синтетика / 🚗\r\n\t7  "
        val data = snapshot(1, card(2, payload = literal, name = "Б"), card(1, name = "А"))
        assertTrue(inbox.accept(data))
        val rows = inbox.rows()
        assertEquals(listOf("Б", "А"), rows.map { it.title })
        assertFalse(rows.toString().contains(literal))
        assertFalse(inbox.showOnTap(FavoriteRow("Б")) { _, _ -> fail() })
        var called = false
        assertTrue(inbox.showOnTap(rows[0]) { kind, value ->
            called = true
            assertEquals(CardFormat.QR, kind)
            assertTrue(value == literal)
        })
        assertTrue(called)
        assertTrue(inbox.accept(snapshot(2, card(2, name = "Б"))))
        assertFalse(inbox.showOnTap(rows[0]) { _, _ -> fail() })
    }

    @Test fun removalReplacesRatherThanMergesAndEmptySnapshotClears() {
        assertTrue(inbox.accept(snapshot(4L, card(), card(2L))))
        assertTrue(inbox.accept(snapshot(5L, card())))
        assertEquals(1, inbox.rows().size)
        val old = inbox.rows().single()
        assertTrue(inbox.accept(snapshot(6L)))
        assertTrue(inbox.rows().isEmpty())
        assertFalse(inbox.accept(snapshot(5L, card())))
        assertFalse(inbox.accept(snapshot(6L, card())))
        assertFalse(inbox.showOnTap(old) { _, _ -> fail() })
    }

    @Test fun exactPhoneFormatNamesAndLeadingZeroesArePreserved() {
        val examples = listOf("QR" to "пример", "EAN13" to "0".repeat(13), "EAN8" to "0".repeat(8),
            "UPCA" to "0".repeat(12), "CODE128" to " 00-X ")
        val incoming = examples.mapIndexed { i, (format, value) -> card(i.toLong(), format, value) }
        assertTrue(inbox.accept(snapshot(1, *incoming.toTypedArray())))
        assertEquals(examples.size, inbox.rows().size)
        inbox.rows().forEachIndexed { index, row ->
            assertTrue(inbox.showOnTap(row) { kind, value ->
                assertTrue(kind.name == examples[index].first && value == examples[index].second)
            })
        }
    }

    @Test fun rejectInvalidCardAtomicallyWithoutConsumingRevision() {
        assertTrue(inbox.accept(snapshot(1, card())))
        val old = inbox.rows().single()
        val invalid = listOf(
            card(2, name = "  "), card(2, name = "a".repeat(61)),
            card(2, payload = "я".repeat(1025)), card(2, payload = "otpauth://synthetic"),
            card(2, "EAN8", "00000001"), card(2, "CODE128", "\n"), card(2, "PDF417"),
            card(2).put("id", "invalid"), card(2).put("image", "unexpected"),
            card(2).put("payload", 7), card(2).put("id", "FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF"),
            card() // duplicate ID
        )
        invalid.forEach { bad ->
            assertFalse(inbox.accept(snapshot(2, card(), bad)))
            assertSame(old, inbox.rows().single())
        }
        assertTrue(inbox.accept(snapshot(2, card(3L))))
    }

    @Test fun enforceWireAndCountLimitsWithoutTruncation() {
        val list = (1L..25L).map { card(it) }
        assertFalse(inbox.accept(snapshot(1, *list.toTypedArray())))
        val legal = snapshot(1, *list.take(24).toTypedArray())
        val padded = legal + ByteArray(65_536 - legal.size) { 32 }
        assertFalse(inbox.accept(padded + 32.toByte()))
        assertTrue(inbox.accept(padded))
        assertEquals(24, inbox.rows().size)
    }

    @Test fun malformedDuplicateMissingAndTrailingDataCannotClear() {
        assertTrue(inbox.accept(snapshot(1, card())))
        assertFalse(inbox.accept(byteArrayOf(0xC0.toByte(), 0xAF.toByte())))
        val invalid = listOf(
            """{"schemaVersion":1,"revision":2}""",
            """{"schemaVersion":2,"revision":2,"cards":[]}""",
            """{"schemaVersion":1,"revision":2,"cards":[],"cards":[]}""",
            """{"schemaVersion":1,"revision":"2","cards":[]}""",
            """{"schemaVersion":1,"revision":2.5,"cards":[]}""",
            """{"schemaVersion":1,"revision":9223372036854775808,"cards":[]}""",
            """{"schemaVersion":1,"revision":2,"cards":[]} {}"""
        )
        invalid.forEach { assertFalse(inbox.accept(it.encodeToByteArray())) }
        assertEquals(1, inbox.rows().size)
        assertTrue(inbox.accept(snapshot(Long.MAX_VALUE)))
    }
}
