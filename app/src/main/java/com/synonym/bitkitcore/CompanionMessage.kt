package com.synonym.bitkitcore

/**
 * Sends a signed message to the app whose sign-in link is [authUrl], over its relay. The next bitkit-core release adds
 * this call; until that release is pinned and this file goes, it fails before anything is sent.
 */
@Suppress("UNUSED_PARAMETER")
suspend fun pubkyDeliverCompanionMessage(
    authUrl: String,
    queryParameter: String,
    claimType: String,
    message: ByteArray,
): Unit = throw PubkyCompanionClaimException.InvalidClaim("unavailable")
