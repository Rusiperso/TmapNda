package com.tmap.nda

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

/**
 * 전기차 충전기 정보(위치·용량·상태) 읽기.
 *
 * 2026-12-02 변경: 예전엔 각자 발급받은 공공데이터 키로 환경공단 API를 전국 첫 9999건(전국은
 * 53만 대)만 받아서 내 동네 충전기가 거의 빠졌음. 지금은 집 태블릿이 전국을 끝까지 받아
 * 0.2도 격자 파일로 쪼개 깃허브 ev-data 가지에 올려두고(약 10분마다 상태 갱신), 앱은 내 위치
 * 주변 격자만 읽어서 15km 이내로 거름. 키가 필요 없음. 격자 파일 형식:
 * {"t":시각,"s":[[충전소id,이름,위도,경도,운영기관,이용시간,[[충전기id,타입,kW,상태],...]],...]}
 * 만든 쪽 코드는 tools/ev/ev_fetch.py. #문제시 원복
 */
object EvChargerHelper {
    data class ChargerStation(
        val name: String,
        val chargerType: String,
        val outputKw: Double?,
        val statusText: String,
        val distanceMeters: Double,
        val lat: Double,
        val lon: Double
    )

    private const val TILE_DEG = 0.2
    private const val RADIUS_M = 15000.0
    private const val BASE_URL = "https://raw.githubusercontent.com/Rusiperso/RusiWay/ev-data/"
    private const val CACHE_MS = 5 * 60 * 1000L

    // 같은 격자를 5분 안에 다시 열면 다시 받지 않음(한 격자가 최대 1~2MB라 데이터 아낌).
    private class CachedTile(val atMs: Long, val body: String)
    private val tileCache = ConcurrentHashMap<String, CachedTile>()

    fun fetchNearby(
        context: Context,
        httpClient: OkHttpClient,
        lat: Double,
        lon: Double,
        onResult: (List<ChargerStation>) -> Unit
    ) {
        // 15km 반경이 걸치는 격자 번호 범위(경도 1도 길이는 위도에 따라 줄어듦)
        val dLat = RADIUS_M / 111320.0
        val dLon = RADIUS_M / (111320.0 * cos(Math.toRadians(lat)))
        val ixMin = floor((lon - dLon) / TILE_DEG).toInt()
        val ixMax = floor((lon + dLon) / TILE_DEG).toInt()
        val iyMin = floor((lat - dLat) / TILE_DEG).toInt()
        val iyMax = floor((lat + dLat) / TILE_DEG).toInt()
        val names = ArrayList<String>()
        for (ix in ixMin..ixMax) for (iy in iyMin..iyMax) names.add("${ix}_$iy")
        NavLogger.d(context, "[전기차충전소] 격자 ${names.size}개 요청 lat=$lat lon=$lon")

        val bodies = ConcurrentHashMap<String, String>()
        val failed = AtomicInteger(0)
        val remaining = AtomicInteger(names.size)

        fun finish() {
            if (remaining.decrementAndGet() != 0) return
            val stations = ArrayList<ChargerStation>()
            var stationCount = 0
            for ((name, body) in bodies) {
                try {
                    val arr = JSONObject(body).getJSONArray("s")
                    for (i in 0 until arr.length()) {
                        val s = arr.getJSONArray(i)
                        val slat = s.getDouble(2)
                        val slon = s.getDouble(3)
                        val dist = haversineMeters(lat, lon, slat, slon)
                        if (dist > RADIUS_M) continue
                        stationCount++
                        val chargers = s.getJSONArray(6)
                        for (j in 0 until chargers.length()) {
                            val c = chargers.getJSONArray(j)
                            stations.add(
                                ChargerStation(
                                    name = s.getString(1),
                                    chargerType = c.optString(1, ""),
                                    outputKw = if (c.isNull(2)) null else c.optDouble(2).takeIf { !it.isNaN() },
                                    statusText = when (c.optString(3, "")) {
                                        "2" -> "충전대기"
                                        "3" -> "충전중"
                                        "1" -> "통신이상"
                                        "4", "5" -> "운영중지"
                                        else -> "상태 미확인"
                                    },
                                    distanceMeters = dist,
                                    lat = slat,
                                    lon = slon
                                )
                            )
                        }
                    }
                } catch (e: Exception) {
                    failed.incrementAndGet()
                    tileCache.remove(name)
                    NavLogger.e(context, "[전기차충전소] 격자 $name 파싱 실패: ${e.message}")
                }
            }
            stations.sortBy { it.distanceMeters }
            NavLogger.d(context, "[전기차충전소] 격자 ${bodies.size}/${names.size}개 읽음(실패 ${failed.get()}) → 15km 이내 충전소 ${stationCount}곳, 충전기 ${stations.size}대")
            onResult(stations)
        }

        val now = System.currentTimeMillis()
        for (name in names) {
            val cached = tileCache[name]
            if (cached != null && now - cached.atMs < CACHE_MS) {
                bodies[name] = cached.body
                finish()
                continue
            }
            val request = Request.Builder().url("$BASE_URL$name.json").build()
            httpClient.newCall(request).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    failed.incrementAndGet()
                    NavLogger.e(context, "[전기차충전소] 격자 $name 요청 실패: ${e.message}")
                    finish()
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.use {
                        if (it.code == 404) {
                            // 충전소가 하나도 없는 격자(바다 등)는 파일이 없음 - 정상
                        } else if (!it.isSuccessful) {
                            failed.incrementAndGet()
                            NavLogger.e(context, "[전기차충전소] 격자 $name 실패 code=${it.code}")
                        } else {
                            val body = it.body?.string()
                            if (body != null) {
                                tileCache[name] = CachedTile(System.currentTimeMillis(), body)
                                bodies[name] = body
                            }
                        }
                    }
                    finish()
                }
            })
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return r * 2 * atan2(sqrt(a), sqrt(1 - a))
    }
}
