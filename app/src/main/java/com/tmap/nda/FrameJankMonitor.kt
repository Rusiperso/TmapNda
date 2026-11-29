package com.tmap.nda

import android.content.Context
import android.os.SystemClock

/**
 * 화면 끊김 진단 로그(재억 요청 2026-11-29, 알파고 폰에서 지도가 뚝뚝 끊겨 보이는 현상).
 * 지도 화면이 떠 있는 동안 화면을 한 장 그릴 때마다 걸린 시간을 재서 15초마다 한 줄로 요약해 남김.
 * 한 장이 0.25초 넘게 걸린 순간은 따로 바로 남김(1초에 최대 1줄).
 * 같이 남기는 것: 위치가 지도 엔진에 들어온 횟수·최대 간격(위치 자체가 불규칙한지 구분용),
 * 프레임마다 도는 운전자쪽 중심 맞춤 함수가 쓴 시간(이게 느린지 확인용). #문제시 원복: 이 파일과 MapActivity의 jank 호출부 제거
 */
object FrameJankMonitor {
    private const val REPORT_MS = 15_000L
    private const val LONG_FRAME_MS = 250L

    private var lastFrameNs = 0L
    private var windowStart = 0L
    private var frames = 0
    private var sumGapMs = 0L
    private var maxGapMs = 0L
    private var over50 = 0
    private var over100 = 0
    private var over250 = 0
    private var applySumNs = 0L
    private var applyMaxNs = 0L
    private var locCount = 0
    private var locMaxGapMs = 0L
    private var lastLocAt = 0L
    private var lastLongLogAt = 0L

    fun reset() {
        lastFrameNs = 0L
        windowStart = 0L
        clear()
    }

    private fun clear() {
        frames = 0; sumGapMs = 0; maxGapMs = 0; over50 = 0; over100 = 0; over250 = 0
        applySumNs = 0; applyMaxNs = 0; locCount = 0; locMaxGapMs = 0
    }

    /** 지도 엔진에 위치를 넣을 때마다(실제 GPS든 추측이든) 호출. 메인 스레드. */
    fun noteLocation() {
        val now = SystemClock.elapsedRealtime()
        if (lastLocAt != 0L) {
            val g = now - lastLocAt
            if (g > locMaxGapMs) locMaxGapMs = g
        }
        lastLocAt = now
        locCount++
    }

    /** 프레임마다 호출. applyCostNs = 이 프레임에 우리가 한 일(운전자쪽 중심 맞춤)에 쓴 시간. */
    fun onFrame(context: Context, frameTimeNanos: Long, applyCostNs: Long) {
        if (lastFrameNs != 0L) {
            val gapMs = (frameTimeNanos - lastFrameNs) / 1_000_000L
            // 화면이 가려졌다 돌아온 경우(수 초 이상)는 끊김이 아니라 정지 상태라 제외
            if (gapMs in 1..5_000L) {
                frames++
                sumGapMs += gapMs
                if (gapMs > maxGapMs) maxGapMs = gapMs
                if (gapMs > 50) over50++
                if (gapMs > 100) over100++
                if (gapMs > LONG_FRAME_MS) {
                    over250++
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLongLogAt > 1000L) {
                        lastLongLogAt = now
                        NavLogger.d(context, "[화면끊김] 한 장 ${gapMs}ms 걸림 (이번 프레임 중심맞춤=${applyCostNs / 1000}µs)")
                    }
                }
            }
        }
        lastFrameNs = frameTimeNanos
        applySumNs += applyCostNs
        if (applyCostNs > applyMaxNs) applyMaxNs = applyCostNs
        val now = SystemClock.elapsedRealtime()
        if (windowStart == 0L) windowStart = now
        if (now - windowStart >= REPORT_MS) {
            if (frames > 0) {
                val avg = sumGapMs.toDouble() / frames
                NavLogger.d(
                    context,
                    "[화면끊김진단] 15초: 프레임=${frames}장 평균간격=${"%.1f".format(avg)}ms 최대=${maxGapMs}ms " +
                        "50ms초과=${over50} 100ms초과=${over100} 250ms초과=${over250} | " +
                        "중심맞춤 평균=${applySumNs / frames / 1000}µs 최대=${applyMaxNs / 1000}µs | " +
                        "위치입력=${locCount}회 최대간격=${locMaxGapMs}ms"
                )
            }
            windowStart = now
            clear()
        }
    }
}
