package com.ggumtak.readeraplus.ui.settings

import android.app.Activity
import android.content.Intent
import com.ggumtak.readeraplus.sync.DriveConnectActivity
import com.ggumtak.readeraplus.sync.DriveIssue
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.ggumtak.readeraplus.sync.CloudBooks
import com.ggumtak.readeraplus.sync.ShelfIO
import kotlinx.coroutines.Job
import com.ggumtak.readeraplus.reader.ReaderActivity
import com.ggumtak.readeraplus.ui.kit.row
import com.ggumtak.readeraplus.sync.DEFAULT_SERVER
import com.ggumtak.readeraplus.sync.ReadingSync
import com.ggumtak.readeraplus.sync.SyncAccount
import com.ggumtak.readeraplus.sync.SyncHttpError
import com.ggumtak.readeraplus.ui.kit.confirm
import com.ggumtak.readeraplus.ui.kit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ProgressSyncPage(a: SettingsActivity) : SettingsPage(a, SettingsActivity.PAGE_SYNC, "동기화 서재") {
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private var busy = false
    private var gone = false
    private var showOther = false
    private var dav = true
    private var shelf: List<CloudBooks.Entry>? = null
    private var transferJob: Job? = null
    private lateinit var cancel: TextView
    private var revealedAccount: TextView? = null

    override fun build(): View {
        body = ctx.pageBody()
        render()
        return ctx.pageScroll(body)
    }

    private fun render() {
        hideAccount()
        body.removeAllViews()
        val user = ReadingSync.user(ctx)
        val connected = user != null
        val issue = DriveIssue.last(ctx)
        if (issue != null) {
            val notice = ctx.warning(issue.text).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            body.addView(notice)
            body.addView(ctx.textButton("연결 안내 닫기") { button ->
                DriveIssue.remember(ctx, null)
                body.removeView(notice)
                body.removeView(button)
                if (connected && !busy) render()
            })
        }
        if (connected) body.section("이어서 읽기")
        else body.addView(ctx.note("두 기기를 같은 계정에 연결하면 책을 열 때 읽던 위치를 가져옵니다."))
        val message = if (issue != null && connected) "기존 연결 정보와 전송 대기 기록을 유지했습니다."
            else ReadingSync.status(ctx).ifBlank { if (CloudBooks.enabled(ctx)) "목록에서 책을 선택하면 마지막 위치에서 열립니다." else "" }
        status = ctx.note(message).also(body::addView)
        cancel = ctx.textButton("취소") {
            transferJob?.cancel()
            transferJob = null
            busy = false
            cancel.visibility = View.GONE
            status.text = "취소했습니다. 책을 다시 선택할 수 있습니다."
        }.apply { visibility = View.GONE }.also(body::addView)
        if (user != null) {
            if (CloudBooks.supportsFiles(ctx)) {
                if (CloudBooks.enabled(ctx)) bookList()
                else body.addView(ctx.note("위치만 동기화 중입니다. 이 기기에 책이 없다면 아래에서 책 파일 동기화를 켜세요."))
                body.section("동기화 설정")
                fileControls()
                body.addView(ctx.note(if (ReadingSync.orderPending(ctx)) "내 순서 전송 대기 중 · 아래에서 다시 시도하세요."
                    else "책 메뉴에서 ‘내 순서 위치 지정’을 누르세요. 다른 기기에서 정렬을 ‘내 순서’로 바꾸면 같은 순서로 보입니다."))
            } else body.addView(ctx.note("KOReader는 위치만 동기화합니다. 같은 책 파일을 이 기기에서 여세요."))
            for ((doc, record) in ReadingSync.conflicts(ctx)) {
                val hash = doc.removePrefix("pr1_")
                val name = shelf?.find { it.item.hash == hash }?.item?.name ?: hash.take(10)
                val label = "$name · ${(record.point.fraction * 100).toInt()}%"
                body.addView(ctx.textButton("충돌한 기기 위치 복원 · $label") {
                    activity.confirm("기기 위치를 사용할까요?", "$label 위치로 서버 기록을 변경합니다.") {
                        runTask { ReadingSync.restore(ctx, doc, record) }
                    }
                })
            }
            if (CloudBooks.usesDrive(ctx)) {
                body.addView(ctx.note("Google Drive · PureReader 폴더"))
                if (issue == null) ReadingSync.owner(ctx)?.let { body.addView(accountButton(it)) }
                body.addView(ctx.textButton("Google 권한 다시 연결") { chooseDrive(true) })
            } else body.addView(ctx.note("연결 계정 · $user"))
            body.addView(ctx.textButton("위치와 순서 다시 동기화") { runTask { ReadingSync.retry(ctx); ReadingSync.refreshOrder(ctx) } })
            body.addView(ctx.textButton("이 기기 로그아웃") {
                activity.confirm("이 기기에서 로그아웃할까요?", "아직 보내지 않은 동기화 기록은 지워집니다. 기기에서 읽던 위치는 보관합니다.") {
                    runTask { ReadingSync.disconnect(ctx) }; shelf = null
                }
            })
            return
        }
        body.section("Google Drive")
        body.addView(ctx.note("두 기기에서 같은 Google 계정을 선택하세요. PureReader 폴더에 읽던 위치를 보관하고, 책 파일 전송은 연결 후 켤 수 있습니다."))
        body.addView(ctx.textButton("Google Drive 연결") { chooseDrive(false) })
        body.addView(ctx.textButton(if (showOther) "다른 연결 방식 접기" else "WebDAV · KOReader 연결") {
            if (!busy) { showOther = !showOther; render() }
        })
        if (!showOther) return
        body.section(if (dav) "책 파일과 위치 · 개인 WebDAV" else "읽던 위치만 · KOReader")
        body.addView(ctx.textButton(if (dav) "위치만 동기화하는 계정 사용" else "책 파일도 동기화하는 계정 사용") {
            if (!busy) { dav = !dav; render() }
        })
        body.addView(ctx.note(if (dav) "두 기기에 같은 개인 WebDAV 폴더 주소와 계정을 입력하세요. 연결하면 이 폴더에 읽은 위치가 저장됩니다. 파일 전송은 연결 후 따로 켤 수 있습니다." else "로그인 또는 가입하면 선택한 KOReader 동기화 서버에 책 파일의 식별값과 읽은 위치를 보냅니다. 책 본문·제목·메모는 보내지 않습니다."))
        val server = field(if (dav) "개인 WebDAV 폴더 주소 (https://…)" else "동기화 서버 주소", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { if (!dav) setText(DEFAULT_SERVER) }
        val name = field(if (dav) "WebDAV 아이디" else "아이디 (영문·숫자)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val secret = field(if (dav) "WebDAV 앱 비밀번호" else "동기화 계정 비밀번호", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        fun connect(register: Boolean) {
            val account = runCatching { SyncAccount.from(server.text.toString(), name.text.toString(), secret.text.toString(), dav) }.getOrNull()
            if (account == null) { status.text = "HTTPS 서버 주소, 영문 아이디, 비밀번호를 확인하세요."; return }
            runTask { ReadingSync.connect(ctx, account, register) }
        }
        if (dav) body.addView(ctx.textButton("개인 저장소 연결") { connect(false) })
        else body.addView(ctx.buttonBar(ctx.textButton("로그인") { connect(false) }, ctx.textButton("새 계정 만들기") { connect(true) }))
    }

    // Reveal only on this page, for the same saved session. Never restore the expanded text.
    private fun accountButton(owner: String) = ctx.textButton(SHOW_ACCOUNT) { button ->
        if (revealedAccount != null) return@textButton hideAccount()
        if (busy || owner != ReadingSync.owner(ctx) || !CloudBooks.usesDrive(ctx) || DriveIssue.last(ctx) != null) return@textButton
        val name = ReadingSync.user(ctx) ?: return@textButton
        revealedAccount = (button as TextView).apply { text = "연결 계정 · $name\n계정 숨기기" }
    }.apply {
        isSaveEnabled = false
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun hideAccount() {
        revealedAccount?.text = SHOW_ACCOUNT
        revealedAccount = null
    }

    override fun onPause() = hideAccount()
    override fun onHidden() = hideAccount()

    private fun chooseDrive(reauthorize: Boolean) {
        if (busy) return
        hideAccount()
        busy = true
        try {
            activity.startActivityForResult(Intent(activity, DriveConnectActivity::class.java)
                .putExtra("reauthorize", reauthorize), DRIVE_REQUEST)
        } catch (_: Exception) { driveResult(DriveIssue.CHOOSER) }
    }

    private fun driveResult(issue: DriveIssue?) {
        busy = false
        DriveIssue.remember(ctx, issue)
        render()
        (view as? android.widget.ScrollView)?.scrollTo(0, 0)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != DRIVE_REQUEST) return false
        val code = data?.getStringExtra(DriveConnectActivity.ISSUE)
        val connected = resultCode == Activity.RESULT_OK && CloudBooks.usesDrive(ctx) && !ReadingSync.user(ctx).isNullOrBlank()
        driveResult(if (connected) null else DriveIssue.entries.find { it.name == code } ?: DriveIssue.INTERRUPTED)
        return true
    }

    private companion object {
        const val DRIVE_REQUEST = 5701
        const val SHOW_ACCOUNT = "연결된 Google 계정 확인"
    }

    private fun fileControls() {
        val enabled = CloudBooks.enabled(ctx)
        body.addView(ctx.row(if (enabled) "책 파일 동기화 켜짐" else "책 파일 동기화 켜기",
            if (enabled) "누르면 이 기기의 자동 업로드를 끕니다" else "읽는 TXT · EPUB · PDF를 내 저장소에 보관") {
            if (busy) return@row
            if (enabled) { CloudBooks.setEnabled(ctx, false); shelf = null; render() }
            else activity.confirm("책 파일도 동기화할까요?", "앞으로 여는 책의 파일 전체와 파일명을 연결한 개인 폴더에 올립니다. 다른 기기에서는 목록에서 책을 눌러 받을 수 있습니다.", "켜기") {
                CloudBooks.setEnabled(ctx, true); render()
            }
        })
        if (!enabled) return
        body.addView(ctx.textButton("다시 업로드 준비") {
            if (!busy) { CloudBooks.retryUploads(ctx); render() }
        })
        body.addView(ctx.note(CloudBooks.status(ctx).ifEmpty { "원본이 있는 기기에서 책을 한 번 열어 주세요." }))
    }

    private fun bookList() {
        body.addView(ctx.textButton(if (shelf == null) "동기화한 책 불러오기" else "목록 새로고침") {
            transfer("내 서재와 대조 중…", { active ->
                runCatching { ReadingSync.refreshOrder(ctx) }
                CloudBooks.list(ctx, active)
            }) { shelf = it; render() }
        })
        val books = shelf ?: return
        if (books.isEmpty()) body.addView(ctx.note("저장소에 책 파일이 없습니다."))
        val counts = books.groupingBy { it.item.name }.eachCount()
        for (entry in books) {
            val item = entry.item
            val local = entry.local
            val action = if (local == null) "받고 이어 읽기 · ${SettingsFormat.bytes(item.size)}"
                else "이 기기에 있음 · 이어 읽기"
            val title = if (counts.getValue(item.name) > 1) "${item.name} · ${item.hash.take(8)}" else item.name
            body.addView(ctx.row(title, action) {
                transfer(if (local == null) "받는 중 · 완료 후 원본과 대조합니다" else "파일 확인 중…",
                    { active -> CloudBooks.fetch(ctx, entry, active) }) { book ->
                    status.text = "파일 확인 완료"
                    if (activity.isResumedNow) ReaderActivity.open(activity, book)
                }
            })
        }
        body.addView(ctx.note("찾는 책이 없나요? 위치만 저장됐을 수 있습니다. 원본 기기에서 같은 계정으로 파일 동기화를 켜고 책을 연 뒤 새로고침하세요."))
    }

    private fun <T> transfer(message: String, work: (() -> Boolean) -> T, done: (T) -> Unit) {
        if (busy) return
        hideAccount()
        busy = true
        status.text = message
        cancel.visibility = View.VISIBLE
        status.post { status.requestRectangleOnScreen(android.graphics.Rect(0, 0, status.width, status.height + cancel.height), true) }
        val owner = ReadingSync.owner(ctx)
        transferJob = activity.scope.launch {
            val result = ShelfIO.read { active ->
                fun allowed() = active() && owner == ReadingSync.owner(ctx)
                check(allowed())
                work(::allowed)
            }
            busy = false
            transferJob = null
            if (gone) return@launch
            cancel.visibility = View.GONE
            if (owner != ReadingSync.owner(ctx)) status.text = "취소했습니다. 책을 다시 선택할 수 있습니다."
            else result.onSuccess(done).onFailure {
                status.text = when {
                    it is NoSuchElementException || (it as? SyncHttpError)?.status == 404 ->
                        "저장소에서 파일을 찾지 못했습니다. 원본 기기에서 ‘다시 업로드 준비’를 누르고 책을 다시 여세요."
                    it is IllegalArgumentException -> "원본과 일치하지 않습니다. 원본 기기에서 파일을 확인한 뒤 다시 시도하세요."
                    else -> "연결과 저장 공간을 확인하고 다시 시도하세요."
                }
            }
        }
    }

    private fun field(label: String, type: Int): EditText = EditText(ctx).apply {
        setSingleLine(true)
        inputType = type
        hint = label
        contentDescription = label
        isSaveEnabled = false
        setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10))
        body.addView(this)
    }

    private fun runTask(action: () -> Unit) {
        if (busy) return
        hideAccount()
        busy = true
        status.text = "연결 중…"
        activity.scope.launch {
            val error = withContext(Dispatchers.IO) { runCatching(action).exceptionOrNull() }
            busy = false
            if (gone) return@launch
            if (error == null) render() else {
                val http = generateSequence(error) { it.cause }.filterIsInstance<SyncHttpError>().firstOrNull()
                status.text = when (http?.status) {
                    401 -> "계정 권한을 확인하고 다시 연결하세요."
                    402, 409 -> "이미 사용 중인 아이디입니다."
                    403 -> "서버가 요청을 허용하지 않았습니다. 가입 허용 여부를 확인하세요."
                    else -> "연결하지 못했습니다. 네트워크와 서버 주소를 확인하고 다시 시도하세요."
                }
            }
        }
    }

    override fun onDestroy() { hideAccount(); gone = true; transferJob?.cancel() }
}
