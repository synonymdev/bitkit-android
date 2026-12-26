package to.bitkit.services.paykit

import com.synonym.paykit.PriorPaymentDoubt
import com.synonym.paykit.ProviderLossBoundary

/** What Paykit says of a payment that is in doubt only since the server lost the account. */
internal val doubtSinceLoss = PriorPaymentDoubt(
    obligation = byteArrayOf(9),
    // Paykit names the claim's step it read, which is no doubt of its own.
    step = 1uL,
    restored = emptyList(),
    unknown = emptyList(),
    orphaned = emptyList(),
    nextPossiblyDuplicate = false,
    pendingAtMethod = emptyList(),
    otherAppFailed = emptyList(),
    divergent = false,
    afterDistrust = false,
    earlyPin = false,
    beforeLoss = ProviderLossBoundary(
        generation = 2uL,
        declaredAtMs = 1uL,
        uncertainUntilMs = 2uL,
        payment = null,
    ),
    unverifiedHistory = false,
    mayBeMoved = false,
    claimDeletedByAge = false,
)
