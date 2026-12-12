package com.ggumtak.readeraplus.ui.settings

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ggumtak.readeraplus.data.OfflineTransfer
import com.ggumtak.readeraplus.ui.kit.alert
import com.ggumtak.readeraplus.ui.kit.row
import com.ggumtak.readeraplus.ui.kit.showNoAnim
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream

/** One manual SAF operation. Only the approved preview lives across the create-document picker. */
internal class OfflinePage(a: SettingsActivity) : SettingsPage(a, SettingsActivity.PAGE_OFFLINE, "오프라인 이전") {
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private var pendingExport: OfflineTransfer.Export? = null
    private var job: Work? = null
    private var list: Dialog? = null

    override fun build(): View {
        body = ctx.pageBody()
        scroll = ctx.pageScroll(body)
        home()
        return scroll
    }

    override fun onDestroy() {
        job?.cancelled = true
        job = null
        pendingExport = null
        list?.dismiss()
    }

    private fun begin(title: String) {
        body.removeAllViews()
        scroll.scrollTo(0, 0)
        body.section(title).apply {
            maxLines = Int.MAX_VALUE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
    }

    private fun home(title: String = FORMAT, message: String? = null) {
        begin(title)
        if (message != null) body.addView(ctx.warning(message))
        body.addView(ctx.row("이전 파일 만들기", "이 기기의 책과 기록을 확인한 뒤 저장") {
            work("내보낼 책 확인 중", "원본 파일을 확인하고 다시 시도하세요.",
                { task -> OfflineTransfer.prepare(activity.applicationContext, task::active) }, ::exportPreview)
        })
        body.addView(ctx.row("이전 파일 열기", "폴더나 USB에서 고른 뒤 가져올 내용 확인") {
            pick(Intent.ACTION_OPEN_DOCUMENT, SettingsActivity.REQ_OFFLINE_OPEN)
        })
        body.addView(ctx.note("허용된 폴더나 USB에 파일을 저장해 옮깁니다. 인터넷이나 Drive 연결은 필요 없습니다."))
        body.addView(ctx.note("내려받지 않은 책은 목록에 없을 수 있습니다. 휴지통, 온라인 전용 책, DRM 보호 책, 계정 인증 정보와 기기 권한은 옮기지 않습니다. 앱 설치 파일(APK)은 별도입니다."))
    }

    private fun exportPreview(plan: OfflineTransfer.Export) {
        begin("내보내기 미리보기")
        body.addView(ctx.warning("$FORMAT\n책 원본 ${plan.count}권 · ${SettingsFormat.bytes(plan.bytes)}"))
        names("포함할 책", plan.titles)
        names("원본 없음", plan.missing)
        if (plan.missing.isNotEmpty()) {
            body.addView(ctx.note("원본이 없는 책은 제외됩니다. 이 기기에 책을 내려받은 뒤 다시 시도하세요."))
        }
        names("보호되거나 지원하지 않아 제외", plan.excluded)
        if (plan.count == 0) {
            body.addView(ctx.warning("옮길 수 있는 책이 없습니다. 로컬 원본을 준비한 뒤 다시 시도하세요."))
        } else {
            body.addView(ctx.note("책장, 내 순서, 진도, 노트, 읽기 설정과 기록도 담습니다. 암호화되지 않으니 본인만 접근할 수 있는 곳에 새 이름으로 저장하세요."))
            body.addView(ctx.textButton("저장 위치 선택") {
                pendingExport = plan
                pick(Intent.ACTION_CREATE_DOCUMENT, SettingsActivity.REQ_OFFLINE_CREATE)
            })
        }
        body.addView(ctx.textButton("취소") { home() })
    }

    private fun names(label: String, names: List<String>) {
        if (names.isEmpty()) return
        val title = "$label ${names.size}권"
        body.addView(ctx.infoRow(title, names.take(3).joinToString("\n") { it.take(100) }))
        if (names.size > 3) body.addView(ctx.textButton("$label 전체 보기") {
            list = ctx.alert().setTitle(title).setItems(names.toTypedArray(), null).setOnDismissListener { list = null }
                .setNegativeButton("닫기", null).showNoAnim()
        })
    }

    @Suppress("DEPRECATION")
    private fun pick(action: String, code: Int) {
        val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .setType(if (action == Intent.ACTION_CREATE_DOCUMENT) "application/octet-stream" else "*/*")
        if (action == Intent.ACTION_CREATE_DOCUMENT) {
            intent.putExtra(Intent.EXTRA_TITLE, "PureReader-${System.currentTimeMillis()}.prlib")
        }
        try {
            activity.startActivityForResult(intent, code)
        } catch (_: Exception) {
            pendingExport = null
            home("파일을 선택하지 못했습니다", "시스템 파일 선택기를 사용할 수 있는지 확인하세요.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val create = requestCode == SettingsActivity.REQ_OFFLINE_CREATE
        if (!create && requestCode != SettingsActivity.REQ_OFFLINE_OPEN) return false
        val plan = pendingExport
        pendingExport = null
        if (resultCode != Activity.RESULT_OK || job != null) return true
        val uri = data?.data
        when {
            uri == null || uri.scheme != "content" ->
                home("파일을 열 수 없습니다", "시스템 파일 선택기에서 사용할 수 있는 파일을 선택하세요.")
            !create -> work("가져올 내용 확인 중", "완전히 저장된 .prlib 파일을 선택하세요.",
                { task -> read(uri, task) { OfflineTransfer.preview(activity.applicationContext, it, task::active) } },
                { importPreview(uri, it) })
            plan == null -> home("미리보기가 만료됐습니다", "다시 내보낼 책을 확인한 뒤 새 위치를 선택하세요.")
            else -> export(uri, plan)
        }
        return true
    }

    private fun export(uri: Uri, plan: OfflineTransfer.Export) {
        work("내보내는 중", "미완성 파일은 사용하지 마세요. 새 파일로 다시 저장하세요.", { task ->
            // 'rw' never requests truncation. Refuse a non-empty document even if the provider offered it.
            val descriptor = activity.contentResolver.openFileDescriptor(uri, "rw") ?: error("파일을 만들 수 없습니다")
            descriptor.use { fd ->
                ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                    check(output.channel.size() == 0L) { "빈 파일이나 새 이름을 선택하세요." }
                    // Some USB providers expose a proxy descriptor with no volume statistics.
                    val volume = runCatching { Os.fstatvfs(fd.fileDescriptor) }.getOrNull()
                    if (volume != null && volume.f_blocks > 0 && volume.f_frsize > 0) {
                        check(volume.f_bavail >= (plan.bytes - 1) / volume.f_frsize + 1) {
                            "저장할 곳에 ${SettingsFormat.bytes(plan.bytes)} 이상의 여유 공간이 필요합니다."
                        }
                    }
                    OfflineTransfer.write(plan, task.output(output), task::active)
                    output.flush()
                    check(output.channel.size() == plan.bytes) { "파일이 끝까지 저장되지 않았습니다." }
                }
            }
        }) {
            home("내보내기 완료", "$FORMAT · ${plan.count}권\n다른 기기에서 ‘이전 파일 열기’를 누르고 저장한 파일을 고르세요.")
        }
    }

    private fun importPreview(uri: Uri, plan: OfflineTransfer.Preview) {
        begin("가져오기 미리보기")
        val summary = if (plan.conflicts > 0) {
            "충돌 ${plan.conflicts}권 · 가져오기 보류"
        } else {
            "새로 복사 ${plan.count - plan.existing}권 · 기존 원본 사용 ${plan.existing}권"
        }
        body.addView(ctx.warning("$FORMAT · ${plan.count}권\n$summary"))
        body.addView(ctx.note("컬렉션 ${plan.collections}개 · 본문 북마크 ${plan.bookmarks}개 · 하이라이트 ${plan.quotes}개\nPDF 필기·북마크 기록 ${plan.pdfNotes}건"))
        body.addView(ctx.infoRow("필요 공간 · 여유 공간", "${SettingsFormat.bytes(plan.bytes)} · ${SettingsFormat.bytes(plan.free)}"))
        names("파일 속 책", plan.titles)
        names("확인이 필요한 책", plan.blockedTitles)
        when {
            plan.conflicts > 0 -> body.addView(ctx.warning("휴지통, 중복 또는 변경된 원본을 확인하세요. 서재를 다시 스캔하고 충돌을 해결한 뒤 파일을 다시 선택하세요."))
            plan.free < plan.bytes -> body.addView(ctx.warning("저장 공간이 부족합니다. 여유 공간을 확보한 뒤 다시 선택하세요."))
            else -> {
                body.addView(ctx.note("이 기기의 내 순서와 진도를 유지하고, 다른 진도는 북마크로 남깁니다. 노트와 기록은 합칩니다. 본인이 만든 파일만 가져오세요."))
                var settings = false
                body.addView(ctx.toggleRow("읽기 설정 적용", "이 기기의 읽기 설정을 파일 속 설정으로 변경", false) { settings = it })
                body.addView(ctx.textButton("가져오기") {
                    work("가져오는 중", "같은 파일을 다시 선택하면 중복 없이 가져올 수 있습니다.", { task ->
                        read(uri, task) { OfflineTransfer.restore(activity.applicationContext, plan, it, settings, task::active) }
                    }) {
                        home("가져오기 완료", "책 ${plan.count}권의 기록을 합쳤습니다. 서재에서 확인하세요. 옮긴 순서는 ‘내 순서’에서 볼 수 있습니다.")
                    }
                })
            }
        }
        body.addView(ctx.textButton("취소") { home() })
    }

    private fun <T> read(uri: Uri, task: Work, use: (InputStream) -> T): T {
        val stream = activity.contentResolver.openInputStream(uri) ?: error("파일을 열 수 없습니다")
        return stream.use { use(task.input(it)) }
    }

    private fun <T> work(title: String, retry: String, run: (Work) -> T, done: (T) -> Unit) {
        if (job != null) return
        begin(title)
        val line = ctx.warning("파일 확인 중…")
        val task = Work(line)
        job = task
        body.addView(line)
        body.addView(ctx.textButton("작업 취소") { button ->
            task.cancelled = true
            button.isEnabled = false
            line.text = "취소 요청 중…"
        })
        body.addView(ctx.note("이 화면을 나가면 진행 중인 작업이 중단될 수 있습니다."))
        activity.scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { run(task) } }
            if (job !== task) return@launch
            job = null
            result.onSuccess(done).onFailure { error ->
                val message = if (task.cancelled) "작업을 취소했습니다" else ErrorLines.line("작업을 완료하지 못했습니다", error)
                home(message, retry)
            }
        }
    }

    /** Progress follows actual I/O, never a timer. Limit e-ink updates during long transfers. */
    private class Work(private val status: TextView) {
        @Volatile var cancelled = false
        fun active() = !cancelled
        private var bytes = 0L
        private var last = 0L

        private fun progress(count: Int) {
            if (count <= 0) return
            bytes += count
            val now = SystemClock.uptimeMillis()
            if (now - last < 1000L) return
            last = now
            val value = SettingsFormat.bytes(bytes)
            status.post { if (!cancelled) status.text = "$value 처리 중…" }
        }

        fun input(stream: InputStream) = object : FilterInputStream(stream) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also(::progress)
        }

        fun output(stream: OutputStream) = object : FilterOutputStream(stream) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                progress(len)
            }
        }
    }

    companion object {
        private const val FORMAT = "PureReader 이전 파일 v${OfflineTransfer.VERSION} · .prlib"
    }
}
