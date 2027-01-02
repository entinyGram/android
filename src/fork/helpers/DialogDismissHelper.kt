package desu.inugram.helpers

import android.app.Dialog
import android.content.DialogInterface
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

object DialogDismissHelper {
    private val active = WeakHashMap<Dialog, Any>()

    fun interface OnDismissCleanup {
        fun run(dialog: DialogInterface?, current: Boolean)
    }

    fun wrap(
        token: Any,
        action: () -> Unit,
    ): DialogInterface.OnDismissListener = wrap(token, DialogInterface.OnDismissListener { action() }, null)

    @JvmStatic
    fun wrap(
        token: Any,
        action: DialogInterface.OnDismissListener,
        cleanup: OnDismissCleanup?,
    ): DialogInterface.OnDismissListener {
        val fired = AtomicBoolean(false)
        return DialogInterface.OnDismissListener { dialog ->
            if (!fired.compareAndSet(false, true)) return@OnDismissListener
            val current = finish(dialog, token)
            try {
                action.onDismiss(dialog)
            } finally {
                cleanup?.run(dialog, current)
            }
        }
    }

    @JvmStatic
    fun begin(dialog: Dialog?): Any {
        val token = Any()
        if (dialog != null) {
            synchronized(active) {
                active[dialog] = token
            }
        }
        return token
    }

    @JvmStatic
    fun finish(dialog: DialogInterface?, token: Any): Boolean {
        val d = dialog as? Dialog ?: return true
        if (d.isShowing) {
            return false
        }
        val current = synchronized(active) {
            if (active[d] !== token) return false
            active.remove(d)
            true
        }
        if (current) {
            d.setOnDismissListener(null)
        }
        return current
    }

    @JvmStatic
    fun cancel(dialog: Dialog?, token: Any): Boolean {
        if (dialog == null) return false
        val current = synchronized(active) {
            if (active[dialog] !== token) return false
            active.remove(dialog)
            true
        }
        if (current && !dialog.isShowing) {
            dialog.setOnDismissListener(null)
        }
        return current
    }

    @JvmStatic
    fun isActive(dialog: DialogInterface?): Boolean {
        val d = dialog as? Dialog ?: return false
        return synchronized(active) { active.containsKey(d) } || d.isShowing
    }
}
