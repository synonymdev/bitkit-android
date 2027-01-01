package to.bitkit.ext

import org.lightningdevkit.ldknode.LightningBalance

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
