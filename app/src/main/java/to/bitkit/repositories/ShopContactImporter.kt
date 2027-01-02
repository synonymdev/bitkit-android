package to.bitkit.repositories

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.PubkyService

/**
 * Adds the Shop sellers a buyer bought from as contacts; [importContacts] keeps the new ones for the sign-in the page
 * was read under and returns them.
 */
internal class ShopContactImporter(
    private val service: PubkyService,
    private val importContacts: suspend (PubkySignIn, List<String>) -> List<String>,
) {
    companion object {
        /** Shop's permanent per-seller interaction markers on the buyer's homeserver. */
        const val MARKER_PATH = "/pub/pubky.app/migrations/seller-auto-follow/v1/"

        /** The seller's public storefront, not proof of which app wrote a marker. */
        const val SHOP_PATH = "/pub/pubky.app/marketplace/v1/shop.json"

        /** Maximum markers processed by one import. */
        const val PAGE_SIZE: UShort = 10u

        /** Maximum accepted marker JSON size. */
        const val MARKER_MAX_BYTES: ULong = 4096u

        /** Maximum accepted storefront JSON size. */
        const val SHOP_MAX_BYTES: ULong = 65_536u
    }

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var owner: PubkySignIn? = null
    private var cursor: String? = null
    private val handled = mutableSetOf<String>()

    // Marker addresses whose marker or storefront was read and doesn't count. The listing doesn't tell when one
    // changed, so they are read again at the next launch or sign-in.
    private val refused = mutableSetOf<String>()
    private var refreshPending = false
    private var pageFull = false

    /**
     * Imports page after page until the markers run out, a page can't finish, or the sign-in ends; the whole run holds
     * the lock, so a concurrent call returns at once.
     */
    suspend fun importAll(
        signIn: PubkySignIn,
        refreshContacts: suspend () -> Boolean = { true },
        isStillCurrent: () -> Boolean,
    ) {
        if (!mutex.tryLock()) return
        try {
            // Reset first, so a new sign-in's first page compares against its own start, not the last one's cursor.
            resetIfNewSignIn(signIn)
            do {
                val before = cursor
                importPageLocked(signIn, refreshContacts, isStillCurrent)
            } while (pageFull && cursor != before && isStillCurrent())
            // A short page ends the pass, so the next starts over and reads markers sorting earlier or failed before.
            if (!pageFull) cursor = null
        } finally {
            mutex.unlock()
        }
    }

    suspend fun importPage(
        signIn: PubkySignIn,
        refreshContacts: suspend () -> Boolean = { true },
        isStillCurrent: () -> Boolean,
    ): Boolean {
        if (!mutex.tryLock()) return false
        return try {
            importPageLocked(signIn, refreshContacts, isStillCurrent)
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun importPageLocked(
        signIn: PubkySignIn,
        refreshContacts: suspend () -> Boolean,
        isStillCurrent: () -> Boolean,
    ): Boolean {
        requireCurrent(isStillCurrent)
        resetIfNewSignIn(signIn)
        if (refreshPending) {
            if (!refreshContacts()) return false
            requireCurrent(isStillCurrent)
            refreshPending = false
        }
        val buyer = requireNotNull(PubkyPublicKeyFormat.normalizedStored(signIn.publicKey)).removePrefix("pubky")
        val root = "pubky://$buyer$MARKER_PATH"
        val page = service.listPublicDirectoryPage(root, cursor, PAGE_SIZE)
        pageFull = page.size >= PAGE_SIZE.toInt()
        requireCurrent(isStillCurrent)
        val sellers = page.mapNotNull { verifiedSeller(it, root, buyer, isStillCurrent) }.toSet()
        requireCurrent(isStillCurrent)
        // A cancelled write may have committed; refresh before further discovery on retry.
        refreshPending = sellers.isNotEmpty()
        val saved = if (sellers.isEmpty()) emptyList() else importContacts(signIn, sellers.map { "pubky$it" })
        requireCurrent(isStillCurrent)
        if (refreshPending && refreshContacts()) {
            requireCurrent(isStillCurrent)
            refreshPending = false
        }
        if (!refreshPending) {
            handled.addAll(sellers)
            cursor = page.lastOrNull()
        }
        return saved.isNotEmpty()
    }

    private fun resetIfNewSignIn(signIn: PubkySignIn) {
        if (owner?.publicKey == signIn.publicKey && owner?.generation == signIn.generation) return
        owner = signIn
        cursor = null
        pageFull = false
        handled.clear()
        refused.clear()
        refreshPending = false
    }

    private suspend fun verifiedSeller(
        uri: String,
        root: String,
        buyer: String,
        isStillCurrent: () -> Boolean,
    ): String? {
        requireCurrent(isStillCurrent)
        val seller = uri.removePrefix(root).removeSuffix(".json")
        if (uri != "$root$seller.json" || !isRawKey(seller) || uri in refused) return null
        // Compared as keys: another encoding of the buyer or of a handled seller is the same peer.
        val canonicalSeller = canonicalRawKey(seller)
        if (canonicalSeller == canonicalRawKey(buyer) || canonicalSeller in handled) return null
        return runSuspendCatching {
            val marker = decodeOrNull<SellerMarker>(service.fetchFile(uri, MARKER_MAX_BYTES))
            requireCurrent(isStillCurrent)
            if (marker?.seller != seller || marker.completedAt <= 0) {
                refused += uri
                return@runSuspendCatching null
            }
            val shop = decodeOrNull<Storefront>(service.fetchFile("pubky://$seller$SHOP_PATH", SHOP_MAX_BYTES))
            requireCurrent(isStillCurrent)
            if (shop?.schemaVersion != 1 || shop.recordType != "shop" || shop.ownerPubky != seller) {
                refused += uri
                return@runSuspendCatching null
            }
            canonicalSeller
        }.getOrNull()
    }

    private inline fun <reified T> decodeOrNull(bytes: ByteArray): T? =
        runCatching { json.decodeFromString<T>(bytes.decodeToString()) }.getOrNull()

    private suspend fun requireCurrent(isStillCurrent: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!isStillCurrent()) throw PubkyContactError.SignInChanged
    }

    private fun isRawKey(value: String): Boolean =
        PubkyPublicKeyFormat.normalizedStored(value) == "pubky$value"

    private fun canonicalRawKey(rawKey: String): String? =
        PubkyPublicKeyFormat.canonicalizedStored(rawKey)?.removePrefix("pubky")
}

@Serializable
private data class SellerMarker(val seller: String, val completedAt: Long)

@Serializable
private data class Storefront(val schemaVersion: Int, val recordType: String, val ownerPubky: String)
