package desu.inugram.helpers.security

import android.content.SharedPreferences
import android.util.Base64
import org.telegram.messenger.FileLog
import org.telegram.messenger.Utilities
import java.nio.charset.StandardCharsets

object SecretHash {
    private val storeLock = Any()

    private fun hash(code: String, salt: ByteArray): String {
        val pwd = code.toByteArray(StandardCharsets.UTF_8)
        val bytes = ByteArray(32 + pwd.size)
        System.arraycopy(salt, 0, bytes, 0, 16)
        System.arraycopy(pwd, 0, bytes, 16, pwd.size)
        System.arraycopy(salt, 0, bytes, pwd.size + 16, 16)
        return Utilities.bytesToHex(Utilities.computeSHA256(bytes, 0, bytes.size.toLong()))
    }

    fun store(prefs: SharedPreferences, hashKey: String, saltKey: String, code: String): Boolean = synchronized(storeLock) {
        val oldHash = prefs.getString(hashKey, null)
        val oldSalt = prefs.getString(saltKey, null)
        return try {
            val salt = ByteArray(16).also { Utilities.random.nextBytes(it) }
            val newHash = hash(code, salt)
            val newSalt = Base64.encodeToString(salt, Base64.DEFAULT)
            val committed = prefs.edit()
                .putString(hashKey, newHash)
                .putString(saltKey, newSalt)
                .commit()
            if (!committed) {
                restorePrevious(prefs, hashKey, saltKey, oldHash, oldSalt)
            }
            committed
        } catch (e: Exception) {
            FileLog.e(e)
            restorePrevious(prefs, hashKey, saltKey, oldHash, oldSalt)
            false
        }
    }

    private fun restorePrevious(
        prefs: SharedPreferences,
        hashKey: String,
        saltKey: String,
        oldHash: String?,
        oldSalt: String?,
    ) {
        runCatching {
            val editor = prefs.edit()
            if (oldHash == null) editor.remove(hashKey) else editor.putString(hashKey, oldHash)
            if (oldSalt == null) editor.remove(saltKey) else editor.putString(saltKey, oldSalt)
            editor.commit()
        }.onFailure { FileLog.e(it) }
    }

    fun verify(prefs: SharedPreferences, hashKey: String, saltKey: String, code: String): Boolean = try {
        val stored = prefs.getString(hashKey, "") ?: ""
        if (stored.isEmpty()) {
            false
        } else {
            val saltB64 = prefs.getString(saltKey, "") ?: ""
            val salt = if (saltB64.isNotEmpty()) Base64.decode(saltB64, Base64.DEFAULT) else ByteArray(0)
            stored == hash(code, salt)
        }
    } catch (e: Exception) {
        FileLog.e(e); false
    }
}
