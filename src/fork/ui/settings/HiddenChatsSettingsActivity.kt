package desu.inugram.ui.settings

import android.content.Context
import android.view.View
import desu.inugram.helpers.security.BiometricHelper
import desu.inugram.helpers.security.HiddenChatsHelper
import org.telegram.messenger.LocaleController.formatString
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter

class HiddenChatsSettingsActivity : SettingsPageActivity() {
    override fun getTitle(): CharSequence = getString(R.string.InuHiddenChatsSettings)

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val count = HiddenChatsHelper.getHiddenIds(currentAccount).size
        val summary = if (count > 0) formatString(R.string.InuHiddenChatsManageCount, count) else getString(R.string.InuHiddenChatsManageNone)
        items.add(UItem.asButton(MANAGE_CHATS, R.drawable.entiny_hidden_chats, getString(R.string.InuHiddenChatsHideChats), summary))
        items.add(UItem.asShadow(getString(R.string.InuHiddenChatsInfo)))

        items.add(UItem.asHeader(getString(R.string.InuHiddenChatsSectionAccess)))
        items.add(UItem.asButton(CHANGE_PIN, R.drawable.msg_pin_code, getString(R.string.InuHiddenChatsChangePin)))
        items.add(
            UItem.asButton(
                DECOY_PIN,
                R.drawable.msg_secret,
                getString(R.string.InuHiddenChatsDecoyPin),
                if (HiddenChatsHelper.hasDecoyPin(currentAccount)) getString(R.string.InuHiddenChatsDecoyPinSet) else getString(R.string.InuHiddenChatsDecoyPinNotSet),
            )
        )
        items.add(
            mkTwoLineCheckItem(
                PASSCODE_DECOY,
                R.string.InuHiddenChatsPasscodeDecoy,
                R.string.InuHiddenChatsPasscodeDecoyInfo,
                HiddenChatsHelper.isPasscodeDecoyEnabled(currentAccount),
            )
        )
        if (BiometricHelper.canAuthenticateBiometricOnly()) {
            items.add(
                mkTwoLineCheckItem(
                    BIOMETRIC_DECOY,
                    R.string.InuHiddenChatsBiometricDecoy,
                    R.string.InuHiddenChatsBiometricDecoyInfo,
                    HiddenChatsHelper.isBiometricDecoyEnabled(currentAccount),
                )
            )
        }
        items.add(UItem.asShadow(getString(R.string.InuHiddenChatsDecoyPinInfo)))

        items.add(UItem.asHeader(getString(R.string.InuHiddenChatsSectionAutoClose)))
        items.add(
            mkTwoLineCheckItem(
                LOCK_SCREEN_OFF,
                R.string.InuHiddenChatsLockScreenOff,
                R.string.InuHiddenChatsLockScreenOffInfo,
                HiddenChatsHelper.isLockOnScreenOff(currentAccount),
            )
        )
        items.add(
            mkTwoLineCheckItem(
                END_CALL_POWER,
                R.string.InuHiddenChatsEndCallPower,
                R.string.InuHiddenChatsEndCallPowerInfo,
                HiddenChatsHelper.isEndCallOnPower(currentAccount),
            )
        )
        items.add(
            mkTwoLineCheckItem(
                LOCK_LEAVE_APP,
                R.string.InuHiddenChatsLockLeaveApp,
                R.string.InuHiddenChatsLockLeaveAppInfo,
                HiddenChatsHelper.isLockOnLeaveApp(currentAccount),
            )
        )
        items.add(
            mkTwoLineCheckItem(
                LOCK_LEAVE_STACK,
                R.string.InuHiddenChatsLockLeaveStack,
                R.string.InuHiddenChatsLockLeaveStackInfo,
                HiddenChatsHelper.isLockOnLeaveStack(currentAccount),
            )
        )
        items.add(
            mkTwoLineCheckItem(
                BLOCK_SCREENSHOTS,
                R.string.InuHiddenChatsBlockScreenshots,
                R.string.InuHiddenChatsBlockScreenshotsInfo,
                HiddenChatsHelper.isBlockScreenshots(currentAccount),
            )
        )
        items.add(UItem.asShadow(null))

        items.add(UItem.asHeader(getString(R.string.InuHiddenChatsSectionPrivacy)))
        items.add(
            mkTwoLineCheckItem(
                HIDE_NOTIFICATIONS,
                R.string.InuHiddenChatsHideNotifications,
                R.string.InuHiddenChatsHideNotificationsInfo,
                HiddenChatsHelper.isHideNotifications(currentAccount),
            )
        )
        items.add(
            mkTwoLineCheckItem(
                BLOCK_CALLS,
                R.string.InuHiddenChatsBlockCalls,
                R.string.InuHiddenChatsBlockCallsInfo,
                HiddenChatsHelper.isBlockIncomingCalls(currentAccount),
            )
        )
        items.add(
            mkTwoLineCheckItem(
                HIDE_STORAGE,
                R.string.InuHiddenChatsHideStorage,
                R.string.InuHiddenChatsHideStorageInfo,
                HiddenChatsHelper.isHideFromStorage(currentAccount),
            )
        )
        items.add(UItem.asShadow(null))

        if (count > 0) {
            items.add(UItem.asButton(UNHIDE_ALL, R.drawable.msg_clear, getString(R.string.InuHiddenChatsUnhideAll)))
        }
        if (HiddenChatsHelper.hasPin(currentAccount)) {
            items.add(UItem.asButton(REMOVE_PIN, R.drawable.msg_delete, getString(R.string.InuHiddenChatsRemovePin)).red())
        }
        items.add(UItem.asShadow(null))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            MANAGE_CHATS -> HiddenChatsHelper.openHiddenChatsPicker(this)
            CHANGE_PIN -> HiddenChatsHelper.showSetPinDialog(this, requireOldPin = true) {
                listView?.adapter?.update(true)
            }
            DECOY_PIN -> HiddenChatsHelper.showSetDecoyPinDialog(this) {
                listView?.adapter?.update(true)
            }
            PASSCODE_DECOY -> HiddenChatsHelper.togglePasscodeDecoy(this) { enabled ->
                setCellChecked(view, enabled)
            }
            BIOMETRIC_DECOY -> toggle(view, HiddenChatsHelper.isBiometricDecoyEnabled(currentAccount)) {
                HiddenChatsHelper.setBiometricDecoyEnabled(currentAccount, it)
            }
            LOCK_SCREEN_OFF -> toggle(view, HiddenChatsHelper.isLockOnScreenOff(currentAccount)) {
                HiddenChatsHelper.setLockOnScreenOff(currentAccount, it)
            }
            END_CALL_POWER -> toggle(view, HiddenChatsHelper.isEndCallOnPower(currentAccount)) {
                HiddenChatsHelper.setEndCallOnPower(currentAccount, it)
            }
            LOCK_LEAVE_APP -> toggle(view, HiddenChatsHelper.isLockOnLeaveApp(currentAccount)) {
                HiddenChatsHelper.setLockOnLeaveApp(currentAccount, it)
            }
            LOCK_LEAVE_STACK -> toggle(view, HiddenChatsHelper.isLockOnLeaveStack(currentAccount)) {
                HiddenChatsHelper.setLockOnLeaveStack(currentAccount, it)
            }
            BLOCK_SCREENSHOTS -> toggle(view, HiddenChatsHelper.isBlockScreenshots(currentAccount)) {
                HiddenChatsHelper.setBlockScreenshots(currentAccount, it)
            }
            HIDE_NOTIFICATIONS -> toggle(view, HiddenChatsHelper.isHideNotifications(currentAccount)) {
                HiddenChatsHelper.setHideNotifications(currentAccount, it)
            }
            BLOCK_CALLS -> toggle(view, HiddenChatsHelper.isBlockIncomingCalls(currentAccount)) {
                HiddenChatsHelper.setBlockIncomingCalls(currentAccount, it)
            }
            HIDE_STORAGE -> toggle(view, HiddenChatsHelper.isHideFromStorage(currentAccount)) {
                HiddenChatsHelper.setHideFromStorage(currentAccount, it)
            }
            UNHIDE_ALL -> confirmUnhideAll()
            REMOVE_PIN -> HiddenChatsHelper.showRemovePinDialog(this) {
                finishFragment()
            }
        }
    }

    private inline fun toggle(view: View, current: Boolean, apply: (Boolean) -> Unit) {
        val next = !current
        apply(next)
        setCellChecked(view, next)
    }

    private fun confirmUnhideAll() {
        val ctx: Context = parentActivity ?: return
        AlertDialog.Builder(ctx, resourceProvider)
            .setTitle(getString(R.string.InuHiddenChatsUnhideAll))
            .setMessage(getString(R.string.InuHiddenChatsUnhideAllConfirm))
            .setNegativeButton(getString(R.string.Cancel), null)
            .setPositiveButton(getString(R.string.OK)) { _, _ ->
                HiddenChatsHelper.unhideAll(currentAccount)
                listView?.adapter?.update(true)
            }
            .create()
            .also { showDialog(it) }
    }

    override fun onResume() {
        super.onResume()
        if (!HiddenChatsHelper.isSessionUnlockedForAccount(currentAccount)) {
            HiddenChatsHelper.lockNow(this)
            return
        }
        listView?.adapter?.update(false)
    }

    companion object {
        private const val MANAGE_CHATS = 1
        private const val CHANGE_PIN = 2
        private const val DECOY_PIN = 3
        private const val PASSCODE_DECOY = 4
        private const val BIOMETRIC_DECOY = 5
        private const val LOCK_SCREEN_OFF = 6
        private const val END_CALL_POWER = 7
        private const val LOCK_LEAVE_APP = 8
        private const val LOCK_LEAVE_STACK = 9
        private const val BLOCK_SCREENSHOTS = 10
        private const val HIDE_NOTIFICATIONS = 11
        private const val BLOCK_CALLS = 12
        private const val HIDE_STORAGE = 13
        private const val UNHIDE_ALL = 14
        private const val REMOVE_PIN = 15
    }
}
