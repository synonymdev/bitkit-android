package to.bitkit.dev

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.async.ServiceQueue
import to.bitkit.nfc.NfcDevOverride
import to.bitkit.repositories.LightningRepo
import to.bitkit.ui.shared.effects.NfcState
import to.bitkit.utils.Logger

private const val TAG = "DevToolsProvider"

/** UID of the ADB shell; `Process.SHELL_UID` holds the same value but is public only from API 29. */
private const val SHELL_UID = 2000
private val DEV_JSON = Json { encodeDefaults = true }

class DevToolsProvider : ContentProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun lightningRepo(): LightningRepo
    }

    private val deps: Dependencies by lazy {
        val ctx = requireNotNull(context) { "DevToolsProvider context is null" }
        EntryPointAccessors.fromApplication(ctx, Dependencies::class.java)
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == SHELL_UID) { "Only ADB shell callers are allowed" }
        return runCatching {
            // Needs no wallet, so it does not wait behind wallet work.
            if (method == OverrideNfc.METHOD) return@runCatching OverrideNfc.execute(arg)
            val command = requireNotNull(DevCommand.parse(method, arg)) { "Unknown command: '$method'" }
            ServiceQueue.CORE.blocking { command.execute(deps) }
        }.getOrElse {
            Logger.error("Failed to execute command '$method'", it, context = TAG)
            DevResult.Error(it.message)
        }.toBundle()
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, sel: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, sel: String?, args: Array<String>?) = 0
    override fun query(uri: Uri, proj: Array<String>?, sel: String?, args: Array<String>?, sort: String?) = null
}

private object OverrideNfc {
    const val METHOD = "overrideNfc"

    /** Null fields clear the override. */
    @Serializable
    data class Args(val adapterState: NfcState? = null, val cameraStopsPolling: Boolean? = null)

    fun execute(arg: String?): DevResult {
        val args = arg.deserialize<Args>()
        Logger.info("Overriding NFC '$args' via devtools", context = TAG)
        NfcDevOverride.set(args.adapterState, args.cameraStopsPolling)
        return DevResult.Ack()
    }
}

private sealed interface DevCommand {

    companion object {
        fun parse(method: String, arg: String?): DevCommand? = when (method) {
            CreateInvoice.METHOD -> CreateInvoice.parse(arg)
            else -> null
        }
    }

    suspend fun execute(deps: DevToolsProvider.Dependencies): DevResult

    data class CreateInvoice(val args: Args) : DevCommand {
        companion object {
            const val METHOD = "createInvoice"
            fun parse(arg: String?) = CreateInvoice(arg.deserialize<Args>())
        }

        @Serializable
        data class Args(val amount: ULong? = null, val description: String = "dev-invoice")

        override suspend fun execute(deps: DevToolsProvider.Dependencies) =
            deps.lightningRepo().createInvoice(args.amount, args.description).fold(
                onSuccess = { DevResult.Invoice(it) },
                onFailure = {
                    Logger.error("Failed to create invoice", it, context = TAG)
                    DevResult.Error(it.message)
                },
            )
    }
}

@Serializable
private sealed interface DevResult {

    companion object {
        private const val KEY_RESULT = "result"
    }

    @Serializable data class Invoice(val bolt11: String) : DevResult

    @Serializable data class Ack(val success: Boolean = true) : DevResult

    @Serializable data class Error(val message: String? = null) : DevResult

    fun toBundle() = Bundle().apply { putString(KEY_RESULT, DEV_JSON.encodeToString(this@DevResult)) }
}

private inline fun <reified T> String?.deserialize(): T =
    if (isNullOrBlank()) Json.decodeFromString("{}") else Json.decodeFromString(this)
