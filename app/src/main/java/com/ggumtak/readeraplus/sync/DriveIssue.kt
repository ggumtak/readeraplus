package com.ggumtak.readeraplus.sync

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import java.io.IOException
import java.util.concurrent.TimeoutException

/** Only these fixed codes cross activities or survive a page change. Never copy provider error text. */
internal enum class DriveIssue(val text: String) {
    PLAY("Google Play 서비스를 사용할 수 없습니다. 사용 설정과 업데이트 상태를 확인하세요."),
    CHOOSER("Google 계정 선택 화면을 열 수 없습니다. 기기의 계정 사용 제한을 확인하세요."),
    ACCOUNT("Google 계정 선택이 완료되지 않았습니다. 기기에서 Google 계정을 사용할 수 있는지 확인하세요."),
    EMPTY("Google 계정 정보가 비어 있습니다. 기기 설정에서 사용할 수 있는 Google 계정을 확인하세요."),
    CONSENT("Google Drive 권한 요청이 완료되지 않았습니다. 승인 결과를 받지 못했습니다. Google Play 서비스와 계정 제한을 확인하세요."),
    RESOLUTION("Google Drive 권한 화면을 열 수 없습니다. Google Play 서비스 상태와 기기 제한을 확인하세요."),
    SCOPE("Google Drive 파일 접근 권한이 부여되지 않았습니다. 요청한 파일 권한과 계정 정책을 확인하세요."),
    GRANT("Google Drive 승인 결과를 확인하지 못했습니다. Google Play 서비스 상태를 확인하세요."),
    CLIENT("Google 앱 설정 오류(10)입니다. 개발자가 Android OAuth 클라이언트의 패키지와 서명 SHA-1을 확인해야 합니다."),
    NETWORK("Google에 연결할 수 없습니다. 인터넷 연결과 Google 서비스 사용 가능 여부를 확인하세요."),
    UNAUTHORIZED("Drive가 인증을 받아들이지 않았습니다(401). 계정의 앱 접근 권한을 확인하세요."),
    FORBIDDEN("Drive 접근이 거부됐습니다(403). 계정 정책과 앱 접근 권한을 확인하세요."),
    DISABLED("Drive API를 사용할 수 없습니다(403). 개발자가 이 앱의 Google Cloud 프로젝트에서 Drive API 사용 설정을 확인해야 합니다."),
    DRIVE("Drive 폴더를 확인하지 못했습니다. 인터넷 연결과 Drive 사용 가능 여부를 확인하세요."),
    LOCAL("이 기기에서 연결 정보를 확인하거나 저장하지 못했습니다. 기기 잠금과 저장 공간을 확인하세요."),
    INTERRUPTED("Google Drive 연결이 중단됐습니다. 동기화 서재의 연결 상태를 확인하세요.");

    companion object {
        private const val KEY = "driveIssue"
        private fun prefs(c: Context) = c.getSharedPreferences("reading_sync", Context.MODE_PRIVATE)
        fun last(c: Context) = prefs(c).getString(KEY, null)?.let { code -> entries.find { it.name == code } }
        fun remember(c: Context, issue: DriveIssue?) = prefs(c).edit().putString(KEY, issue?.name).apply()

        fun classify(error: Throwable?, fallback: DriveIssue): DriveIssue {
            val causes = generateSequence(error) { it.cause }.take(8)
            val http = causes.filterIsInstance<SyncHttpError>().firstOrNull()
            return when (causes.filterIsInstance<ApiException>().firstOrNull()?.statusCode) {
                CommonStatusCodes.DEVELOPER_ERROR -> CLIENT
                CommonStatusCodes.NETWORK_ERROR, CommonStatusCodes.TIMEOUT -> NETWORK
                CommonStatusCodes.SERVICE_DISABLED, CommonStatusCodes.SERVICE_VERSION_UPDATE_REQUIRED,
                CommonStatusCodes.API_NOT_CONNECTED -> PLAY
                CommonStatusCodes.CANCELED -> CONSENT
                else -> when (http?.status) {
                    401 -> UNAUTHORIZED
                    403 -> if (http.driveApiDisabled) DISABLED else FORBIDDEN
                    null -> when {
                        error is java.util.concurrent.ExecutionException && fallback == DRIVE -> LOCAL
                        causes.any { it is IOException || it is TimeoutException } -> NETWORK
                        else -> fallback
                    }
                    else -> DRIVE
                }
            }
        }
    }
}
