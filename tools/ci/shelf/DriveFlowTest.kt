@file:Suppress("DEPRECATION")
package com.ggumtak.readeraplus

import android.accounts.AccountManager
import android.app.Activity
import android.app.Activity.RESULT_CANCELED
import android.app.Activity.RESULT_OK
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.ggumtak.readeraplus.sync.*
import com.ggumtak.readeraplus.ui.settings.SettingsActivity
import com.google.android.gms.auth.api.identity.*
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLStreamHandler
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@Implements(GoogleApiAvailability::class, isInAndroidSdk = false)
class Available {
    @Implementation fun isGooglePlayServicesAvailable(c: Context) = 0
}

@Implements(AccountVault::class, isInAndroidSdk = false)
internal class MemoryVault {
    @Implementation fun save(c: Context, a: SyncAccount) { check(saved == null); saved = a }
    @Implementation fun read(c: Context) = saved
    @Implementation fun clear(c: Context) { error("Unexpected logout") }
    companion object { var saved: SyncAccount? = null }
}

@Implements(Identity::class, isInAndroidSdk = false)
class Grants {
    companion object {
        var step = ""
        var requests = 0
        private fun granted() = AuthorizationResult(null, "fixture", null,
            if (step == "DENIED") emptyList() else listOf(DriveAuthorization.SCOPE), null, null)

        @JvmStatic @Implementation fun getAuthorizationClient(a: Activity): AuthorizationClient {
            val type = AuthorizationClient::class.java
            return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                if (method.name == "getAuthorizationResultFromIntent") {
                    if (step == "API") throw ApiException(Status(10, "untrusted"))
                    return@newProxyInstance granted()
                }
                check(method.name == "authorize")
                val request = args[0] as AuthorizationRequest
                check(request.requestedScopes.single().scopeUri == DriveAuthorization.SCOPE)
                check(request.account?.name == "synthetic" && ++requests == 1)
                when (step) {
                    "DEVELOPER" -> Tasks.forException<AuthorizationResult>(ApiException(Status(10, "untrusted")))
                    "TASK" -> Tasks.forCanceled<AuthorizationResult>()
                    "CONSENT", "CANCELED_DATA", "API", "LOST", "PENDING", "ROTATE" -> {
                        val ui = PendingIntent.getActivity(a, 9, Intent("consent"), PendingIntent.FLAG_IMMUTABLE)
                        Tasks.forResult(AuthorizationResult(null, null, null, emptyList(), null, ui))
                    }
                    else -> Tasks.forResult(granted())
                }
            } as AuthorizationClient
        }
    }
}

/** Real DriveShelf.connect against an in-memory URL handler. OfflineRunner blocks all sockets. */
private class DriveFixture : URLStreamHandler() {
    var calls = 0
    override fun openConnection(url: URL) = object : HttpURLConnection(url) {
        init { calls++ }
        override fun getResponseCode(): Int {
            check(url.host == "www.googleapis.com" && url.path == "/drive/v2/files")
            check(requestMethod == "GET" && getRequestProperty("Authorization") == "Bearer fixture")
            return if (Grants.step in setOf("FORBIDDEN", "DISABLED")) 403 else 200
        }
        override fun getErrorStream() = if (Grants.step == "DISABLED")
            """{"error":{"errors":[{"reason":"accessNotConfigured"}]}}""".byteInputStream() else null
        override fun getInputStream() = """{"items":[{"id":"root"}]}""".byteInputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "ko-w320dp-h600dp-mdpi", shadows = [Available::class, Grants::class, MemoryVault::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DriveFlowTest : OfflineFlow() {
    @Test fun enterSyncFromSettings() {
        val control = File(System.getProperty("shots"), "ref").readText().startsWith("12dfb24859d18bafc569d7dc20b87f3cd6b63e81")
        val drive = DriveFixture()
        URL.setURLStreamHandlerFactory { if (it == "https") drive else null }
        val parent = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        parent.get().tap("동기화 서재")

        fun attempt(step: String, expected: String) {
            Grants.step = step
            Grants.requests = 0
            val connected = ReadingSync.owner(c) != null
            val initial = parent.get().visibleText()
            parent.get().tap(if (connected) "Google 권한 다시 연결" else "Google Drive 연결")
            val start = shadowOf(parent.get()).nextStartedActivityForResult
            check(start.intent.component?.className == DriveConnectActivity::class.java.name)
            var child = Robolectric.buildActivity(DriveConnectActivity::class.java, start.intent).setup()
            if (step == "MISSING") {
                child.get().finish()
            } else if (!connected) {
                val account = shadowOf(child.get()).nextStartedActivityForResult.requestCode
                if (step == "EMPTY" && !control) {
                    child.recreate()
                    check(shadowOf(child.get()).nextStartedActivityForResult == null)
                }
                val chooser = shadowOf(child.get())
                if (step == "PENDING") chooser.setThrowIntentSenderException(true)
                if (step == "ACCOUNT") chooser.callOnActivityResult(account, RESULT_CANCELED, null)
                else chooser.callOnActivityResult(account, RESULT_OK, Intent().putExtra(AccountManager.KEY_ACCOUNT_NAME,
                    if (step == "EMPTY") "" else "synthetic"))
            }
            if (step in setOf("CONSENT", "CANCELED_DATA", "API", "LOST", "ROTATE")) {
                child.get().await { shadowOf(child.get()).lastIntentSenderRequest != null }
                val code = shadowOf(child.get()).lastIntentSenderRequest.requestCode
                if (step == "LOST") {
                    val state = Bundle()
                    child.pause().saveInstanceState(state).stop().destroy()
                    child = Robolectric.buildActivity(DriveConnectActivity::class.java, start.intent).setup(state)
                } else if (step == "ROTATE") {
                    child.recreate()
                    parent.recreate()
                    check(shadowOf(child.get()).lastIntentSenderRequest == null)
                    shadowOf(child.get()).callOnActivityResult(code, RESULT_OK, Intent())
                } else shadowOf(child.get()).callOnActivityResult(code, RESULT_CANCELED, if (step == "CONSENT") null else Intent())
            }
            child.get().await { child.get().isFinishing }
            val done = shadowOf(child.get())
            val success = step == "GRANTED" || step == "ROTATE"
            check(done.resultCode == if (success) RESULT_OK else RESULT_CANCELED)
            shadowOf(parent.get()).callOnActivityResult(start.requestCode, done.resultCode, done.resultIntent)
            if (control) {
                check(initial == parent.get().visibleText())
                println("237 $step unchanged")
                parent.get().shot("before-" + step)
                return
            }
            check("account" !in done.resultIntent?.extras?.keySet().orEmpty())
            fun visible() = parent.get().visibleText().let { expected in it && "untrusted" !in it }
            parent.get().await { visible() }
            val shown = parent.get().visibleText()
            check("synthetic" !in shown && "fixture" !in shown)
            val button = if (success || connected) "Google 권한 다시 연결" else "Google Drive 연결"
            check(shown.split(" / ").count { it == button } == 1)
            if (success) {
                check("연결 안내 닫기" !in shown)
                parent.get().shot("after-" + step)
            } else {
                check(ReadingSync.owner(c) == null || connected)
                if (connected) check("기존 연결 정보" in shown && "연결됐습니다" !in shown)
                else parent.get().shot("after-" + step)
                parent.recreate()
                check(visible())
                parent.get().onBackPressed()
                parent.get().tap("동기화 서재")
                check(visible())
            }
            println("$step checked")
        }

        attempt("ACCOUNT", "계정 선택이 완료되지")
        attempt("EMPTY", "계정 정보가 비어")
        attempt("CONSENT", "권한 요청이 완료되지")
        if (control) return
        attempt("MISSING", "연결이 중단")
        attempt("CANCELED_DATA", "권한 요청이 완료되지")
        attempt("LOST", "연결이 중단")
        attempt("API", "앱 설정")
        attempt("PENDING", "권한 화면을 열 수")
        attempt("TASK", "권한 요청이 완료되지")
        attempt("DENIED", "파일 접근 권한이")
        attempt("DEVELOPER", "앱 설정")
        check(drive.calls == 0)
        attempt("FORBIDDEN", "Drive 접근이 거부")
        check(MemoryVault.saved == null && drive.calls == 1)
        attempt("DISABLED", "Drive API를 사용할 수 없습니다")
        check(MemoryVault.saved == null && drive.calls == 2)
        attempt("GRANTED", "책 파일 동기화 켜기")
        val owner = checkNotNull(ReadingSync.owner(c))
        check(owner == MemoryVault.saved?.device && !CloudBooks.enabled(c))
        val prefs = c.getSharedPreferences("reading_sync", 0)
        prefs.edit().putBoolean("files", true).putString("pending.sample", "keep").commit()
        attempt("FORBIDDEN", "Drive 접근이 거부")
        attempt("ROTATE", "Drive에 다시 연결했습니다")
        check(ReadingSync.owner(c) == owner && CloudBooks.enabled(c))
        check(prefs.getString("pending.sample", null) == "keep" && drive.calls == 5)
        // Simulate a kill after saving a verified account but before its first prefs commit.
        prefs.edit().clear().commit()
        parent.recreate()
        attempt("GRANTED", "책 파일 동기화 켜기")
        check(ReadingSync.owner(c) == owner && drive.calls == 6)
    }
}

/** Separate short check. No identity in saved UI state or app-to-app results. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "ko-w320dp-h600dp-mdpi", shadows = [Available::class, Grants::class, MemoryVault::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DriveAccountTest : OfflineFlow() {
    @Test fun revealOnlyForConnectedSession() {
        val drive = DriveFixture()
        URL.setURLStreamHandlerFactory { if (it == "https") drive else null }
        val prefs = c.getSharedPreferences("reading_sync", 0)
        val guest = ShelfOrder().front("a".repeat(64), 42).encode()
        check(prefs.edit().putString("localOrder.v1", guest).putBoolean("orderPending", false).commit())
        val page = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val show = "연결된 Google 계정 확인"
        val account = "synthetic"
        fun hidden() = check(account !in page.get().visibleText())
        fun connect(first: Boolean) {
            Grants.step = if (first) "GRANTED" else "FORBIDDEN"
            Grants.requests = 0
            page.get().tap(if (first) "Google Drive 연결" else "Google 권한 다시 연결")
            hidden()
            val request = shadowOf(page.get()).nextStartedActivityForResult
            check(request.intent.extras?.keySet() == setOf("reauthorize"))
            check(request.intent.getBooleanExtra("reauthorize", first) == !first)
            val child = Robolectric.buildActivity(DriveConnectActivity::class.java, request.intent).setup().get()
            val result = shadowOf(child)
            if (first) result.callOnActivityResult(result.nextStartedActivityForResult.requestCode, RESULT_OK,
                Intent().putExtra(AccountManager.KEY_ACCOUNT_NAME, account))
            child.await { child.isFinishing }
            check(result.resultCode == if (first) RESULT_OK else RESULT_CANCELED)
            if (first) check(result.resultIntent == null)
            else checkNotNull(result.resultIntent).let {
                check(it.extras?.keySet() == setOf("driveIssue") && it.getStringExtra("driveIssue") == "FORBIDDEN")
            }
            shadowOf(page.get()).callOnActivityResult(request.requestCode, result.resultCode, result.resultIntent)
            hidden()
        }
        page.get().tap("동기화 서재")
        check(show !in page.get().visibleText())
        connect(true)
        check(prefs.getString("localOrder.v1", null) == guest && ReadingSync.order(c).moves.isEmpty())
        check(!CloudBooks.enabled(c) && !ReadingSync.orderPending(c))
        val owner = checkNotNull(ReadingSync.owner(c))
        page.get().shot("account-collapsed")
        page.get().tap(show)
        val button = page.get().label("연결 계정 · $account\n계정 숨기기")
        check(!button.isSaveEnabled && account == MemoryVault.saved?.user)
        page.get().shot("account-revealed")
        check(button.performClick())
        hidden()
        page.get().tap(show)
        page.pause()
        hidden()
        page.resume().recreate()
        hidden()
        page.get().tap(show)
        connect(false)
        check("Drive 접근이 거부" in page.get().visibleText() && show !in page.get().visibleText())
        check(ReadingSync.owner(c) == owner && drive.calls == 2)
        page.get().shot("account-error")
    }
}
