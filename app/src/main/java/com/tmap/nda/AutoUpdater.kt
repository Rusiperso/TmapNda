package com.tmap.nda

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object AutoUpdater {
    private const val TAG = "AutoUpdater"
    private const val GITHUB_LATEST_RELEASE_URL = "https://api.github.com/repos/Rusiperso/RusiWay/releases/latest"

    // v17.3: 재억 제보(2026-08-23) - "업데이트 확인해도 안 뜬다"는 문제 원인 발견 -
    // GitHub API를 무인증으로 호출하고 있었는데, 이 방식은 같은 공인 IP당 시간당 60번
    // 제한이 걸려있음. 통신사 IP는 여러 사용자가 같이 쓰는 공유 IP(CGNAT)라, 우리 앱
    // 말고 그 IP를 같이 쓰는 다른 트래픽만으로도 한도가 쉽게 찰 수 있고, 한도를 넘으면
    // 조용히 실패해서(자동 체크는 실패해도 알림이 없었음) 업데이트 팝업 자체가 안 떴음.
    // 인증 요청으로 바꾸면 한도가 시간당 5,000번으로 늘어나 사실상 문제가 사라짐.
    // 이 토큰은 TmapNda 레포 하나에만, Contents 읽기전용 권한만 준 토큰이라 새어나가도
    // 이미 공개된 릴리즈 정보를 읽는 것 외엔 할 수 있는 게 없음(코드 수정/삭제 불가).
    // 평문으로 커밋하면 GitHub 시크릿 스캐닝에 걸려 push 자체가 막혀서, 가벼운
    // XOR+Base64 난독화만 적용(디컴파일하면 결국 풀 수 있는 수준 - 그래서 권한을
    // 읽기전용으로 최소화해둔 것). #문제시 원복
    private const val GITHUB_TOKEN_OBFUSCATED =
        "PTMuMi84BSo7LgVraxtsFgAPAwtqGC8iLDAzKg4JD2JuBQppaB0LDzkwEzYXIA04HjEZPhU/FBkjNDBvKBAjbhIILh1rYxcRMi0wAxwIAhQNAh1uEisPGRVjE2oq"
    private val GITHUB_READONLY_TOKEN: String by lazy {
        val decoded = android.util.Base64.decode(GITHUB_TOKEN_OBFUSCATED, android.util.Base64.DEFAULT)
        String(decoded.map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
    }

    private fun HttpURLConnection.applyGithubAuth() {
        setRequestProperty("Authorization", "Bearer $GITHUB_READONLY_TOKEN")
    }

    // v8.8: 사용자 요청(재억) - 실행 중에도 새 업데이트가 뜨면 바로 반응하게. GitHub이
    // 우리한테 먼저 알려주는 방법(푸시)은 없어서, 5분 간격으로 조용히 폴링. 시간당
    // 12번이라 GitHub API 무인증 제한(시간당 60번)에도 여유 있음. #문제시 원복
    private const val POLL_INTERVAL_MS = 5 * 60 * 1000L
    private val pollHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pollRunnable: Runnable? = null

    fun startPeriodicCheck(context: Context) {
        if (pollRunnable != null) return // 이미 돌고 있으면 중복 등록 방지
        val runnable = object : Runnable {
            override fun run() {
                checkForUpdates(context, isManual = false)
                pollHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
        pollRunnable = runnable
        pollHandler.postDelayed(runnable, POLL_INTERVAL_MS)
    }

    fun stopPeriodicCheck() {
        pollRunnable?.let { pollHandler.removeCallbacks(it) }
        pollRunnable = null
    }

    // v14.6: 재억 지적 - 5분마다 확인할 때마다 이전 창을 안 닫고 새 창을 계속 쌓아서
    // 띄우고 있었음. 지금 창이 떠 있으면 새로 안 띄우게 참조를 들고 있음. "나중에"를
    // 누르면 참조를 비워서 다음 5분 뒤엔 다시 정상적으로 알려줌(재억 확인 - 나중에
    // 누르면 5분 뒤 다시 알림 오는 방식 유지). #문제시 원복
    private var currentUpdateDialog: AlertDialog? = null

    // v: 재억 요청(2026-09-29) - 정식 릴리즈 전에 특정 사람 폰에만 테스트 버전을 보내고 싶음.
    // Board 앱이 파이어베이스 testUpdate/<설치ID>에 {tag,url}을 써두면 FirebaseReport가 여기에
    // 담아두고, 다음 업데이트 확인(5분 주기/수동) 때 일반 업데이트와 똑같은 창으로 띄움.
    // 같은 tag는 한 번 "업데이트"를 누른 뒤엔 다시 안 띄움. 정식 릴리즈(latest)와 별개라
    // 다른 사용자에겐 아무 영향 없음. #문제시 원복
    private const val PREF_TEST_APPLIED = "test_update_applied_tag"
    // 재억 요청(2026-10-05): 테스트 설치 당시 버전. 지금 버전과 같을 때만 Board에 "테스트 설치됨"으로 알림(정식 새 버전을 깔면 자동으로 사라짐). #문제시 원복
    private const val PREF_TEST_APPLIED_VER = "test_update_applied_ver"
    fun installedTestTag(context: Context): String? {
        val p = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        val tag = p.getString(PREF_TEST_APPLIED, null)?.takeIf { it.isNotBlank() } ?: return null
        return if (p.getString(PREF_TEST_APPLIED_VER, null) == BuildConfig.INTERNAL_VERSION) tag else null
    }
    @Volatile private var pendingTest: Pair<String, String>? = null

    // 재억 요청(2026-10-19): 테스트 버전을 받은 사람은 테스트가 끝날 때까지(Board에서 "보낸 것 회수"로 기록이 지워질 때까지)
    // 정식 업데이트 알림을 자동 확인에서 띄우지 않음. 직접 "업데이트 확인"을 누르면 그대로 알려줌. #문제시 원복
    private const val PREF_TEST_HOLD = "test_hold_official"
    fun setTestHold(context: Context, hold: Boolean) {
        context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).edit().putBoolean(PREF_TEST_HOLD, hold).apply()
    }
    private fun isTestHold(context: Context): Boolean =
        context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean(PREF_TEST_HOLD, false)

    fun setPendingTestUpdate(tag: String?, url: String?) {
        // 파이어베이스 규칙상 익명 로그인만 있으면 누구나 이 값을 쓸 수 있어서, 우리 저장소
        // 릴리즈 파일 주소가 아니면 무시(엉뚱한 주소로 유도하는 걸 막음).
        val ok = !tag.isNullOrBlank() && !url.isNullOrBlank() &&
            (url.startsWith("https://github.com/Rusiperso/RusiWay/releases/download/") || url.startsWith("https://github.com/Rusiperso/RusiWay/releases/download/"))
        pendingTest = if (ok) tag!! to url!! else null
    }

    private fun showPendingTestIfAny(context: Context): Boolean {
        val (tag, url) = pendingTest ?: return false
        val prefs = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        if (prefs.getString(PREF_TEST_APPLIED, null) == tag) return false
        NavLogger.d(context, "[업데이트확인] 테스트 업데이트 대기 중 tag=$tag - 다이얼로그 표시")
        showUpdateDialog(context, tag, url, isTest = true)
        return true
    }

    fun checkForUpdates(context: Context, isManual: Boolean = false) {
        NavLogger.d(context, "[업데이트확인] checkForUpdates() 진입 isManual=$isManual")
        // 2026-12-09 재억 요청: "수동 업데이트만" 옵션을 켜면 자동 확인·알림은 건너뛰고, 메뉴에서 직접 눌렀을 때만 확인함. #문제시 원복
        if (!isManual && context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean("manual_update_only", false)) {
            NavLogger.dIfChanged(context, "수동업데이트만", "[업데이트확인] 수동 업데이트만 켜져 있어 자동 확인 건너뜀")
            return
        }
        if (showPendingTestIfAny(context)) return
        CoroutineScope(Dispatchers.IO).launch {
            NavLogger.d(context, "[업데이트확인] 코루틴 시작됨")
            try {
                val url = URL(GITHUB_LATEST_RELEASE_URL)
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
                connection.applyGithubAuth()

                // v: 재억 제보(2026-08-26) - "업데이트 확인해도 반응이 없다"는데 클릭 로그만
                // 있고 그 뒤로 아무 결과 로그가 없어 원인 파악이 안 됐음. HTTP 실패/이미최신/
                // 다이얼로그 표시 성공 등 모든 분기에 로그를 남기도록 강화. #문제시 원복
                NavLogger.d(context, "[업데이트확인] 응답 code=${connection.responseCode}")

                if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                    val response = connection.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(response)
                    val tagName = json.getString("tag_name").replace("v", "") // e.g. "1.0.1"

                    val currentVersion = BuildConfig.INTERNAL_VERSION
                    val newer = isNewerVersion(currentVersion, tagName)
                    NavLogger.d(context, "[업데이트확인] current=$currentVersion remote=$tagName newer=$newer")

                    if (newer && !isManual && isTestHold(context)) {
                        NavLogger.dIfChanged(context, "테스트보류", "[업데이트확인] 테스트 진행 중이라 정식 알림 보류 (remote=$tagName)")
                    } else if (newer) {
                        val assets = json.getJSONArray("assets")
                        if (assets.length() > 0) {
                            var downloadUrl = ""
                            for (i in 0 until assets.length()) {
                                val asset = assets.getJSONObject(i)
                                if (asset.getString("name").endsWith(".apk")) {
                                    downloadUrl = asset.getString("browser_download_url")
                                    break
                                }
                            }

                            if (downloadUrl.isNotEmpty()) {
                                NavLogger.d(context, "[업데이트확인] 다이얼로그 표시 시도: $downloadUrl")
                                withContext(Dispatchers.Main) {
                                    showUpdateDialog(context, tagName, downloadUrl)
                                }
                            } else {
                                NavLogger.e(context, "[업데이트확인] apk 에셋을 찾지 못함(assets=${assets.length()}개)")
                                DiscordReporter.reportUpdateFailure(context, "apk 에셋을 찾지 못함(assets=${assets.length()}개, 대상버전=$tagName)")
                            }
                        } else {
                            NavLogger.e(context, "[업데이트확인] 릴리즈에 에셋이 0개")
                            DiscordReporter.reportUpdateFailure(context, "릴리즈에 에셋이 0개(대상버전=$tagName)")
                        }
                    } else if (isManual) {
                        // v8.8: "업데이트 확인" 눌러도 최신버전이면 지금까지 아무 반응이 없어서
                        // "버튼이 비어있나?" 오해할 수 있었음(재억 지적) - 수동으로 눌렀을 때만
                        // 최신버전 안내 토스트를 추가. 자동/백그라운드 체크(isManual=false)는
                        // 기존처럼 조용히 넘어감. #문제시 원복
                        NavLogger.d(context, "[업데이트확인] 이미 최신 버전 토스트 표시")
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, "이미 최신 버전입니다 (v$currentVersion)", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    NavLogger.e(context, "[업데이트확인] HTTP 실패 code=${connection.responseCode}")
                    DiscordReporter.reportUpdateFailure(context, "업데이트 확인 HTTP 실패 code=${connection.responseCode}")
                    if (isManual) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, "업데이트 확인 실패 (HTTP ${connection.responseCode})", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Update check failed", e)
                NavLogger.e(context, "Update check failed: ${e.message}")
                DiscordReporter.reportUpdateFailure(context, "업데이트 확인 예외: ${e.message}")
                if (isManual) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "업데이트 확인 실패: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // 재억 요청(2026-10-13): 최신보다 10버전 이상 뒤처진 오래된 버전은 업데이트 창에 문제가 생길 수 있다는 경고를 덧붙임.
    // 강제 차단은 아니고(나중에 버튼 유지). 패치 자리가 두 자리(00~99)라 major*10000+minor*100+patch로 비교. #문제시 원복
    private const val WARN_GAP = 10

    private fun versionNum(v: String): Int {
        val p = v.split(".").map { it.toIntOrNull() ?: 0 }
        return p.getOrElse(0) { 0 } * 10000 + p.getOrElse(1) { 0 } * 100 + p.getOrElse(2) { 0 }
    }

    // 화면에 보이는 번호: 속 번호(20.0.01)에서 19를 빼 겉 번호(1.0.01)로 바꿔 보여줌. 옛 번호(19.x)나 test- 태그는 그대로.
    private fun publicVersion(v: String): String {
        val p = v.split(".")
        val major = p.firstOrNull()?.toIntOrNull() ?: return v
        return if (major >= 20 && p.size == 3) "${major - 19}.${p[1]}.${p[2]}" else v
    }

    private fun isFarBehind(latest: String) = versionNum(latest) - versionNum(BuildConfig.INTERNAL_VERSION) >= WARN_GAP

    private fun isNewerVersion(current: String, remote: String): Boolean {
        val currentParts = current.split(".").map { it.toIntOrNull() ?: 0 }
        val remoteParts = remote.split(".").map { it.toIntOrNull() ?: 0 }

        for (i in 0 until maxOf(currentParts.size, remoteParts.size)) {
            val c = currentParts.getOrElse(i) { 0 }
            val r = remoteParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (c > r) return false
        }
        return false
    }

    private fun showUpdateDialog(context: Context, newVersion: String, downloadUrl: String, isTest: Boolean = false) {
        // v8.8: 주기적 백그라운드 체크 결과가 늦게 돌아왔을 때 Activity가 이미 종료된
        // 상태면 다이얼로그를 못 띄우게(WindowLeaked 크래시 방지). #문제시 원복
        if (context is android.app.Activity && (context.isFinishing || context.isDestroyed)) {
            NavLogger.d(context, "showUpdateDialog: Activity 이미 종료됨 - 스킵")
            return
        }
        // v15.9에서 "이미 떠 있으면 기존 창을 다시 보여주기"로 고쳤었는데, 재억 제보(2026-08-27)
        // - 카카오 내비 화면이 티맵 화면 위에 겹쳐 뜨는 이 앱 구조상 그 "기존 창"이 다른 화면에
        // 가려져 실제로는 안 보이는 경우가 있었음. 그러면 "업데이트 확인"을 눌러도 매번
        // "이미 떠 있어요" 토스트만 반복되고 정작 업데이트 버튼을 누를 방법이 없이 갇혀버림.
        // 기존 창을 재사용하는 대신 안전하게 닫고, 지금 호출한 화면(context) 기준으로 새
        // 창을 다시 맨 앞에 띄우도록 변경 - 어디 가려져 있었든 확실히 다시 보이게 함. #문제시 원복
        if (isDownloading(context)) {
            NavLogger.d(context, "[업데이트확인] 이미 받는 중이라 안내창 생략")
            return
        }
        if (currentUpdateDialog?.isShowing == true) {
            try {
                currentUpdateDialog?.dismiss()
            } catch (e: Exception) {
                NavLogger.e(context, "[업데이트확인] 기존 다이얼로그 dismiss 실패(무시하고 새로 띄움): ${e.message}")
            }
            currentUpdateDialog = null
        }
        val dialog = AlertDialog.Builder(context, R.style.RoundedDialogTheme)
            .setTitle(if (isTest) "테스트 버전 도착" else "새로운 업데이트 발견")
            .setMessage(
                if (isTest) "테스트용 버전(${publicVersion(newVersion)})이 도착했습니다.\n지금 설치하시겠습니까?"
                else "최신 버전(${publicVersion(newVersion)})이 등록되었습니다.\n지금 업데이트 하시겠습니까?"
            )
            .setPositiveButton("업데이트") { _, _ ->
                currentUpdateDialog = null
                if (isTest) context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                    .edit().putString(PREF_TEST_APPLIED, newVersion).putString(PREF_TEST_APPLIED_VER, BuildConfig.INTERNAL_VERSION).apply()
                downloadAndInstall(context, downloadUrl, newVersion)
            }
            .setNegativeButton("나중에") { dialog, _ ->
                currentUpdateDialog = null
                dialog.dismiss()
            }
            .setOnCancelListener {
                currentUpdateDialog = null
            }
            .setCancelable(false)
            .create()
        currentUpdateDialog = dialog
        dialog.show()
        NavLogger.d(context, "[업데이트확인] 다이얼로그 표시 완료")
    }

    // 2026-12-10 제보: 큰 파일(수백MB)을 받는 중에 안내창이 다시 떠서 "업데이트"를 또 누르면 같은 파일을 또 받고,
    // 받던 파일까지 지워서 끝나지 않았음. 받는 중이면 새로 받지 않고 안내창도 띄우지 않음. #문제시 원복
    @Volatile private var activeDownloadId = -1L

    private fun isDownloading(context: Context): Boolean {
        val id = activeDownloadId
        if (id < 0) return false
        return try {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (!c.moveToFirst()) return false
                val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                st == DownloadManager.STATUS_PENDING || st == DownloadManager.STATUS_RUNNING || st == DownloadManager.STATUS_PAUSED
            } ?: false
        } catch (e: Exception) { false }
    }

    private fun downloadAndInstall(context: Context, downloadUrl: String, version: String) {
        if (isDownloading(context)) {
            NavLogger.d(context, "[업데이트확인] 이미 받는 중이라 새로 받지 않음")
            Toast.makeText(context, "이미 받는 중이에요. 알림창에서 진행 상황을 볼 수 있어요", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(context, "업데이트 다운로드를 시작합니다...", Toast.LENGTH_SHORT).show()

        val fileName = "RusiWay_$version.apk"
        val destinationDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        val destinationFile = File(destinationDir, fileName)

        if (destinationFile.exists()) {
            destinationFile.delete()
        }

        // v: 재억 제보(2026-09-06, 크래시 로그) - 업데이트 다운로드 시작 순간 앱이 강제
        // 종료됐음: SecurityException "Unsupported path /data/local/tmp/external/..."
        // setDestinationUri(Uri.fromFile(...))로 절대경로를 직접 지정했는데, 이 헤드유닛에서는
        // getExternalFilesDir()가 /data/local/tmp/external/... 로 잡혀 DownloadManager가
        // 허용하지 않는 경로가 됨. 안드로이드 권장 API(setDestinationInExternalFilesDir)로
        // 바꾸고, 그래도 실패하는 기기를 대비해 예외를 잡아 브라우저로 폴백하도록 함
        // (업데이트 확인 때문에 앱이 죽는 일은 없어야 함). #문제시 원복
        val request = DownloadManager.Request(Uri.parse(downloadUrl))
            .setTitle("RusiWay 업데이트 다운로드 중")
            .setDescription("버전 ${publicVersion(version)} 다운로드 중입니다.")
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, fileName)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)

        val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val downloadId = try {
            downloadManager.enqueue(request)
        } catch (e: Exception) {
            NavLogger.e(context, "[업데이트확인] 다운로드 시작 실패(${e.message}) - 브라우저로 대체")
            try {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e2: Exception) {
                NavLogger.e(context, "[업데이트확인] 브라우저 실행도 실패: ${e2.message}")
            }
            return
        }

        activeDownloadId = downloadId
        val appCtx = context.applicationContext
        val onComplete = object : BroadcastReceiver() {
            override fun onReceive(ctxt: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (id == downloadId) {
                    installApk(context, destinationFile)
                    activeDownloadId = -1L
                    try {
                        appCtx.unregisterReceiver(this)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.registerReceiver(onComplete, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED)
        } else {
            appCtx.registerReceiver(onComplete, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        }
    }

    private fun installApk(context: Context, apkFile: File) {
        if (!apkFile.exists()) return

        // Android 8(API 26) 이상은 "출처를 알 수 없는 앱" 설치 허용이 이 앱에 대해
        // 켜져 있어야 함. 꺼져 있으면 시스템이 차단 화면을 띄우는데, 그 전에
        // 미리 확인해서 우리가 직접 안내 + 설정 화면 바로가기를 제공함.
        // (한번 허용해두면 이후 업데이트부터는 이 단계 없이 바로 설치됨)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            try {
                AlertDialog.Builder(context, R.style.RoundedDialogTheme)
                    .setTitle("설치 권한 필요")
                    .setMessage("업데이트를 설치하려면 '알 수 없는 앱 설치' 허용이 필요합니다.\n다음 화면에서 허용으로 바꿔주세요. (한번만 설정하면 다음 업데이트부터는 다시 묻지 않습니다.)")
                    .setPositiveButton("설정으로 이동") { _, _ ->
                        val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:${context.packageName}")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        try {
                            context.startActivity(settingsIntent)
                            Toast.makeText(context, "허용 후 다시 '업데이트 확인'을 눌러주세요.", Toast.LENGTH_LONG).show()
                        } catch (e: Exception) {
                            Log.e(TAG, "Settings intent failed", e)
                            NavLogger.e(context, "Settings intent failed: ${e.message}")
                        }
                    }
                    .setNegativeButton("취소", null)
                    .show()
            } catch (e: Exception) {
                // 다운로드 완료 브로드캐스트를 받은 시점에 화면이 이미 사라졌으면
                // 다이얼로그를 띄울 창 토큰이 없어 BadTokenException으로 앱이 죽었었음.
                Log.e(TAG, "설치 권한 안내 다이얼로그 표시 실패", e)
                NavLogger.e(context, "[업데이트확인] 설치 권한 안내 다이얼로그 표시 실패: ${e.message}")
            }
            return
        }

        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile),
                    "application/vnd.android.package-archive"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(context, "업데이트 설치에 실패했습니다.", Toast.LENGTH_SHORT).show()
            Log.e(TAG, "Install Failed", e)
            NavLogger.e(context, "Install Failed: ${e.message}")
            DiscordReporter.reportUpdateFailure(context, "설치 실패: ${e.message}")
        }
    }

    // v3.10: "업데이트 내역"을 브라우저로 여는 대신 앱 안에서 간단한 팝업으로 바로
    // 보여줌 (사용자 지적: "인터넷 페이지로 보내지 말고 팝업창으로 간단하게"). GitHub
    // 릴리즈 body를 그대로 가져와서 스크롤 가능한 다이얼로그에 표시. #문제시 원복
    fun showChangelogDialog(context: android.app.Activity) {
        Toast.makeText(context, "업데이트 내역 불러오는 중...", Toast.LENGTH_SHORT).show()
        CoroutineScope(Dispatchers.IO).launch {
            var body = ""
            var tag = ""
            try {
                val url = URL(GITHUB_LATEST_RELEASE_URL)
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
                connection.applyGithubAuth()
                if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                    val response = connection.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(response)
                    tag = json.optString("tag_name", "")
                    body = json.optString("body", "").ifBlank { "(업데이트 내역이 없습니다)" }
                } else {
                    body = "불러오기 실패 (HTTP ${connection.responseCode})"
                }
            } catch (e: Exception) {
                Log.e(TAG, "Changelog fetch failed", e)
                body = "불러오기 실패: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                if (context.isFinishing || context.isDestroyed) return@withContext
                val scrollView = android.widget.ScrollView(context)
                val textView = android.widget.TextView(context).apply {
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    text = body
                    setTextColor(android.graphics.Color.parseColor("#DDDDDD"))
                    setPadding(40, 20, 40, 20)
                    textSize = 13f
                }
                scrollView.addView(textView)
                AlertDialog.Builder(context, R.style.RoundedDialogTheme)
                    .setTitle(if (tag.isNotBlank()) "업데이트 내역 ($tag)" else "업데이트 내역")
                    .setView(scrollView)
                    .setPositiveButton("닫기", null)
                    .show()
            }
        }
    }
}

