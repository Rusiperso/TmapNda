package com.tmap.nda

/**
 * GPS가 끊겨 추측주행 중인지(티맵·카카오 공통) 알려주는 표시판. 재억 요청(2026-12-08).
 * 터널·지하차도에서는 도로 정보가 새로 안 들어오는 게 정상이라, 제한속도를 "정보 없음(0)"으로 지우지 않게 하는 데 씀.
 * #문제시 원복: UdpSenderService의 holdLimit() 호출부 제거 후 이 파일 삭제
 */
object GpsLossState {
    @Volatile var tmapDr = false
    @Volatile var kakaoDr = false
    @Volatile private var lastEndAt = 0L
    private var wasActive = false

    /** 추측주행 중이거나 막 끝난 직후(GPS 복귀 후 도로 정보 확정까지 시간 필요)면 true */
    fun holdLimit(): Boolean {
        val now = System.currentTimeMillis()
        val act = tmapDr || kakaoDr
        if (act) { wasActive = true; return true }
        if (wasActive) { wasActive = false; lastEndAt = now }
        return now - lastEndAt < GRACE_MS
    }

    private const val GRACE_MS = 10_000L
}
