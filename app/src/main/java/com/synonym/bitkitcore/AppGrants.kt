package com.synonym.bitkitcore

/**
 * Ends every homeserver grant of the identity whose rights name [path], and returns how many ended. The next
 * bitkit-core release adds this call; until that release is pinned and this file goes, it fails and ends none.
 */
@Suppress("UNUSED_PARAMETER")
suspend fun pubkyRevokeGrantsForPath(secretKeyHex: String, path: String): UInt =
    throw PubkyException.WriteFailed("unavailable")
