package to.bitkit.services.paykit

import com.synonym.paykit.PriorPaymentDoubt
import com.synonym.paykit.ProviderLossBoundary

/** What Paykit says of a payment that is in doubt only since the server lost the account. */
internal val doubtSinceLoss = PriorPaymentDoubt(
    obligation = byteArrayOf(9),
    step = null,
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
)
