package desu.inugram.ui

import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.AlertDialogDecor
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.EditTextBoldCursor
import org.telegram.ui.Components.LayoutHelper
fun showInputDialog(
    fragment: BaseFragment,
    title: CharSequence,
    hint: CharSequence? = null,
    initialText: CharSequence? = null,
    selectAll: Boolean = false,
    inputType: Int = InputType.TYPE_CLASS_TEXT,
    multiline: Boolean = false,
    neutralText: CharSequence? = null,
    onNeutral: ((AlertDialog) -> Unit)? = null,
    onCreated: ((dialog: AlertDialog, input: EditTextBoldCursor, errorText: TextView) -> Unit)? = null,
    onSubmitAsync: ((String, (Boolean) -> Unit) -> Unit)? = null,
    onSubmit: (String) -> Boolean = { true },
): AlertDialog? {
    val ctx = fragment.parentActivity ?: return null
    return showInputDialog(
        ctx, fragment.resourceProvider, title, hint, initialText, selectAll, inputType,
        multiline = multiline,
        neutralText = neutralText,
        onNeutral = onNeutral,
        showDialog = { fragment.showDialog(it) },
        onCreated = onCreated,
        onSubmitAsync = onSubmitAsync,
        onSubmit = onSubmit,
    )
}

fun showInputDialog(
    ctx: Context,
    theme: Theme.ResourcesProvider? = null,
    title: CharSequence,
    hint: CharSequence? = null,
    initialText: CharSequence? = null,
    selectAll: Boolean = false,
    inputType: Int = InputType.TYPE_CLASS_TEXT,
    adaptive: Boolean = false,
    multiline: Boolean = false,
    neutralText: CharSequence? = null,
    onNeutral: ((AlertDialog) -> Unit)? = null,
    showDialog: (AlertDialog) -> Unit = { it.show() },
    onCreated: ((dialog: AlertDialog, input: EditTextBoldCursor, errorText: TextView) -> Unit)? = null,
    onSubmitAsync: ((String, (Boolean) -> Unit) -> Unit)? = null,
    onSubmit: (String) -> Boolean = { true },
): AlertDialog {
    val typedInputType = inputType
    val editText = EditTextBoldCursor(ctx).apply {
        background = null
        setLineColors(
            Theme.getColor(Theme.key_dialogInputField, theme),
            Theme.getColor(Theme.key_dialogInputFieldActivated, theme),
            Theme.getColor(Theme.key_text_RedBold, theme),
        )
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        setTextColor(Theme.getColor(Theme.key_dialogTextBlack, theme))
        setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, theme))
        if (multiline) {
            setSingleLine(false)
            minLines = 4
            maxLines = 8
            this.inputType = typedInputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        } else {
            maxLines = 1
            setLines(1)
            this.inputType = typedInputType
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val variation = typedInputType and InputType.TYPE_MASK_VARIATION
        val technical = when (typedInputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME -> true
            else -> when (variation) {
                InputType.TYPE_TEXT_VARIATION_URI, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> true
                else -> false
            }
        }
        gravity = Gravity.TOP or (if (technical) Gravity.LEFT else LayoutHelper.getAbsoluteGravityStart())
        if (technical) textDirection = View.TEXT_DIRECTION_LTR
        else if (LocaleController.isRTL) textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
        setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, theme))
        setCursorSize(AndroidUtilities.dp(20f))
        setCursorWidth(1.5f)
        setPadding(0, AndroidUtilities.dp(4f), 0, if (multiline) AndroidUtilities.dp(10f) else 0)
        if (hint != null) this.hint = hint
        if (initialText != null) {
            setText(initialText)
            if (selectAll) setSelection(0, initialText.length)
        }
    }
    val errorText = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
        setTextColor(Theme.getColor(Theme.key_text_RedBold, theme))
        gravity = LayoutHelper.getAbsoluteGravityStart()
        visibility = View.GONE
        setPadding(0, AndroidUtilities.dp(6f), 0, 0)
    }
    val container = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(
            editText,
            LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, if (multiline) LayoutHelper.WRAP_CONTENT else 36, Gravity.TOP or LayoutHelper.getAbsoluteGravityStart(), 24, 6, 24, 0),
        )
        addView(
            errorText,
            LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP or LayoutHelper.getAbsoluteGravityStart(), 24, 2, 24, 0),
        )
    }
    val builder = (if (adaptive) AlertDialogDecor.Builder(ctx, theme) else AlertDialog.Builder(ctx, theme))
        .setTitle(title)
        .setView(container)
        .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
        .setPositiveButton(LocaleController.getString(R.string.OK)) { _, _ -> }
    if (neutralText != null && onNeutral != null) {
        builder.setNeutralButton(neutralText) { _, _ -> }
    }
    val dialog = builder.create()
    var submitting = false
    fun setDialogEnabled(enabled: Boolean) {
        editText.isEnabled = enabled
        dialog.setCancelable(enabled)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = enabled
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.isEnabled = enabled
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.isEnabled = enabled
    }
    val submit = {
        if (!submitting) {
            val text = editText.text?.toString()?.trim().orEmpty()
            if (onSubmitAsync != null) {
                submitting = true
                setDialogEnabled(false)
                onSubmitAsync(text) { ok ->
                    AndroidUtilities.runOnUIThread {
                        submitting = false
                        if (!dialog.isShowing) return@runOnUIThread
                        if (ok) {
                            dialog.dismiss()
                        } else {
                            setDialogEnabled(true)
                            AndroidUtilities.shakeView(editText)
                            editText.requestFocus()
                        }
                    }
                }
            } else {
                val ok = onSubmit(text)
                if (ok) dialog.dismiss() else AndroidUtilities.shakeView(editText)
            }
        }
    }
    editText.setOnEditorActionListener { _, _, _ ->
        submit()
        true
    }
    dialog.setOnShowListener {
        AndroidUtilities.runOnUIThread {
            editText.requestFocus()
            AndroidUtilities.showKeyboard(editText)
        }
    }
    if (adaptive) {
        (dialog as AlertDialogDecor).showDelayed(250)
    } else {
        showDialog(dialog)
    }
    dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
        submit()
    }
    if (neutralText != null && onNeutral != null) {
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
            AndroidUtilities.hideKeyboard(editText)
            dialog.dismiss()
            onNeutral(dialog)
        }
    }
    onCreated?.invoke(dialog, editText, errorText)
    return dialog
}
