package to.bitkit.ui.screens.contacts

import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat

internal sealed interface AddContactValidationResult {
    data object Empty : AddContactValidationResult
    data class ExistingContact(val normalizedKey: String) : AddContactValidationResult
    data object InvalidKey : AddContactValidationResult
    data object OwnKey : AddContactValidationResult
    data class Valid(val normalizedKey: String) : AddContactValidationResult
}

internal fun resolveAddContactValidation(
    input: String,
    ownPublicKey: String?,
    contacts: List<PubkyProfile> = emptyList(),
): AddContactValidationResult {
    val trimmedInput = input.trim()

    if (trimmedInput.isEmpty()) {
        return AddContactValidationResult.Empty
    }

    val normalizedKey = PubkyPublicKeyFormat.canonicalized(trimmedInput)
        ?: return AddContactValidationResult.InvalidKey

    if (PubkyPublicKeyFormat.matches(normalizedKey, ownPublicKey)) {
        return AddContactValidationResult.OwnKey
    }

    if (contacts.any { PubkyPublicKeyFormat.matches(it.publicKey, normalizedKey) }) {
        return AddContactValidationResult.ExistingContact(normalizedKey)
    }

    return AddContactValidationResult.Valid(normalizedKey = normalizedKey)
}
