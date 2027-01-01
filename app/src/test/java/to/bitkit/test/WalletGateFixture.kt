package to.bitkit.test

import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.WalletGate
import to.bitkit.data.keychain.Keychain

/** The gate of a phone that has a wallet and owes nothing. */
fun openWalletGate(): WalletGate {
    val keychain = mock<Keychain> { on { exists(Keychain.Key.BIP39_MNEMONIC.name) } doReturn true }
    return WalletGate(keychain, ProfileRemovalStore.inMemoryForTesting())
}
