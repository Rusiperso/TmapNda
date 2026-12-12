package com.tmap.nda

import android.content.Context
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 뮤즈: 기존 음성 명령이 못 알아들은 말을 무료 AI(Groq)에게 보내 "어떤 기능인지" 고르게 함.
 * AI는 정해진 기능 목록에서 고르기만 하고, 실제 실행은 기존 음성 명령 코드가 그대로 함.
 * 키는 사용자가 설정 화면에 직접 넣음(muse_api_key). 키가 없거나 실패하면 null을 돌려줘 기존 방식으로 처리됨.
 */
object MuseAssistant {
    private const val PREF = "TmapNdaPrefs"
    const val KEY_PREF = "muse_api_key"
    private val MODELS = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b")

    private val client by lazy {
        OkHttpClient.Builder()
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    fun apiKey(context: Context): String =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_PREF, "")?.trim().orEmpty()

    fun isEnabled(context: Context) = apiKey(context).isNotEmpty()

    private fun systemPrompt(favoriteNames: List<String>, settingNames: List<String>): String = """
너는 자동차 내비 앱의 음성 명령 해석기야. 사용자가 한 말이 아래 기능 중 무엇인지 골라서 JSON 한 줄로만 답해.
형식: {"action":"기능이름","args":{}}
기능 목록:
- navigate_favorite: 즐겨찾기(집/회사/번호)로 길안내 시작. args: name
- navigate_place: 장소를 검색해서 길안내. args: query
- search_nearby: 주변 검색(주유소, 충전소, 맛집 등). args: query, sort(nearest|cheapest|none)
- stop_guidance: 길안내 종료
- remaining: 남은 거리/시간/도착시간 알려주기
- mute: 안내 음성 음소거. args: on(true/false)
- volume: 볼륨. args: dir(up|down|max)
- media: 음악 제어. args: cmd(next|prev|pause|play)
- map_mode: 지도 밝기 모드. args: mode(auto|day|night)
- setting: 설정 켜고 끄기. args: name(아래 설정 이름 중 하나), on(true/false)
- weather: 날씨 알려주기
- time: 현재 시간 알려주기
- timer: 타이머/알람. args: minutes(숫자)
- memo: 메모. args: cmd(save|read|delete), text
- car_location: 내 차 주차 위치 알려주기
- web_search: 인터넷/유튜브 검색. args: site(youtube|naver|google), query
- none: 위 기능에 해당 없음 또는 알아듣지 못함
설정 이름: ${settingNames.joinToString(", ")}
사용자 즐겨찾기 이름: ${if (favoriteNames.isEmpty()) "(없음)" else favoriteNames.joinToString(", ")}
목록에 없는 말이면 action을 none으로 해. 설명은 쓰지 마.
""".trimIndent()

    /** 말한 글자를 해석해서 기존 음성 명령 코드가 알아듣는 문장으로 바꿔 돌려줌. 실패/해당없음이면 null. */
    fun interpret(
        context: Context,
        spoken: String,
        favoriteNames: List<String>,
        settingNames: List<String>,
        onResult: (String?) -> Unit
    ) {
        val key = apiKey(context)
        if (key.isEmpty()) { onResult(null); return }
        tryModel(context, key, 0, spoken, systemPrompt(favoriteNames, settingNames), onResult)
    }

    private fun tryModel(
        context: Context, key: String, idx: Int, spoken: String, system: String, onResult: (String?) -> Unit
    ) {
        if (idx >= MODELS.size) { onResult(null); return }
        val body = JSONObject().apply {
            put("model", MODELS[idx])
            put("temperature", 0)
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", org.json.JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", system))
                put(JSONObject().put("role", "user").put("content", spoken))
            })
        }.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("https://api.groq.com/openai/v1/chat/completions")
            .header("Authorization", "Bearer $key")
            .header("User-Agent", "RusiWay-Muse/1.0")
            .post(body)
            .build()
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                NavLogger.e(context, "[뮤즈] 실패(${MODELS[idx]}): ${e.message}")
                tryModel(context, key, idx + 1, spoken, system, onResult)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    val text = r.body?.string().orEmpty()
                    if (!r.isSuccessful) {
                        // 429(한도 초과) 등은 다음 모델로 넘어감
                        NavLogger.e(context, "[뮤즈] 오류 ${r.code}(${MODELS[idx]})")
                        tryModel(context, key, idx + 1, spoken, system, onResult)
                        return
                    }
                    val phrase = try {
                        val content = JSONObject(text).getJSONArray("choices")
                            .getJSONObject(0).getJSONObject("message").getString("content")
                        toPhrase(JSONObject(content))
                    } catch (e: Exception) {
                        NavLogger.e(context, "[뮤즈] 해석 실패: ${e.message}")
                        null
                    }
                    NavLogger.d(context, "[뮤즈] '$spoken' → ${phrase ?: "해당없음"} (${MODELS[idx]})")
                    onResult(phrase)
                }
            }
        })
    }

    /** AI가 고른 기능을 기존 음성 명령이 알아듣는 문장으로 바꿈. */
    private fun toPhrase(j: JSONObject): String? {
        val a = j.optJSONObject("args") ?: JSONObject()
        fun s(k: String) = a.optString(k, "").trim()
        fun on() = a.optBoolean("on", true)
        return when (j.optString("action")) {
            "navigate_favorite" -> s("name").takeIf { it.isNotEmpty() }?.let { "$it 가자" }
            "navigate_place" -> s("query").takeIf { it.isNotEmpty() }?.let { "$it 가자" }
            "search_nearby" -> s("query").takeIf { it.isNotEmpty() }?.let { q ->
                when (s("sort")) {
                    "cheapest" -> "가장 저렴한 $q 찾아줘"
                    "nearest" -> "가장 가까운 $q 찾아줘"
                    else -> "근처 $q 찾아줘"
                }
            }
            "stop_guidance" -> "안내종료"
            "remaining" -> "도착시간 알려줘"
            "mute" -> if (on()) "음소거 켜줘" else "음소거 해제"
            "volume" -> when (s("dir")) { "down" -> "볼륨내려"; "max" -> "볼륨최대"; else -> "볼륨올려" }
            "media" -> when (s("cmd")) {
                "next" -> "다음곡"; "prev" -> "이전곡"; "pause" -> "일시정지"; else -> "음악 틀어줘"
            }
            "map_mode" -> when (s("mode")) {
                "day" -> "지도밝기 낮 모드"; "auto" -> "지도밝기 자동 모드"; else -> "지도밝기 밤 모드"
            }
            "setting" -> s("name").takeIf { it.isNotEmpty() }?.let { "$it ${if (on()) "켜줘" else "꺼줘"}" }
            "weather" -> "날씨 알려줘"
            "time" -> "지금 몇 시야"
            "timer" -> a.optInt("minutes", 0).takeIf { it > 0 }?.let { "${it}분 뒤에 알려줘" }
            "memo" -> when (s("cmd")) {
                "read" -> "메모 읽어줘"
                "delete" -> "메모 지워줘"
                else -> s("text").takeIf { it.isNotEmpty() }?.let { "메모 $it" }
            }
            "car_location" -> "내차위치"
            "web_search" -> s("query").takeIf { it.isNotEmpty() }?.let { q ->
                when (s("site")) {
                    "youtube" -> "유튜브에서 $q 검색해줘"
                    "naver" -> "네이버에서 $q 검색해줘"
                    else -> "구글에서 $q 검색해줘"
                }
            }
            else -> null
        }
    }
}
