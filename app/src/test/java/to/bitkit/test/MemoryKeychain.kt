package to.bitkit.test

import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import to.bitkit.data.keychain.Keychain

/** A keychain that keeps its strings in [values], which outlive it as they outlive the process. */
fun memoryKeychain(values: MutableMap<String, String> = mutableMapOf()): Keychain = mock {
    on { loadString(any()) } doAnswer { values[it.getArgument<String>(0)] }
    on { exists(any()) } doAnswer { it.getArgument<String>(0) in values }
    onBlocking { upsertString(any(), any()) } doAnswer {
        values[it.getArgument(0)] = it.getArgument(1)
    }
    onBlocking { delete(any()) } doAnswer { values -= it.getArgument<String>(0) }
}
