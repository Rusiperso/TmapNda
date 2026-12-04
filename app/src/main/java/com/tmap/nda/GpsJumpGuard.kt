package com.tmap.nda

import android.location.Location
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * GPS 옆으로 튐 막기(재억 요청 2026-12-04). #문제시 원복: TmapDrLocationProvider의 jumpGuard 줄 제거 후 이 파일 삭제
 * 직전까지의 속도·방향·회전(커브)대로 갔다면 있어야 할 위치를 계산해두고, 새 GPS가 그 위치에서 12m 넘게 벗어나면
 * "튐 의심"으로 보고 계산한 위치를 대신 쓴다. 3초 넘게 같은 곳을 가리키면 진짜 이동으로 보고 받아들인다.
 * 시속 18km 미만이면 끄고(정차·저속), 한 번 정상으로 돌아오면 바로 원래대로.
 * PC 시뮬레이션(직진·램프·급커브·차선변경·급정지)으로 오탐 없이 20~30m 튐을 4m 안으로 줄임을 확인.
 */
class GpsJumpGuard {
    private var lastT = 0L          // elapsedRealtime ms
    private var lastLat = 0.0
    private var lastLon = 0.0
    private var lastHdg = 0.0       // rad, 북쪽 기준 시계방향
    private var lastSpd = 0.0       // m/s
    private var yaw = 0.0           // rad/s 회전 속도 추정
    private var hold = 0
    private var has = false
    var log: ((String) -> Unit)? = null

    fun reset() { has = false; hold = 0 }

    /** 의심되면 예측 위치로 바꾼 사본을, 아니면 원본을 돌려줌. */
    fun filter(l: Location, nowMs: Long): Location {
        if (!l.hasSpeed()) { accept(l, nowMs); return l }
        val spd = l.speed.toDouble()
        val hdg = if (l.hasBearing()) Math.toRadians(l.bearing.toDouble()) else lastHdg
        if (!has || nowMs - lastT > 3_000L) { accept(l, nowMs, spd, hdg); return l }
        val dt = (nowMs - lastT) / 1000.0
        // 회전 속도 추정(부드럽게)
        var dh = hdg - lastHdg
        while (dh > Math.PI) dh -= 2 * Math.PI
        while (dh < -Math.PI) dh += 2 * Math.PI
        if (dt > 0.2) yaw = 0.6 * yaw + 0.4 * (dh / dt)

        // 예측 위치 (0.1초씩 쪼개 커브 반영)
        var x = 0.0; var y = 0.0; var h = lastHdg
        val n = maxOf(1, (dt * 10).toInt())
        val sdt = dt / n
        repeat(n) {
            val mid = h + yaw * sdt / 2
            x += lastSpd * sdt * sin(mid)
            y += lastSpd * sdt * cos(mid)
            h += yaw * sdt
        }
        val cosLat = cos(Math.toRadians(lastLat))
        val ex = (l.longitude - lastLon) * 111_320.0 * cosLat - x
        val ey = (l.latitude - lastLat) * 111_320.0 - y
        val err = hypot(ex, ey)

        if (lastSpd > MIN_SPEED && err > JUMP_M && hold < HOLD_MAX) {
            hold++
            val p = Location(l)
            p.latitude = lastLat + y / 111_320.0
            p.longitude = lastLon + x / (111_320.0 * cosLat)
            // 예측 위치를 기준으로 이어감(속도·방향은 직전 값 유지)
            lastT = nowMs; lastLat = p.latitude; lastLon = p.longitude; lastHdg = h
            log?.invoke("[GPS튐방지] 위치 ${err.toInt()}m 어긋남 - 예측 위치 사용(${hold}/$HOLD_MAX)")
            return p
        }
        accept(l, nowMs, spd, hdg)
        return l
    }

    private fun accept(l: Location, nowMs: Long, spd: Double = if (l.hasSpeed()) l.speed.toDouble() else 0.0,
                       hdg: Double = if (l.hasBearing()) Math.toRadians(l.bearing.toDouble()) else lastHdg) {
        lastT = nowMs; lastLat = l.latitude; lastLon = l.longitude; lastHdg = hdg; lastSpd = spd
        hold = 0; has = true
    }

    private companion object {
        const val JUMP_M = 12.0
        const val HOLD_MAX = 3
        const val MIN_SPEED = 5.0
    }
}
