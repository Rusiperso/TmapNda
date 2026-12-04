package com.tmap.nda

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * TmapNav 관련 로그를 logcat에 찍는 동시에 파일에도 누적 저장.
 * 저장 위치: <externalFilesDir>/logs/tmapnda_log.txt (FileProvider paths의 external-files-path와 매칭)
 */
object NavLogger {

    private const val TAG = "TmapNav"
    private const val FILE_NAME = "tmapnda_log.txt"
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

    private fun logFile(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "logs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FILE_NAME)
    }

    // 로그 파일에 회전/크기제한이 없어서 리플렉션 전체 필드 덤프(세션마다 반복) +
    // 주행 중 매 틱마다 rgData 전체 필드 덤프가 계속 append되어 로그 파일이 무한정 커지는 문제가
    // 있었음(실사용 며칠 만에 40~48MB, 앱 데이터 용량 문제의 주요 원인으로 확인됨).
    // 10MB 넘으면 이전 로그를 밀어내고(1개만 보관) 새로 시작.
    private const val MAX_LOG_SIZE_BYTES = 10L * 1024 * 1024

    // 이전엔 회전될 때마다 prev 파일 하나만 남기고 그 이전 건 덮어써서 지워버렸음.
    // "로그 보내기"를 오래 안 누르면 회전된 로그들이 통째로 유실되던 문제 -> 타임스탬프 파일로
    // 각각 보관하고, 공유할 때 한꺼번에 다 보낸 뒤(공유 성공 시) 삭제하는 방식으로 변경. #문제시 원복
    // v: 로그 파일 자체에는 앱 버전이 전혀 안 남아있어서, 로그만 보고는 이 로그가
    // 정확히 어느 빌드에서 난 건지 알 방법이 없었음(공유 시 이메일 본문에만 버전이
    // 적혔는데, 그 본문 텍스트를 안 보고 로그 txt 파일만 따로 보면 버전을 알 수 없음).
    // 사용자 요청으로 매 로그 줄마다 버전을 찍도록 변경 - PackageManager 호출은 비용이
    // 있으니 최초 1회만 조회해서 캐싱. #문제시 원복
    // v: 재억 제보(2026-08-26) - 앱이 자동업데이트로 새 버전을 받아 실제로는 최신 코드가
    // 돌고 있는데도, 로그엔 그 프로세스가 맨 처음 시작됐을 때의 옛날 버전이 계속 찍혔음
    // (한 번 캐싱하면 그 프로세스 생명주기 내내 다신 안 바뀌는 구조라서). PackageManager
    // 조회 비용이 크지 않으니 캐싱 자체를 없애고 매번 조회해서 항상 실제 버전을 정확히
    // 반영하도록 함. #문제시 원복
    private fun versionTag(context: Context): String {
        return try {
            "v" + (context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?")
        } catch (e: Exception) {
            "v?"
        }
    }

    // v: 재억 재제보(2026-09-03) - 워치독이 "메인스레드 멈춤"을 감지할 때마다 그걸 로그로
    // 남기고 디스코드로 보고하는 과정이 전부 메인 스레드에서(동기적으로 디스크 IO까지)
    // 실행되고 있었음. 멈춤이 한 번 생기면 → 그걸 보고하려고 메인 스레드가 또 파일 IO로
    // 묶여서 → 다음 감지 때 더 심한 멈춤으로 이어지는 악순환 가능성이 실제 로그 패턴
    // (1초대 → 25초까지 점점 심해짐)과 들어맞음. 파일 쓰기를 전용 백그라운드 스레드로
    // 옮겨서, 로그를 남기는 행위 자체가 메인 스레드를 묶지 않도록 함. #문제시 원복
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private fun writeLine(appContextSafe: Context, level: String, message: String) {
        val file = logFile(appContextSafe)
        if (file.exists() && file.length() > MAX_LOG_SIZE_BYTES) {
            val rotatedName = "tmapnda_log_${System.currentTimeMillis()}.txt"
            file.renameTo(File(file.parentFile, rotatedName))
        }
        val line = "${timeFormat.format(Date())} [${versionTag(appContextSafe)}] [$level] $message\n"
        // 플랫폼 기본 charset에 의존하던 FileWriter 대신 UTF-8을 명시함.
        // 예전엔 로그 공유/전송 과정에서 한글이 mojibake(占쏙옙 패턴)로 영구 손상되는 문제가 있었음. #문제시 원복
        OutputStreamWriter(FileOutputStream(logFile(appContextSafe), true), StandardCharsets.UTF_8).use { it.write(line) }
        // 재억 지시(2026-11-13): NAS 실시간 전송용. 파일에 쓴 뒤에만 큐에 넣음(NAS 5분 전체 업로드가 항상 이 줄을 포함). #문제시 원복
        if (liveCollect) {
            liveQueue.add(line)
            while (liveQueue.size > 30000) liveQueue.pollFirst()
        }
    }

    @Volatile var liveCollect = false
    val liveQueue = java.util.concurrent.ConcurrentLinkedDeque<String>()

    private fun appendToFile(context: Context, level: String, message: String) {
        val appContextSafe = context.applicationContext
        ioExecutor.execute {
            try {
                writeLine(appContextSafe, level, message)
            } catch (e: Exception) {
                Log.e(TAG, "NavLogger appendToFile error: ${e.message}")
            }
        }
    }

    // v: 재억 제보(2026-09-13, 크래시 로그) - 크래시 핸들러가 NavLogger.e()로 FATAL 로그를
    // 남겨도 그게 ioExecutor 큐에 던져지기만 하고 실제 디스크 기록은 비동기라서, 그 직후
    // 곧바로 프로세스가 죽으면 파일에 채 쓰이기도 전에 죽어버림. 디스코드 자동보고가 그
    // 로그 파일을 첨부하는데, 정작 첨부파일엔 "왜 죽었는지"가 하나도 안 남는 문제가 있었음.
    // 크래시처럼 "이 줄만은 무조건 디스크에 남아야 하는" 경우를 위해 그 자리에서 바로(동기)
    // 써버리는 버전을 따로 둠. #문제시 원복
    fun eCrashBlocking(context: Context, message: String) {
        Log.e(TAG, message)
        try {
            writeLine(context.applicationContext, "E", message)
        } catch (e: Exception) {
            Log.e(TAG, "NavLogger eCrashBlocking error: ${e.message}")
        }
    }

    /** 보관 중인 로그 파일 전부, 오래된 것 -> 최신(현재 쓰는 파일) 순. 원격 4일치 업로드용. */
    fun allLogFilesChronological(context: Context): List<File> =
        allLogFiles(context).sortedBy { if (it.name == "tmapnda_log.txt") Long.MAX_VALUE else it.lastModified() }

    /**
     * 재억 지시(2026-10-11) 보드 "최신로그" = 오늘(0시 이후) 줄만. 현재 파일이 오늘 도중에 회전돼 시작됐으면 직전 파일도 이어서 본다.
     * 자정 직후라 오늘 분량이 [minChars]보다 적으면 그 앞 기록 끝부분을 덧붙여 거의 빈 로그가 안 나가게 함. [maxChars] 넘으면 끝부분만. #문제시 원복
     */
    fun todayLogText(context: Context, maxChars: Int = 1_500_000, minChars: Int = 200_000): String {
        return try {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
            var todayPart = ""
            var before = ""
            for (f in allLogFilesChronological(context).reversed()) { // 최신 -> 오래된
                val len = f.length()
                val skip = (len - 4L * maxChars).coerceAtLeast(0L)
                val text = java.io.RandomAccessFile(f, "r").use { raf ->
                    raf.seek(skip)
                    val buf = ByteArray((len - skip).toInt()); raf.readFully(buf)
                    String(buf, Charsets.UTF_8)
                }
                val idx = if (text.startsWith(today)) 0 else text.indexOf("\n$today").let { if (it < 0) -1 else it + 1 }
                if (idx < 0) { before = text; break }              // 이 파일엔 오늘 줄이 없음 = 전부 오늘 이전
                todayPart = text.substring(idx) + todayPart
                if (idx > 0 || skip > 0L) { before = text.substring(0, idx); break }
                // idx == 0: 파일이 오늘 줄로 시작 -> 직전(더 오래된) 파일도 이어서 봄
            }
            val out = if (todayPart.length >= minChars) todayPart else before.takeLast(minChars - todayPart.length) + todayPart
            if (out.length > maxChars) out.takeLast(maxChars) else out
        } catch (e: Exception) { "" }
    }

    /** 현재 쓰고 있는 로그 파일(회전 안 된 최신 파일). 디스코드 자동 보고 등 외부에서 첨부용으로 씀. */
    fun activeLogFile(context: Context): File = logFile(context)

    /** logs 디렉토리에 있는 tmapnda_log*.txt 전부 (현재 쓰는 파일 + 회전되어 보관중인 파일들) */
    private fun allLogFiles(context: Context): List<File> {
        val dir = File(context.getExternalFilesDir(null), "logs")
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.startsWith("tmapnda_log") && f.name.endsWith(".txt") }
            ?.filter { it.length() > 0 }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    // Context를 직접 받을 수 없는 곳(예: 오디오 포커스 후킹 등)에서도 로그를 남길 수 있도록
    // 앱 시작 시점에 한 번 세팅해두는 전역 컨텍스트
    @Volatile
    var appContext: Context? = null

    fun d(context: Context, message: String) {
        Log.d(TAG, message)
        appendToFile(context, "D", message)
    }

    fun e(context: Context, message: String) {
        Log.e(TAG, message)
        appendToFile(context, "E", message)
    }

    /** Context 없이 호출하는 버전. appContext가 세팅 안 돼있으면 logcat에만 남고 파일에는 못 남음. */
    fun d(message: String) {
        Log.d(TAG, message)
        appContext?.let { appendToFile(it, "D", message) }
    }

    fun e(message: String) {
        Log.e(TAG, message)
        appContext?.let { appendToFile(it, "E", message) }
    }

    // v: 재억 요청(2026-09-02) - "로그를 계속 쌓지 말고 상태가 바뀔 때만 남게 정리하자".
    // 실기기 로그 5.6만 줄을 세어보니 70%가 "같은 상태를 반복해서 알리는 줄"이었음
    // (예: "비콘 타임아웃" 10,766줄, "전송됨" 7,639줄, "워치독 정상" 1,092줄).
    // 값이 실제로 바뀌는 순간만 남기면 정보는 그대로면서 용량만 줄어듦.
    //
    // dIfChanged: 같은 key로 들어온 직전 메시지와 내용이 같으면 생략.
    //             (상태가 다시 바뀌면 그때 다시 남으므로 변화는 절대 놓치지 않음)
    // dThrottled: 값이 매번 달라지는 로그(좌표 등)를 최소 간격 이상일 때만 남김.
    // #문제시 원복: 각 호출부를 NavLogger.d(...)로 되돌리면 됨
    private val lastLoggedMessage = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastLoggedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun dIfChanged(context: Context, key: String, message: String) {
        if (lastLoggedMessage.put(key, message) == message) return
        d(context, message)
    }

    /** [message]가 바뀔 때만 남기되, 매번 달라지는 값([extra], 예: 속도)은 비교에서 빼고 바뀐 줄 끝에만 붙임. */
    fun dIfChanged(context: Context, key: String, message: String, extra: String) {
        if (lastLoggedMessage.put(key, message) == message) return
        d(context, "$message $extra")
    }

    fun dIfChanged(key: String, message: String) {
        if (lastLoggedMessage.put(key, message) == message) return
        d(message)
    }

    // v: 재억 질문(2026-09-02) - "끊겼을 때 왜?만 남기면 앞뒤 상황을 몰라서 또 안 되나?"
    // 정확한 지적. 원인이 그 한 줄에 다 담기는 경우(권한 없음, 블루투스 꺼짐)는 괜찮지만,
    // "연결이 끊겼다" 같은 건 **직전에 뭘 하다 끊겼는지**가 곧 원인이라 한 줄로는 부족함.
    //
    // 그래서 평소에는 파일에 안 쓰고 메모리에만 최근 기록을 들고 있다가(trace),
    // 문제가 터지는 순간 그 직전 상황까지 한꺼번에 파일에 남김(flushTrace).
    // 평소 용량은 0이고, 문제 순간에만 앞뒤 맥락이 남음.
    // #문제시 원복: trace() 호출을 d()로 바꾸면 예전처럼 전부 기록됨
    private const val TRACE_MAX = 40
    private val traceBuffers = java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<String>>()

    /** 평소엔 파일에 안 남기고 메모리에만 쌓아둠(최근 40줄). */
    fun trace(key: String, message: String) {
        val buf = traceBuffers.getOrPut(key) { java.util.ArrayDeque() }
        synchronized(buf) {
            buf.addLast("${timestamp()} $message")
            while (buf.size > TRACE_MAX) buf.removeFirst()
        }
    }

    /** 문제가 생긴 순간 호출 - 직전 상황을 한꺼번에 파일에 남기고 버퍼를 비움. */
    fun flushTrace(context: Context, key: String, reason: String) {
        val buf = traceBuffers[key]
        val lines = synchronized(buf ?: java.util.ArrayDeque<String>()) {
            buf?.toList().orEmpty().also { buf?.clear() }
        }
        e(context, reason)
        if (lines.isEmpty()) return
        e(context, "  ↑ 직전 상황 ${lines.size}줄:")
        lines.forEach { e(context, "  | $it") }
    }

    fun flushTrace(key: String, reason: String) {
        val ctx = appContext
        if (ctx != null) {
            flushTrace(ctx, key, reason)
        } else {
            e(reason)
        }
    }

    private fun timestamp(): String =
        java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.KOREA).format(java.util.Date())

    fun dThrottled(context: Context, key: String, minIntervalMs: Long, message: String) {
        val now = System.currentTimeMillis()
        val last = lastLoggedAt[key] ?: 0L
        if (now - last < minIntervalMs) return
        lastLoggedAt[key] = now
        d(context, message)
    }

    /** 로그 파일(들)을 이메일로 공유하는 Intent 생성. 회전되어 쌓여있던 로그가 있으면 전부 한번에 첨부함.
     *  v10.1: 공유 화면에서 돌아오면 MapActivity/KakaoNaviActivity의 shareLogLauncher가
     *  deleteAllLogFiles를 호출해서 삭제함(재억 재요청으로 원복). #문제시 원복 */
    fun buildShareIntent(context: Context): Pair<Intent, List<String>>? {
        val files = allLogFiles(context)
        if (files.isEmpty()) return null

        val uris = ArrayList(files.map { file ->
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        })

        // v14.7: 재억 요청 - 10MB 기준으로 주소를 갈라서 보내던 방식을 없애고, 두 주소
        // 모두에 동시에 발송되도록 함. EXTRA_EMAIL에 배열로 둘 다 넣으면 메일 앱이
        // "받는사람" 칸에 두 주소를 나란히 채워줌(이름 없이 주소만 그대로 노출). #문제시 원복
        val recipients = arrayOf("jaeeok.cho@icloud.com", "choksa55@gmail.com")

        // v5.2: 로그 전송 양식 개편(사용자 요청) - "로그 보낸 메일 주소" 항목 제거,
        // "현재 사용 중인 버전"(TmapNda 자체 앱 버전) 항목 추가. "브렌치 이름"은 openpilot
        // 자체 브랜치명을 UDP로 안 받고 있어서 정확히는 못 채우지만, openpilot이 보내는
        // 자체 버전 문자열(Carrot2 필드, 화면에 "통신중" 옆에 표시되는 그 값)이 가장
        // 가까운 대체 정보라 그걸로 자동 채움 - 연결 안 돼있으면 빈 채로 남음. #문제시 원복
        val appVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (e: Exception) { "" }
        val opBranchGuess = OpenpilotStateRepository.state.value?.carrot2?.takeIf { it.isNotBlank() && it != "-" } ?: ""

        // v: 재억 요청(2026-09-02) - "자동 오류 보고"에 넣어둔 닉네임을 여기 이메일 양식에도
        // 그대로 재활용 - 저장해뒀으면 매번 다시 안 적어도 되게 함(설정 안 했으면 빈칸 유지). #문제시 원복
        val savedNickname = DiscordReporter.getNickname(context)

        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "message/rfc822"
            putExtra(Intent.EXTRA_EMAIL, recipients)
            putExtra(Intent.EXTRA_SUBJECT, "TmapNda 로그 (${files.size}개 파일)")
            putExtra(
            Intent.EXTRA_TEXT,
            """
            1. 디스코드 닉네임: $savedNickname
            2. 브렌치 이름: $opBranchGuess
            3. 브렌치 주소:
            4. 현재 사용 중인 버전: $appVersion
            5. 오류 증상:

            첨부 로그: 총 ${files.size}개
            """.trimIndent()
        )
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return intent to files.map { it.absolutePath }
    }

    /** v: 재억 요청 - 로그 보내기 때 선택창에서 이메일 앱을 못 찾는 사람이 많아서, 설치된 이메일 앱을
     *  직접 찾아 선택창 없이 바로 작성 화면으로 보냄(Gmail 우선, 없으면 첫 번째 이메일 앱).
     *  이메일 앱이 하나도 없으면 null - 호출한 쪽에서 설치 안내 문구를 띄움. #문제시 원복 */
    fun resolveEmailIntent(context: Context, shareIntent: Intent): Intent? {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:"))
        // 폰에 "기본 이메일 앱"으로 지정된 게 있으면 시스템이 그 앱을 바로 돌려줌(지정 없이 여러 개면
        // 선택창 담당인 "android"가 나오므로 그건 건너뜀). 지정된 앱이 있으면 그걸 우선 사용.
        try {
            val def = pm.resolveActivity(probe, 0)?.activityInfo?.packageName
            if (def != null && def != "android") {
                val candidate = Intent(shareIntent).setPackage(def)
                if (candidate.resolveActivity(pm) != null) return candidate
            }
        } catch (e: Exception) { /* 아래 순서대로 찾기로 넘어감 */ }
        val packages = try {
            pm.queryIntentActivities(probe, 0).map { it.activityInfo.packageName }.distinct()
        } catch (e: Exception) { emptyList() }
        val ordered = packages.sortedBy { if (it == "com.google.android.gm") 0 else 1 }
        for (pkg in ordered) {
            val candidate = Intent(shareIntent).setPackage(pkg)
            if (candidate.resolveActivity(pm) != null) return candidate
        }
        return null
    }

    /** 앱 종료 시 호출 - logs 디렉토리의 로그 파일(현재 파일 + 회전되어 보관중이던 파일) 전부 삭제.
     *  실행 중엔 계속 쌓이다가(10MB 넘으면 회전) 종료할 때만 비워지는 방식으로 변경. #문제시 원복 */
    fun deleteAllLogFiles(context: Context) {
        // v4.23: "로그 전체 삭제 눌러도 안 지워지는 거 같다"(사용자 8번) 확인용 - 실제로
        // 몇 개를 지우려 시도했고 몇 개가 성공했는지 로그로 남김. #문제시 원복
        val targets = allLogFiles(context)
        var success = 0
        for (file in targets) {
            try {
                if (file.delete()) success++
            } catch (e: Exception) {
                Log.e(TAG, "NavLogger deleteAllLogFiles error: ${e.message}")
            }
        }
        Log.i(TAG, "[로그삭제] 대상 ${targets.size}개 중 $success 개 삭제 성공")
    }

    fun clear(context: Context) {
        try {
            logFile(context).delete()
        } catch (e: Exception) {
            Log.e(TAG, "NavLogger clear error: ${e.message}")
        }
    }

    // v: 재억 지시(2026-09-27) - "앱 종료" 버튼이 그 자리에서 로그를 통째로 지워버려서,
    // 운전 끝나고 앱을 끄고 나면 보드앱 "로그 요청"으로도 그 주행 기록을 영영 못 뽑는
    // 문제였음(deleteAllLogFiles를 종료 시점에 호출하던 걸 원복). 대신 앱을 새로 켤 때마다
    // (MainActivity.onCreate) 이 함수를 불러서, 마지막으로 수정된 지 3일 지난 로그 파일만
    // 지움 - 최근 며칠치 주행 기록은 남아있고, 저장공간은 계속 늘어나지 않게 함. #문제시 원복
    // 2026-10-09 재억 지시: 3일 -> 4일 보관(원격 4일치 로그 요청용). 함수 이름은 그대로 둠. #문제시 원복
    // 2026-10-11 재억 지시: 4일 -> 5일("지난로그"=최근 5일치). #문제시 원복
    private const val LOG_MAX_AGE_MS = 5L * 24 * 60 * 60 * 1000

    fun deleteLogsOlderThan3Days(context: Context) {
        try {
            val cutoff = System.currentTimeMillis() - LOG_MAX_AGE_MS
            var deleted = 0
            for (file in allLogFiles(context)) {
                if (file.lastModified() < cutoff && file.delete()) deleted++
            }
            if (deleted > 0) Log.i(TAG, "[로그정리] 3일 지난 로그 $deleted 개 삭제")
        } catch (e: Exception) {
            Log.e(TAG, "NavLogger deleteLogsOlderThan3Days error: ${e.message}")
        }
    }
}
