package to.bitkit.models

import kotlinx.serialization.Serializable

/** A contact's profile as the user edited it, and when, so the later of two devices' edits stays. */
@Serializable
data class PubkyContactEdit(
    val profile: PubkyProfileData,
    /** In epoch milliseconds; zero for an edit from a version that kept no time. */
    val updatedAt: Long = 0,
)

/** Each identity's edits by contact, both by canonical pubky; [UNKNOWN_EDIT_IDENTITY] holds those of none known. */
typealias PubkyContactEdits = Map<String, Map<String, PubkyContactEdit>>

/** Stands for the identity of an edit from a version that kept none, until one that has the contact signs in. */
const val UNKNOWN_EDIT_IDENTITY = ""

/**
 * Adds the edits of [other], another device's or a backup's: the later edit of a contact stays, this one's at equal
 * times. One for a contact without an edit here is left out if its identity [deleted] the contact, and one of no known
 * identity once an identity has the same edit.
 */
fun PubkyContactEdits.mergedWith(
    other: PubkyContactEdits,
    deleted: Map<String, Set<String>> = emptyMap(),
): PubkyContactEdits {
    val merged = (keys + other.keys).associateWith { identity ->
        val own = this[identity].orEmpty()
        val gone = if (identity == UNKNOWN_EDIT_IDENTITY) deleted.values.flatten() else deleted[identity].orEmpty()
        own + other[identity].orEmpty().filter { (contact, edit) ->
            own[contact]?.let { edit.updatedAt > it.updatedAt } ?: (contact !in gone)
        }
    }
    val known = merged - UNKNOWN_EDIT_IDENTITY
    val unknown = merged[UNKNOWN_EDIT_IDENTITY].orEmpty().filterNot { (contact, edit) ->
        known.values.any { it[contact]?.profile == edit.profile }
    }
    return (known + (UNKNOWN_EDIT_IDENTITY to unknown)).filterValues { it.isNotEmpty() }
}
