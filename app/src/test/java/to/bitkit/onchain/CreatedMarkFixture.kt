package to.bitkit.onchain

import org.junit.rules.TemporaryFolder
import java.io.File

/** The created mark on real files of [folder], one per wallet index. */
internal fun createdMarkIn(folder: TemporaryFolder) = OnchainCreatedMark { createdMarkFile(folder, it) }

internal fun createdMarkFile(folder: TemporaryFolder, walletIndex: Int): File =
    File(folder.root, "onchain-created/wallet$walletIndex")
