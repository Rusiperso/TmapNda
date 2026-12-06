package com.tmap.nda

/**
 * GPS 속도 흔들림 다듬기(재억 요청 2026-12-06, 카링킷 차량 GPS 대응). #문제시 원복: 사용처(MapActivity, TmapDrLocationProvider)에서 호출 제거
 * - 3km/h 미만은 정차로 보고 0으로 만들고, 기록도 비워서 멈춤은 바로 반영
 * - 그 외에는 최근 1초 값의 평균(속도 구간과 상관없이 동일)
 */
class SpeedSmoother {
    private val times = LongArray(32)
    private val vals = FloatArray(32)
    private var n = 0

    /** rawMs: GPS 속도(m/s). 돌려주는 값도 m/s. */
    @Synchronized
    fun filter(rawMs: Float, nowMs: Long): Float {
        if (rawMs < STOP_MS) { n = 0; return 0f }
        // 1초 지난 기록 제거
        var drop = 0
        while (drop < n && nowMs - times[drop] > WINDOW_MS) drop++
        if (drop > 0) {
            System.arraycopy(times, drop, times, 0, n - drop)
            System.arraycopy(vals, drop, vals, 0, n - drop)
            n -= drop
        }
        if (n == times.size) {
            System.arraycopy(times, 1, times, 0, n - 1)
            System.arraycopy(vals, 1, vals, 0, n - 1)
            n--
        }
        times[n] = nowMs
        vals[n] = rawMs
        n++
        var s = 0f
        for (i in 0 until n) s += vals[i]
        return s / n
    }

    private companion object {
        const val STOP_MS = 3f / 3.6f   // 3km/h
        const val WINDOW_MS = 1_000L
    }
}
