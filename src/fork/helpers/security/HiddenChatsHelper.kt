package desu.inugram.helpers.security

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.SparseArray
import android.view.View
import android.widget.TextView
import androidx.core.content.edit
import desu.inugram.helpers.InuPrefs
import desu.inugram.helpers.dialogs.RecentChatsHelper
import desu.inugram.ui.settings.HiddenChatsSettingsActivity
import desu.inugram.ui.showInputDialog
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FilePathDatabase
import org.telegram.messenger.FlagSecureReason
import org.telegram.messenger.LocaleController.formatString
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.NotificationsController
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.messenger.voip.VoIPService
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ArticleViewer
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.MediaActivity
import org.telegram.ui.ContentPreviewViewer
import org.telegram.ui.DialogsActivity
import org.telegram.ui.GroupCreateActivity
import org.telegram.ui.LaunchActivity
import org.telegram.ui.PhotoViewer
import org.telegram.ui.ProfileActivity
import org.telegram.ui.SecretMediaViewer
import org.telegram.ui.Stories.StoryViewer
import org.telegram.ui.TopicsFragment
import java.io.File
import java.lang.ref.WeakReference
import java.util.LinkedHashSet
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier

object HiddenChatsHelper {
    private const val KEY_PIN_HASH = "pinHash"
    private const val KEY_PIN_SALT = "pinSalt"
    private const val KEY_DECOY_HASH = "decoyHash"
    private const val KEY_DECOY_SALT = "decoySalt"
    private const val KEY_BIOMETRIC_DECOY = "biometricDecoy"
    private const val KEY_PASSCODE_DECOY = "passcodeDecoy"
    private const val KEY_LOCK_SCREEN_OFF = "lockScreenOff"
    private const val KEY_END_CALL_POWER = "endCallPower"
    private const val KEY_LOCK_LEAVE_APP = "lockLeaveApp"
    private const val KEY_LOCK_LEAVE_STACK = "lockLeaveStack"
    private const val KEY_BLOCK_SCREENSHOTS = "blockScreenshots"
    private const val KEY_HIDE_NOTIFICATIONS = "hideNotifications"
    private const val KEY_BLOCK_CALLS = "blockCalls"
    private const val KEY_HIDE_STORAGE = "hideStorage"
    private const val KEY_HIDDEN_PREFIX = "hidden"
    private const val KEY_FAIL_COUNT = "failCount"
    private const val KEY_LOCKOUT_UNTIL = "lockoutUntil"
    private const val KEY_SLOT_OWNER_PREFIX = "slotOwner_"

    private const val AUTH_PROMPT_GRACE_MS = 30_000L
    private const val EXTERNAL_PICKER_GRACE_MS = 120_000L
    private const val MAX_LOCKOUT_MS = 300_000L

    private data class PendingExternalRequest(
        val sessionGen: Long,
        val account: Int,
        val ownerUid: Long,
        val requestCode: Int,
        val isPermission: Boolean,
        val startedAt: Long,
    )

    private val prefs by lazy { InuPrefs.of("inugram_hidden_chats") }
    private val cache = SparseArray<LinkedHashSet<Long>>()
    private val slotOwners = LongArray(UserConfig.MAX_ACCOUNT_COUNT)
    private val authGeneration = AtomicLong(0L)
    private val sessionGeneration = AtomicLong(0L)

    @Volatile
    private var sessionUnlocked = false

    @Volatile
    private var unlockedAccount = -1

    @Volatile
    private var unlockedOwnerUid = 0L

    @Volatile
    private var authPromptStartedAt = 0L

    @Volatile
    private var pendingExternal: PendingExternalRequest? = null

    @Volatile
    private var invalidatedExternalKey: Pair<Int, Boolean>? = null

    @Volatile
    private var activeAuthDialog: WeakReference<AlertDialog>? = null

    @Volatile
    private var isCleaning = false

    private var screenReceiverRegistered = false

    private fun ownerUserId(account: Int): Long {
        if (account !in 0 until UserConfig.MAX_ACCOUNT_COUNT) return 0L
        val uc = UserConfig.getInstance(account)
        if (!uc.isClientActivated || uc.clientUserId == 0L) return 0L
        return uc.clientUserId
    }

    private fun userKey(account: Int, base: String): String? {
        val uid = ownerUserId(account)
        return if (uid == 0L) null else "${base}_u$uid"
    }

    private fun syncOwnerLocked(account: Int, uid: Long) {
        if (account !in 0 until UserConfig.MAX_ACCOUNT_COUNT) return
        val prev = slotOwners[account]
        if (prev != uid) {
            cache.remove(account)
            slotOwners[account] = uid
            if (uid != 0L) {
                prefs.edit { putLong("$KEY_SLOT_OWNER_PREFIX$account", uid) }
            }
        }
    }

    private fun loadedSet(account: Int): LinkedHashSet<Long> {
        val uid = ownerUserId(account)
        if (uid == 0L) {
            synchronized(cache) {
                if (account in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                    cache.remove(account)
                    slotOwners[account] = 0L
                }
            }
            return LinkedHashSet()
        }
        synchronized(cache) {
            syncOwnerLocked(account, uid)
            cache.get(account)?.let { return it }
            val parsed = LinkedHashSet<Long>()
            val raw = prefs.getStringSet("${KEY_HIDDEN_PREFIX}_u$uid", null)
            if (raw != null) {
                for (entry in raw) {
                    val id = entry.toLongOrNull() ?: continue
                    if (id != 0L && !DialogObject.isFolderDialogId(id)) {
                        parsed.add(id)
                    }
                }
            }
            cache.put(account, parsed)
            return parsed
        }
    }

    @JvmStatic
    fun resetSlot(account: Int) {
        authGeneration.incrementAndGet()
        dismissActiveAuthDialog()
        synchronized(cache) {
            if (account in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                cache.remove(account)
                slotOwners[account] = 0L
            }
        }
        if (pendingExternal?.account == account) {
            pendingExternal = null
        }
        if (sessionUnlocked && unlockedAccount == account) {
            lockAndCleanStack(LaunchActivity.instance)
        }
    }

    @JvmStatic
    fun clearAccount(account: Int) {
        authGeneration.incrementAndGet()
        dismissActiveAuthDialog()
        val uid = synchronized(cache) {
            val prev = if (account in 0 until UserConfig.MAX_ACCOUNT_COUNT) slotOwners[account] else 0L
            if (account in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                slotOwners[account] = 0L
                cache.remove(account)
            }
            if (prev != 0L) prev else ownerUserId(account)
        }.let { if (it != 0L) it else prefs.getLong("$KEY_SLOT_OWNER_PREFIX$account", 0L) }

        prefs.edit {
            remove("$KEY_SLOT_OWNER_PREFIX$account")
            if (uid != 0L) {
                val suffix = "_u$uid"
                for (key in prefs.all.keys) {
                    if (key.endsWith(suffix)) {
                        remove(key)
                    }
                }
            }
        }
        if (pendingExternal?.account == account) {
            pendingExternal = null
        }
        if (sessionUnlocked && unlockedAccount == account) {
            lockAndCleanStack(LaunchActivity.instance)
        }
        if (account in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            NotificationsController.getInstance(account).updateBadge()
            MediaDataController.getInstance(account).buildShortcuts()
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload)
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.mainUserInfoChanged)
            }
        }
    }

    @JvmStatic
    fun onAccountSwitch(activity: LaunchActivity?, targetAccount: Int) {
        authGeneration.incrementAndGet()
        authPromptStartedAt = 0L
        dismissActiveAuthDialog()
        if (sessionUnlocked || unlockedAccount != -1 || hasLockedFragments(activity)) {
            lockAndCleanStack(activity)
        } else if (pendingExternal != null && pendingExternal?.account != targetAccount) {
            pendingExternal = null
        }
    }

    private fun dismissActiveAuthDialog() {
        val dialog = activeAuthDialog?.get() ?: return
        activeAuthDialog = null
        val dismiss = { runCatching { if (dialog.isShowing) dialog.dismiss() } }
        if (Looper.myLooper() == Looper.getMainLooper()) dismiss() else AndroidUtilities.runOnUIThread { dismiss() }
    }

    @JvmStatic
    fun hasPin(account: Int): Boolean {
        val hashKey = userKey(account, KEY_PIN_HASH) ?: return false
        val saltKey = userKey(account, KEY_PIN_SALT) ?: return false
        return prefs.contains(hashKey) && prefs.contains(saltKey)
    }

    @JvmStatic
    fun verifyPin(account: Int, code: String): Boolean {
        if (code.length < 4) return false
        val hashKey = userKey(account, KEY_PIN_HASH) ?: return false
        val saltKey = userKey(account, KEY_PIN_SALT) ?: return false
        if (!prefs.contains(hashKey) || !prefs.contains(saltKey)) return false
        return SecretHash.verify(prefs, hashKey, saltKey, code)
    }

    @JvmStatic
    fun setPin(account: Int, code: String): Boolean {
        val hashKey = userKey(account, KEY_PIN_HASH) ?: return false
        val saltKey = userKey(account, KEY_PIN_SALT) ?: return false
        if (!SecretHash.store(prefs, hashKey, saltKey, code)) return false
        resetFailedAttempts(account)
        return true
    }

    @JvmStatic
    fun clearPin(account: Int) {
        val uid = ownerUserId(account)
        if (uid != 0L) {
            prefs.edit {
                remove("${KEY_PIN_HASH}_u$uid")
                remove("${KEY_PIN_SALT}_u$uid")
                remove("${KEY_DECOY_HASH}_u$uid")
                remove("${KEY_DECOY_SALT}_u$uid")
                remove("${KEY_FAIL_COUNT}_u$uid")
                remove("${KEY_LOCKOUT_UNTIL}_u$uid")
            }
        }
        unhideAll(account)
        lockAndCleanStack(LaunchActivity.instance)
    }

    @JvmStatic
    fun hasDecoyPin(account: Int): Boolean {
        val hashKey = userKey(account, KEY_DECOY_HASH) ?: return false
        val saltKey = userKey(account, KEY_DECOY_SALT) ?: return false
        return prefs.contains(hashKey) && prefs.contains(saltKey)
    }

    @JvmStatic
    fun verifyDecoyPin(account: Int, code: String): Boolean {
        if (code.length < 4) return false
        val hashKey = userKey(account, KEY_DECOY_HASH) ?: return false
        val saltKey = userKey(account, KEY_DECOY_SALT) ?: return false
        if (!prefs.contains(hashKey) || !prefs.contains(saltKey)) return false
        return SecretHash.verify(prefs, hashKey, saltKey, code)
    }

    @JvmStatic
    fun setDecoyPin(account: Int, code: String): Boolean {
        val hashKey = userKey(account, KEY_DECOY_HASH) ?: return false
        val saltKey = userKey(account, KEY_DECOY_SALT) ?: return false
        return SecretHash.store(prefs, hashKey, saltKey, code)
    }

    @JvmStatic
    fun clearDecoyPin(account: Int) {
        val hashKey = userKey(account, KEY_DECOY_HASH) ?: return
        val saltKey = userKey(account, KEY_DECOY_SALT) ?: return
        prefs.edit {
            remove(hashKey)
            remove(saltKey)
        }
    }

    private fun getBool(account: Int, base: String, default: Boolean): Boolean {
        val key = userKey(account, base) ?: return default
        return prefs.getBoolean(key, default)
    }

    private fun setBool(account: Int, base: String, enabled: Boolean) {
        val key = userKey(account, base) ?: return
        prefs.edit { putBoolean(key, enabled) }
    }

    @JvmStatic
    fun isBiometricDecoyEnabled(account: Int): Boolean = getBool(account, KEY_BIOMETRIC_DECOY, true)

    @JvmStatic
    fun setBiometricDecoyEnabled(account: Int, enabled: Boolean) = setBool(account, KEY_BIOMETRIC_DECOY, enabled)

    @JvmStatic
    fun isPasscodeDecoyEnabled(account: Int): Boolean = getBool(account, KEY_PASSCODE_DECOY, false)

    @JvmStatic
    fun setPasscodeDecoyEnabled(account: Int, enabled: Boolean) = setBool(account, KEY_PASSCODE_DECOY, enabled)

    @JvmStatic
    fun collidesWithAccountPasscodeSetup(account: Int, passcode: String): Boolean {
        if (passcode.length < 4 || account !in 0 until UserConfig.MAX_ACCOUNT_COUNT) return false
        if (!UserConfig.getInstance(account).isClientActivated) return false
        return isPasscodeDecoyEnabled(account) && verifyPin(account, passcode)
    }

    @JvmStatic
    fun collidesWithGlobalPasscodeSetup(passcode: String): Boolean {
        if (passcode.length < 4) return false
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (collidesWithAccountPasscodeSetup(a, passcode)) return true
        }
        return false
    }

    fun togglePasscodeDecoy(fragment: BaseFragment, onUpdated: (Boolean) -> Unit) {
        val account = fragment.currentAccount
        val uid = ownerUserId(account)
        if (uid == 0L || UserConfig.selectedAccount != account) return
        if (isPasscodeDecoyEnabled(account)) {
            setPasscodeDecoyEnabled(account, false)
            onUpdated(false)
            return
        }
        if (!hasPin(account) || !PasscodeHelper.hasAppOrAccountPasscode(account)) {
            setPasscodeDecoyEnabled(account, true)
            onUpdated(true)
            return
        }
        val gen = authGeneration.get()
        showInputDialog(
            fragment = fragment,
            title = getString(R.string.InuHiddenChatsCurrentPinTitle),
            hint = getString(R.string.InuHiddenChatsPinHint),
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        ) { code ->
            if (!isAuthStillValid(fragment, gen, account, uid)) return@showInputDialog true
            if (!verifyPin(account, code)) return@showInputDialog false
            if (PasscodeHelper.matchesAccountPasscode(account, code)) {
                setPasscodeDecoyEnabled(account, false)
                AndroidUtilities.runOnUIThread {
                    BulletinFactory.of(fragment)
                        .createErrorBulletin(getString(R.string.InuHiddenChatsPinMatchesPasscodeError))
                        .show()
                    onUpdated(false)
                }
                return@showInputDialog true
            }
            setPasscodeDecoyEnabled(account, true)
            AndroidUtilities.runOnUIThread {
                if (isAuthStillValid(fragment, gen, account, uid)) {
                    onUpdated(true)
                }
            }
            true
        }
    }

    @JvmStatic
    fun isLockOnScreenOff(account: Int): Boolean = getBool(account, KEY_LOCK_SCREEN_OFF, true)

    @JvmStatic
    fun setLockOnScreenOff(account: Int, enabled: Boolean) = setBool(account, KEY_LOCK_SCREEN_OFF, enabled)

    @JvmStatic
    fun isEndCallOnPower(account: Int): Boolean = getBool(account, KEY_END_CALL_POWER, false)

    @JvmStatic
    fun setEndCallOnPower(account: Int, enabled: Boolean) = setBool(account, KEY_END_CALL_POWER, enabled)

    @JvmStatic
    fun isLockOnLeaveApp(account: Int): Boolean = getBool(account, KEY_LOCK_LEAVE_APP, true)

    @JvmStatic
    fun setLockOnLeaveApp(account: Int, enabled: Boolean) = setBool(account, KEY_LOCK_LEAVE_APP, enabled)

    @JvmStatic
    fun isLockOnLeaveStack(account: Int): Boolean = getBool(account, KEY_LOCK_LEAVE_STACK, true)

    @JvmStatic
    fun setLockOnLeaveStack(account: Int, enabled: Boolean) = setBool(account, KEY_LOCK_LEAVE_STACK, enabled)

    @JvmStatic
    fun isBlockScreenshots(account: Int): Boolean = getBool(account, KEY_BLOCK_SCREENSHOTS, true)

    @JvmStatic
    fun setBlockScreenshots(account: Int, enabled: Boolean) {
        setBool(account, KEY_BLOCK_SCREENSHOTS, enabled)
        updateSecureFlag(LaunchActivity.instance)
    }

    @JvmStatic
    fun shouldBlockScreenshots(): Boolean =
        sessionUnlocked &&
            unlockedAccount >= 0 &&
            ownerUserId(unlockedAccount) == unlockedOwnerUid &&
            unlockedOwnerUid != 0L &&
            isBlockScreenshots(unlockedAccount)

    @JvmStatic
    fun isHideNotifications(account: Int): Boolean = getBool(account, KEY_HIDE_NOTIFICATIONS, true)

    @JvmStatic
    fun setHideNotifications(account: Int, enabled: Boolean) {
        setBool(account, KEY_HIDE_NOTIFICATIONS, enabled)
        if (account in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (enabled) {
                NotificationsController.getInstance(account).inu_refreshHiddenNotifications()
            } else {
                NotificationsController.getInstance(account).updateBadge()
            }
        }
    }

    @JvmStatic
    fun isBlockIncomingCalls(account: Int): Boolean = getBool(account, KEY_BLOCK_CALLS, true)

    @JvmStatic
    fun setBlockIncomingCalls(account: Int, enabled: Boolean) = setBool(account, KEY_BLOCK_CALLS, enabled)

    @JvmStatic
    fun isHideFromStorage(account: Int): Boolean = getBool(account, KEY_HIDE_STORAGE, true)

    @JvmStatic
    fun setHideFromStorage(account: Int, enabled: Boolean) = setBool(account, KEY_HIDE_STORAGE, enabled)

    private fun remainingCooldownMs(account: Int): Long {
        val untilKey = userKey(account, KEY_LOCKOUT_UNTIL) ?: return 0L
        val until = prefs.getLong(untilKey, 0L)
        if (until <= 0L) return 0L
        val now = System.currentTimeMillis()
        if (until <= now) {
            prefs.edit { remove(untilKey) }
            return 0L
        }
        val diff = until - now
        if (diff > MAX_LOCKOUT_MS) {
            prefs.edit { putLong(untilKey, now + MAX_LOCKOUT_MS) }
            return MAX_LOCKOUT_MS
        }
        return diff
    }

    private fun recordFailedAttempt(account: Int): Long {
        val failKey = userKey(account, KEY_FAIL_COUNT) ?: return 0L
        val untilKey = userKey(account, KEY_LOCKOUT_UNTIL) ?: return 0L
        val fails = prefs.getInt(failKey, 0) + 1
        val delayMs = when {
            fails < 5 -> 0L
            fails == 5 -> 10_000L
            fails == 6 -> 30_000L
            fails == 7 -> 60_000L
            else -> minOf(MAX_LOCKOUT_MS, 60_000L shl minOf(fails - 7, 3))
        }
        prefs.edit {
            putInt(failKey, fails)
            if (delayMs > 0L) {
                putLong(untilKey, System.currentTimeMillis() + delayMs)
            }
        }
        return delayMs
    }

    private fun resetFailedAttempts(account: Int) {
        val failKey = userKey(account, KEY_FAIL_COUNT) ?: return
        val untilKey = userKey(account, KEY_LOCKOUT_UNTIL) ?: return
        if (prefs.contains(failKey) || prefs.contains(untilKey)) {
            prefs.edit {
                remove(failKey)
                remove(untilKey)
            }
        }
    }

    @JvmStatic
    fun hasHidden(account: Int): Boolean {
        if (account < 0 || ownerUserId(account) == 0L) return false
        val set = loadedSet(account)
        synchronized(cache) { return set.isNotEmpty() }
    }

    @JvmStatic
    fun isHidden(account: Int, dialogId: Long): Boolean {
        if (account < 0 || dialogId == 0L || DialogObject.isFolderDialogId(dialogId) || ownerUserId(account) == 0L) {
            return false
        }
        val set = loadedSet(account)
        synchronized(cache) { return set.contains(dialogId) }
    }

    @JvmStatic
    fun getHiddenIds(account: Int): ArrayList<Long> {
        if (ownerUserId(account) == 0L) return ArrayList()
        val set = loadedSet(account)
        synchronized(cache) { return ArrayList(set) }
    }

    @JvmStatic
    fun getHiddenDialogs(account: Int): ArrayList<TLRPC.Dialog> {
        val ids = getHiddenIds(account)
        if (ids.isEmpty()) return ArrayList()
        val mc = MessagesController.getInstance(account)
        val out = ArrayList<TLRPC.Dialog>(ids.size)
        val missing = ArrayList<Long>()
        for (id in ids) {
            val existing = mc.dialogs_dict.get(id)
            if (existing != null) {
                out.add(existing)
                continue
            }
            val peer = mc.getInputPeer(id)
            if (peer !is TLRPC.TL_inputPeerEmpty || DialogObject.isEncryptedDialog(id)) {
                val synthetic = TLRPC.TL_dialog()
                synthetic.id = id
                synthetic.peer = mc.getPeer(id)
                out.add(synthetic)
            }
            missing.add(id)
        }
        out.sortWith(compareByDescending<TLRPC.Dialog> { it.pinned }.thenByDescending { it.last_message_date })
        if (missing.isNotEmpty()) {
            for (id in missing) {
                mc.inu_loadDialog(id) {
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload)
                }
            }
        }
        return out
    }

    @JvmStatic
    fun hideDialogs(account: Int, dialogIds: Collection<Long>) {
        if (dialogIds.isEmpty() || ownerUserId(account) == 0L) return
        val current = LinkedHashSet(getHiddenIds(account))
        var changed = false
        for (id in dialogIds) {
            if (id != 0L && !DialogObject.isFolderDialogId(id) && current.add(id)) {
                changed = true
            }
        }
        if (changed) applyHiddenSet(account, current)
    }

    @JvmStatic
    fun unhideDialogs(account: Int, dialogIds: Collection<Long>) {
        if (dialogIds.isEmpty() || ownerUserId(account) == 0L) return
        val current = LinkedHashSet(getHiddenIds(account))
        var changed = false
        for (id in dialogIds) {
            if (current.remove(id)) changed = true
        }
        if (changed) applyHiddenSet(account, current)
    }

    @JvmStatic
    fun unhideAll(account: Int) {
        if (!hasHidden(account)) return
        applyHiddenSet(account, emptySet())
    }

    @JvmStatic
    fun setHiddenDialogs(account: Int, dialogIds: Collection<Long>) {
        if (ownerUserId(account) == 0L) return
        val cleaned = LinkedHashSet<Long>(dialogIds.size)
        for (id in dialogIds) {
            if (id != 0L && !DialogObject.isFolderDialogId(id)) {
                cleaned.add(id)
            }
        }
        applyHiddenSet(account, cleaned)
    }

    private fun applyHiddenSet(account: Int, next: Set<Long>) {
        val uid = ownerUserId(account)
        if (uid == 0L) return
        val previous: Set<Long>
        synchronized(cache) {
            syncOwnerLocked(account, uid)
            val current = loadedSet(account)
            previous = HashSet(current)
            current.clear()
            current.addAll(next)
            prefs.edit {
                val key = "${KEY_HIDDEN_PREFIX}_u$uid"
                if (current.isEmpty()) {
                    remove(key)
                } else {
                    putStringSet(key, current.map { it.toString() }.toHashSet())
                }
            }
        }
        val added = next.filter { it !in previous }
        if (added.isNotEmpty()) {
            for (id in added) {
                RecentChatsHelper.removeRecentDialog(account, id)
            }
        }
        MessagesController.getInstance(account).sortDialogs(null)
        // Refresh only notifications belonging to hidden chats and update unread/badge counts without clearing visible chat alerts or channel groups
        NotificationsController.getInstance(account).inu_refreshHiddenNotifications()
        MediaDataController.getInstance(account).buildShortcuts()
        AndroidUtilities.runOnUIThread {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload)
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.mainUserInfoChanged)
        }
    }

    @JvmStatic
    fun isSessionUnlocked(): Boolean =
        sessionUnlocked &&
            unlockedAccount >= 0 &&
            unlockedOwnerUid != 0L &&
            ownerUserId(unlockedAccount) == unlockedOwnerUid

    @JvmStatic
    fun isSessionUnlockedForAccount(account: Int): Boolean =
        isSessionUnlocked() && unlockedAccount == account

    @JvmStatic
    fun getUnlockedAccount(): Int = if (isSessionUnlocked()) unlockedAccount else -1

    @JvmStatic
    fun canOpenDialog(account: Int, dialogId: Long): Boolean {
        if (!isHidden(account, dialogId)) return true
        return isSessionUnlockedForAccount(account)
    }

    /**
     * Direct and group incoming calls share this rule: hidden chats block incoming calls when configured
     * and locked, and intentionally allow them only while the owning account's Hidden Chats session is
     * actively unlocked. Paranoia-hidden accounts remain blocked in [ParanoiaHelper.isHiddenCall].
     */
    @JvmStatic
    fun shouldBlockIncomingCall(account: Int, dialogId: Long): Boolean {
        if (dialogId == 0L || !isBlockIncomingCalls(account) || !isHidden(account, dialogId)) return false
        return !isSessionUnlockedForAccount(account)
    }

    private fun isAuthStillValid(fragment: BaseFragment, gen: Long, account: Int, uid: Long): Boolean {
        if (authGeneration.get() != gen) return false
        if (fragment.currentAccount != account || UserConfig.selectedAccount != account) return false
        if (ownerUserId(account) != uid) return false
        val act = fragment.parentActivity
        return act != null && !act.isFinishing
    }

    @JvmStatic
    fun openHiddenChats(fragment: BaseFragment) {
        val activity = fragment.parentActivity ?: return
        if (activity.isFinishing) return
        val account = fragment.currentAccount
        val uid = ownerUserId(account)
        if (uid == 0L || UserConfig.selectedAccount != account) return
        if (isSessionUnlockedForAccount(account)) {
            presentHiddenChatsList(fragment, account, uid)
            return
        }
        val gen = authGeneration.incrementAndGet()
        if (!hasPin(account)) {
            showSetPinDialog(fragment, requireOldPin = false) {
                if (isAuthStillValid(fragment, gen, account, uid)) {
                    unlockAndOpen(fragment, account, uid)
                }
            }
            return
        }
        if (isBiometricDecoyEnabled(account) && BiometricHelper.canAuthenticateBiometricOnly()) {
            authPromptStartedAt = SystemClock.elapsedRealtime()
            BiometricHelper.promptBiometricDecoy(
                activity,
                title = getString(R.string.InuHiddenChatsBiometricTitle),
                negativeText = getString(R.string.InuHiddenChatsUsePin),
                onDecoySuccess = {
                    authPromptStartedAt = 0L
                    if (isAuthStillValid(fragment, gen, account, uid)) {
                        openNormalApp(fragment)
                    }
                },
                onFallbackToPin = {
                    authPromptStartedAt = 0L
                    if (isAuthStillValid(fragment, gen, account, uid)) {
                        showPinUnlockDialog(fragment, gen, account, uid)
                    }
                },
                onCancel = {
                    authPromptStartedAt = 0L
                },
            )
        } else {
            showPinUnlockDialog(fragment, gen, account, uid)
        }
    }

    private fun showPinUnlockDialog(fragment: BaseFragment, gen: Long, account: Int, uid: Long) {
        var statusView: TextView? = null
        var tickRunnable: Runnable? = null
        fun cancelCooldownTicker() {
            tickRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
            tickRunnable = null
        }
        fun refreshCooldownUi() {
            val view = statusView ?: return
            val rem = remainingCooldownMs(account)
            if (rem <= 0L) {
                cancelCooldownTicker()
                view.visibility = View.GONE
                return
            }
            val secs = ((rem + 999L) / 1000L).toInt().coerceAtLeast(1)
            view.text = formatString(R.string.InuHiddenChatsPinCooldown, secs)
            view.visibility = View.VISIBLE
            cancelCooldownTicker()
            val tick = object : Runnable {
                override fun run() {
                    val v = statusView ?: return
                    if (!isAuthStillValid(fragment, gen, account, uid)) {
                        tickRunnable = null
                        return
                    }
                    val left = remainingCooldownMs(account)
                    if (left <= 0L) {
                        v.visibility = View.GONE
                        tickRunnable = null
                    } else {
                        val s = ((left + 999L) / 1000L).toInt().coerceAtLeast(1)
                        v.text = formatString(R.string.InuHiddenChatsPinCooldown, s)
                        v.visibility = View.VISIBLE
                        AndroidUtilities.runOnUIThread(this, 250L)
                    }
                }
            }
            tickRunnable = tick
            AndroidUtilities.runOnUIThread(tick, 250L)
        }
        var dialogRef: AlertDialog? = null
        dialogRef = showInputDialog(
            fragment = fragment,
            title = getString(R.string.InuHiddenChatsEnterPinTitle),
            hint = getString(R.string.InuHiddenChatsPinHint),
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            onCreated = { dialog, _, errorView ->
                statusView = errorView
                refreshCooldownUi()
                dialog.setOnDismissListener {
                    cancelCooldownTicker()
                    statusView = null
                }
            },
        ) { code ->
            if (!isAuthStillValid(fragment, gen, account, uid)) {
                cancelCooldownTicker()
                return@showInputDialog true
            }
            val cooldownMs = remainingCooldownMs(account)
            if (cooldownMs > 0L) {
                refreshCooldownUi()
                return@showInputDialog false
            }
            if (verifyPin(account, code)) {
                cancelCooldownTicker()
                // Legacy upgrades may retain Secret PIN == Decoy/app passcode; treat the overlap as decoy before unlockAndOpen.
                val overlapsDecoy = verifyDecoyPin(account, code) ||
                    (isPasscodeDecoyEnabled(account) && PasscodeHelper.matchesAccountPasscode(account, code))
                if (overlapsDecoy) {
                    AndroidUtilities.runOnUIThread {
                        if (isAuthStillValid(fragment, gen, account, uid)) {
                            openNormalApp(fragment)
                        }
                    }
                    return@showInputDialog true
                }
                resetFailedAttempts(account)
                AndroidUtilities.runOnUIThread {
                    if (isAuthStillValid(fragment, gen, account, uid)) {
                        unlockAndOpen(fragment, account, uid)
                    }
                }
                return@showInputDialog true
            }
            val isDecoy = verifyDecoyPin(account, code) ||
                (isPasscodeDecoyEnabled(account) && PasscodeHelper.matchesAccountPasscode(account, code))
            if (isDecoy) {
                cancelCooldownTicker()
                AndroidUtilities.runOnUIThread {
                    if (isAuthStillValid(fragment, gen, account, uid)) {
                        openNormalApp(fragment)
                    }
                }
                return@showInputDialog true
            }
            val newDelay = recordFailedAttempt(account)
            if (newDelay > 0L) {
                refreshCooldownUi()
            }
            false
        }
        activeAuthDialog = dialogRef?.let { WeakReference(it) }
    }

    fun showSetDecoyPinDialog(fragment: BaseFragment, onDone: (() -> Unit)? = null) {
        val account = fragment.currentAccount
        val uid = ownerUserId(account)
        if (uid == 0L) return
        if (hasDecoyPin(account)) {
            val ctx = fragment.parentActivity ?: return
            AlertDialog.Builder(ctx, fragment.resourceProvider)
                .setTitle(getString(R.string.InuHiddenChatsDecoyPin))
                .setMessage(getString(R.string.InuHiddenChatsDecoyPinInfo))
                .setNeutralButton(getString(R.string.InuHiddenChatsDecoyPinRemove)) { _, _ ->
                    if (ownerUserId(account) == uid) {
                        clearDecoyPin(account)
                        onDone?.invoke()
                    }
                }
                .setNegativeButton(getString(R.string.Cancel), null)
                .setPositiveButton(getString(R.string.InuHiddenChatsDecoyPinChange)) { _, _ ->
                    promptNewDecoyPin(fragment, account, uid, onDone)
                }
                .create()
                .also { fragment.showDialog(it) }
        } else {
            promptNewDecoyPin(fragment, account, uid, onDone)
        }
    }

    private fun showConfirmAndSavePinDialog(
        fragment: BaseFragment,
        gen: Long,
        account: Int,
        uid: Long,
        expectedPin: String,
        persistPin: () -> Boolean,
        onDone: (() -> Unit)?,
    ) {
        var statusView: TextView? = null
        showInputDialog(
            fragment = fragment,
            title = getString(R.string.InuHiddenChatsConfirmPinTitle),
            hint = getString(R.string.InuHiddenChatsPinHint),
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            onCreated = { _, _, errorView -> statusView = errorView },
            onSubmitAsync = { confirm, done ->
                if (!isAuthStillValid(fragment, gen, account, uid)) {
                    done(true)
                    return@showInputDialog
                }
                if (confirm != expectedPin) {
                    statusView?.visibility = View.GONE
                    BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.InuHiddenChatsPinMismatch)).show()
                    done(false)
                    return@showInputDialog
                }
                statusView?.visibility = View.GONE
                Utilities.globalQueue.postRunnable {
                    val saved = persistPin()
                    AndroidUtilities.runOnUIThread {
                        if (!saved) {
                            statusView?.text = getString(R.string.InuHiddenChatsPinSaveError)
                            statusView?.visibility = View.VISIBLE
                            BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.InuHiddenChatsPinSaveError)).show()
                            done(false)
                            return@runOnUIThread
                        }
                        done(true)
                        if (isAuthStillValid(fragment, gen, account, uid)) {
                            onDone?.invoke()
                        }
                    }
                }
            },
        )
    }

    private fun promptNewDecoyPin(fragment: BaseFragment, account: Int, uid: Long, onDone: (() -> Unit)?) {
        val gen = authGeneration.get()
        showInputDialog(
            fragment = fragment,
            title = getString(R.string.InuHiddenChatsDecoyPinSetTitle),
            hint = getString(R.string.InuHiddenChatsPinHint),
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        ) { first ->
            if (!isAuthStillValid(fragment, gen, account, uid)) return@showInputDialog true
            if (first.length < 4 || !first.all { it.isDigit() }) {
                BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.InuHiddenChatsPinDigitsError)).show()
                return@showInputDialog false
            }
            if (verifyPin(account, first)) {
                BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.InuHiddenChatsDecoySameError)).show()
                return@showInputDialog false
            }
            AndroidUtilities.runOnUIThread {
                if (!isAuthStillValid(fragment, gen, account, uid)) return@runOnUIThread
                showConfirmAndSavePinDialog(
                    fragment = fragment,
                    gen = gen,
                    account = account,
                    uid = uid,
                    expectedPin = first,
                    persistPin = { setDecoyPin(account, first) },
                    onDone = onDone,
                )
            }
            true
        }
    }

    fun showSetPinDialog(fragment: BaseFragment, requireOldPin: Boolean, onDone: (() -> Unit)? = null) {
        val account = fragment.currentAccount
        val uid = ownerUserId(account)
        if (uid == 0L) return
        val gen = authGeneration.get()
        if (requireOldPin && hasPin(account)) {
            showInputDialog(
                fragment = fragment,
                title = getString(R.string.InuHiddenChatsCurrentPinTitle),
                hint = getString(R.string.InuHiddenChatsPinHint),
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            ) { code ->
                if (!isAuthStillValid(fragment, gen, account, uid)) return@showInputDialog true
                if (!verifyPin(account, code)) return@showInputDialog false
                AndroidUtilities.runOnUIThread {
                    if (isAuthStillValid(fragment, gen, account, uid)) {
                        promptNewPin(fragment, account, uid, gen, isChange = true, onDone = onDone)
                    }
                }
                true
            }
        } else {
            promptNewPin(fragment, account, uid, gen, isChange = false, onDone = onDone)
        }
    }

    private fun promptNewPin(
        fragment: BaseFragment,
        account: Int,
        uid: Long,
        gen: Long,
        isChange: Boolean,
        onDone: (() -> Unit)?,
    ) {
        val title = getString(if (isChange) R.string.InuHiddenChatsNewPinTitle else R.string.InuHiddenChatsSetPinTitle)
        showInputDialog(
            fragment = fragment,
            title = title,
            hint = getString(R.string.InuHiddenChatsPinHint),
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        ) { first ->
            if (!isAuthStillValid(fragment, gen, account, uid)) return@showInputDialog true
            if (first.length < 4 || !first.all { it.isDigit() }) {
                BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.InuHiddenChatsPinDigitsError)).show()
                return@showInputDialog false
            }
            if (hasDecoyPin(account) && verifyDecoyPin(account, first)) {
                BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.InuHiddenChatsPinMatchesDecoyError)).show()
                return@showInputDialog false
            }
            if (isPasscodeDecoyEnabled(account) && PasscodeHelper.matchesAccountPasscode(account, first)) {
                BulletinFactory.of(fragment).createErrorBulletin(getString(R.string.InuHiddenChatsPinMatchesPasscodeError)).show()
                return@showInputDialog false
            }
            AndroidUtilities.runOnUIThread {
                if (!isAuthStillValid(fragment, gen, account, uid)) return@runOnUIThread
                showConfirmAndSavePinDialog(
                    fragment = fragment,
                    gen = gen,
                    account = account,
                    uid = uid,
                    expectedPin = first,
                    persistPin = { setPin(account, first) },
                    onDone = onDone,
                )
            }
            true
        }
    }

    fun showRemovePinDialog(fragment: BaseFragment, onDone: (() -> Unit)? = null) {
        val account = fragment.currentAccount
        val uid = ownerUserId(account)
        if (uid == 0L || !hasPin(account)) return
        val gen = authGeneration.get()
        val hiddenCount = getHiddenIds(account).size
        val confirmRemove = {
            showInputDialog(
                fragment = fragment,
                title = getString(R.string.InuHiddenChatsCurrentPinTitle),
                hint = getString(R.string.InuHiddenChatsPinHint),
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            ) { code ->
                if (!isAuthStillValid(fragment, gen, account, uid)) return@showInputDialog true
                if (!verifyPin(account, code)) return@showInputDialog false
                AndroidUtilities.runOnUIThread {
                    if (isAuthStillValid(fragment, gen, account, uid)) {
                        clearPin(account)
                        onDone?.invoke()
                    }
                }
                true
            }
            Unit
        }
        val context = fragment.parentActivity ?: return
        val msg = if (hiddenCount > 0) {
            formatString(R.string.InuHiddenChatsRemovePinConfirm, hiddenCount)
        } else {
            getString(R.string.InuHiddenChatsRemovePinSimple)
        }
        AlertDialog.Builder(context, fragment.resourceProvider)
            .setTitle(getString(R.string.InuHiddenChatsRemovePin))
            .setMessage(msg)
            .setNegativeButton(getString(R.string.Cancel), null)
            .setPositiveButton(getString(R.string.OK)) { _, _ -> confirmRemove() }
            .create()
            .also {
                fragment.showDialog(it)
                it.redPositive()
            }
    }

    private fun openNormalApp(fragment: BaseFragment) {
        lockAndCleanStack(fragment.parentActivity as? LaunchActivity ?: LaunchActivity.instance)
        (fragment as? DialogsActivity)?.closeSearching()
    }

    private fun unlockAndOpen(fragment: BaseFragment, account: Int, uid: Long) {
        if (ownerUserId(account) != uid || uid == 0L) return
        val dialogs = DialogsActivity(Bundle().apply { putBoolean("inu_hiddenChats", true) })
        val prevUnlocked = sessionUnlocked
        val prevAccount = unlockedAccount
        val prevUid = unlockedOwnerUid
        val newGen = sessionGeneration.incrementAndGet()
        sessionUnlocked = true
        unlockedAccount = account
        unlockedOwnerUid = uid
        if (!fragment.presentFragment(dialogs)) {
            if (sessionGeneration.get() == newGen) {
                sessionUnlocked = prevUnlocked
                unlockedAccount = prevAccount
                unlockedOwnerUid = prevUid
                sessionGeneration.incrementAndGet()
            }
            return
        }
        updateSecureFlag(fragment.parentActivity as? LaunchActivity ?: LaunchActivity.instance)
    }

    private fun presentHiddenChatsList(fragment: BaseFragment, account: Int, uid: Long) {
        if (!isSessionUnlockedForAccount(account) || ownerUserId(account) != uid) return
        val dialogs = DialogsActivity(Bundle().apply { putBoolean("inu_hiddenChats", true) })
        fragment.presentFragment(dialogs)
    }

    @JvmStatic
    fun openHiddenChatsPicker(fragment: BaseFragment) {
        val account = fragment.currentAccount
        if (!isSessionUnlockedForAccount(account)) return
        val args = Bundle().apply {
            putBoolean("isNeverShare", true)
            putInt("chatAddType", 2)
            putBoolean("inu_allowChannels", true)
            putBoolean("inu_includeHidden", true)
            putBoolean("inu_allowEmpty", true)
        }
        val picker = GroupCreateActivity(args)
        picker.setTitle(getString(R.string.InuHiddenChatsHideChats))
        picker.select(ArrayList(getHiddenIds(account)), false, false)
        picker.setDelegate { _, _, ids ->
            setHiddenDialogs(account, ids)
        }
        fragment.presentFragment(picker)
    }

    @JvmStatic
    fun openHiddenChatsSettings(fragment: BaseFragment) {
        if (!isSessionUnlockedForAccount(fragment.currentAccount)) return
        fragment.presentFragment(HiddenChatsSettingsActivity())
    }

    @JvmStatic
    @JvmOverloads
    fun lockNow(fragment: BaseFragment? = null) {
        val activity = (fragment?.parentActivity as? LaunchActivity) ?: LaunchActivity.instance
        lockAndCleanStack(activity)
        val layout = fragment?.parentLayout
        if (layout != null &&
            layout !== activity?.actionBarLayout &&
            layout !== activity?.getRightActionBarLayout() &&
            layout !== activity?.getLayersActionBarLayout()
        ) {
            layout.inu_removeFragments { isHiddenArtifact(it) }
        }
    }

    @JvmStatic
    fun isAllowedUnlockedFragment(fragment: BaseFragment?, account: Int): Boolean {
        if (fragment == null) return true
        if (fragment is DialogsActivity && fragment.inu_isHiddenForward()) return true
        if (fragment is TopicsFragment && fragment.inu_isHiddenForward()) return true
        if (fragment.currentAccount != account) return false
        return when (fragment) {
            is DialogsActivity -> fragment.inu_isHiddenChats() || fragment.inu_isHiddenForward()
            is HiddenChatsSettingsActivity -> true
            is GroupCreateActivity -> fragment.inu_isIncludeHidden()
            is ChatActivity -> {
                val id = resolveDialogId(fragment)
                id != 0L && isHidden(account, id)
            }
            is TopicsFragment -> fragment.inu_isHiddenForward() || isHidden(account, fragment.dialogId)
            is ProfileActivity -> {
                val id = resolveProfileDialogId(fragment)
                id != 0L && isHidden(account, id)
            }
            is MediaActivity -> {
                val id = fragment.arguments?.getLong("dialog_id", 0L) ?: 0L
                id == 0L || isHidden(account, id)
            }
            else -> false
        }
    }

    private fun resolveDialogId(chat: ChatActivity): Long {
        val live = chat.dialogId
        if (live != 0L) return live
        val args = chat.arguments ?: return 0L
        val encId = args.getInt("enc_id", 0)
        if (encId != 0) return DialogObject.makeEncryptedDialogId(encId.toLong())
        val userId = args.getLong("user_id", 0L)
        if (userId != 0L) return userId
        val chatId = args.getLong("chat_id", 0L)
        if (chatId != 0L) return -chatId
        return args.getLong("dialog_id", 0L)
    }

    private fun resolveProfileDialogId(profile: ProfileActivity): Long {
        val args = profile.arguments ?: return 0L
        val encId = args.getInt("enc_id", 0)
        if (encId != 0) return DialogObject.makeEncryptedDialogId(encId.toLong())
        val userId = args.getLong("user_id", 0L)
        if (userId != 0L) return userId
        val chatId = args.getLong("chat_id", 0L)
        if (chatId != 0L) return -chatId
        return args.getLong("dialog_id", 0L)
    }

    private fun isHiddenArtifact(fragment: BaseFragment?): Boolean {
        if (fragment == null) return false
        val account = fragment.currentAccount
        return when (fragment) {
            is DialogsActivity -> fragment.inu_isHiddenChats() || fragment.inu_isHiddenForward()
            is HiddenChatsSettingsActivity -> true
            is GroupCreateActivity -> fragment.inu_isIncludeHidden()
            is ChatActivity -> {
                val id = resolveDialogId(fragment)
                id != 0L && isHidden(account, id)
            }
            is TopicsFragment -> fragment.inu_isHiddenForward() || isHidden(account, fragment.dialogId)
            is ProfileActivity -> {
                val id = resolveProfileDialogId(fragment)
                id != 0L && isHidden(account, id)
            }
            is MediaActivity -> {
                val id = fragment.arguments?.getLong("dialog_id", 0L) ?: 0L
                id != 0L && isHidden(account, id)
            }
            else -> false
        }
    }

    @JvmStatic
    fun onFragmentStackChanged(activity: LaunchActivity?) {
        if (!sessionUnlocked || isCleaning || activity == null) return
        val acc = unlockedAccount
        if (acc < 0 || ownerUserId(acc) != unlockedOwnerUid || unlockedOwnerUid == 0L) {
            deferStackCleanup(activity, artifactsOnly = false)
            return
        }
        val stack = activity.actionBarLayout?.fragmentStack ?: return
        val hasHiddenRoot = stack.any { it is DialogsActivity && it.inu_isHiddenChats() && it.currentAccount == acc }
        if (!hasHiddenRoot) {
            deferStackCleanup(activity, artifactsOnly = false)
            return
        }
        if (isLockOnLeaveStack(acc)) {
            val top = stack.lastOrNull()
            if (top == null || !isAllowedUnlockedFragment(top, acc)) {
                val preserveNormalTop = top != null && !isHiddenArtifact(top)
                deferStackCleanup(activity, artifactsOnly = preserveNormalTop)
            }
        }
    }

    private fun deferStackCleanup(activity: LaunchActivity, artifactsOnly: Boolean) {
        sessionGeneration.incrementAndGet()
        pendingExternal?.let {
            invalidatedExternalKey = it.requestCode to it.isPermission
        }
        pendingExternal = null
        sessionUnlocked = false
        unlockedAccount = -1
        unlockedOwnerUid = 0L
        updateSecureFlag(activity)
        AndroidUtilities.runOnUIThread {
            if (!activity.isFinishing && !isSessionUnlocked() && hasLockedFragments(activity)) {
                cleanAllLayouts(activity, artifactsOnly = artifactsOnly)
            }
        }
    }

    private fun isAuthPromptActive(): Boolean =
        authPromptStartedAt != 0L && (SystemClock.elapsedRealtime() - authPromptStartedAt) < AUTH_PROMPT_GRACE_MS

    private fun isKeyguardLocked(activity: LaunchActivity?): Boolean {
        val ctx = activity ?: LaunchActivity.instance ?: return false
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km != null && km.isKeyguardLocked
    }

    private fun isExternalPickerActive(): Boolean {
        val pending = pendingExternal ?: return false
        if (!isSessionUnlockedForAccount(pending.account)) return false
        if (pending.sessionGen != sessionGeneration.get() || pending.ownerUid != unlockedOwnerUid) return false
        return (SystemClock.elapsedRealtime() - pending.startedAt) < EXTERNAL_PICKER_GRACE_MS
    }

    private fun hasActiveUnlockedHiddenFragment(activity: LaunchActivity?, account: Int): Boolean {
        if (activity == null) return false
        val candidates = listOfNotNull(
            activity.actionBarLayout?.lastFragment,
            activity.getRightActionBarLayout()?.lastFragment,
            activity.getLayersActionBarLayout()?.lastFragment,
        )
        return candidates.any { isAllowedUnlockedFragment(it, account) }
    }

    @JvmStatic
    fun onExternalRequestStarted(activity: LaunchActivity?, requestCode: Int, isPermission: Boolean): Boolean {
        if (!isSessionUnlocked()) return false
        val account = unlockedAccount
        val uid = unlockedOwnerUid
        if (!hasActiveUnlockedHiddenFragment(activity, account)) return false
        invalidatedExternalKey = null
        pendingExternal = PendingExternalRequest(
            sessionGen = sessionGeneration.get(),
            account = account,
            ownerUid = uid,
            requestCode = requestCode,
            isPermission = isPermission,
            startedAt = SystemClock.elapsedRealtime(),
        )
        return true
    }

    @JvmStatic
    fun clearPendingExternalRequest() {
        pendingExternal = null
    }

    @JvmStatic
    fun requestPermissions(activity: android.app.Activity?, permissions: Array<out String>, requestCode: Int) {
        if (activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val tracked = onExternalRequestStarted(activity as? LaunchActivity, requestCode, isPermission = true)
        try {
            activity.requestPermissions(permissions, requestCode)
        } catch (t: Throwable) {
            if (tracked) {
                clearPendingExternalRequest()
            }
            throw t
        }
    }

    @JvmStatic
    fun onExternalRequestResult(activity: LaunchActivity?, requestCode: Int, isPermission: Boolean): Boolean {
        val staleKey = invalidatedExternalKey
        if (staleKey != null && staleKey.first == requestCode && staleKey.second == isPermission) {
            invalidatedExternalKey = null
            pendingExternal = null
            lockAndCleanStack(activity)
            return false
        }
        val pending = pendingExternal
        pendingExternal = null
        if (pending != null) {
            val valid = isSessionUnlockedForAccount(pending.account) &&
                pending.isPermission == isPermission &&
                pending.requestCode == requestCode &&
                pending.sessionGen == sessionGeneration.get() &&
                pending.ownerUid == unlockedOwnerUid &&
                (SystemClock.elapsedRealtime() - pending.startedAt) < EXTERNAL_PICKER_GRACE_MS &&
                !isKeyguardLocked(activity)
            if (!valid) {
                lockAndCleanStack(activity)
                return false
            }
            return true
        }
        if (hasLockedFragments(activity) && !isSessionUnlocked()) {
            lockAndCleanStack(activity)
            return false
        }
        return true
    }

    private fun isInProximityCall(): Boolean {
        val voip = VoIPService.getSharedInstance()
        return voip != null && voip.inu_isProximityNear()
    }

    @JvmStatic
    fun onActivityPause(activity: LaunchActivity?) {
        if (isSessionUnlocked() && isLockOnLeaveApp(unlockedAccount) && !isAuthPromptActive() && !isExternalPickerActive() && !isInProximityCall() && (activity == null || activity.isFinishing)) {
            lockAndCleanStack(activity)
        }
    }

    @JvmStatic
    fun onUserLeaveHint(activity: LaunchActivity?) {
        if (isSessionUnlocked() && isLockOnLeaveApp(unlockedAccount) && !isAuthPromptActive() && !isExternalPickerActive() && !isInProximityCall()) {
            lockAndCleanStack(activity)
        }
    }

    @JvmStatic
    fun onActivityStop(activity: LaunchActivity?) {
        if (isSessionUnlocked() && isLockOnLeaveApp(unlockedAccount) && !isAuthPromptActive() && !isExternalPickerActive() && !isInProximityCall()) {
            lockAndCleanStack(activity)
        }
    }

    @JvmStatic
    fun onTrimMemory(activity: LaunchActivity?, level: Int) {
        if (isSessionUnlocked() && isLockOnLeaveApp(unlockedAccount) && !isAuthPromptActive() && !isExternalPickerActive() && !isInProximityCall() &&
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            lockAndCleanStack(activity)
        }
    }

    @JvmStatic
    fun onWindowFocusChanged(activity: LaunchActivity?, hasFocus: Boolean) {
        if (!isSessionUnlocked() || !isLockOnScreenOff(unlockedAccount) || activity == null || hasFocus || isAuthPromptActive() || isInProximityCall()) return
        if (isKeyguardLocked(activity)) {
            lockAndCleanStack(activity)
        }
    }

    @JvmStatic
    fun onActivityResume(activity: LaunchActivity?) {
        if (activity == null) return
        if (sessionUnlocked) {
            val acc = unlockedAccount
            if (acc < 0 || ownerUserId(acc) != unlockedOwnerUid || unlockedOwnerUid == 0L || isKeyguardLocked(activity)) {
                lockAndCleanStack(activity)
                return
            }
            val pending = pendingExternal
            if (pending != null && !isExternalPickerActive()) {
                lockAndCleanStack(activity)
                return
            }
            if (pending != null) {
                val capturedGen = pending.sessionGen
                AndroidUtilities.runOnUIThread({
                    val cur = pendingExternal
                    if (cur != null && cur.sessionGen == capturedGen &&
                        (SystemClock.elapsedRealtime() - cur.startedAt) >= EXTERNAL_PICKER_GRACE_MS
                    ) {
                        lockAndCleanStack(LaunchActivity.instance)
                    } else if (cur != null && cur.sessionGen == capturedGen) {
                        pendingExternal = null
                    }
                }, 400L)
            }
        } else {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cleanAllLayouts(activity)
            } else {
                AndroidUtilities.runOnUIThread { cleanAllLayouts(activity) }
            }
            updateSecureFlag(activity)
        }
    }

    @JvmStatic
    fun onActivityDestroy(activity: LaunchActivity?) {
        if (activity == null || LaunchActivity.instance == null || LaunchActivity.instance === activity) {
            authGeneration.incrementAndGet()
            sessionGeneration.incrementAndGet()
            sessionUnlocked = false
            unlockedAccount = -1
            unlockedOwnerUid = 0L
            pendingExternal = null
            invalidatedExternalKey = null
            activeAuthDialog = null
        }
    }

    @JvmStatic
    fun lockAndCleanStack(activity: LaunchActivity?) {
        val wasUnlocked = sessionUnlocked
        sessionGeneration.incrementAndGet()
        pendingExternal?.let {
            invalidatedExternalKey = it.requestCode to it.isPermission
        }
        pendingExternal = null
        sessionUnlocked = false
        unlockedAccount = -1
        unlockedOwnerUid = 0L
        updateSecureFlag(activity)
        if (activity == null) return

        val run = {
            if (wasUnlocked || hasLockedFragments(activity)) {
                cleanAllLayouts(activity)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else AndroidUtilities.runOnUIThread(run)
    }

    private fun hasLockedFragments(activity: LaunchActivity?): Boolean {
        if (activity == null) return false
        val layouts = listOfNotNull(
            activity.actionBarLayout,
            activity.getRightActionBarLayout(),
            activity.getLayersActionBarLayout(),
        )
        for (layout in layouts) {
            val stack = layout.fragmentStack ?: continue
            if (stack.any { isHiddenArtifact(it) }) return true
        }
        return false
    }

    private fun cleanAllLayouts(activity: LaunchActivity, artifactsOnly: Boolean = false) {
        if (isCleaning) return
        isCleaning = true
        try {
            val mainLayout = activity.actionBarLayout
            val mainStack = mainLayout?.fragmentStack
            val rootIdx = mainStack?.indexOfFirst { it is DialogsActivity && it.inu_isHiddenChats() } ?: -1
            val mainMatches = mainStack != null && ((!artifactsOnly && rootIdx >= 0) || mainStack.any { isHiddenArtifact(it) })
            val rightLayout = activity.getRightActionBarLayout()
            val layersLayout = activity.getLayersActionBarLayout()
            val secondaryMatches = listOfNotNull(rightLayout, layersLayout).any { l ->
                l.fragmentStack?.any { isHiddenArtifact(it) } == true
            }
            if (!mainMatches && !secondaryMatches) return

            if (!artifactsOnly) {
                dismissLockedOverlays()
            }

            if (mainLayout != null) {
                val targetSet = HashSet<BaseFragment>()
                if (!artifactsOnly && rootIdx >= 0 && mainStack != null) {
                    for (i in rootIdx until mainStack.size) {
                        targetSet.add(mainStack[i])
                    }
                }
                mainLayout.inu_removeFragments { fragment ->
                    targetSet.contains(fragment) || isHiddenArtifact(fragment)
                }
            }
            rightLayout?.inu_removeFragments { fragment -> isHiddenArtifact(fragment) }
            layersLayout?.inu_removeFragments { fragment -> isHiddenArtifact(fragment) }
        } finally {
            isCleaning = false
        }
    }

    private fun dismissLockedOverlays() {
        runCatching { LaunchActivity.dismissAllWeb() }
        runCatching {
            if (PhotoViewer.hasInstance() && PhotoViewer.getInstance().isVisible) {
                PhotoViewer.getInstance().closePhoto(false, false)
            }
        }
        runCatching {
            if (SecretMediaViewer.hasInstance() && SecretMediaViewer.getInstance().isVisible) {
                SecretMediaViewer.getInstance().closePhoto(false, false)
            }
        }
        runCatching {
            if (ArticleViewer.hasInstance() && ArticleViewer.getInstance().isVisible) {
                ArticleViewer.getInstance().close(false, true)
            }
        }
        runCatching {
            if (ContentPreviewViewer.hasInstance() && ContentPreviewViewer.getInstance().isVisible) {
                ContentPreviewViewer.getInstance().close()
            }
        }
        runCatching { StoryViewer.closeGlobalInstances() }
    }

    private fun updateSecureFlag(activity: LaunchActivity?) {
        val target = activity ?: LaunchActivity.instance ?: return
        val run = {
            target.window?.let { FlagSecureReason.inu_update(it) }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else AndroidUtilities.runOnUIThread(run)
    }

    @JvmStatic
    fun onVoipScreenOff(voip: VoIPService?) {
        if (voip == null || voip.inu_isProximityNear()) return
        val callAccount = voip.inu_getAccount()
        if (callAccount >= 0 && hasPin(callAccount) && isEndCallOnPower(callAccount) && voip.inu_isHiddenCall()) {
            voip.hangUp()
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    @JvmStatic
    fun registerScreenReceiver(context: Context) {
        if (screenReceiverRegistered) return
        screenReceiverRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == Intent.ACTION_SCREEN_OFF) {
                    val voip = VoIPService.getSharedInstance()
                    val nearEar = voip != null && voip.inu_isProximityNear()
                    onVoipScreenOff(voip)
                    if (!nearEar && isSessionUnlocked() && isLockOnScreenOff(unlockedAccount)) {
                        lockAndCleanStack(LaunchActivity.instance)
                    }
                } else if (action == Intent.ACTION_USER_BACKGROUND) {
                    if (isSessionUnlocked() && isLockOnLeaveApp(unlockedAccount)) {
                        lockAndCleanStack(LaunchActivity.instance)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_BACKGROUND)
        }
        val app = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
    }

    @JvmStatic
    fun hasStorageFilter(account: Int): Boolean =
        isHideFromStorage(account) && hasHidden(account)

    @JvmStatic
    @JvmOverloads
    fun getFilteredDirSize(
        account: Int,
        dir: File?,
        documentsMusicType: Int,
        canceled: BooleanSupplier? = null,
    ): Long {
        if (dir == null || !dir.exists() || canceled?.asBoolean == true || Thread.currentThread().isInterrupted) {
            return 0L
        }
        if (!hasStorageFilter(account)) {
            return Utilities.getDirSize(dir.absolutePath, documentsMusicType, false)
        }
        val hiddenIds = getHiddenIds(account)
        if (hiddenIds.isEmpty()) {
            return Utilities.getDirSize(dir.absolutePath, documentsMusicType, false)
        }
        val hiddenPaths = FileLoader.getInstance(account).fileDatabase.inu_getPathsForDialogs(hiddenIds)
        if (hiddenPaths.isEmpty()) {
            return Utilities.getDirSize(dir.absolutePath, documentsMusicType, false)
        }
        if (dir.isFile) {
            return if (hiddenPaths.contains(FilePathDatabase.inu_shield(dir.path))) 0L else dir.length()
        }
        if (canceled?.asBoolean == true || Thread.currentThread().isInterrupted) return 0L
        val total = Utilities.getDirSize(dir.absolutePath, documentsMusicType, false)
        if (total <= 0L) return 0L
        val dirPrefix = dir.path.trimEnd('/')
        var subtract = 0L
        for (path in hiddenPaths) {
            if (canceled?.asBoolean == true || Thread.currentThread().isInterrupted) return 0L
            val slash = path.lastIndexOf('/')
            if (slash <= 0 || path.substring(0, slash) != dirPrefix) continue
            val name = path.substring(slash + 1)
            if (name.startsWith(".") || !matchesDocType(name, documentsMusicType)) continue
            val entry = File(path)
            if (entry.isFile) {
                subtract += entry.length()
            }
        }
        return (total - subtract).coerceAtLeast(0L)
    }

    private fun matchesDocType(name: String, docType: Int): Boolean {
        if (docType <= 0) return true
        val lower = name.lowercase()
        val isMusic = lower.endsWith(".mp3") || lower.endsWith(".m4a")
        val isEmoji = lower.endsWith(".tgs") || lower.endsWith(".webm")
        val isTemp = lower.endsWith(".tmp") || lower.endsWith(".temp") || lower.endsWith(".preload")
        return when (docType) {
            1 -> !isMusic
            2 -> isMusic
            3 -> isEmoji
            4 -> isTemp
            5 -> !isEmoji && !isTemp
            else -> true
        }
    }
}
