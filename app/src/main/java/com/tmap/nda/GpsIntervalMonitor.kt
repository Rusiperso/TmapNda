package com.tmap.nda

import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * GPS 도착 간격 진단(재억 요청 2026-12-04, 카링킷에서 GPS가 늦게 오는 듯한 제보 - 나무망치2).
 * GPS 칩(GPS_PROVIDER)에서 위치가 들어오는 간격과 "위치가 만들어진 뒤 우리에게 오기까지 걸린 시간(나이)"을
 * 15초마다 한 줄로 요약하고, 1.5초 넘게 비었다가 들어오면 그 순간 한 줄을 따로 남김.
 * 읽기만 하는 리스너라 안내 동작에는 영향 없음. #문제시 원복: 이 파일과 UdpSenderService의 GpsIntervalMonitor 호출부 제거
 */
object GpsIntervalMonitor {
        private const val GAP_LOG_MS = 1_500L

    private var listener: LocationListener? = null
    private var handler: Handler? = null
    private var ctx: Context? = null

    private var lastArriveMs = 0L
    private var lastFixNs = 0L
    private var count = 0
    private var sumGapMs = 0L
    private var maxGapMs = 0L
    private var over1500 = 0
    private var maxAgeMs = 0L
    private var sumAgeMs = 0L
    private var lastSpeedKmh = -1

    private var tickCount = 0

    // 5초마다: 앱 화면이 보일 때만 GPS를 구독(안 보이면 배터리 위해 해제), 3번(15초)에 한 번 요약
    private val tick = object : Runnable {
        override fun run() {
            val visible = MainThreadWatchdog.isAppVisible()
            if (visible && listener == null) subscribe()
            if (!visible && listener != null) unsubscribe()
            tickCount++
            if (tickCount % 3 == 0) report()
            handler?.postDelayed(this, 5_000L)
        }
    }

    fun start(context: Context) {
        if (handler != null) return
        ctx = context.applicationContext
        handler = Handler(Looper.getMainLooper())
        handler?.post(tick)
    }

    fun stop() {
        unsubscribe()
        handler?.removeCallbacks(tick)
        handler = null
        ctx = null
    }

    private fun subscribe() {
        val c = ctx ?: return
        if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        try {
            val lm = c.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val l = object : LocationListener {
                override fun onLocationChanged(location: Location) { onFix(location) }
                @Deprecated("old") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            clear()
            lastArriveMs = 0L
            lastFixNs = 0L
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, l, Looper.getMainLooper())
            listener = l
        } catch (e: Exception) {
            NavLogger.e(c, "[GPS간격] 시작 실패: ${e.message}")
        }
    }

    private fun unsubscribe() {
        val c = ctx ?: return
        listener?.let { try { (c.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) } catch (_: Exception) {} }
        listener = null
    }

    private fun clear() {
        count = 0; sumGapMs = 0; maxGapMs = 0; over1500 = 0; maxAgeMs = 0; sumAgeMs = 0
    }

    private fun onFix(loc: Location) {
        val c = ctx ?: return
        val nowMs = SystemClock.elapsedRealtime()
        val ageMs = ((SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L).coerceAtLeast(0L)
        val fixGapMs = if (lastFixNs != 0L) (loc.elapsedRealtimeNanos - lastFixNs) / 1_000_000L else 0L
        if (lastArriveMs != 0L) {
            val gap = nowMs - lastArriveMs
            count++
            sumGapMs += gap
            if (gap > maxGapMs) maxGapMs = gap
            if (gap > GAP_LOG_MS) {
                over1500++
                NavLogger.d(c, "[GPS간격] ${"%.1f".format(gap / 1000.0)}초 비었다가 도착 (위치 시각 차이=${fixGapMs}ms, 도착 때 나이=${ageMs}ms, 속도=${if (loc.hasSpeed()) (loc.speed * 3.6f).toInt() else -1}km/h)")
            }
        }
        lastArriveMs = nowMs
        lastFixNs = loc.elapsedRealtimeNanos
        if (ageMs > maxAgeMs) maxAgeMs = ageMs
        sumAgeMs += ageMs
        if (loc.hasSpeed()) lastSpeedKmh = (loc.speed * 3.6f).toInt()
    }

    private fun report() {
        val c = ctx ?: return
        if (count == 0) {
            // 최근 1분 안에 위치를 받은 적이 있는데 15초째 하나도 없을 때만 남김(실내 대기 중 로그 폭주 방지)
            if (lastArriveMs != 0L && SystemClock.elapsedRealtime() - lastArriveMs < 60_000L) {
                NavLogger.d(c, "[GPS간격진단] 15초: 도착=0회 (마지막 위치가 ${(SystemClock.elapsedRealtime() - lastArriveMs) / 1000}초 전)")
            }
            return
        }
        NavLogger.d(
            c,
            "[GPS간격진단] 15초: 도착=${count + 1}회 평균간격=${sumGapMs / count}ms 최대간격=${maxGapMs}ms 1.5초초과=${over1500} | " +
                "도착때 나이 평균=${sumAgeMs / (count + 1)}ms 최대=${maxAgeMs}ms | 마지막속도=${lastSpeedKmh}km/h"
        )
        clear()
    }
}
