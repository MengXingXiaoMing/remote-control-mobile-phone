package com.remotecontrol

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/**
 * 用来接收输入的输入框：输入法上屏的文字会直接转发到远程设备，本地不留内容。
 *
 * 走 InputConnection 而不是 TextWatcher，是因为中文输入法在组合拼音阶段会频繁
 * 触发文本变化，用 TextWatcher 会把拼音也发出去；这里只在 commitText 时发送，
 * 拿到的就是最终上屏的汉字。
 */
class RemoteInputEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatEditText(context, attrs) {

    /** 输入法上屏一段文字 */
    var onCommitText: ((String) -> Unit)? = null
    /** 退格，参数是要删除的字符数 */
    var onDeleteBackward: ((Int) -> Unit)? = null
    /** 特殊键，参数为键名和是否按下 */
    var onSpecialKey: ((String, Boolean) -> Unit)? = null

    init {
        // 兜底：个别输入法或外接键盘会直接把字符写进输入框，不走 commitText，
        // 这里把“不在拼音组词状态”的文字也转发出去，避免丢字。
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val value = s?.toString().orEmpty()
                if (value.isEmpty() || isComposing()) return
                onCommitText?.invoke(value)
                post { setText("") }
            }
        })
    }

    /** 输入法是否还在组词（拼音尚未上屏），此时回车应交给输入法选词 */
    fun isComposing(): Boolean {
        val editable = text ?: return false
        return BaseInputConnection.getComposingSpanStart(editable) >= 0
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                // 拼音组合阶段照常显示在输入框里，但不发送
                return super.setComposingText(text, newCursorPosition)
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val value = text?.toString().orEmpty()
                if (value.isNotEmpty()) {
                    onCommitText?.invoke(value)
                }
                // 发送后清空本地显示，避免内容堆在输入框里
                post { setText("") }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) onDeleteBackward?.invoke(beforeLength)
                return true
            }

            override fun sendKeyEvent(event: KeyEvent?): Boolean {
                if (event != null) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                onSpecialKey?.invoke("Enter", true)
                                onSpecialKey?.invoke("Enter", false)
                                return true
                            }
                            KeyEvent.KEYCODE_DEL -> {
                                onDeleteBackward?.invoke(1)
                                return true
                            }
                            KeyEvent.KEYCODE_ESCAPE -> {
                                onSpecialKey?.invoke("Escape", true)
                                onSpecialKey?.invoke("Escape", false)
                                return true
                            }
                            KeyEvent.KEYCODE_TAB -> {
                                onSpecialKey?.invoke("Tab", true)
                                onSpecialKey?.invoke("Tab", false)
                                return true
                            }
                            else -> {
                                // 外接物理键盘走的是 sendKeyEvent 而不是 commitText，
                                // 这里要把普通字符也转发出去，否则打字没反应
                                val ch = event.unicodeChar
                                if (ch != 0) {
                                    onCommitText?.invoke(String(Character.toChars(ch)))
                                    return true
                                }
                            }
                        }
                    } else if (event.action == KeyEvent.ACTION_UP) {
                        // 已在按下时发送过，抬起直接吞掉，避免重复
                        val upChar = event.unicodeChar
                        if (upChar != 0) return true
                    }
                }
                return super.sendKeyEvent(event)
            }
        }
    }
}
