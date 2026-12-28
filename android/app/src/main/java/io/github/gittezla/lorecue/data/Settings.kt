package io.github.gittezla.lorecue.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import io.github.gittezla.lorecue.core.SummaryAccess
import io.github.gittezla.lorecue.net.TokenStore
import io.github.gittezla.lorecue.net.Tokens
import org.json.JSONObject
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The app's settings. Nothing in here is confidential. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Address of the Audiobookshelf server, empty before the first sign-in. */
    var serverUrl: String
        get() = sp.getString("serverUrl", "").orEmpty()
        set(value) = sp.edit { putString("serverUrl", value.trim().trimEnd('/')) }

    /** Address of the Lorecue server, empty without one. */
    var loreUrl: String
        get() = sp.getString("loreUrl", "").orEmpty()
        set(value) = sp.edit { putString("loreUrl", value.trim().trimEnd('/')) }

    /** The setup step for the Lorecue server was completed or skipped. */
    var setupDone: Boolean
        get() = sp.getBoolean("setupDone", false)
        set(value) = sp.edit { putBoolean("setupDone", value) }

    /** The Lorecue server answers questions, as it said itself last time. */
    var canAsk: Boolean
        get() = sp.getBoolean("canAsk", false)
        set(value) = sp.edit { putBoolean("canAsk", value) }

    /** What this user can do about missing summaries, as the Lorecue server said last time. */
    var summaryAccess: SummaryAccess
        get() = SummaryAccess.entries.firstOrNull { it.name == sp.getString("summaryAccess", "") } ?: SummaryAccess.NONE
        set(value) = sp.edit { putString("summaryAccess", value.name) }

    /** Light, dark or like the phone, see [Theme]. */
    var theme: Theme
        get() = Theme.entries.firstOrNull { it.key == sp.getString("theme", "") } ?: Theme.SYSTEM
        set(value) = sp.edit { putString("theme", value.key) }

    var libraryId: String
        get() = sp.getString("libraryId", "").orEmpty()
        set(value) = sp.edit { putString("libraryId", value) }

    var lastBookId: String
        get() = sp.getString("lastBookId", "").orEmpty()
        set(value) = sp.edit { putString("lastBookId", value) }

    var speed: Float
        get() = sp.getFloat("speed", 1f)
        set(value) = sp.edit { putFloat("speed", value) }

    /** How far the skip buttons go, in seconds. */
    var jumpBack: Int
        get() = sp.getInt("jumpBack", 10)
        set(value) = sp.edit { putInt("jumpBack", value) }

    var jumpForward: Int
        get() = sp.getInt("jumpForward", 30)
        set(value) = sp.edit { putInt("jumpForward", value) }

    var sort: String
        get() = sp.getString("sort", "title").orEmpty()
        set(value) = sp.edit { putString("sort", value) }

    var filter: String
        get() = sp.getString("filter", "all").orEmpty()
        set(value) = sp.edit { putString("filter", value) }

    /** Books the user took out of "Continue", and when. They come back when they are used again after that. */
    val setAside: Map<String, Long>
        get() = sp.all.entries.filter { it.key.startsWith(ASIDE) }.associate { it.key.removePrefix(ASIDE) to (it.value as? Long ?: 0L) }

    /** false if the book would be back in "Continue" after a restart. */
    @SuppressLint("UseKtx")
    fun setAside(itemId: String, at: Long): Boolean = sp.edit().putLong(ASIDE + itemId, at).commit()

    var libraryLoadedAt: Long
        get() = sp.getLong("libraryLoadedAt", 0)
        set(value) = sp.edit { putLong("libraryLoadedAt", value) }

    /** When the server's listening statistics were last fetched, 0 = never. */
    var statsLoadedAt: Long
        get() = sp.getLong("statsLoadedAt", 0)
        set(value) = sp.edit { putLong("statsLoadedAt", value) }

    /** Random id of this installation, for the server's list of devices. */
    val deviceId: String
        get() = sp.getString("deviceId", null) ?: UUID.randomUUID().toString().also { id -> sp.edit { putString("deviceId", id) } }

    /** The account the data on the phone belongs to. When another one signs in, everything is deleted first. */
    var userId: String
        get() = sp.getString("userId", "").orEmpty()
        set(value) = sp.edit { putString("userId", value) }

    /** Backup on the Lorecue server: when last, its checksum, and whether an existing one has been dealt with. */
    var backupAt: Long
        get() = sp.getLong("backupAt", 0)
        set(value) = sp.edit { putLong("backupAt", value) }

    var backupHash: String
        get() = sp.getString("backupHash", "").orEmpty()
        set(value) = sp.edit { putString("backupHash", value) }

    /**
     * Checksum of the backup on the server if it holds this phone's data and nothing else. Empty if another phone added
     * something. Older versions only ever sent their own data.
     */
    var backupThere: String
        get() = sp.getString("backupThere", null) ?: backupHash
        set(value) = sp.edit { putString("backupThere", value) }

    /** Checksum of the phone's own data as it was last sent. It may have arrived even if the answer was lost. */
    var backupSending: String
        get() = sp.getString("backupSending", "").orEmpty()
        set(value) = sp.edit(commit = true) { putString("backupSending", value) }

    /** Has this version of the app looked at the backup on the server yet? */
    val backupChecked: Boolean get() = sp.contains("backupThere")

    var backupAnswered: Boolean
        get() = sp.getBoolean("backupAnswered", false)
        set(value) = sp.edit { putBoolean("backupAnswered", value) }

    fun clearBackup() = sp.edit(commit = true) {
        remove("backupAt")
        remove("backupHash")
        remove("backupThere")
        remove("backupSending")
        remove("backupAnswered")
    }

    /** The server of the account whose data is on the phone, while another one is signed in. */
    var previousServer: String
        get() = sp.getString("previousServer", "").orEmpty()
        set(value) = sp.edit { if (value.isEmpty()) remove("previousServer") else putString("previousServer", value) }

    /** Fails with [StorageFull] if the old values would be back after a restart. */
    fun clearAccount() = sp.change {
        remove("previousServer")
        remove("userId")
        remove("libraryId")
        remove("lastBookId")
        remove("libraryLoadedAt")
        remove("statsLoadedAt")
        remove("setupDone")
        remove("canAsk")
        remove("summaryAccess")
        setAside.keys.forEach { remove(ASIDE + it) }
    }

    private companion object {
        const val ASIDE = "aside."
    }
}

/** Something could not be stored because there is no room left on the phone. */
class StorageFull : IOException("The storage of the phone is full")

/** The key store of the phone does not encrypt. */
class KeyStoreTrouble(cause: Exception) : IOException("The key store of the phone does not work", cause)

/** Changes settings and waits until they are stored. The usual way does not tell when that fails. */
@SuppressLint("UseKtx")
internal fun SharedPreferences.change(change: SharedPreferences.Editor.() -> Unit) {
    if (!edit().apply(change).commit()) throw StorageFull()
}

enum class Theme(val key: String) { SYSTEM("system"), LIGHT("light"), DARK("dark") }

/**
 * The tokens of the sign-in, encrypted with a key from the Android Keystore (AES-GCM). The key never leaves the
 * device, and the file is excluded from backups.
 */
class TokenVault(context: Context) : TokenStore {
    private val sp = context.getSharedPreferences("account", Context.MODE_PRIVATE)

    override fun load(): Tokens? = open("tokens")?.let { o -> Tokens(o.getString("access"), o.getString("refresh"), o.getString("user"), o.optString("name"), o.optString("server")) }

    override fun save(tokens: Tokens?) =
        seal("tokens", tokens?.let { JSONObject().put("access", it.access).put("refresh", it.refresh).put("user", it.userId).put("name", it.username).put("server", it.server) })

    private fun open(name: String): JSONObject? {
        val packed = sp.getString(name, null) ?: return null
        return try {
            val raw = Base64.decode(packed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_LEN))
            JSONObject(String(cipher.doFinal(raw, IV_LEN, raw.size - IV_LEN), Charsets.UTF_8))
        } catch (_: Exception) {
            // The key is gone, for example after moving to a new phone. Signing in again helps
            null
        }
    }

    private fun seal(name: String, value: JSONObject?) {
        if (value == null) return sp.change { remove(name) }
        val plain = value.toString().toByteArray(Charsets.UTF_8)
        // Often the second try already works. After that the key is of no use any more, which happens after some system
        // updates, and a new one replaces it. What it protected are the tokens that are being replaced right now
        val packed = attempt(plain).getOrNull() ?: attempt(plain).getOrNull() ?: attempt(plain, anew = true).getOrThrow()
        sp.change { putString(name, Base64.encodeToString(packed, Base64.NO_WRAP)) }
    }

    private fun attempt(plain: ByteArray, anew: Boolean = false): Result<ByteArray> = try {
        if (anew) KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        Result.success(cipher.iv + cipher.doFinal(plain))
    } catch (e: GeneralSecurityException) {
        Result.failure(KeyStoreTrouble(e))
    } catch (e: ProviderException) {
        Result.failure(KeyStoreTrouble(e))
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    private companion object {
        const val ALIAS = "lorecue_account"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_LEN = 12
    }
}
