package dev.mishakov.pockethub.wear

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** An opaque phone ID and its last complete, authenticated favorites list. Never log this state. */
internal class WalletReplicaState(
    private val source: String? = null,
    val inbox: FavoritesInbox = FavoritesInbox(),
    val unreadable: Boolean = false,
) {
    fun revisionFor(phoneId: String) = if (source == phoneId) inbox.currentRevision() else 0L
    fun sameRevisionAs(other: WalletReplicaState): Boolean =
        source == other.source && inbox.currentRevision() == other.inbox.currentRevision() &&
            unreadable == other.unreadable

    override fun toString() = "WalletReplicaState([redacted])"
}

internal interface WalletReplica {
    /** These operations may touch disk or Keystore. Run off the UI thread. */
    fun restore(): WalletReplicaState

    /** Compare-and-replace the revision read in the same foreground session. */
    fun replace(phoneId: String, heard: WalletReplicaState, snapshot: ByteArray): WalletReplicaState?
}

internal class WalletReplicaFile(
    private val file: File,
    private val cipher: (Boolean, ByteArray?) -> Cipher,
) : WalletReplica {
    private val staging get() = File(file.parentFile, file.name + ".part")

    override fun restore(): WalletReplicaState = synchronized(lock) {
        staging.delete() // A process interrupted mid-write leaves only encrypted scratch bytes.
        restoreLocked()
    }

    private fun restoreLocked(): WalletReplicaState = try {
        val size = Files.size(file.toPath())
        require(size in (Int.SIZE_BYTES + IV_BYTES + TAG_BYTES + 1).toLong()..MAX_FILE.toLong())
        // The file is not shared; updates replace it atomically under this same process lock.
        val saved = file.inputStream().use { input ->
            val result = ByteArray(size.toInt())
            var written = 0
            while (written < result.size) {
                val read = input.read(result, written, result.size - written)
                require(read > 0)
                written += read
            }
            require(input.read() == -1)
            result
        }
        val header = ByteBuffer.wrap(saved)
        require(header.int == MAGIC)
        val iv = ByteArray(IV_BYTES).also { header.get(it) }
        val reader = cipher(false, iv).apply { updateAAD(AAD) }
        val plain = reader.doFinal(saved, header.position(), header.remaining())
        try {
            val body = ByteBuffer.wrap(plain)
            val idSize = body.short.toInt()
            require(idSize in 1..MAX_ID && idSize < body.remaining())
            val owner = ByteArray(idSize).also { body.get(it) }
                .decodeToString(throwOnInvalidSequence = true)
            require(owner.isNotBlank() && owner.none { it.isISOControl() })
            val packet = ByteArray(body.remaining()).also { body.get(it) }
            try {
                val inbox = FavoritesInbox()
                require(inbox.accept(packet))
                WalletReplicaState(owner, inbox)
            } finally {
                packet.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    } catch (_: NoSuchFileException) {
        WalletReplicaState()
    } catch (_: Exception) {
        // Bad/temporarily locked data is not silently deleted, exposed or interpreted as a clear.
        WalletReplicaState(unreadable = true)
    }

    override fun replace(phoneId: String, heard: WalletReplicaState, snapshot: ByteArray): WalletReplicaState? =
        synchronized(lock) {
            try {
                val owner = phoneId.encodeToByteArray(throwOnInvalidSequence = true)
                require(owner.size in 1..MAX_ID && phoneId.isNotBlank() && phoneId.none { it.isISOControl() })
                val current = restoreLocked()
                if (!current.sameRevisionAs(heard)) return@synchronized null
                val revision = current.revisionFor(phoneId)
                val candidate = FavoritesInbox()
                // Phone-side attempt numbers are reserved before sending. A retry or a new
                // receiver can see a gap. Require monotonic, not consecutive, revisions.
                if (!candidate.accept(snapshot) || candidate.currentRevision() <= revision ||
                    candidate.currentRevision() == Long.MAX_VALUE
                ) {
                    return@synchronized null
                }
                val plain = ByteBuffer.allocate(Short.SIZE_BYTES + owner.size + snapshot.size)
                    .putShort(owner.size.toShort()).put(owner).put(snapshot).array()
                val writer: Cipher
                val encrypted = try {
                    writer = cipher(true, null).apply { updateAAD(AAD) }
                    writer.doFinal(plain)
                } finally {
                    plain.fill(0)
                }
                val iv = writer.iv
                require(iv.size == IV_BYTES)
                FileOutputStream(staging).use {
                    it.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(MAGIC).array())
                    it.write(iv)
                    it.write(encrypted)
                    it.fd.sync()
                }
                Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                // The old list survives a cancelled, invalid or failed replacement. A valid
                // empty snapshot is an explicit, durable clear that still saves its revision.
                WalletReplicaState(phoneId, candidate)
            } catch (_: Exception) {
                null
            } finally {
                staging.delete()
            }
        }

    companion object {
        private val lock = Any()
        private const val ALIAS = "PocketHubWear.WalletFavorites.v1"
        private const val NAME = "wear-favorites.v1"
        private const val MAGIC = 0x50485731
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        private const val MAX_ID = 256
        private const val MAX_FILE = Int.SIZE_BYTES + IV_BYTES + TAG_BYTES + Short.SIZE_BYTES + MAX_ID + 65_536
        private val AAD = "PocketHubWear.WalletFavorites/v1".encodeToByteArray()

        fun appPrivate(context: Context): WalletReplicaFile =
            WalletReplicaFile(File(requireNotNull(context.noBackupFilesDir), NAME), ::keyStoreCipher)

        private fun keyStoreCipher(encrypt: Boolean, iv: ByteArray?): Cipher {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = (keyStore.getKey(ALIAS, null) as? SecretKey) ?: if (encrypt) {
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                    init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .build())
                }.generateKey()
            } else error("Wallet key unavailable")
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                if (encrypt) init(Cipher.ENCRYPT_MODE, key)
                else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, requireNotNull(iv)))
            }
        }
    }
}
