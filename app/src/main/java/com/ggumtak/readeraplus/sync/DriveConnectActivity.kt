package com.ggumtak.readeraplus.sync

import android.accounts.AccountManager
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/** One foreground request. A rotation keeps the task, never a second chooser or permission prompt. */
class DriveConnectActivity : Activity() {
    private enum class Step { ACCOUNT, AUTHORIZING, CONSENT, VERIFYING }

    private class Attempt(val owner: String?) {
        var step = Step.ACCOUNT
        var user: String? = null
        var task: Task<*>? = null
        var resumed: (() -> Unit)? = null
        @Volatile var cancelled = false

        fun await(next: Step, work: Task<*>) {
            step = next
            task = work
            work.addOnCompleteListener { resumed?.invoke() }
        }
    }

    private lateinit var attempt: Attempt

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val retained = lastNonConfigurationInstance as? Attempt
        attempt = retained ?: Attempt(ReadingSync.owner(this))
        setContentView(TextView(this).apply {
            gravity = Gravity.CENTER
            text = "Google Drive 연결을 확인하고 있습니다…"
        })
        if (retained != null) return
        if (state != null) {
            // After process loss only a still-open chooser can safely supply the missing account.
            if (!state.getBoolean("choosing") || attempt.owner != null) fail(DriveIssue.INTERRUPTED)
            return
        }
        try {
            if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) != ConnectionResult.SUCCESS) {
                fail(DriveIssue.PLAY)
            } else if (intent.getBooleanExtra("reauthorize", false)) {
                if (!CloudBooks.usesDrive(this)) fail(DriveIssue.INTERRUPTED) else authorize(ReadingSync.user(this))
            } else if (attempt.owner != null) {
                fail(DriveIssue.INTERRUPTED)
            } else {
                val chooser = AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), null, null, null, null)
                startActivityForResult(chooser, ACCOUNT)
            }
        } catch (_: Exception) { fail(DriveIssue.CHOOSER) }
    }

    override fun onRetainNonConfigurationInstance(): Any = attempt

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean("choosing", attempt.step == Step.ACCOUNT)
    }

    override fun onResume() {
        super.onResume()
        attempt.resumed = ::consume
        consume()
    }

    override fun onPause() {
        attempt.resumed = null
        super.onPause()
    }

    override fun finish() {
        if (::attempt.isInitialized) attempt.cancelled = true
        super.finish()
    }

    private fun authorize(user: String?) {
        if (user.isNullOrBlank()) return fail(DriveIssue.EMPTY)
        attempt.user = user
        try {
            val client = Identity.getAuthorizationClient(this)
            attempt.await(Step.AUTHORIZING, client.authorize(DriveAuthorization.request(user)))
        } catch (e: Exception) { fail(DriveIssue.classify(e, DriveIssue.GRANT)) }
    }

    private fun consume() {
        val task = attempt.task ?: return
        if (!task.isComplete || isFinishing || isDestroyed) return
        attempt.task = null
        val verifying = attempt.step == Step.VERIFYING
        when {
            task.isCanceled -> fail(if (verifying) DriveIssue.INTERRUPTED else DriveIssue.CONSENT)
            !task.isSuccessful -> fail(DriveIssue.classify(task.exception, if (verifying) DriveIssue.DRIVE else DriveIssue.GRANT))
            verifying -> { setResult(RESULT_OK); finish() }
            else -> handle(task.result as? AuthorizationResult)
        }
    }

    @Suppress("DEPRECATION")
    private fun handle(result: AuthorizationResult?) {
        if (result == null) return fail(DriveIssue.GRANT)
        if (result.hasResolution()) {
            if (attempt.step == Step.CONSENT) return fail(DriveIssue.CONSENT)
            try {
                val pending = result.pendingIntent ?: return fail(DriveIssue.RESOLUTION)
                attempt.step = Step.CONSENT
                startIntentSenderForResult(pending.intentSender, CONSENT, null, 0, 0, 0)
            } catch (_: Exception) { fail(DriveIssue.RESOLUTION) }
            return
        }
        if (DriveAuthorization.SCOPE !in result.grantedScopes) return fail(DriveIssue.SCOPE)
        val grant = result.accessToken?.takeIf { it.isNotBlank() } ?: return fail(DriveIssue.GRANT)
        val app = applicationContext
        val flow = attempt
        val user = flow.user ?: return fail(DriveIssue.EMPTY)
        // Use this grant once for the foreground folder check. No token in an Intent, Bundle or vault.
        flow.await(Step.VERIFYING, Tasks.call(Dispatchers.IO.asExecutor()) {
            ReadingSync.connectDrive(app, user, grant) { !flow.cancelled && flow.owner == ReadingSync.owner(app) }
        })
    }

    @Deprecated("Activity result callback for native settings")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (isFinishing) return
        when {
            requestCode == ACCOUNT && attempt.step == Step.ACCOUNT -> {
                when {
                    data?.getIntExtra(AccountManager.KEY_ERROR_CODE, 0) == AccountManager.ERROR_CODE_NETWORK_ERROR ->
                        fail(DriveIssue.NETWORK)
                    resultCode != RESULT_OK -> fail(DriveIssue.ACCOUNT)
                    else -> authorize(data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME))
                }
            }
            requestCode == CONSENT && attempt.step == Step.CONSENT -> {
                val ok = resultCode == RESULT_OK
                val fallback = if (ok) DriveIssue.GRANT else DriveIssue.CONSENT
                if (data == null) return fail(fallback)
                try {
                    // A canceled result can carry an ApiException. Never accept a grant on cancellation.
                    val result = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)
                    if (ok) handle(result) else fail(DriveIssue.CONSENT)
                } catch (e: Exception) { fail(DriveIssue.classify(e, fallback)) }
            }
        }
    }

    private fun fail(issue: DriveIssue) {
        setResult(RESULT_CANCELED, Intent().putExtra(ISSUE, issue.name))
        finish()
    }

    internal companion object {
        const val ISSUE = "driveIssue"
        private const val ACCOUNT = 1
        private const val CONSENT = 2
    }
}
