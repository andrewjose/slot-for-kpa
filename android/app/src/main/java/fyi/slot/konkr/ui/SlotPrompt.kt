package fyi.slot.konkr.ui

import android.app.Activity
import android.content.Context
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import fyi.slot.konkr.SlotModalDialog

/**
 * The one text-entry surface (SPEC 4.3): a single field with the system keyboard. The keyboard's Done, or OK,
 * gives the text; B closes the keyboard, then the prompt. A page uses it through its `text` rows.
 */
internal object SlotPrompt {
    /**
     * UI thread. [onDone] gets the text as typed, after the prompt is gone; [onClosed] runs however it closed.
     * A [secret] field is masked and cleared when the prompt closes.
     */
    fun text(activity: Activity, title: String, initial: String, secret: Boolean = false,
             onClosed: () -> Unit = {}, onDone: (String) -> Unit) {
        val dialog = SlotModalDialog(activity, title, "") { onClosed() }
        val field = dialog.addInput(title, "", secret)
        field.setText(initial)
        field.setSelection(field.length())
        field.imeOptions = EditorInfo.IME_ACTION_DONE
        var done = false
        fun accept() {
            if (done) return
            done = true
            val typed = field.text.toString()
            dialog.dismiss()
            onDone(typed)
        }
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) accept()
            action == EditorInfo.IME_ACTION_DONE
        }
        dialog.addButton("OK") { accept() }
        dialog.addButton("CANCEL") { dialog.dismiss() }
        dialog.show()
        field.post {
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
        }
    }
}
