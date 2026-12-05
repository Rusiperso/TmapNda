package com.tmap.nda

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.kakaomobility.knsdk.KNRoutePriority
import com.kakaomobility.knsdk.KNSDK
import com.kakaomobility.knsdk.common.objects.KNPOI
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_RouteGuideDelegate
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_VoiceGuideDelegate
import com.kakaomobility.knsdk.guidance.knguidance.routeguide.KNGuide_Route
import com.kakaomobility.knsdk.guidance.knguidance.voiceguide.KNGuide_Voice
import com.tmap.nda.naver.NaverNavigator

/**
 * 네이버 길안내 중에 카카오 안내를 "소리·화면 없이" 뒤에서 같이 돌려서 차선 정보만 빌려온다.
 *
 * - 같은 목적지로 카카오 경로를 따로 받아 안내를 시작하고, 위치는 네이버 쪽 GPS를 그대로 넘겨준다.
 * - 카카오 음성은 전부 막는다(shouldPlayVoiceGuide=false). 콤마/HUD로 가는 값(KakaoRouteDataRepository)은 건드리지 않는다.
 * - 항상 띄우지 않고, "다음 안내까지 500m 이내 + 카카오가 가리키는 방향이 좌/우회전·유턴·램프(진출입)" 일 때만
 *   LaneSignalRepository.assistShow = true 로 켜서 네이버 화면에 차선 막대를 보여준다.
 * - 카카오 길과 네이버 길이 다를 수 있으니 이 차선은 참고용이다(같은 목적지·추천경로 기준).
 */
object NaverKakaoLaneAssist {
    private const val SHOW_DIST_M = 500

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var gen = 0

    private var gpsMethod: java.lang.reflect.Method? = null
    private var lastFedAt = 0L

    private val EVENT_CODES = setOf(
        "KNRGCode_LeftTurn", "KNRGCode_UnprotectedLeftTurn", "KNRGCode_RightTurn", "KNRGCode_UTurn",
        "KNRGCode_LeftDirection", "KNRGCode_RightDirection",
        "KNRGCode_LeftOutHighway", "KNRGCode_RightOutHighway", "KNRGCode_OutHighway",
        "KNRGCode_LeftOutCityway", "KNRGCode_RightOutCityway", "KNRGCode_OutCityway",
        "KNRGCode_ChangeLeftHighway", "KNRGCode_ChangeRightHighway",
        "KNRGCode_LeftInHighway", "KNRGCode_RightInHighway"
    )

    fun isEnabled(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        return p.getBoolean("naver_kakao_lane_enabled", true) &&
            !p.getString("kakao_native_app_key", "").isNullOrBlank()
    }

    fun start(ctx: Context, destLat: Double, destLon: Double, destName: String) {
        val app = ctx.applicationContext as? Application ?: return
        if (!isEnabled(app)) return
        stop(app)
        val myGen = ++gen
        running = true
        val key = app.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
            .getString("kakao_native_app_key", "").orEmpty().trim()
        KakaoSdkState.ensureInitialized(app, key) { ok, msg ->
            if (myGen != gen || !running) return@ensureInitialized
            if (!ok) { NavLogger.e(app, "[네이버차선] 카카오 초기화 실패: $msg"); return@ensureInitialized }
            try { KNSDK.handleWillEnterForeground(); KNSDK.handleDidBecomeActive() } catch (_: Exception) {}
            requestTrip(app, myGen, destLat, destLon, destName, 0)
        }
    }

    private fun requestTrip(app: Application, myGen: Int, destLat: Double, destLon: Double, destName: String, tries: Int) {
        if (myGen != gen || !running) return
        val fix = NaverNavigator.lastLocation
        if (fix == null) {
            if (tries < 20) main.postDelayed({ requestTrip(app, myGen, destLat, destLon, destName, tries + 1) }, 1000L)
            return
        }
        try {
            val s = KNSDK.convertWGS84ToKATEC(fix.longitude, fix.latitude)
            val g = KNSDK.convertWGS84ToKATEC(destLon, destLat)
            val start = KNPOI("현 위치", s.x.toInt(), s.y.toInt(), "")
            val goal = KNPOI(destName, g.x.toInt(), g.y.toInt(), "")
            KakaoUsage.countCall(app)
            KNSDK.makeTripWithStart(start, goal, null) { error, trip ->
                main.post {
                    if (myGen != gen || !running) return@post
                    if (error != null || trip == null) {
                        NavLogger.e(app, "[네이버차선] 카카오 경로요청 실패: ${error?.msg}")
                        return@post
                    }
                    try {
                        trip.setRouteConfig(CarFuelSettings.buildRouteConfiguration(app))
                        val guidance = KNSDK.sharedGuidance()
                        if (guidance == null) { NavLogger.e(app, "[네이버차선] sharedGuidance null"); return@post }
                        guidance.routeGuideDelegate = routeDelegate
                        guidance.voiceGuideDelegate = voiceDelegate
                        guidance.startWithTrip(trip, KNRoutePriority.KNRoutePriority_Recommand, 0)
                        NavLogger.d(app, "[네이버차선] 카카오 뒤 안내 시작(차선 전용, 소리 없음)")
                        feedGps(app, myGen)
                    } catch (e: Exception) {
                        NavLogger.e(app, "[네이버차선] 시작 예외: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            NavLogger.e(app, "[네이버차선] 경로요청 예외: ${e.message}")
        }
    }

    // 네이버가 받은 GPS를 카카오 SDK에 매초 넘겨준다(카카오는 위치를 스스로 안 받음).
    private fun feedGps(app: Application, myGen: Int) {
        if (myGen != gen || !running) return
        try {
            val loc = NaverNavigator.lastLocation
            val gm = KNSDK.sharedGpsManager()
            if (loc != null && gm != null && loc.time != lastFedAt) {
                lastFedAt = loc.time
                if (gpsMethod == null) gpsMethod = gm.javaClass.getMethod("onLocationChanged", android.location.Location::class.java)
                gpsMethod?.invoke(gm, loc)
            }
        } catch (e: Exception) {
            NavLogger.dThrottled(app, "naver_lane_gps", 10000L, "[네이버차선] GPS 전달 예외: ${e.message}")
        }
        main.postDelayed({ feedGps(app, myGen) }, 1000L)
    }

    fun stop(ctx: Context) {
        if (!running) return
        running = false
        gen++
        main.removeCallbacksAndMessages(null)
        try { KNSDK.sharedGuidance()?.stop() } catch (_: Exception) {}
        clearShow()
    }

    private fun clearShow() {
        LaneSignalRepository.assistShow = false
        LaneSignalRepository.kakaoLane = null
        main.post { LaneSignalRepository.notifyChanged() }
    }

    private fun getter(o: Any?, name: String): Any? = try {
        o?.javaClass?.methods?.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }?.invoke(o)
    } catch (_: Exception) { null }

    private val routeDelegate = object : KNGuidance_RouteGuideDelegate {
        override fun guidanceDidUpdateRouteGuide(guidance: KNGuidance, routeGuide: KNGuide_Route) {
            try {
                val cur = getter(routeGuide, "getCurDirection")
                val code = getter(cur, "getRgCode")?.toString()
                val dist = (getter(cur, "getDist") as? Number)?.toInt() ?: Int.MAX_VALUE
                val lane = routeGuide.lane
                val show = lane != null && code != null && code in EVENT_CODES && dist <= SHOW_DIST_M
                LaneSignalRepository.kakaoLane = if (show) lane else null
                LaneSignalRepository.assistShow = show
                LaneSignalRepository.lastUpdateTime = System.currentTimeMillis()
                LaneSignalRepository.source = "kakao"
                main.post { LaneSignalRepository.notifyChanged() }
            } catch (_: Exception) { }
        }
    }

    // 뒤에서 도는 카카오 안내는 소리를 절대 내지 않는다.
    private val voiceDelegate = object : KNGuidance_VoiceGuideDelegate {
        override fun shouldPlayVoiceGuide(guidance: KNGuidance, voiceGuide: KNGuide_Voice, voiceData: MutableList<ByteArray>): Boolean = false
        override fun willPlayVoiceGuide(guidance: KNGuidance, voiceGuide: KNGuide_Voice) {}
        override fun didFinishPlayVoiceGuide(guidance: KNGuidance, voiceGuide: KNGuide_Voice) {}
    }
}
