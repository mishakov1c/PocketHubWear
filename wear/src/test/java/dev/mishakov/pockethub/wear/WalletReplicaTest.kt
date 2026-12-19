package dev.mishakov.pockethub.wear

import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35, 36], qualifiers = "ru-rRU-sw160dp-w160dp-h160dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WalletReplicaTest {
    @get:Rule val dir = TemporaryFolder()
    private val title = "Autotest test shop"
    private val original = "00STANDALONE-TEST"
    private val testId = "00000000-0000-4000-8000-000000000001"
    private val phone = "TEST_A"
    private val secondPhone = "TEST_B"
    private val file get() = File(dir.root, "wear-favorites.v1")
    private val staging get() = File(dir.root, "wear-favorites.v1.part")
    private fun packet(rev: Long, code: String? = original): ByteArray {
        val cards = if (code == null) "" else """{"id":"$testId","name":"$title","format":"CODE128","payload":"$code"}"""
        return """{"schemaVersion":1,"revision":$rev,"cards":[$cards]}""".encodeToByteArray()
    }
    private fun replica(secret: Byte = 7) = WalletReplicaFile(file) { encrypt, iv ->
        val key = SecretKeySpec(ByteArray(32) { secret }, "AES") // Synthetic test key only.
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (encrypt) init(Cipher.ENCRYPT_MODE, key)
            else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, requireNotNull(iv)))
        }
    }
    private fun checkCode(state: WalletReplicaState, expected: String) {
        val row = state.inbox.rows().single()
        assertEquals(title, row.title)
        var shown = false
        assertTrue(state.inbox.showOnTap(row) { format, raw ->
            assertEquals(CardFormat.CODE128, format)
            assertEquals(expected, raw)
            shown = true
        })
        assertTrue(shown)
    }

    @Test fun ciphertextAndExactCodesSurviveNewObjectsAndPriorEncryptedFormat() {
        val initial = replica()
        val empty = initial.restore()
        assertFalse(file.exists())
        assertFalse(empty.unreadable)
        assertEquals(0, empty.inbox.rows().size)
        requireNotNull(initial.replace(phone, empty, packet(5))) // Existing phone can skip revisions.
        assertFalse(staging.exists())
        val ciphertext = file.readBytes()
        listOf(title, original, phone).forEach {
            assertFalse(ciphertext.toString(Charsets.ISO_8859_1).contains(it))
        }
        val reopened = replica().restore()
        assertEquals(5L, reopened.revisionFor(phone))
        assertEquals(0L, reopened.revisionFor(secondPhone))
        checkCode(reopened, original)
        assertArrayEquals(ciphertext, file.readBytes())
    }

    @Test fun staleWriterAndMalformedFramesNeverReplaceExistingData() {
        val first = replica()
        val old = first.restore()
        requireNotNull(first.replace(phone, old, packet(7)))
        val next = replica()
        val stale = first.restore()
        requireNotNull(next.replace(phone, stale, packet(9, "00123456789")))
        val unchanged = file.readBytes()
        assertNull(first.replace(phone, stale, packet(10, null)))
        assertNull(first.replace(secondPhone, old, packet(13, null)))
        assertNull(first.replace(phone, next.restore(), packet(9, null)))
        assertNull(first.replace(phone, next.restore(), packet(7, null)))
        assertNull(first.replace(phone, next.restore(), packet(Long.MAX_VALUE, null)))
        assertNull(first.replace(phone, next.restore(), byteArrayOf(0, 1, 2, 3)))
        assertArrayEquals(unchanged, file.readBytes())
        checkCode(replica().restore(), "00123456789")
    }

    @Test fun damagedAndTemporarilyUnavailableStoresDoNotDiscardTheExistingFile() {
        val first = replica()
        requireNotNull(first.replace(phone, first.restore(), packet(4)))
        val ciphertext = file.readBytes()
        val unavailable = replica(8).restore()
        assertTrue(unavailable.unreadable)
        assertTrue(unavailable.inbox.rows().isEmpty())
        assertArrayEquals(ciphertext, file.readBytes())
        checkCode(replica().restore(), original)
        file.writeBytes(ciphertext.also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
        assertTrue(replica().restore().unreadable) // GCM tampering detected.
        requireNotNull(replica().replace(phone, replica().restore(), packet(9)))
        checkCode(replica().restore(), original) // explicit authenticated recovery is possible
    }

    @Test fun interruptedOrFailedWritePreservesOldListAndClearRemainsClearedAfterRestart() {
        val first = replica()
        requireNotNull(first.replace(phone, first.restore(), packet(11)))
        val before = file.readBytes()
        assertTrue(staging.mkdir())
        val blocked = File(staging, "blocked")
        blocked.writeText("test fixture")
        assertNull(first.replace(phone, first.restore(), packet(12, null)))
        assertArrayEquals(before, file.readBytes())
        assertTrue(blocked.delete())
        assertTrue(staging.delete())
        staging.writeBytes(ByteArray(32)) // Partial ciphertext interrupted before rename.
        checkCode(replica().restore(), original)
        assertFalse(staging.exists())
        requireNotNull(first.replace(phone, first.restore(), packet(17, null))) // Intentional empty.
        val restored = replica().restore()
        assertTrue(restored.inbox.rows().isEmpty())
        assertEquals(17L, restored.revisionFor(phone))
        assertNull(first.replace(phone, restored, packet(16))) // No stale resurrection after clear.
    }

    @Test fun recreatedActivityWalletOpensPersistedFavoritesWithoutWakingPhoneLink() {
        enableWatchBack()
        val shared = replica()
        requireNotNull(shared.replace(phone, shared.restore(), packet(3)))
        repeat(2) { index ->
            val ctl = Robolectric.buildActivity(WearActivity::class.java).setup()
            val activity = ctl.get()
            val noLink = object : PhoneLink {
                override fun nearby(done: (NearbyPhone?) -> Unit) = error("Unexpected discovery")
                override fun subscribe(phoneId: String, receive: WalletRequest, ready: (Boolean) -> Unit): () -> Unit =
                    error("Unexpected subscription")
            }
            val screens = WalletScreens(activity, noLink, { replica() }, { it() })
            try {
                screens.open()
                assertEquals(title, (activity.requireViewById<LinearLayout>(R.id.wallet_rows).getChildAt(0) as Button).text)
                assertTrue((activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
                if (index == 0) {
                    screens.onPause()
                    assertNull(activity.findViewById<TextView>(R.id.wallet_rows))
                    screens.onResume()
                    assertEquals(1, activity.requireViewById<LinearLayout>(R.id.wallet_rows).childCount)
                }
            } finally {
                screens.destroy()
                ctl.pause().stop().destroy()
            }
        }
    }
}
