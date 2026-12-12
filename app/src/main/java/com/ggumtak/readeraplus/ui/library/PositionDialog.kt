package com.ggumtak.readeraplus.ui.library

import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import com.ggumtak.readeraplus.data.Book
import com.ggumtak.readeraplus.sync.CloudBooks
import com.ggumtak.readeraplus.sync.ReadingSync
import com.ggumtak.readeraplus.ui.kit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Positions always refer to All books, even when the menu was opened from search. */
internal fun LibraryActivity.choosePosition(book: Book) {
    val owner = ReadingSync.owner(this)
    val info = label("내 순서를 확인하는 중…", 16f).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val input = EditText(this).apply {
        id = View.generateViewId()
        inputType = InputType.TYPE_CLASS_NUMBER
        minHeight = dp(48)
        isEnabled = false
    }
    val caption = label("", 15f).apply { labelFor = input.id }
    val form = vertical {
        setPadding(dp(20), dp(12), dp(20), dp(12))
        addView(label(book.title, 17f, bold = true))
        addView(info)
        addView(caption)
        addView(input)
        if (CloudBooks.supportsFiles(context)) addView(label(
            "앞선 책의 식별값과 크기도 동기화합니다.", 14f))
    }
    val dialog = alert().setTitle("내 순서 위치 지정")
        .setView(ScrollView(this).apply { addView(form) })
        .setNegativeButton("취소", null).setPositiveButton("이동", null).showNoAnim()
    val move = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    move.isEnabled = false
    var task: Job? = null
    dialog.setOnDismissListener { task?.cancel() }
    task = scope.launch {
        val plan = runCatching {
            withContext(Dispatchers.IO) { ReadingSync.placement(applicationContext, book.id, owner) { isActive } }
        }.getOrNull()
        if (!isActive || !dialog.isShowing) return@launch
        if (plan == null) {
            info.text = "서재를 다시 열고 순서를 확인하세요."
            return@launch
        }
        val n = plan.books.size
        info.text = "모든 책 · 현재 ${plan.index + 1}번째"
        caption.text = "새 위치 (1~$n)"
        input.contentDescription = "새 위치, 1부터 ${n}까지 숫자 입력"
        input.isEnabled = true
        move.isEnabled = true
        move.setOnClickListener {
            val position = input.text.toString().toIntOrNull()
            if (position == null || position !in 1..n) {
                input.requestFocus()
                input.error = "1부터 ${n}까지 입력하세요."
                return@setOnClickListener
            }
            input.isEnabled = false
            move.isEnabled = false
            info.text = "책을 확인하는 중…"
            task = scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) { ReadingSync.moveTo(applicationContext, plan, position - 1) { isActive } }
                }
                if (isActive && dialog.isShowing) {
                    if (result.isSuccess) {
                        placed(position)
                        dialog.dismiss()
                    } else info.text = "책이나 순서가 바뀌었을 수 있습니다. 닫고 다시 시도하세요."
                }
            }
        }
    }
}
