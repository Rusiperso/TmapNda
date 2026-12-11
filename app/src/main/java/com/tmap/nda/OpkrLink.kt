package com.tmap.nda

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * OPKR(openpilotkr, C2) 연결 방식.
 * 2026-12-10 OPKR 소스(selfdrive/navi/navi_app.py)로 확인한 규격:
 *  1) 콤마가 2초마다 폰에 UDP(7705/17705/17706)로 {"ip","Kisa2":"OPKR_C2","port":7712,"IsOnroad"} 를 알림.
 *  2) 폰은 그 알림을 듣고 콤마의 ip:port 로 TCP 직접 연결.
 *  3) 연결 뒤 폰이 한 줄(\n 끝)씩 JSON을 보냄:
 *     {"source":"tmap","navi_state":{"instance_id":문자열,"sequence":증가하는 정수,"active":bool,"foreground":bool,
 *      "foreground_since_elapsed_ms":숫자},"rgdata":{vpPosPointLat/Lon,nPosAngle,nPosSpeed,nSdi*,nRoadLimitSpeed...}}
 * 콤마는 12초간 아무것도 못 받으면 연결을 끊음 -> 0.25초마다 보냄.
 * 감속까지 시키려면 콤마 설정(ExternalDeviceIP)에 폰 IP가 들어 있어야 함(콤마 쪽 규칙).
 */
class OpkrLink(
    private val context: Context,
    private val payloadProvider: () -> String
) {
    private val instanceId = java.util.UUID.randomUUID().toString()
    private val startedAt = SystemClock.elapsedRealtime()
    private val lock = Any()

    @Volatile private var currentKey: String? = null
    @Volatile private var currentSocket: Socket? = null
    @Volatile private var worker: Thread? = null
    @Volatile var connected: Boolean = false
        private set
    private var sequence = 0

    /** 콤마 알림(JSON) 한 개를 처리. 알림이 아니면 false. */
    fun handleAdvert(data: String, srcAddr: String?): Boolean {
        if (!data.contains("\"Kisa2\"")) return false
        try {
            val j = JSONObject(data)
            val port = j.optInt("port", 7712)
            // 알림 안의 ip보다 실제 보낸 주소를 우선(핫스팟/이중 와이파이에서 더 정확)
            val ip = srcAddr?.takeIf { it.isNotBlank() && !it.contains(':') } ?: j.optString("ip", "")
            NavLogger.dThrottled(context, "opkr_advert", 10_000L,
                "[OPKR] 콤마 알림 수신: ip=$ip port=$port 종류=${j.optString("Kisa2")} 주행중=${j.opt("IsOnroad")} (보낸주소=$srcAddr)")
            start(ip, port)
        } catch (e: Exception) {
            NavLogger.dThrottled(context, "opkr_advert_err", 10_000L, "[OPKR] 알림 해석 실패: ${e.message}")
        }
        return true
    }

    private fun start(ip: String, port: Int) {
        if (ip.isBlank() || port !in 1..65535) return
        val key = "$ip:$port"
        synchronized(lock) {
            if (worker?.isAlive == true) {
                if (currentKey == key) return          // 이미 그 콤마와 연결 중
                try { currentSocket?.close() } catch (_: Exception) {}   // 다른 콤마 주소가 오면 옛 연결을 닫고 새로
            }
            currentKey = key
            val t = Thread({ run(ip, port, key) }, "OpkrLink")
            t.isDaemon = true
            worker = t
            t.start()
        }
    }

    fun stop() {
        synchronized(lock) {
            currentKey = null
            try { currentSocket?.close() } catch (_: Exception) {}
        }
    }

    private fun run(ip: String, port: Int, key: String) {
        var sock: Socket? = null
        var frames = 0L
        var lastLog = SystemClock.elapsedRealtime()
        try {
            sock = Socket()
            val local = localAddressFor(ip)
            if (local != null) sock.bind(InetSocketAddress(local, 0))
            sock.tcpNoDelay = true
            sock.keepAlive = true
            sock.connect(InetSocketAddress(ip, port), 2500)
            currentSocket = sock
            connected = true
            OpenpilotStateRepository.opkrConnected = true
            NavLogger.d(context, "[OPKR] 콤마 연결됨: $ip:$port (폰쪽 주소=${local?.hostAddress ?: "기본"})")
            val out = sock.getOutputStream()
            while (currentKey == key && !sock.isClosed) {
                val line = buildFrame() + "\n"
                out.write(line.toByteArray(Charsets.UTF_8))
                out.flush()
                frames++
                val now = SystemClock.elapsedRealtime()
                if (now - lastLog > 10_000L) {
                    lastLog = now
                    NavLogger.d(context, "[OPKR] 전송 중: 지금까지 ${frames}줄 -> $ip:$port")
                }
                Thread.sleep(250)
            }
        } catch (e: InterruptedException) {
            // 종료
        } catch (e: Exception) {
            if (currentKey == key) {
                NavLogger.dThrottled(context, "opkr_conn_err", 5_000L,
                    "[OPKR] 콤마 연결/전송 실패: $ip:$port ${e.javaClass.simpleName} ${e.message} (보낸줄=$frames)")
            }
        } finally {
            connected = false
            OpenpilotStateRepository.opkrConnected = false
            try { sock?.close() } catch (_: Exception) {}
            synchronized(lock) {
                if (currentKey == key) currentKey = null   // 다음 알림(2초 뒤)에 다시 연결 시도
            }
        }
    }

    private fun buildFrame(): String {
        val raw = payloadProvider()
        val src = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        val hasPos = src.has("latitude") && src.has("longitude")
        val rg = JSONObject()
        val keys = src.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            rg.put(k, src.get(k))
        }
        if (hasPos) {
            rg.put("vpPosPointLat", src.optDouble("latitude"))
            rg.put("vpPosPointLon", src.optDouble("longitude"))
            rg.put("nPosAngle", src.optDouble("heading", 0.0).toInt())
            rg.put("nPosSpeed", (src.optDouble("gps_speed", 0.0) * 3.6).toInt())
        }
        val state = JSONObject().apply {
            put("instance_id", instanceId)
            put("sequence", ++sequence)
            put("active", hasPos)
            put("foreground", true)
            put("foreground_since_elapsed_ms", startedAt)
        }
        // 2026-12-11: 카카오/네이버 길안내 중엔 OPKR 쪽에 "네이버"로 알림(콤마 화면에 N 표시). 티맵 안내는 그대로 tmap. #문제시 원복
        val srcName = if (KakaoRouteDataRepository.isFresh(5000L)) "naver-map" else "tmap"
        return JSONObject().apply {
            put("source", srcName)
            put("navi_state", state)
            if (hasPos) put("rgdata", rg)
        }.toString()
    }

    /** 콤마와 같은 대역의 폰 쪽 IPv4 주소(와이파이/핫스팟 어느 쪽이든). 못 찾으면 null(기본 경로 사용). */
    private fun localAddressFor(commaIp: String): InetAddress? {
        try {
            val target = InetAddress.getByName(commaIp) as? Inet4Address ?: return null
            val t = toInt(target)
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address as? Inet4Address ?: continue
                    val prefix = ia.networkPrefixLength.toInt()
                    if (prefix <= 0 || prefix > 32) continue
                    val mask = if (prefix == 32) -1 else (-1 shl (32 - prefix))
                    if ((toInt(a) and mask) == (t and mask)) return a
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun toInt(a: Inet4Address): Int {
        val b = a.address
        return ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
    }
}
