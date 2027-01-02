package to.bitkit.ext

import com.synonym.bitkitcore.ClosedChannelDetails
import org.lightningdevkit.ldknode.ChannelConfig
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.MaxDustHtlcExposure
import to.bitkit.models.msatFloorOf
import to.bitkit.models.safe

/**
 * Calculates our total balance in the channel (see `value_to_self_msat` in rust-lightning).
 *
 * This represents the amount we would receive if the channel closes now (excluding fees).
 * Approximates ldk-node's `ClaimableOnChannelClose.amountSatoshis` (excluding HTLCs).
 *
 * Formula: outbound_capacity + our_reserve
 * - outbound_capacity: What we can spend now over Lightning
 * - our_reserve: Our reserve that we get back on close
 */
val ChannelDetails.amountOnClose: ULong
    @Suppress("ForbiddenComment")
    get() {
        // TODO: use channelDetails.claimableOnCloseSats
        val outboundCapacitySat = msatFloorOf(this.outboundCapacityMsat)
        val ourReserve = this.unspendablePunishmentReserve ?: 0u

        return outboundCapacitySat + ourReserve
    }

/** Our balance in a closed channel as recorded at close: outbound capacity plus our reserve, never the capacity. */
val ClosedChannelDetails.amountOnClose: ULong
    get() = msatFloorOf(this.outboundCapacityMsat).safe() + this.unspendablePunishmentReserve.safe()

/** Returns only `open` channels, filtering out pending ones. */
fun List<ChannelDetails>.filterOpen(): List<ChannelDetails> = this.filter { it.isChannelReady }

/** Returns only `pending` channels. */
fun List<ChannelDetails>.filterPending(): List<ChannelDetails> = this.filterNot { it.isChannelReady }

/** Returns a limit in sats as close as possible to the HTLC limit we can currently send. */
fun List<ChannelDetails>?.totalNextOutboundHtlcLimitSats(): ULong = this?.filter { it.isUsable }
    ?.sumOf { msatFloorOf(it.nextOutboundHtlcLimitMsat) }
    ?: 0u

/**
 * Whether a payment waits for these channels to be usable: none is yet, or those that are can't send [amountSats] but
 * can together with the ready ones whose peer isn't back. A payment is split over channels, so their limits add up.
 */
fun List<ChannelDetails>.awaitsUsable(amountSats: ULong?): Boolean {
    if (none { it.isUsable }) return isNotEmpty()
    if (amountSats == null || totalNextOutboundHtlcLimitSats() >= amountSats) return false
    return filterOpen().sumOf { msatFloorOf(it.nextOutboundHtlcLimitMsat) } >= amountSats
}

/** Calculates the total remote balance (inbound capacity) from open channels. */
fun List<ChannelDetails>.calculateRemoteBalance(): ULong = this
    .filterOpen()
    .sumOf { msatFloorOf(it.inboundCapacityMsat) }

fun createChannelDetails(): ChannelDetails = ChannelDetails(
    channelId = "channelId",
    counterpartyNodeId = "counterpartyNodeId",
    fundingTxo = null,
    shortChannelId = null,
    outboundScidAlias = null,
    inboundScidAlias = null,
    channelValueSats = 0u,
    unspendablePunishmentReserve = null,
    userChannelId = "0",
    feerateSatPer1000Weight = 0u,
    outboundCapacityMsat = 0u,
    inboundCapacityMsat = 0u,
    confirmationsRequired = null,
    confirmations = null,
    isOutbound = false,
    isChannelReady = false,
    isUsable = false,
    isAnnounced = false,
    cltvExpiryDelta = null,
    counterpartyUnspendablePunishmentReserve = 0u,
    counterpartyOutboundHtlcMinimumMsat = null,
    counterpartyOutboundHtlcMaximumMsat = null,
    counterpartyForwardingInfoFeeBaseMsat = null,
    counterpartyForwardingInfoFeeProportionalMillionths = null,
    counterpartyForwardingInfoCltvExpiryDelta = null,
    nextOutboundHtlcLimitMsat = 0u,
    nextOutboundHtlcMinimumMsat = 0u,
    forceCloseSpendDelay = null,
    inboundHtlcMinimumMsat = 0u,
    inboundHtlcMaximumMsat = null,
    claimableOnCloseSats = 0u,
    config = ChannelConfig(
        forwardingFeeProportionalMillionths = 0u,
        forwardingFeeBaseMsat = 0u,
        cltvExpiryDelta = 0u,
        maxDustHtlcExposure = MaxDustHtlcExposure.FixedLimit(limitMsat = 0u),
        forceCloseAvoidanceMaxFeeSatoshis = 0u,
        acceptUnderpayingHtlcs = false,
    ),
)
