package to.bitkit.test

import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainWalletService

/** An on-chain wallet that knows only which accounts are loaded. [openIndex] null means it is closed. */
class LoadedAccounts(var openIndex: Int? = 0) {
    val loaded = linkedSetOf<OnchainAccount>()

    /** Every load and unload, in order, such as "add 1" and "remove 1". */
    val calls = mutableListOf<String>()
    val xpubs = mutableMapOf<OnchainAccount, String>()

    /** What the next calls throw, by the text of the call. */
    val errors = mutableMapOf<String, Throwable>()
    var beforeCall: suspend (String) -> Unit = {}

    val wallet: OnchainWalletService = mock {
        on { openWalletIndex }.thenAnswer { openIndex }
        onBlocking { accounts() } doSuspendableAnswer { loaded.toList() }
        onBlocking { addAccount(any(), any(), anyOrNull()) } doSuspendableAnswer {
            val account = it.getArgument<OnchainAccount>(0)
            loaded += account
            xpubs[account] = it.getArgument(1)
            call("add ${account.accountIndex}")
        }
        onBlocking { removeAccount(any()) } doSuspendableAnswer {
            val account = it.getArgument<OnchainAccount>(0)
            call("remove ${account.accountIndex}")
            loaded -= account
        }
    }

    private suspend fun call(name: String) {
        calls += name
        beforeCall(name)
        errors[name]?.let { throw it }
    }
}
