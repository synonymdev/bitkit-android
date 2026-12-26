package to.bitkit.ext

import org.lightningdevkit.ldknode.LightningBalance

fun LightningBalance.amountSats(): ULong {
    return when (this) {
        is LightningBalance.ClaimableOnChannelClose -> this.amountSatoshis
        is LightningBalance.ClaimableAwaitingConfirmations -> this.amountSatoshis
        is LightningBalance.ContentiousClaimable -> this.amountSatoshis
        is LightningBalance.MaybeTimeoutClaimableHtlc -> this.amountSatoshis
        is LightningBalance.MaybePreimageClaimableHtlc -> this.amountSatoshis
        is LightningBalance.CounterpartyRevokedOutputClaimable -> this.amountSatoshis
    }
}

fun LightningBalance.channelId(): String {
    return when (this) {
        is LightningBalance.ClaimableOnChannelClose -> this.channelId
        is LightningBalance.ClaimableAwaitingConfirmations -> this.channelId
        is LightningBalance.ContentiousClaimable -> this.channelId
        is LightningBalance.MaybeTimeoutClaimableHtlc -> this.channelId
        is LightningBalance.MaybePreimageClaimableHtlc -> this.channelId
        is LightningBalance.CounterpartyRevokedOutputClaimable -> this.channelId
    }
}

fun LightningBalance.counterpartyNodeId(): String {
    return when (this) {
        is LightningBalance.ClaimableOnChannelClose -> this.counterpartyNodeId
        is LightningBalance.ClaimableAwaitingConfirmations -> this.counterpartyNodeId
        is LightningBalance.ContentiousClaimable -> this.counterpartyNodeId
        is LightningBalance.MaybeTimeoutClaimableHtlc -> this.counterpartyNodeId
        is LightningBalance.MaybePreimageClaimableHtlc -> this.counterpartyNodeId
        is LightningBalance.CounterpartyRevokedOutputClaimable -> this.counterpartyNodeId
    }
}

fun LightningBalance.claimableAtHeight(): UInt? = when (this) {
    is LightningBalance.ClaimableAwaitingConfirmations -> this.confirmationHeight
    is LightningBalance.ContentiousClaimable -> this.timeoutHeight
    is LightningBalance.MaybeTimeoutClaimableHtlc -> this.claimableHeight
    else -> null
}
