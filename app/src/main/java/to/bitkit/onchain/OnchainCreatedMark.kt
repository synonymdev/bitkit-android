package to.bitkit.onchain

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.env.Env
import to.bitkit.utils.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OnchainCreatedMark"
private const val SALT_BYTES = 32
private const val DIGEST_BYTES = 32

/**
 * Says that a wallet was created on this installation and never handed out an address: such a wallet owes no scan
 * and no import at its first open. The create flow writes the mark before it saves the seed, and every open deletes
 * it before the wallet can hand out an address, see [OnchainWalletService.open].
 *
 * It is a file in the no-backup directory, so that it never comes back beside a seed that was used since.
 *
 * It holds a random salt and a hash of the salt and the seed. The hash of a 128-bit seed cannot be searched, so the
 * file gives nothing away. Neither is logged.
 */
@Singleton
class OnchainCreatedMark internal constructor(
    private val fileOf: (walletIndex: Int) -> File,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this({
        File(context.noBackupFilesDir, "onchain-created/${Env.network.name.lowercase()}/wallet$it")
    })

    /**
     * On disk when this returns. An empty passphrase counts as none. When it throws the wallet can still be created;
     * it then owes a scan it did not need.
     */
    fun write(walletIndex: Int, mnemonic: String, passphrase: String?) {
        val file = fileOf(walletIndex)
        val directory = file.absoluteFile.parentFile ?: throw IOException("The created mark has no directory")
        Files.createDirectories(directory.toPath())
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val temp = tempOf(file)
        FileOutputStream(temp).use {
            it.write(salt + digest(salt, mnemonic, passphrase))
            it.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        flush(directory)
    }

    /** False for a mark that is missing, cannot be read, has another length or is of another seed. */
    fun matches(walletIndex: Int, mnemonic: String, passphrase: String?): Boolean {
        val file = fileOf(walletIndex)
        val content = runCatching { if (file.exists()) file.readBytes() else null }
            .onFailure { Logger.warn("Failed to read the created mark of wallet '$walletIndex'", it, context = TAG) }
            .getOrNull()
        if (content?.size != SALT_BYTES + DIGEST_BYTES) return false
        val salt = content.copyOf(SALT_BYTES)
        return content.copyOfRange(SALT_BYTES, content.size).contentEquals(digest(salt, mnemonic, passphrase))
    }

    /**
     * Whether or not there is a mark, it is gone from the disk when this returns: a removal that an app that died did
     * not flush could be undone by a power cut.
     */
    fun delete(walletIndex: Int) {
        val file = fileOf(walletIndex)
        val directory = file.absoluteFile.parentFile?.takeIf { it.exists() } ?: return
        Files.deleteIfExists(file.toPath())
        // What a write that died left
        Files.deleteIfExists(tempOf(file).toPath())
        flush(directory)
    }

    private fun tempOf(file: File) = File(file.absoluteFile.parentFile, "${file.name}.tmp")

    private fun flush(directory: File) =
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }

    private fun digest(salt: ByteArray, mnemonic: String, passphrase: String?): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            update(salt)
            update(mnemonic.encodeToByteArray())
            update(0.toByte())
            update(passphrase.orEmpty().encodeToByteArray())
            digest()
        }
}
