package to.bitkit.test

import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import to.bitkit.data.keychain.Keychain

/** A keychain that keeps its strings in memory. */
fun memoryKeychain(): Keychain {
    val values = mutableMapOf<String, String>()
    return mock {
        on { loadString(any()) } doAnswer { values[it.getArgument<String>(0)] }
        onBlocking { upsertString(any(), any()) } doAnswer {
            values[it.getArgument(0)] = it.getArgument(1)
        }
        onBlocking { delete(any()) } doAnswer { values -= it.getArgument<String>(0) }
    }
}
