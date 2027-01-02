package to.bitkit.data

/** Keeps a send of [paymentHash] that the node took, with its invoice's expiry in epoch seconds, [expiresAt]. */
internal suspend fun CacheStore.addLdkSendHash(paymentHash: String, expiresAt: Long? = null) {
    addLdkUncertainSend(paymentHash, expiresAt, failedBefore = null)
    removeLdkUncertainSend(paymentHash)
}
