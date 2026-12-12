package com.tmap.nda

import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.car.app.notification.CarAppExtender
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.kakaomobility.knsdk.KNRouteAvoidOption
import com.kakaomobility.knsdk.KNRoutePriority
import com.kakaomobility.knsdk.KNSDK
import com.kakaomobility.knsdk.KNSpeedOverAlertOption
import com.kakaomobility.knsdk.common.objects.KNPOI
import com.kakaomobility.knsdk.common.objects.KNError
import com.kakaomobility.knsdk.common.util.FloatPoint
import com.kakaomobility.knsdk.map.knmaprenderer.objects.KNMapCameraUpdate
import com.kakaomobility.knsdk.map.uicustomsupport.renewal.KNMapMarker
import com.kakaomobility.knsdk.ui.view.KNNaviView
import com.tmap.nda.databinding.ActivityKakaoNaviBinding
import com.tmapmobility.tmap.tmapsdk.ui.util.TmapUISDK
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * v1.0.83: TmapNda 안에서 flKakaoOverlay(FrameLayout)를 visibility/bringToFront/재적용
 * 타이머로 억지로 띄우던 기존 방식을 버리고, 카카오내비 화면 자체를 완전히 분리된
 * 별도 Activity로 만듦(CarrotNavi 앱 실제 동작 코드에서 확인된 패턴을 그대로 따름).
 *
 * 이렇게 하면 "SDK 상태(naviViewGuideState)는 OnRouteGuide로 정상인데 화면은 안 넘어감"
 * 증상의 근본 원인이었던 같은 윈도우 내 View z-order 경쟁/SurfaceView 재생성 타이밍
 * 문제가 원천적으로 사라짐 - startActivity()/finish()는 안드로이드 윈도우 매니저가
 * 직접 보장하는 화면전환이라 우리가 bringToFront()류로 손댈 필요가 없음.
 *
 * MapActivity → (검색 성공) → startActivity(이 Activity, dest_name/lat/lon 담아서)
 * 이 Activity: KNSDK 초기화(이미 됐으면 스킵) → 현재위치 확보 → makeTripWithStart →
 * naviView.initWithGuidance() → 안내 종료/도착/사용자 종료 버튼 시 finish()로 복귀.
 *
 * v1.0.90: KNSDK.sharedGpsManager()는 안드로이드 실시간 GPS를 자동으로 받는 게 아니라,
 * 앱이 LocationManager로 직접 구독해서 매번 gpsManager.onLocationChanged(location)을
 * 리플렉션으로 수동으로 찔러줘야 갱신됨(CarrotNavi 실제 코드에서 확인). 이걸 안 해줘서
 * 경로요청 시점 스냅샷 위치에 계속 멈춰있던 것 - 이 Activity도 LocationListener로
 * 실시간 GPS를 구독해서 매번 KNSDK GPS 매니저에 전달하도록 함.
 */
class KakaoNaviActivity : AppCompatActivity(), LocationListener {

    // v19.3.25: 재억 제보(폴드4 외부화면) - 카카오 SDK가 화면을 태블릿급으로 오판해 UI가
    // 잘려 보이는 문제 대응. 자세한 이유는 CoverScreenConfigFix 주석 참고. #문제시 원복
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(CoverScreenConfigFix.wrapIfDistorted(newBase))
    }

    private lateinit var binding: ActivityKakaoNaviBinding
    private lateinit var naviView: KNNaviView
    private var kakaoGuidanceDelegate: KakaoGuidanceDelegate? = null
    private var exitHookAttached = false
    private var wasTmapMuted = false
    private var kakaoMuted = false
    private var locationManager: LocationManager? = null
    // v14.2: MapActivity와 동일 - 항목을 골라 안내를 시작하려 할 때, 배경으로 돌던
    // 나머지 목록 계산들을 그만두게 하는 세대 카운터(재억 아이디어). #문제시 원복
    private var etaQueueGeneration = 0
    // v19.3.72: 신규기능(경로 선택 팝업에 목적지 핀 표시, 재억 요청 2026-09-18) - 지금
    // 찍혀있는 목적지 핀을 기억해뒀다가 팝업이 닫힐 때 지우기 위한 참조.
    private var destinationPinMarker: KNMapMarker? = null
    // v19.3.78: 재억 실기기 제보 - 경로선택 카드가 떠있는 상태(완료/취소 전)에서 경유지 등
    // 다른 목적지를 또 고르면, showRouteChoicePanel()이 매번 새 카드를 만들어서 root에
    // 추가만 하고 이전 카드는 안 지워서 두 카드가 겹쳐 보였음. 지금 떠있는 카드를 기억해두고,
    // 새 카드를 띄우기 전에 먼저 이전 카드를 지우도록 함. #문제시 원복
    private var activeRouteChoicePanel: View? = null
    // v19.3.78: 이전 카드를 지울 때, 그 카드의 자동시작 카운트다운도 같이 멈춰야 함.
    // 안 멈추면 카드는 지워졌는데 타이머만 뒤에서 계속 돌다가, 시간이 다 되면 이미 지운
    // (엉뚱한) 예전 목적지로 안내가 시작돼버림. #문제시 원복
    private var activeRouteChoicePanelCancel: (() -> Unit)? = null
    // v19.3.72: 재억이 준 CarrotNavi 2.2.0 원본 소스(KakaoMapActivity.kt)에서 확인한 정석
    // 방식 - 경로 미리보기 중엔 지도 모드를 Top(진북고정 2D)으로 바꿔서 자동 추적을 잠깐
    // 멈추고, 끝나면 원래 모드로 되돌림. 이전에 썼던 "위치 갱신 자체를 끊는" 방식보다
    // 이게 원본이 검증한 진짜 방법. #문제시 원복
    private var savedMapViewMode: com.kakaomobility.knsdk.ui.component.MapViewCameraMode? = null
    // v19.3.72: 화면이 방금 막 열려서 아직 안내를 시작한 적 없는 첫 목적지 확정
    // 단계인지 표시. 경로선택 카드에서 "취소"를 눌렀을 때 티맵으로 돌아갈지
    // (finish) 판단하는 데 씀 - 이미 안내 중이던 걸 바꾸려다 취소한 경우는 false로
    // 유지되어 기존 안내가 그대로 이어짐. #문제시 원복
    private var isFirstTimeDestinationChoice = false
    private val originalTopMargins = mutableMapOf<Int, Int>()
    private val originalBottomMargins = mutableMapOf<Int, Int>()

    // v19.3.32: 설정 백업 파일을 골라오는 표준 파일 선택기(MapActivity와 동일). #문제시 원복
    private val restoreBackupLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val ok = SettingsBackup.restoreFromUri(this, uri)
            Toast.makeText(
                this,
                if (ok) "설정을 복원했습니다. 앱을 다시 시작해주세요." else "복원 실패 - 올바른 백업 파일인지 확인해주세요.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun applyTopPanelExpansion(view: View?, expandedHeight: Int) {
        if (view == null) return
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val originalMargin = originalTopMargins.getOrPut(view.id) { params.topMargin }
        val targetMargin = originalMargin + expandedHeight
        if (params.topMargin == targetMargin) return

        params.topMargin = targetMargin
        view.layoutParams = params
    }

    // v4.10: 지도(naviView)는 바가 baseline 높이일 때도 마진이 0이면 카카오 자체 UI
    // 요소(도로번호/속도 표지 등)가 바 바로 밑에 딱 붙어서 가려짐(사용자 지적: "66
    // 서울톨골 표지가 살짝 짤린다"). applyTopPanelExpansion은 baseline보다 "더 커진
    // 만큼"만 밀어내서 baseline 상태에서 마진이 0이 되는 게 원인 - 이 함수는 바의
    // 실제 전체 높이만큼 정확히 밀어내서 gap도 안 남고 겹침도 안 생기게 함. #문제시 원복
    private fun applyExactTopOffset(view: View?, panelHeight: Int) {
        if (view == null) return
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (params.topMargin == panelHeight) return
        params.topMargin = panelHeight
        view.layoutParams = params
    }

    // v19.3.30: 재억 요청(Tmap 화면과 동일) - 상단바를 화면 아래로 내려서 확정하면 지도가
    // 그만큼 위로 올라와서 자리를 맞바꿔야 함. 상단바가 화면 위/아래 어느 가장자리에
    // 붙어있는지(PanelDragHelper.currentSnapEdge)에 따라 naviView 위/아래 여백을 다시 계산. #문제시 원복
    // v19.3.59: Tmap 화면과 동일 - 상단바가 반투명 유리로 바뀌면서, 지도를 상단바 높이
    // 전체만큼 밀어내면 바 밑에 지도가 없어 반투명이 안 보임. 바 기본 높이(baseHeight)만큼은
    // 지도를 그대로 두고, 그보다 "더 커진 만큼(expandedHeight)"만 밀어냄. #문제시 원복
    private fun applyMapOffsetForBarPosition() {
        val panel = binding.llLeftHudPanel ?: return
        val panelHeight = panel.height
        if (panelHeight <= 0) return
        val baseHeight = binding.llTopBarRow.minimumHeight
        val expandedHeight = (panelHeight - baseHeight).coerceAtLeast(0)
        val naviViewRef = naviView
        val params = naviViewRef.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val originalTop = originalTopMargins.getOrPut(naviViewRef.id) { 0 }
        val originalBottom = originalBottomMargins.getOrPut(naviViewRef.id) { params.bottomMargin }
        when (PanelDragHelper.currentSnapEdge(panel)) {
            PanelDragHelper.SnapEdge.TOP -> {
                params.topMargin = originalTop + expandedHeight
                params.bottomMargin = originalBottom
            }
            PanelDragHelper.SnapEdge.BOTTOM -> {
                params.topMargin = originalTop
                params.bottomMargin = originalBottom + expandedHeight
            }
            PanelDragHelper.SnapEdge.OTHER -> {
                params.topMargin = originalTop
                params.bottomMargin = originalBottom
            }
        }
        naviViewRef.layoutParams = params
    }

    // v19.3.37: Tmap 화면과 동일 - 상단바가 GONE이면 panelHeight가 0이 돼서
    // applyMapOffsetForBarPosition()이 아무것도 안 하고 리턴해버리므로, 숨길 때는
    // 이 함수가 직접 naviView 여백을 원래대로 되돌림. #문제시 원복
    private fun isTopPanelHidden(): Boolean =
        getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean("top_panel_hidden", false)

    private fun setTopPanelHidden(hidden: Boolean) {
        getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).edit()
            .putBoolean("top_panel_hidden", hidden).apply()
        binding.llLeftHudPanel.visibility = if (hidden) View.GONE else View.VISIBLE
        // v19.3.40: Tmap 화면과 동일 - 화살표 대신 "숨김"/"표시" 글자로 명확하게 표시. #문제시 원복
        binding.btnToggleTopPanel?.text = if (hidden) "표시" else "숨김"
        if (hidden) {
            val naviViewRef = naviView
            val params = naviViewRef.layoutParams as? ViewGroup.MarginLayoutParams
            if (params != null) {
                val originalTop = originalTopMargins.getOrPut(naviViewRef.id) { 0 }
                val originalBottom = originalBottomMargins.getOrPut(naviViewRef.id) { params.bottomMargin }
                params.topMargin = originalTop
                params.bottomMargin = originalBottom
                naviViewRef.layoutParams = params
            }
        } else {
            applyMapOffsetForBarPosition()
        }
    }

    /** 상단 HUD 자동 확장 시 카카오 지도·플로팅 UI도 같은 만큼 아래로 이동한다. */
    private fun installTopPanelAutoOffset() {
        binding.llLeftHudPanel.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val panelHeight = bottom - top
            val baseHeight = binding.llTopBarRow.minimumHeight
            val expandedHeight = (panelHeight - baseHeight).coerceAtLeast(0)

            // v19.3.33: Tmap 화면과 동일 - 바 안의 글자만 바뀌어도 이 리스너가 불리면서 바 위치와
            // 상관없이 지도 위쪽을 바 높이만큼 다시 밀어내, 바를 아래로 내려도 위에 여백이
            // 남았음. 바 위치를 보고 계산하는 함수로 통일. #문제시 원복
            applyMapOffsetForBarPosition()
            applyTopPanelExpansion(binding.svSecondaryPanel, expandedHeight)
            // v19.3.36: Tmap 화면과 동일 - 상단바가 맨 아래에 붙어있을 때 바 높이가 커지면
            // 아래쪽(검색창/메뉴 등)이 화면 밖으로 밀려 안 보이는 문제 방지. #문제시 원복
            val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            PanelDragHelper.reclampBottomEdgeIfNeeded(this, binding.llLeftHudPanel, "llLeftHudPanel", isLandscape)
        }
    }

    // v1.7: 검색 버튼 짧게=음성, 길게=텍스트 - Tmap 화면과 동일하게 맞춤(사용자 지적 1번). #문제시 원복
    private val voiceSearchLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) voiceAssistant.cancelAnswer()
        if (result.resultCode == RESULT_OK) {
            val spokenList = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.map { it.trim() }?.filter { it.isNotEmpty() }
            if (!spokenList.isNullOrEmpty()) {
                NavLogger.d(this, "음성검색 결과: ${spokenList.first()}")
                voiceAssistant.handleAlternatives(spokenList)
            } else {
                Toast.makeText(this, "음성 인식 결과가 없습니다.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val voiceAssistant by lazy {
        VoiceAssistant(this, object : VoiceAssistant.Host {
            override fun currentLatLon() = resolveCurrentWgs84LatLonForSearch()
            override fun search(query: String) = performInPlaceSearch(query)
            override fun goFavorite(entry: HistoryEntry, priorityIndex: Int?, replace: Boolean) {
                if (priorityIndex == null) {
                    if (replace) startGuidanceToQuickSlot(entry) else handleQuickSlotTap(entry)
                    return
                }
                val prio = if (priorityIndex == 1) KNRoutePriority.KNRoutePriority_HighWay
                else KNRoutePriority.KNRoutePriority_Recommand
                val avoid = if (priorityIndex == 2) KNRouteAvoidOption.KNRouteAvoidOption_Fare.value else 0
                applyRouteOption(prio, avoid)
                KakaoRouteDataRepository.reset()
                activeWaypoints.clear()
                syncWaypointsToIntent()
                resolveCurrentPositionThenRequestRoute(entry.name, entry.lat, entry.lon, finishOnFailure = false)
            }
            override fun applyDayNight() = applyKakaoDayNight()
            override fun isMuted(): Boolean? = kakaoMuted
            override fun launchRecognizer() = startVoiceSearch()
            override fun currentBearing(): Float? = lastKnownBearing
            override fun registerFavorite(slot: String, query: String): Boolean {
                pendingQuickSlotRegistration = slot
                performInPlaceSearch(query)
                return true
            }
            override fun switchScreen(toKakao: Boolean): String {
                if (toKakao) return "이미 카카오 화면이에요"
                return "카카오 화면에서 티맵 화면으로 가려면 안내를 종료해야 해요. 안내를 종료할까요라고 말씀해 주세요"
            }
            override fun addWaypoint(entry: HistoryEntry) = addWaypointToActiveGuidance(entry)
            override fun addWaypointBySearch(query: String): Boolean {
                pendingWaypointAddition = true
                performInPlaceSearch(query)
                return true
            }
            override fun applySettingSideEffects() {
                val prefs = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                binding.btnAddWaypoint?.visibility = if (prefs.getBoolean("show_waypoint_button", true)) View.VISIBLE else View.GONE
                binding.btnNearbyCategory?.visibility = if (prefs.getBoolean("show_category_button", true)) View.VISIBLE else View.GONE
                binding.btnFavorites?.visibility = if (prefs.getBoolean("show_favorites_button", true)) View.VISIBLE else View.GONE
                CarrotSettingsLink.sync(this@KakaoNaviActivity, binding.btnCarrotSettings)
                syncMenuButtonDetach()
                binding.btnToggleTopPanel?.visibility = if (prefs.getBoolean("show_toggle_top_panel_button", false)) View.VISIBLE else View.GONE
                binding.flMiniPlayerContainer?.let { outer ->
                    com.tmap.nda.miniplayer.MiniPlayerManager.refresh(
                        this@KakaoNaviActivity, outer,
                        binding.ivMiniPlayerArt, binding.tvMiniPlayerTitle, binding.tvMiniPlayerArtist,
                        binding.btnMiniPlayerPlayPause
                    )
                }
            }
        })
    }

    private fun startVoiceSearch() {
        val intent = voiceAssistant.recognizerIntent()
        try {
            voiceSearchLauncher.launch(intent)
        } catch (e: Exception) {
            NavLogger.e(this, "음성인식 실행 실패: ${e.message}")
            Toast.makeText(this, "이 기기에서 음성 인식을 사용할 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyTmapMute(muted: Boolean) {
        try {
            if (muted) {
                VolumeHelper.captureCurrentVolumePercent(this)
                VolumeHelper.setTmapVolume(this, 0)
                KakaoSdkState.lastAppliedTmapVolume = 0
            }
            // MapActivity와 동일한 철학: 음소거 해제 상태에선 볼륨을 아예 안 건드림(사용자가
            // 하드웨어 버튼 등으로 맞춰둔 값을 그대로 둠). 명시적 해제 액션은
            // unmuteTmapVolume()에서 처리. #문제시 원복
            NavLogger.d(this, "[음소거] 티맵 볼륨 적용: muted=$muted")
        } catch (e: Exception) {
            NavLogger.e(this, "티맵 볼륨 적용 예외: ${e.message}")
        }
    }

    private fun unmuteTmapVolume() {
        try {
            VolumeHelper.setTmapVolume(this, VolumeHelper.guideVolumePercent(this))
            KakaoSdkState.lastAppliedTmapVolume = VolumeHelper.guideVolumePercent(this)
        } catch (e: Exception) {
            NavLogger.e(this, "티맵 볼륨 복원 예외: ${e.message}")
        }
    }

    // 재억 요청(2026-09-28): 설정의 "메뉴 버튼 따로 떼어내기"에 맞춰 ≡ 버튼 위치를 맞춤. #문제시 원복
    private fun syncMenuButtonDetach() {
        val btn = binding.btnMoreMenu ?: return
        MenuButtonDetach.sync(this, btn, binding.btnFavorites?.parent as? android.view.ViewGroup, binding.tvConnectionStatus?.parent?.parent as? View)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GuideExclusive.registerKakaoActivity(this)
        onBackPressedDispatcher.addCallback(this, backCallback)
        NavLogger.appContext = applicationContext
        GuideBeep.applyKakaoVoiceUsage(applicationContext) // 2026-11-11 카카오 음성을 길안내 길로(시험). #문제시 원복
        // v: 재억 재제보(2026-08-30) - "카카오 종료할 때 등"의 멈춤도 잡기 위해 여기서도
        // 시작 시도(이미 시작돼 있으면 내부에서 무시됨, MapActivity와 동일한 전역 워치독
        // 하나만 계속 돎). #문제시 원복
        MainThreadWatchdog.ensureStarted(applicationContext)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val destName = intent.getStringExtra("dest_name")
        val destLat = intent.getDoubleExtra("dest_lat", Double.NaN)
        val destLon = intent.getDoubleExtra("dest_lon", Double.NaN)
        val nativeAppKey = intent.getStringExtra("kakao_native_app_key").orEmpty()
        // v13.1-2: 재억 요청 - 검색결과에서 "추천/고속도로우선/무료도로우선" 골랐으면
        // 그 값을 받아서 실제 안내 시작할 때 반영. 안 넘어오면(즐겨찾기 등 기존 경로는)
        // 그냥 기본값(추천) 그대로. #문제시 원복
        val routePriorityName = intent.getStringExtra("route_priority_name")
        val routeAvoidOption = intent.getIntExtra("route_avoid_option", 0)
        val chosenRoutePriority: KNRoutePriority = try {
            if (routePriorityName != null) {
                KNRoutePriority.valueOf(routePriorityName)
            } else {
                KNRoutePriority.KNRoutePriority_Recommand
            }
        } catch (e: Exception) {
            NavLogger.e(this, "[경로선택] KNRoutePriority.valueOf($routePriorityName) 실패: ${e.message}")
            KNRoutePriority.KNRoutePriority_Recommand
        }
        activeRoutePriority = chosenRoutePriority
        activeRouteAvoidOption = routeAvoidOption

        if (destName == null || destLat.isNaN() || destLon.isNaN()) {
            NavLogger.e(this, "KakaoNaviActivity: 목적지 정보 누락됨")
            finish()
            return
        }
        currentDestName = destName
        currentDestLat = destLat
        currentDestLon = destLon

        // v1.0.97: 예전엔 카카오 화면에 들어오면 무조건 티맵 볼륨을 0으로 강제해서, 사용자가
        // 원하는 "티맵 안내음량 버튼"이 있어도 의미가 없었음(항상 0으로 덮어써지니까).
        // 이제 MapActivity와 동일하게 사용자가 저장해둔 tmap_muted 값을 그대로 반영하고,
        // 아래 버튼으로 라이브 토글 가능하게 함. #문제시 원복
        val sharedPref = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        wasTmapMuted = sharedPref.getBoolean("tmap_muted", false)
        applyTmapMute(wasTmapMuted)
        // 재억 요청(2026-11-09): 카카오 길안내가 시작되면 사용자 음소거 설정과 무관하게 티맵 음성은 0. 끝나면(onDestroy) 원래 설정대로 복귀. #문제시 원복
        VolumeHelper.tmapForcedMute = true
        applyTmapMute(true)
        kakaoMuted = sharedPref.getBoolean("kakao_muted", false)

        // v3.13: 카카오 길안내 시작할 때마다 볼륨이 100%로 리셋되던 문제 - 저장해둔 값으로 다시 맞춤.
        // v: 재억 요청(2026-09-02, A안) - 미디어(음악) 볼륨을 건드리던 걸 길안내 음량만
        // 맞추는 것으로 교체. 음악 볼륨은 이제 앱이 절대 안 건드림. #문제시 원복
        VolumeHelper.applyGuideVolume(this)

      KakaoSdkState.ensureInitialized(
    application,
    nativeAppKey
) { success, message ->
    if (isFinishing || isDestroyed) {
        return@ensureInitialized
    }

    if (success) {
        NavLogger.d(
            this,
            "KakaoNaviActivity: KNSDK 초기화 확인 완료"
        )

        try {
            KNSDK.handleWillEnterForeground()
            KNSDK.handleDidBecomeActive()
        } catch (e: Exception) {
            NavLogger.e(
                this,
                "KakaoNaviActivity: KNSDK 활성화 신호 전달 실패: ${e.message}"
            )
        }

        setupContentAndStart(
            destName,
            destLat,
            destLon,
            routePriorityName
        )
    } else {
        val errorMessage = message ?: "알 수 없는 오류"

        NavLogger.e(
            this,
            "KakaoNaviActivity: KNSDK 초기화 실패: $errorMessage"
        )

        Toast.makeText(
            this,
            "카카오내비 초기화 실패: $errorMessage",
            Toast.LENGTH_LONG
        ).show()

        finish()
    }
}
    }

    // 지도 낮/밤: 설정(자동/항상 낮/항상 밤)에 맞춰 카카오 화면 밤 모드(useDarkMode)를 켜고 끔.
    // 자동은 해 뜨고 지는 시각 기준이라 5분마다 다시 확인하고, 바뀌었을 때만 다시 적용. #문제시 원복
    private var lastAppliedKakaoNight: Boolean? = null
    private val kakaoDayNightTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            applyKakaoDayNight(force = false)
            window.decorView.postDelayed(this, 5 * 60 * 1000L)
        }
    }

    private fun applyKakaoDayNight(force: Boolean = true) {
        try {
            val night = DayNightHelper.isNight(this)
            if (!force && night == lastAppliedKakaoNight) return
            naviView.useDarkMode = night
            lastAppliedKakaoNight = night
            NavLogger.d(this, "[카카오낮밤] 적용됨: ${if (night) "밤" else "낮"} (설정=${DayNightHelper.mode(this)})")
        } catch (e: Exception) {
            NavLogger.e(this, "[카카오낮밤] 적용 예외: ${e.message}")
        }
    }

    private fun setupContentAndStart(destName: String, destLat: Double, destLon: Double, routePriorityName: String?) {
        binding = ActivityKakaoNaviBinding.inflate(layoutInflater)
        setContentView(binding.root)
        inflatedOrientation = resources.configuration.orientation
        naviView = binding.naviView
        // v19.3.25: 재억 제보 - "제한속도 60인데 61km/h만 돼도 카메라 500m 전부터 계속
        // 경고음이 울린다"는 건 카카오 SDK가 그 카메라 소리를 재생하는 자체 코드라 우리
        // 쪽(AudioFocusHacker의 playSoundEffect 후킹)으론 안 잡혔던 것 - SDK 클래스를 직접
        // 뒤져보니 KNNaviView에 공식 공개 설정 safetyCameraAlert(KNSpeedOverAlertOption)가
        // 있었음. 기본값(KNSpeedOverDefault)이 너무 민감해서 나던 소리로 보여, 우리가 이미
        // 쓰고 있는 "제한속도 10% 초과" 기준과 맞춰 10%로 설정. #문제시 원복
        naviView.safetyCameraAlert = KNSpeedOverAlertOption.KNSpeedOver_10_PERCENT
        applyKakaoDayNight()
        window.decorView.removeCallbacks(kakaoDayNightTick)
        window.decorView.postDelayed(kakaoDayNightTick, 5 * 60 * 1000L)
        setupWaypointAddButton()
        setupNearbyCategoryButton()

        // v3.9: Tmap 화면과 동일하게 상단바 드래그 편집 기능 연결 (사용자: "기본 UI는
        // 티맵/카카오맵 차등을 주지 말고 동일하게 적용해야돼") - PanelDragHelper 공용
        // 코드라 편집모드 상태(PanelDragHelper.isEditMode)도 두 화면이 공유함. #문제시 원복
        val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // v19.3.39: 재억 요청(Tmap 화면과 동일) - 자유 드래그 대신 "이동" 핸들을 누르면
        // 반대쪽 가장자리로 한 번에 점프하는 버튼으로 바꿈. #문제시 원복
        binding.llLeftHudPanel?.let { panel ->
            fun updateDragHandleArrow() {
                binding.btnDragHandleTopBar?.text = PanelDragHelper.dragHandleArrow(panel)
            }
            binding.btnDragHandleTopBar?.setOnClickListener {
                PanelDragHelper.snapPanelToOppositeEdge(this, panel, "llLeftHudPanel", isLandscape) {
                    applyMapOffsetForBarPosition()
                }
                updateDragHandleArrow()
            }
            panel.post {
                PanelDragHelper.restorePosition(this, panel, "llLeftHudPanel", isLandscape, emptyList())
                // v19.3.30: 저장된 위치를 복원한 직후에도 그 위치 기준으로 지도 여백을 맞춤
                applyMapOffsetForBarPosition()
                updateDragHandleArrow()
            }
        }

        // v: 재억 지적(2026-08-26) - "UI 편집"을 눌러도 경유지/카테고리/경유지취소 버튼은
        // 반응이 없다는 지적 - llLeftHudPanel만 드래그 대상이었고 이 버튼들은 빠져있었음.
        // 같은 방식으로 편집모드에서 같이 옮길 수 있게 추가. #문제시 원복
        // v19.3.41: 재억 요청 - "UI 편집" 모드에 안 들어가도, 플로팅 버튼(상단바 표시/숨김)
        // 처럼 1초 꾹 누르면 바로 그 자리에서 옮길 수 있게. 짧게 누르면 원래 클릭 동작이
        // 그대로 나가야 해서 onTap에서 버튼 자신의 performClick()을 호출. #문제시 원복
        // v19.3.42: 재억 실기기에서 강제 배치까지 해서 재확인 - bringToFront()+requestLayout()+
        // invalidate()(PanelDragHelper.forceToFront)만으로 상단바 표시/숨김 어느 상태에서도,
        // 상단바와 겹치는 자리를 포함해 정상적으로 보이고 눌림. 그래서 충돌 회피로 막지 않고
        // 재억 요청대로 상단바 위로도 자유롭게 이동 가능하게 둠. #문제시 원복
        // v19.3.80: 재억 요청 - 네 아이콘을 2줄x2칸 격자 + 크기 3단 + 살짝 끌어 이동 + 2초 꾹 크기
        // 변경으로 통일(QuickIconGrid). 즐겨찾기/주변 위, 경유지/취소 아래. #문제시 원복
        binding.btnFavorites?.setOnClickListener { showFavoritesCard() }
        val quickItems = ArrayList<QuickIconGrid.Item>()
        binding.btnFavorites?.let { btn -> quickItems.add(QuickIconGrid.Item(btn, "btnFavorites", 0) { btn.performClick() }) }
        binding.btnNearbyCategory?.let { btn -> quickItems.add(QuickIconGrid.Item(btn, "btnNearbyCategory", 1) { btn.performClick() }) }
            binding.btnCarrotSettings?.let { btn -> btn.setOnClickListener { CarrotSettingsLink.open(this) }; quickItems.add(QuickIconGrid.Item(btn, "btnCarrotSettings", 5) { btn.performClick() }) }
        binding.btnAddWaypoint?.let { btn -> quickItems.add(QuickIconGrid.Item(btn, "btnAddWaypoint", 2) { btn.performClick() }) }
        binding.btnCancelWaypoint?.let { btn -> quickItems.add(QuickIconGrid.Item(btn, "btnCancelWaypoint", 3) { btn.performClick() }) }
        QuickIconGrid.snapTargets = { listOfNotNull(binding.tvCurrentSpeed?.parent as? View, binding.tvConnectionStatus?.parent?.parent as? View) }
        if (quickItems.isNotEmpty()) QuickIconGrid.setup(this, quickItems, binding.tvConnectionStatus?.parent?.parent as? View)
        syncMenuButtonDetach()
        // 화면이 새로 만들어질 때도 저장된 버튼 표시 설정을 바로 적용(onResume이 먼저 지나가 건너뛴 경우 대비)
        getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).let { p ->
            binding.btnAddWaypoint?.visibility = if (p.getBoolean("show_waypoint_button", true)) View.VISIBLE else View.GONE
            binding.btnNearbyCategory?.visibility = if (p.getBoolean("show_category_button", true)) View.VISIBLE else View.GONE
            binding.btnFavorites?.visibility = if (p.getBoolean("show_favorites_button", true)) View.VISIBLE else View.GONE
            CarrotSettingsLink.sync(this@KakaoNaviActivity, binding.btnCarrotSettings)
            syncMenuButtonDetach()
        }
        // v19.3.37: 재억 요청 - Tmap 화면과 동일한 상단바 표시/숨김 플로팅 버튼. 카카오
        // SDK 자체가 화면이 좁을수록 왼쪽 안내 박스를 겹쳐 그리는 문제 대응 - 눌러서
        // 상단바를 통째로 치우고 지도한테 세로 공간을 최대한 양보. v19.3.37b: "UI 편집"
        // 모드를 따로 켤 필요 없이 이 버튼 자체를 1초 꾹 누르면 바로 그 자리에서 드래그
        // 이동, 짧게 탭하면 토글. #문제시 원복
        binding.btnToggleTopPanel?.let { btn ->
            // v19.3.44: 재억 요청 - 이 버튼은 기본값 안 보임 - 메뉴 > 설정 > 화면 표시에서
            // 켜야만 보이게 함(Tmap 화면과 동일). #문제시 원복
            btn.visibility = if (getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                    .getBoolean("show_toggle_top_panel_button", false)) View.VISIBLE else View.GONE
            btn.post {
                PanelDragHelper.restorePosition(this, btn, "btnToggleTopPanel", isLandscape, emptyList())
                PanelDragHelper.forceToFront(btn)
            }
            PanelDragHelper.makeLongPressDraggable(this, btn, "btnToggleTopPanel", isLandscape) {
                setTopPanelHidden(!isTopPanelHidden())
            }
        }
        setTopPanelHidden(isTopPanelHidden())

        // v: 신규기능(미니 플레이어) - 재억 요청(2026-08-28). 카드를 길게 누르면 "위치
        // 이동"/"크기 조절" 메뉴가 뜸. #문제시 원복
        binding.flMiniPlayerContainer?.let { outer ->
            com.tmap.nda.miniplayer.MiniPlayerManager.attach(
                this, outer, binding.llMiniPlayer!!,
                binding.ivMiniPlayerArt, binding.tvMiniPlayerTitle, binding.tvMiniPlayerArtist,
                binding.btnMiniPlayerPlayPause, binding.btnMiniPlayerPrev, binding.btnMiniPlayerNext,
                binding.btnMiniPlayerConfirm, binding.vMiniPlayerResizeHandle,
                "llMiniPlayer", isLandscape
            )
        }

        // v3.3: 이 HudScale.install()이 llLeftHudPanel(이제 상단 가로바)을 예전
        // "좌측 세로 패널" 기준 폭으로 강제 리사이즈하고 있었음 - MapActivity에서는
        // v2.6에서 이미 비활성화했는데 KakaoNaviActivity에서는 빼먹어서, 카카오 길안내
        // 화면만 계속 구버전처럼 왼쪽 좁은 패널로 보였던 진짜 원인이었음
        // (사용자 지적: "패널창이 위가 아니라 왼쪽에 있는데??"). #문제시 원복
        // HudScale.install(
        //     binding.root,
        //     binding.llLeftHudPanel,
        //     listOf(binding.naviView, binding.llLaneSignalBar)
        // )

        // 차량 내비의 시스템 바/노치/커브드 가장자리 안전영역을 SDK 지도와 HUD 모두에 반영.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.mandatorySystemGestures()
            )
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            com.tmap.nda.miniplayer.MiniPlayerManager.topSafeInsetPx = safeArea.top
            // v3.0: Tmap 화면과 동일하게 보조패널 스크롤 하단에도 안전여백 추가 (사용자 지적 5번)
            binding.svSecondaryPanel?.let { panel ->
                panel.clipToPadding = false
                panel.setPadding(panel.paddingLeft, panel.paddingTop, panel.paddingRight, safeArea.bottom)
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        installTopPanelAutoOffset()

        binding.btnStopKakaoGuidance.setOnClickListener { finishGuidance() }

        try {
            KNSDK.handleWillEnterForeground()
            KNSDK.handleDidBecomeActive()
        } catch (e: Exception) {
            NavLogger.e(this, "KNSDK 라이프사이클 전달 예외: ${e.message}")
        }

        startRealtimeGpsForwarding()
        startMiniHudBinding()
        setupHudActionButtons()

        ensureNavNotificationChannel()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            androidx.core.app.ActivityCompat.requestPermissions(
                this, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 8420
            )
        }

        // CarrotNavi 실제 동작 코드에서 확인된 핵심 패턴: naviView를 목적지가 확정된
        // 시점에 initWithGuidance(trip=실제경로)로 처음 초기화하는 게 아니라,
        // Activity가 뜨자마자(목적지 정보가 아직 없어도) trip=null로 "경로 없는 idle map"
        // 상태로 먼저 initWithGuidance() 해버림. 그러면 실제 검색 결과(카카오 로컬 API
        // 네트워크 왕복 몇 초)가 돌아올 때쯤엔 naviView/서페이스가 이미 완전히 살아있는
        // 상태라 레이아웃/서페이스 타이밍 레이스가 원천적으로 안 생김. 실제 목적지가
        // 잡히면 initWithGuidance()를 또 부르는 게 아니라 guideNewDestinations()로
        // 이미 떠있는 세션에 목적지만 갈아끼움(이 방식이 정확히 CarrotNavi가 쓰는 방식).
        // #문제시 원복
        val guidance = KNSDK.sharedGuidance()
        if (guidance == null) {
            NavLogger.e(this, "setupContentAndStart: sharedGuidance() null")
            finish()
            return
        }
        hookSurfaceViewLifecycle(naviView)
        // v1.0.95: KNNaviView 내장 설정 팝업의 "안내종료" 버튼이 눌러도 반응이 없다는
        // 제보(재억) - v1.0.89 델리게이트 하이재킹(attachExitHook, 바로 아래 주석)이 지도
        // 렌더링을 통째로 멈추게 했던 전례가 있어서, 이번엔 델리게이트는 절대 안 건드리고
        // 화면에 "안내종료" 문구로 그려지는 View 자체를 찾아 우리 finishGuidance()를 클릭
        // 리스너로 얹기만 함. SDK 팝업은 필요할 때(사용자가 설정 아이콘을 눌렀을 때)에만
        // 새로 그려지므로, naviView 루트에 GlobalLayoutListener를 걸어 레이아웃이 바뀔
        // 때마다(팝업이 뜰 때마다) 가볍게 재스캔. 이미 훅 붙인 View는 태그로 표시해서
        // 중복 스캔해도 리스너를 다시 걸지 않게 함. #문제시 원복
        attachNativeExitButtonHook(naviView)
        // v1.0.89: attachExitHook()이 naviView.setStateDelegate/setGuideStateDelegate/
        // setMapEventDelegate/setScaleDelegate 전부를 리플렉션으로 찾아 "로그만 찍고 아무
        // 실제 동작도 안 하는" 더미 Proxy로 덮어쓰고 있었음. CarrotNavi 실제 코드를 보면
        // naviView.stateDelegate = this@KakaoMapActivity 처럼 진짜 구현체를 등록해서 내부
        // UI 컴포넌트(속도판/방향안내/표지판 등)를 갱신하는 데 씀 - 우리 더미 Proxy가 이
        // 델리게이트 체인을 깨뜨려서 지도 타일은 뜨는데 안내 UI 컴포넌트들이 전부 숨김
        // 상태(vis=8)로 멈춰있던 것으로 추정됨. 지금은 전용 "안내 종료" 버튼이 이미 있어서
        // 리플렉션 exit-hook 자체가 필요 없음 - 완전히 제거. #문제시 원복
        // attachExitHook(naviView)
        val delegate = KakaoGuidanceDelegate(
            this,
            onGuideEnded = { finishGuidance() },
            onGuideStarted = {},
            isRouteGuideActive = { !kakaoMuted },
            onRouteChanged = { showRerouteBanner() }
        ).also { kakaoGuidanceDelegate = it }
        delegate.naviView = naviView
        guidance.guideStateDelegate = delegate
        guidance.routeGuideDelegate = delegate
        guidance.safetyGuideDelegate = delegate
        guidance.voiceGuideDelegate = delegate
        guidance.citsGuideDelegate = delegate
        guidance.locationGuideDelegate = delegate

        NavLogger.d(
            this,
            "[진단] naviView 인터페이스 구현 확인: " +
                "LocationGuideDelegate=${naviView is com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_LocationGuideDelegate} " +
                "RouteGuideDelegate=${naviView is com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_RouteGuideDelegate} " +
                "GuideStateDelegate=${naviView is com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_GuideStateDelegate}"
        )

        // v13.0: [조사] 재억 요청 - "고속도로/국도 우선" 선택 기능, "지금 고속도로 위인지"
        // 표시 기능이 가능한지 확인하려고, 경로 우선순위(KNRoutePriority)/회피 옵션
        // (KNRouteAvoidOption)에 실제로 어떤 선택지들이 있는지, 그리고 안내 중 도로
        // 종류를 알려주는 값이 있는지 로그로 찍어봄. 아직 이 값들을 실제로 쓰는 코드는
        // 없고, 조사만 하는 거라 동작에는 영향 없음. #문제시 원복
        try {
            val priorityValues = KNRoutePriority::class.java.enumConstants
                ?.joinToString(", ") { it.name }
            NavLogger.d(this, "[조사][경로우선순위] KNRoutePriority 선택지들: $priorityValues")
        } catch (e: Exception) {
            NavLogger.e(this, "[조사][경로우선순위] KNRoutePriority 조사 실패: ${e.message}")
        }
        try {
            val avoidValues = KNRouteAvoidOption::class.java.enumConstants
                ?.joinToString(", ") { "${it.name}(value=${it.value})" }
            NavLogger.d(this, "[조사][회피옵션] KNRouteAvoidOption 선택지들: $avoidValues")
        } catch (e: Exception) {
            NavLogger.e(this, "[조사][회피옵션] KNRouteAvoidOption 조사 실패: ${e.message}")
        }
        try {
            val rgCodeClass = Class.forName("com.kakaomobility.knsdk.guidance.knguidance.common.objects.KNRGCode")
            val rgCodeValues = rgCodeClass.enumConstants?.joinToString(", ") { (it as Enum<*>).name }
            NavLogger.d(this, "[조사][도로종류] KNRGCode 선택지들: $rgCodeValues")
        } catch (e: Exception) {
            NavLogger.e(this, "[조사][도로종류] KNRGCode 조사 실패: ${e.message}")
        }
        try {
            val summaryClass = Class.forName("com.kakaomobility.knsdk.trip.knroute.KNRoute_Summary")
            val summaryMethods = summaryClass.methods.joinToString(", ") { it.name }
            NavLogger.d(this, "[조사][경로요약] KNRoute_Summary가 가진 함수들: $summaryMethods")
        } catch (e: Exception) {
            NavLogger.e(this, "[조사][경로요약] KNRoute_Summary 클래스 조사 실패: ${e.message}")
        }

        NavLogger.d(this, "setupContentAndStart: initWithGuidance(trip=null) idle map 선초기화")
        naviView.initWithGuidance(
            guidance,
            null,
            KNRoutePriority.KNRoutePriority_Recommand,
            KNRouteAvoidOption.KNRouteAvoidOption_None.value
        )
        installMapTapPrompt(0)
        // v: 재억 제보 - "고정/이동식/구간단속 카메라 근처에서 10% 안 넘었는데도 계속
        // 경고음이 운다"는 건 우리 코드가 아니라 카카오 SDK 자체 판단 함수
        // (KNGuidance.judgeOverSpeedAlert, initWithGuidance가 내부적으로 등록)가 화면에
        // 안 보이는 "그 카메라 하나에 박혀있는 카카오 자체 DB상의 제한속도"를 기준으로
        // 10%를 계산해서 생기는 불일치였음(classes.jar를 javap로 까서 확인 - 우리
        // SdiDataRepository 값과는 전혀 무관).
        // v: 재억 재제보 - 위 방식(judgeOverSpeedAlert를 무조건 false)으로 껐더니 "000m 전방에
        // 카메라가 있습니다" 카메라 음성 안내 자체가 통째로 같이 사라졌음(이 콜백이 카카오
        // 자체 경고음뿐 아니라 카메라 음성 안내 재생 여부까지 같이 결정하는 것으로 보임).
        // 재억이 실제로 거슬려했던 "300m/100m 전부터 띵띵" 반복음은 이 콜백이 아니라 우리
        // 자체 로직(checkOverSpeedWarning, 카메라 하나당 300~500m/100m 두 번 반복)이었음 -
        // 그건 onLocationChanged에서 이 화면(카카오)만 호출을 뺐음. 그래서 여기는 무조건
        // true로 돌려서 카카오 음성 안내를 살림. initWithGuidance 호출 직후에 다시 세팅해야
        // 카카오가 지 걸로 덮어쓴 걸 우리 걸로 다시 덮어쓸 수 있음. #문제시 원복
        // v: 재억 재제보(2026-09-27) - "원인 찾았으면 왜 안 고치냐"는 지적에 다시 파봄.
        // classes.jar를 javap로 다시 까보니 이 콜백의 진짜 시그니처가
        // Function5<KNSafetyCode, Int, Int, Int, Boolean, Boolean>인 게 확인됨 - 즉 이
        // 안에서 카카오가 우리에게 (안전코드, 정수 3개, 불리언 1개)를 실제로 넘겨주고
        // 있었음. 근데 이 4개 인자 중 어느 게 "그 카메라의 제한속도"고 어느 게 "현재
        // 속도"인지는 공식 문서가 없어 이름만으로는 확정 불가능(네이티브 계층에서 호출돼
        // 자바 바이트코드로는 호출부 추적도 안 됨). 여기서 섣불리 "세 번째 인자가 속도"
        // 식으로 추측해서 조건을 걸면, 추측이 틀렸을 때 카메라 음성 안내가 또 통째로
        // 사라질 위험이 있음(#문제시 원복 - 예전에 이미 한 번 겪은 사고). 그래서 일단
        // true는 그대로 유지하되, 인자 5개의 실제 값과 우리 쪽이 그 순간 알고 있는
        // 진짜 제한속도/속도(SdiDataRepository, KakaoRouteDataRepository)를 나란히
        // 로그로 남김 - 다음 실주행에서 "10% 안 넘었는데 울렸다"는 순간의 이 로그를
        // 보면 인자 순서를 실측으로 확정할 수 있고, 그때 가서 진짜 조건식으로 바꿈. #문제시 원복
        // 재억 요청(2026-09-28) - 9/27~28 실주행 로그 3145건으로 인자 뜻 확정: a=카메라 제한속도,
        // b=현재속도, c=카메라까지 남은 거리(m), d=항상 false. 이 콜백은 속도가 제한을 "조금이라도"
        // 넘을 때마다 불리는데(61/60 같은 1.7% 초과도 호출됨) 예전엔 무조건 true라 10% 안 넘어도
        // 경고음이 났음. 이제 속도가 제한의 110%를 넘을 때만 true. 제한속도를 모르면(a<=0) 예전처럼 true.
        // 주의: 예전에 이 콜백을 false로 껐더니 카메라 음성 안내까지 사라진 적이 있어서, 그런 증상이
        // 다시 보이면 이 조건만 원복(항상 true). #문제시 원복
        guidance.judgeOverSpeedAlert = { code, a, b, c, d ->
            // 재억 요청(2026-09-30): 50으로 달리는데 1km 앞 30 카메라가 잡히면 1km 전부터 경고음이 났음.
            // 시내에선 1km가 너무 멀어서 카메라까지 300m 이내일 때만 허용. 거리를 모르면(c<=0) 속도 조건만. #문제시 원복
            val allow = a <= 0 || (b > a * 1.1 && (c <= 0 || c <= 300))
            NavLogger.d(
                this,
                "[카카오과속알림진단] code=$code a=$a b=$b c=$c d=$d 허용=$allow " +
                    "(참고)우리쪽limit=${SdiDataRepository.roadLimitSpeed} 우리쪽sdiLimit=${KakaoRouteDataRepository.safetySpeedLimit}"
            )
            allow
        }

        // v4.16: [볼륨API스캔]으로도 확인됐지만, 카카오모빌리티 공식 문서
        // (사용자 맞춤 설정하기)에 명시된 공개 API였음 - KNNaviView.sndVolume(Float,
        // 0.0~1.0, 기본값 1f)이 내비게이션 음성 안내 음량을 직접 조정하는 진짜 방법.
        // 그동안 시스템 STREAM_MUSIC을 아무리 만져도 안 먹혔던 이유가 이거였음 - 카카오
        // SDK가 시스템 볼륨과 무관하게 내부적으로 항상 1.0(100%)로 재생하고 있었던 것.
        // 저장된 볼륨%(VolumeHelper)를 0.0~1.0으로 변환해서 실제로 반영.
        // PR#9 병합 과정에서 이 함수 전체가 실수로 같이 삭제됐었음 - 복원. #문제시 원복
        // v: 재억 요청(2026-09-02, A안) - 물리 볼륨버튼으로 "길안내 음량만" 조절하려면
        // VolumeHelper가 카카오 화면의 naviView에 값을 넣을 수 있어야 함. 화면이 살아있는
        // 동안만 등록해두고 onDestroy에서 해제. #문제시 원복
        VolumeHelper.kakaoGuideVolumeApplier = { fraction ->
            runOnUiThread { if (::naviView.isInitialized) applyKakaoSdkVolume(fraction) }
        }
        // v: 재억 제보(2026-09-02) - 토스트는 하나씩 순서대로 뜨고 각각 2초씩 머물러서,
        // 볼륨키를 길게 누르면 값이 뒤늦게 띄엄띄엄(50/45/35) 나타났음. 화면에 직접 그리는
        // 표시로 바꿔서 누르는 즉시 숫자가 갱신되게 함. #문제시 원복
        VolumeHelper.guideVolumeIndicator = { percent ->
            runOnUiThread { showGuideVolumeIndicator(percent) }
        }
        applyKakaoSdkVolume()
        naviView.post { logNaviViewDiagnostics("idle map 초기화 직후") }

        // v: 화면이 다시 만들어진 경우(분할화면 전환 등) 경유지를 넣어둔 채였다면 그 경유지를
        // 포함해서 경로를 다시 짜야 함 - 그냥 목적지만 요청하면 경유지가 조용히 사라짐. #문제시 원복
        restoreWaypointsFromIntent()
        val resumedWithWaypoints = if (activeWaypoints.isNotEmpty()) {
            NavLogger.d(this, "[경유지] 화면 재생성 - 경유지 ${activeWaypoints.size}개를 그대로 이어감")
            rebuildRouteWithWaypoints(activeWaypoints.toList(), "경유지 유지")
        } else {
            false
        }
        if (!resumedWithWaypoints) {
            // v19.3.72: 신규기능(재억 요청 2026-09-18) - "즐겨찾기/주변탐색/검색 등
            // 어디서 들어오든 다 목적지 지도가 나와야 하는 거 아니냐"는 지적 - MapActivity가
            // 방식(route_priority_name)을 미리 정해서 넘겨준 경우(경유지 재구성 등)만 그대로
            // 바로 안내를 시작하고, 안 넘어온 "새로 목적지 고른" 경우는 여기서(idle map이
            // 이미 초기화된 뒤라 핀을 찍을 지도가 있음) 핀 찍고 경로선택 팝업을 직접 띄움.
            // 이러면 MapActivity 쪽 즐겨찾기/검색/주변탐색 등 모든 진입점이 이 화면으로만
            // 넘어오게 통일해두면 자동으로 지도 미리보기가 붙게 됨. #문제시 원복
            val parkedAt = intent.getLongExtra("parked_view_saved_at", 0L)
            if (parkedAt > 0L) {
                // 티맵 화면의 "내 차 위치 > 지도에서 보기"로 열린 경우 - 경로 없이 차 위치만 보여줌
                parkedLaunchedFromTmap = true
                startParkedCarViewWhenReady(destLat, destLon, parkedAt, 0)
            } else if (routePriorityName != null) {
                resolveCurrentPositionThenRequestRoute(destName, destLat, destLon)
            } else {
                // v19.3.72: 재억 실기기 제보 - "취소 눌러도 티맵으로 안 돌아간다"의 원인 -
                // currentDestName이 onCreate 초반에 이미 destName으로 채워져 있어서,
                // "이미 안내 중이던 걸 바꾸려다 취소" 판별에 currentDestName을 썼던 게
                // 이 경로(방금 새로 열린 화면)에서도 항상 false가 되어버렸음. 화면이 갓
                // 열려서 아직 안내를 한 번도 시작한 적 없는 이 경우만 표시해두는 전용
                // 플래그로 교체. #문제시 원복
                isFirstTimeDestinationChoice = true
                showRoutePriorityDialog(HistoryEntry(destName, "", destLat, destLon))
            }
        }
    }

    // v4.16: naviView.sndVolume은 float(0.0~1.0)라 VolumeHelper의 %(0~100) 값과 변환이
    // 필요함. 이 함수를 초기화 시점뿐 아니라 실시간 볼륨 캡처(volumeChangeReceiver)에서도
    // 같이 호출해서, 하드웨어 볼륨버튼으로 조절할 때마다 카카오 SDK 자체 볼륨도 같이
    // 실시간으로 맞춰지게 함. 공식 문서 기준 이름은 "sndVolume"인데, 실제 설치된 SDK
    // 버전(1.12.8-hotfix02)에서 정확히 이 이름이 맞는지 확인이 안 된 상태라, 직접 프로퍼티
    // 접근(컴파일 타임 바인딩) 대신 리플렉션으로 안전하게 시도 - 이름이 다르면 컴파일이
    // 깨지는 대신 로그만 남기고 조용히 스킵됨. #문제시 원복
    private var sndVolumeSetterField: java.lang.reflect.Field? = null
    private var sndVolumeSetterMethod: java.lang.reflect.Method? = null
    private var sndVolumeLookupFailed = false
    // v: 재억 요청(2026-09-02) - 카카오 자체 음량 메뉴에서 바꾼 값을 실시간으로 따라감.
    // 카카오가 값을 바꾸면 우리 저장값도 같이 바꾸고, 화면에도 똑같이 표시해줌(어느 쪽에서
    // 조절하든 같은 표시가 뜨도록). 우리가 방금 적용한 값과 같으면 아무 일도 안 함. #문제시 원복
    private fun syncGuideVolumeFromKakaoNow() {
        try {
            if (!::naviView.isInitialized) return
            if (!sndVolumeGetterLookupFailed && sndVolumeGetterMethod == null) {
                try {
                    sndVolumeGetterMethod = naviView.javaClass.getMethod("getSndVolume")
                } catch (e: NoSuchMethodException) {
                    sndVolumeGetterLookupFailed = true
                    return
                }
            }
            val snd = (sndVolumeGetterMethod?.invoke(naviView) as? Float) ?: return
            val kakaoPercent = (snd * 100).toInt().coerceIn(0, 100)
            val ourPercent = VolumeHelper.guideVolumePercent(this)
            if (kotlin.math.abs(kakaoPercent - ourPercent) <= 1) return
            VolumeHelper.syncGuideVolumeFromKakao(this, snd)
            showGuideVolumeIndicator(kakaoPercent)
        } catch (e: Exception) {
            // 조용히 무시 - 250ms마다 도는 루프라 로그를 남기면 도배됨
        }
    }

    // v: 재억 제보(2026-09-02) - 볼륨키를 길게 누를 때 값이 즉시 보이도록, 화면 가운데
    // 아래쪽에 잠깐 떴다 사라지는 표시를 직접 그림(토스트와 달리 밀리지 않고 바로 갱신됨).
    // 1.2초 동안 새 입력이 없으면 자동으로 사라짐. #문제시 원복
    private var guideVolumeIndicatorView: android.widget.TextView? = null
    private val guideVolumeIndicatorHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private fun showGuideVolumeIndicator(percent: Int) {
        try {
            val root = window?.decorView as? android.view.ViewGroup ?: return
            var view = guideVolumeIndicatorView
            if (view == null || view.parent == null) {
                view = android.widget.TextView(this).apply {
                    setTextColor(android.graphics.Color.WHITE)
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    textSize = 22f
                    gravity = android.view.Gravity.CENTER
                    setPadding(56, 28, 56, 28)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#CC1A1A1A"))
                        cornerRadius = 28f
                        setStroke(2, android.graphics.Color.parseColor("#66FFFFFF"))
                    }
                    elevation = 40f
                }
                val lp = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = android.view.Gravity.CENTER_HORIZONTAL or android.view.Gravity.BOTTOM
                    bottomMargin = 160
                }
                root.addView(view, lp)
                guideVolumeIndicatorView = view
            }
            view.text = "🔊 길안내 음량 ${percent}%"
            view.visibility = View.VISIBLE
            guideVolumeIndicatorHandler.removeCallbacksAndMessages(null)
            guideVolumeIndicatorHandler.postDelayed({
                guideVolumeIndicatorView?.visibility = View.GONE
            }, 1200)
        } catch (e: Exception) {
            NavLogger.e(this, "[안내음량] 화면 표시 예외: ${e.message}")
        }
    }

    // v: 재억 요청(2026-09-02, A안) - 이제 "길안내 음량"이 미디어 음량과 완전히 분리된
    // 별도 값(VolumeHelper.guideVolumePercent)이라 그걸 읽어서 적용함. #문제시 원복
    private fun applyKakaoSdkVolume() {
        applyKakaoSdkVolume(VolumeHelper.guideVolumePercent(this) / 100f)
    }

    private fun applyKakaoSdkVolume(fractionIn: Float) {
        try {
            val fraction = fractionIn.coerceIn(0f, 1f)
            val percent = (fraction * 100).toInt()

            if (!sndVolumeLookupFailed && sndVolumeSetterMethod == null && sndVolumeSetterField == null) {
                // Kotlin의 "var sndVolume: Float"는 바이트코드상 setSndVolume(float) 메서드로 컴파일됨
                try {
                    sndVolumeSetterMethod = naviView.javaClass.getMethod("setSndVolume", Float::class.javaPrimitiveType)
                } catch (e: NoSuchMethodException) {
                    try {
                        sndVolumeSetterField = naviView.javaClass.getField("sndVolume")
                    } catch (e2: NoSuchFieldException) {
                        sndVolumeLookupFailed = true
                        NavLogger.e(this, "[카카오SDK볼륨] setSndVolume/sndVolume 둘 다 못 찾음 - SDK 버전에서 이름이 다를 수 있음")
                    }
                }
            }
            when {
                // v: 재억 요청(2026-09-03) - 이 두 줄은 실기기 로그 348줄 중 347줄이
                // 직전 줄과 완전 동일했음(같은 음량을 계속 다시 적용하니 당연). 음량 값이
                // 실제로 바뀔 때만 남김. #문제시 원복
                sndVolumeSetterMethod != null -> {
                    sndVolumeSetterMethod!!.invoke(naviView, fraction)
                    NavLogger.dIfChanged(this, "카카오SDK볼륨", "[카카오SDK볼륨] setSndVolume($fraction) 호출됨 (저장된 ${percent}%)")
                }
                sndVolumeSetterField != null -> {
                    sndVolumeSetterField!!.setFloat(naviView, fraction)
                    NavLogger.dIfChanged(this, "카카오SDK볼륨", "[카카오SDK볼륨] sndVolume 필드에 $fraction 직접 대입 (저장된 ${percent}%)")
                }
            }
        } catch (e: Exception) {
            NavLogger.e(this, "[카카오SDK볼륨] 적용 예외: ${e.message}")
        }
    }

    // v: 재억 제보(2026-09-02) - "우리 앱에서 안내 음량을 올려도 카카오 메뉴에 있는 길 안내
    // 음량과 동기화가 안 된다".
    //
    // SDK를 뜯어보니 음량이 서로 다른 두 개로 갈라져 있었음:
    //   - sndVolume (0.0~1.0)  : 카카오 음성 자체 크기. 지금 우리 앱만 건드림(applyKakaoSdkVolume)
    //   - 기기 볼륨(STREAM_MUSIC): 카카오 메뉴 하단 볼륨 +/- 버튼이 건드리는 값
    //     (KNComponentBottomMenuView가 DeviceVolumeUseCase / trackingDeviceVolumeUseCase 사용)
    // 서로 다른 값이라 한쪽을 바꿔도 다른 쪽에 반영이 안 됨.
    //
    // 고치기 전에 확인이 필요한 게 두 가지 있어서, 동작은 그대로 두고 값만 관찰함:
    //   1) 카카오 메뉴에서 음량을 조절하면 sndVolume이 바뀌는가, 기기 볼륨이 바뀌는가(아니면 둘 다)
    //   2) 두 값이 곱해지는가(둘 다 50%면 실제로 25%로 들리는지) - 이건 로그의 두 값 조합과
    //      실제로 들리는 크기를 대조해야 알 수 있음
    // 확인되면 "안내 음량" 값 하나로 세 곳(우리 저장값/sndVolume/기기 볼륨)을 함께 맞추는
    // 양방향 동기화를 넣을 예정.
    //
    // 값이 바뀔 때만 남기므로 평소엔 로그가 거의 안 쌓임. #문제시 원복
    private var sndVolumeGetterMethod: java.lang.reflect.Method? = null
    private var sndVolumeGetterLookupFailed = false
    private var lastVolumeDiagKey = ""
    private fun logKakaoVolumeDiagnostics() {
        try {
            if (!::naviView.isInitialized) return
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val deviceCur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            val deviceMax = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            val devicePercent = if (deviceMax > 0) (deviceCur * 100) / deviceMax else -1
            val savedPercent = VolumeHelper.guideVolumePercent(this)

            if (!sndVolumeGetterLookupFailed && sndVolumeGetterMethod == null) {
                try {
                    sndVolumeGetterMethod = naviView.javaClass.getMethod("getSndVolume")
                } catch (e: NoSuchMethodException) {
                    sndVolumeGetterLookupFailed = true
                    NavLogger.e(this, "[안내음량진단] getSndVolume() 없음 - 이 SDK 버전에선 읽기 불가")
                }
            }
            val sndVolume = try {
                (sndVolumeGetterMethod?.invoke(naviView) as? Float)
            } catch (e: Exception) { null }

            // v: 재억 요청(2026-09-02, A안) - 카카오 자체 메뉴에서 안내 음량을 바꾼 경우도
            // 앱 저장값에 그대로 반영해서 양쪽이 항상 같은 값을 가리키게 함(양방향 동기화).
            // 우리가 방금 적용한 값과 같으면 아무 일도 안 일어남. #문제시 원복
            if (sndVolume != null) {
                VolumeHelper.syncGuideVolumeFromKakao(this, sndVolume)
            }

            // 셋 중 하나라도 바뀌었을 때만 남김
            val key = "$savedPercent/$devicePercent/${sndVolume?.let { String.format("%.2f", it) }}"
            if (key == lastVolumeDiagKey) return
            lastVolumeDiagKey = key
            NavLogger.d(
                this,
                "[안내음량진단] 길안내음량=${savedPercent}% | 미디어(음악)음량=${deviceCur}/${deviceMax}(${devicePercent}%) | " +
                    "카카오 sndVolume=${sndVolume ?: "읽기실패"}"
            )
        } catch (e: Exception) {
            NavLogger.e(this, "[안내음량진단] 예외: ${e.message}")
        }
    }

    private fun resolveCurrentPositionThenRequestRoute(destName: String, destLat: Double, destLon: Double, finishOnFailure: Boolean = true) {
        // v: 안내 중에 목적지를 바꾸면(즐겨찾기/검색으로 새 안내 시작) 여기 넘어온 값이 진짜
        // 지금 목적지인데, 예전엔 화면을 처음 열 때 받은 목적지만 들고 있었음. 그 상태로
        // 화면이 다시 만들어지면(분할화면 전환 등) 처음 목적지로 되돌아갔음. #문제시 원복
        currentDestName = destName
        currentDestLat = destLat
        currentDestLon = destLon
        intent.putExtra("dest_name", destName)
        intent.putExtra("dest_lat", destLat)
        intent.putExtra("dest_lon", destLon)
        // v: 재억 재지적(2026-08-29, 실기기 로그로 확인) - "추천/무료도로 골라도 실제
        // 경로가 안 바뀌는 것 같다"는 강한 제보로 아래 "캐시된 경로 재사용" 최적화(v13.7-2)를
        // 제거함. 이 캐시는 3가지 방식(추천/고속도로/무료도로)을 미리 계산할 때 "출발-도착
        // 연결"만 한 번 만들어둔 원본 객체를 재사용하는 거였는데, 그 객체에 카카오 SDK가
        // 내부적으로 "마지막으로 계산한 방식"의 상태를 남겨뒀다가 재사용 시점에 그대로
        // 나갈 위험이 있음(3개 중 마지막 계산이 항상 같은 순서라 매번 같은 방식으로
        // 굳어있을 수 있음) - 정확한 원인을 SDK 문서 없이 확정할 순 없지만, 사용자가
        // 고른 이동방식이 100% 정확히 반영되는 게 1초 미만의 시작 속도보다 훨씬 중요해서
        // 안전하게 매번 새로 계산하도록 되돌림. #문제시 원복
        var startPoi: KNPOI? = null
        val currentGps = KNSDK.sharedGpsManager()?.recentGpsData
        if (currentGps != null && currentGps.pos.x > 0 && currentGps.pos.y > 0) {
            startPoi = KNPOI("현 위치", currentGps.pos.x.toInt(), currentGps.pos.y.toInt(), "")
        } else {
            try {
                val locationManager = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
                val loc = locationManager.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                    ?: locationManager.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                if (loc != null) {
                    val katec = KNSDK.convertWGS84ToKATEC(loc.longitude, loc.latitude)
                    startPoi = KNPOI("현 위치", katec.x.toInt(), katec.y.toInt(), "")
                }
            } catch (e: SecurityException) {
                NavLogger.e(this, "위치 권한 없음: ${e.message}")
            }
        }

        if (startPoi == null) {
            // GPS·저장된 위치가 모두 비었으면 위치를 직접 요청해 받아둔 값(10분 이내)을 출발지로 씀
            com.tmap.nda.naver.FreshLocation.startQuickFix(this)
            val q = com.tmap.nda.naver.FreshLocation.recentQuickFix()
            if (q != null) {
                val katec = KNSDK.convertWGS84ToKATEC(q.longitude, q.latitude)
                startPoi = KNPOI("현 위치", katec.x.toInt(), katec.y.toInt(), "")
                NavLogger.d(this, "[GPS대기] SDK/저장 위치가 없어 직접 요청한 위치(${q.provider})로 출발")
            }
        }

        if (startPoi == null) {
            Toast.makeText(this, "GPS 확인 중입니다...", Toast.LENGTH_SHORT).show()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (!isFinishing) resolveCurrentPositionThenRequestRoute(destName, destLat, destLon, finishOnFailure)
            }, 1000)
            return
        }

        val katec = KNSDK.convertWGS84ToKATEC(destLon, destLat)
        val goalPoi = KNPOI(destName, katec.x.toInt(), katec.y.toInt(), "")

        KakaoUsage.countCall(this)
        KNSDK.makeTripWithStart(startPoi, goalPoi, null) { error, trip ->
            runOnUiThread {
                if (error != null || trip == null) {
                    NavLogger.e(this, "카카오 경로요청 실패: ${error?.msg ?: "알 수 없는 오류"}")
                    Toast.makeText(this, "경로 탐색 실패: ${error?.msg ?: "알 수 없는 오류"}", Toast.LENGTH_SHORT).show()
                    if (finishOnFailure) finish()
                    return@runOnUiThread
                }
                // v: 재억 요청(2026-09-15) - 저장해둔 차종/연료를 이 경로에 적용. 안 하면
                // SDK 기본값(승용차+휘발유)으로만 계산됨. #문제시 원복
                trip.setRouteConfig(CarFuelSettings.buildRouteConfiguration(this))
                NavLogger.d(this, "카카오 경로요청 성공, 안내 시작: $destName")
                DiscordReporter.reportFirstUse(this, "카카오 길안내") // 신규 설치 첫 사용 1회 기록. #문제시 원복
                GuideExclusive.stopNaver(this)
                showKakaoStatusBox(KakaoUsage.label(this))
                // v12.9: 안내 이어가기 - 안내가 실제로 시작되는 이 시점에 목적지를 저장.
                // 정상 도착 또는 안내종료 버튼 - 어느 쪽이든 finishGuidance()에서 지워짐. #문제시 원복
                ResumeGuidanceStore.save(this, HistoryEntry(destName, "", destLat, destLon, routePriorityName = activeRoutePriority.name, routeAvoidOption = activeRouteAvoidOption), waypointsJsonNow())
                // naviView는 setupContentAndStart()에서 이미 initWithGuidance(trip=null)로
                // 초기화돼있는 상태(idle map) - 여기서 또 initWithGuidance()를 부르면 안 되고
                // guideNewDestinations()로 이미 떠있는 세션에 실제 목적지만 갈아끼움.
                // (CarrotNavi 실제 동작 코드에서 확인된 패턴) #문제시 원복
                //
                // v1.0.86: guideNewDestinations()가 내부적으로 성공해도 KNNaviView가
                // 화면을 다시 그리라는 신호를 못 받아 idle map 그대로 멈춰있을 수 있다는
                // 의심(사용자 지적: GPS/위치 로그는 idle 상태에서도 계속 찍히므로 화면전환
                // 증거가 안 됨) - requestLayout()/invalidate()를 명시적으로 강제하고,
                // naviView의 실제 화면 상태(width/height/visibility/트립 식별자)를
                // 별도로 로그에 남겨서 "idle로 멈춘 건지 실제 경로가 붙은 건지"를
                // 로그만으로 구분할 수 있게 함. #문제시 원복
                naviView.guideNewDestinations(
                    trip,
                    activeRoutePriority,
                    RouteAvoidSettings.applySchoolZoneAvoid(this, activeRouteAvoidOption)
                )
                naviView.requestLayout()
                naviView.invalidate()
                // 카카오 SDK가 guideNewDestinations()로 새 길안내를 시작할 때 내부 음량을
                // 자체적으로 기본값(100%)으로 되돌리는 것으로 보임(사용자: "안내 종료하고
                // 다시 안내하면 조절해둔 음량이 아니라 임의로 조절됨") - initWithGuidance()
                // 시점 1회만 적용하던 걸, 새 길안내 시작 직후에도 저장된 값으로 한 번 더
                // 덮어써서 유지되게 함. #문제시 원복
                applyKakaoSdkVolume()
                logNaviViewDiagnostics("guideNewDestinations 직후")
                startFasterRouteWatch()
                naviView.postDelayed({
                    naviView.requestLayout()
                    naviView.invalidate()
                    // 300ms 뒤에도 한 번 더 - SDK가 route 진입 애니메이션/초기화 과정에서
                    // 음량을 뒤늦게 재설정하는 케이스까지 커버. #문제시 원복
                    applyKakaoSdkVolume()
                    logNaviViewDiagnostics("guideNewDestinations 300ms 후")
                }, 300)
            }
        }
    }

    // v14.4: 예전에 "화면이 안 바뀐다" 문제를 진단하려고 3초마다 화면을 통째로 강제로
    // 다시 그리게 하던 코드였음(startNaviStateDiagnosticLoop) - 진단 목적은 끝났고,
    // 안내 내내 3초마다 불필요하게 다시 그리기를 강제해서 배터리/성능을 갉아먹고 있어서
    // 통째로 제거함. #문제시 원복(git log 참고)

    private fun logNaviViewDiagnostics(tag: String) {
        try {
            val curTrip = try {
                KNSDK.sharedGuidance()?.let { g ->
                    val m = g.javaClass.methods.firstOrNull { it.name.equals("getCurTrip", true) || it.name.equals("getTrip", true) }
                    m?.invoke(g)
                }
            } catch (e: Exception) { "조회실패(${e.message})" }
            val gps = try {
                KNSDK.sharedGpsManager()?.recentGpsData?.let { "pos=(${it.pos.x},${it.pos.y}) speed=${it.speed} angle=${it.angle}" }
            } catch (e: Exception) { "조회실패(${e.message})" }
            val childTree = try {
                dumpChildTree(naviView, 0)
            } catch (e: Exception) { "덤프실패(${e.message})" }
            NavLogger.d(
                this,
                "[naviView 진단:$tag] width=${naviView.width} height=${naviView.height} " +
                    "visibility=${naviView.visibility} isAttachedToWindow=${naviView.isAttachedToWindow} " +
                    "isShown=${naviView.isShown} curTrip=$curTrip gps=$gps childTree=$childTree"
            )
        } catch (e: Exception) {
            NavLogger.e(this, "logNaviViewDiagnostics 예외($tag): ${e.message}")
        }
    }

    // naviView 내부에 실제로 어떤 자식 뷰들이 붙어있는지(경로선/방향안내 바 등 가이드 UI
    // 구성요소가 실제로 attach됐는지) 확인하기 위한 트리 덤프. #문제시 원복
    private fun dumpChildTree(view: View, depth: Int): String {
        if (depth > 4) return ""
        val self = "${view.javaClass.simpleName}(${view.width}x${view.height},vis=${view.visibility})"
        if (view !is android.view.ViewGroup || view.childCount == 0) return self
        val children = (0 until view.childCount).joinToString(",") { dumpChildTree(view.getChildAt(it), depth + 1) }
        return "$self[$children]"
    }

    // 서페이스가 실제로 surfaceCreated/surfaceChanged까지 도달하는지 순수 진단용으로 로그만 남김.
    // (이전 MapActivity 오버레이 방식 디버깅에서 이 로그가 근본 원인 진단에 핵심적이었음) #문제시 원복
    private fun hookSurfaceViewLifecycle(root: View) {
        try {
            if (root is android.view.SurfaceView) {
                NavLogger.d(this, "hookSurfaceViewLifecycle: SurfaceView 발견 (${root.javaClass.name}), holder.isCreating=${root.holder?.surface?.isValid}")
                root.holder?.addCallback(object : android.view.SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                        NavLogger.d(this@KakaoNaviActivity, "[SurfaceHolder ${root.javaClass.simpleName}] surfaceCreated")
                    }
                    override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {
                        NavLogger.d(this@KakaoNaviActivity, "[SurfaceHolder ${root.javaClass.simpleName}] surfaceChanged format=$format ${width}x$height")
                    }
                    override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
                        NavLogger.d(this@KakaoNaviActivity, "[SurfaceHolder ${root.javaClass.simpleName}] surfaceDestroyed")
                    }
                })
            }
            if (root is android.view.ViewGroup) {
                for (i in 0 until root.childCount) {
                    hookSurfaceViewLifecycle(root.getChildAt(i))
                }
            }
        } catch (e: Exception) {
            NavLogger.e(this, "hookSurfaceViewLifecycle 예외: ${e.message}")
        }
    }

    // v1.0.95: 델리게이트는 안 건드리고 View 트리에서 "안내종료" 텍스트를 가진 클릭 가능한
    // View만 찾아서 finishGuidance()를 추가로 걸어줌(기존 SDK 내부 클릭 동작을 대체 -
    // 눌러도 반응이 없던 버튼이라 대체해도 기존 동작을 깨뜨릴 게 없음). #문제시 원복
    private val nativeExitHookTagKey = "tmapnda_exit_hooked".hashCode()
    private fun attachNativeExitButtonHook(naviView: KNNaviView) {
        try {
            naviView.viewTreeObserver.addOnGlobalLayoutListener {
                try {
                    scanAndHookExitButton(naviView)
                } catch (e: Exception) {
                    NavLogger.e(this, "[안내종료훅] 스캔 예외: ${e.message}")
                }
                hookKakaoMenuButton(naviView)
            }
        } catch (e: Exception) {
            NavLogger.e(this, "[안내종료훅] 리스너 등록 예외: ${e.message}")
        }
    }

    // 사용량 같은 상태 문구를 알림창 대신 화면 아래에 5초 동안 띄운다(네이버 길안내 화면과 같은 모양).
    private var kakaoStatusBoxView: android.widget.TextView? = null
    private val kakaoStatusBoxHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private fun showKakaoStatusBox(text: String, durationMs: Long = 5000L) {
        try {
            val root = findViewById<android.widget.FrameLayout>(android.R.id.content) ?: return
            var v = kakaoStatusBoxView
            if (v == null || v.parent == null) {
                v = android.widget.TextView(this).apply {
                    setTextColor(android.graphics.Color.WHITE)
                    textSize = 16f
                    gravity = android.view.Gravity.CENTER
                    setPadding(PopupCard.dp(this@KakaoNaviActivity, 22), PopupCard.dp(this@KakaoNaviActivity, 12), PopupCard.dp(this@KakaoNaviActivity, 22), PopupCard.dp(this@KakaoNaviActivity, 12))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#E61B2430"))
                        cornerRadius = PopupCard.dp(this@KakaoNaviActivity, 22).toFloat()
                    }
                    elevation = 30f
                }
                root.addView(v, android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                    bottomMargin = PopupCard.dp(this@KakaoNaviActivity, 120)
                })
                kakaoStatusBoxView = v
            }
            v.text = text
            v.visibility = View.VISIBLE
            kakaoStatusBoxHandler.removeCallbacksAndMessages(null)
            kakaoStatusBoxHandler.postDelayed({ kakaoStatusBoxView?.visibility = View.GONE }, durationMs)
        } catch (e: Exception) {
            NavLogger.e(this, "[사용량표시] 예외: ${e.message}")
        }
    }

    // 아래 바 ☰(SDK 이름 bottom_drive_btn_menu)를 누르면 우리 옵션 판이 먼저 뜨고, 거기서
    // "카카오 메뉴 열기"를 누르면 SDK 원래 메뉴가 열리게 한다. SDK의 클릭 동작은 건드리지 않고
    // 터치만 가로채며, 원래 메뉴는 performClick()으로 그대로 연다. 버튼을 못 찾으면 아무것도 안 바뀐다.
    private val kakaoMenuHookTagKey = "tmapnda_menu_hooked".hashCode()
    private var kakaoMenuSheet: KakaoMenuSheet? = null
    private fun hookKakaoMenuButton(naviView: View) {
        try {
            val id = resources.getIdentifier("bottom_drive_btn_menu", "id", packageName)
            if (id == 0) return
            val btn = naviView.findViewById<View>(id) ?: return
            if (btn.getTag(kakaoMenuHookTagKey) == true) return
            btn.setTag(kakaoMenuHookTagKey, true)
            btn.setOnTouchListener { v, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> true
                    android.view.MotionEvent.ACTION_UP -> {
                        if (event.x >= 0 && event.x <= v.width && event.y >= 0 && event.y <= v.height) {
                            val host = findViewById<android.widget.FrameLayout>(android.R.id.content)
                            val bundled = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean("kakao_options_in_menu", true)
                            if (host != null && bundled) {
                                val sheet = kakaoMenuSheet?.takeIf { true } ?: KakaoMenuSheet(this, host) { btn.performClick() }.also { kakaoMenuSheet = it }
                                if (sheet.isShowing) sheet.dismiss() else sheet.show()
                            } else {
                                btn.performClick()
                            }
                        }
                        true
                    }
                    else -> true
                }
            }
            NavLogger.d(this, "[카카오메뉴훅] 아래 바 메뉴 버튼에 우리 옵션 판 연결됨")
        } catch (e: Exception) {
            NavLogger.e(this, "[카카오메뉴훅] 예외: ${e.message}")
        }
    }

    private fun scanAndHookExitButton(view: View) {
        val text = try {
            when (view) {
                is android.widget.TextView -> view.text?.toString()
                else -> null
            }
        } catch (e: Exception) { null }

        if (text != null && (text == "안내종료" || text == "안내 종료")) {
            if (view.getTag(nativeExitHookTagKey) == null) {
                view.setTag(nativeExitHookTagKey, true)
                view.isClickable = true
                view.setOnClickListener {
                    NavLogger.d(this, "[안내종료훅] 내장 안내종료 버튼 클릭 감지 - finishGuidance() 직접 호출")
                    finishGuidance()
                }
            }
            // v10.4: 로그로 실제 확인됨(재억, 2026-08-16) - "호스트=MaterialTextView(w=0,h=0)".
            // 즉 host 탐색 로직이 글자(view) 자신에서 전혀 확장을 못 했고, 그 이유는 이 블록
            // 전체가 view.getTag(...)==null 가드 안에 있어서 GlobalLayoutListener가 처음
            // 호출된 딱 그 순간(=아직 하위 View들이 측정 전이라 width/height가 0)에만 실행되고
            // 그 뒤로 레이아웃이 실제 최종 크기로 다 잡혀도 다시는 안 돌았기 때문. 클릭리스너
            // 부착(한 번만 해도 되는 것)과 host 재탐색+터치리스너 부착(레이아웃 바뀔 때마다
            // 최신 크기로 다시 계산해야 하는 것)을 분리 - 아래 블록은 태그 가드 밖으로 빼서
            // GlobalLayoutListener가 부를 때마다(=레이아웃이 안정된 이후를 포함해) 매번
            // 재계산하도록 함. setOnTouchListener는 그냥 덮어쓰기라 여러 번 걸어도 무해함. #문제시 원복
            if (view.height > 0) {
                // v9.6: 160dp까지 늘려도 실제로는 안 넓어진다는 재억 실차 영상 확인 결과 -
                // 원인은 "바로 위 부모"가 원래 버튼만큼만 작아서, 그 부모 자체의 원래 테두리
                // 바깥은 애초에 터치가 전달되지 않았던 것. 더 큰 조상(패널 폭만큼 넓은 View)을
                // 찾아서 그쪽에 델리게이트를 걸어야 실제로 넓어짐. #문제시 원복
                try {
                    // v10.6: v10.5에서 "배경이 ColorDrawable(단색)인지"만 검사했더니 실차
                    // 로그에서 파란배경탐지=false만 계속 찍힘(재억 확인) - 카카오 SDK가
                    // 버튼 배경을 단색이 아니라 GradientDrawable(둥근모서리 도형)이나
                    // RippleDrawable/LayerDrawable/InsetDrawable(선택효과 포함 배경) 같은
                    // 감싸는 형태로 그리고 있을 가능성이 높음. 이런 래퍼 안쪽까지 벗겨서
                    // 실제 단색을 찾도록 unwrapColor()를 추가. 파란색을 끝내 못 찾은 경우엔
                    // 안전장치 없이 화면 전체까지 올라가버리던 v10.5 폴백 버그도 같이 고쳐서,
                    // 예전처럼 적당한 크기 제한을 다시 둠(최소한 지금보다 나빠지진 않게).
                    // 그리고 각 단계별 배경 타입을 로그로 남겨서, 이번에도 못 찾으면 다음
                    // 로그에서 정확히 무슨 타입인지 바로 알 수 있게 함. #문제시 원복
                    fun unwrapColor(d: android.graphics.drawable.Drawable?, depthLimit: Int = 5): Int? {
                        if (d == null || depthLimit <= 0) return null
                        return when (d) {
                            is android.graphics.drawable.ColorDrawable -> d.color
                            is android.graphics.drawable.GradientDrawable -> {
                                try {
                                    val f = android.graphics.drawable.GradientDrawable::class.java.getDeclaredField("mFillPaint")
                                    f.isAccessible = true
                                    (f.get(d) as? android.graphics.Paint)?.color
                                } catch (e: Exception) { null }
                            }
                            is android.graphics.drawable.RippleDrawable -> {
                                (0 until d.numberOfLayers).firstNotNullOfOrNull { unwrapColor(d.getDrawable(it), depthLimit - 1) }
                            }
                            is android.graphics.drawable.LayerDrawable -> {
                                (0 until d.numberOfLayers).firstNotNullOfOrNull { unwrapColor(d.getDrawable(it), depthLimit - 1) }
                            }
                            is android.graphics.drawable.InsetDrawable -> unwrapColor(d.drawable, depthLimit - 1)
                            is android.graphics.drawable.StateListDrawable -> {
                                try {
                                    val m = android.graphics.drawable.DrawableContainer::class.java.getDeclaredMethod("getCurrent")
                                    unwrapColor(m.invoke(d) as? android.graphics.drawable.Drawable, depthLimit - 1)
                                } catch (e: Exception) { null }
                            }
                            else -> null
                        }
                    }
                    fun isBlue(color: Int): Boolean {
                        val r = android.graphics.Color.red(color)
                        val g = android.graphics.Color.green(color)
                        val b = android.graphics.Color.blue(color)
                        val a = android.graphics.Color.alpha(color)
                        return a > 40 && b > r + 20 && b > g + 20 && b > 60
                    }
                    var host: android.view.View = view
                    var blueHost: android.view.View? = null
                    var cursor = view.parent
                    var depth = 0
                    // v10.5 폴백 버그 수정: 파란색을 못 찾았을 때 화면 전체까지 올라가버리는 것을
                    // 막기 위한 안전장치(원래 버튼 크기의 6배, 최소 250px) - 아래 "host"(파란색
                    // 아닌 일반 폴백) 후보 크기 제한용으로 계속 씀. #문제시 원복
                    val maxFallbackSize = (view.height * 6).coerceAtLeast(250)
                    // v14.4: 재억 지적 - v14.3의 "화면 위쪽 150px이면 상단바"라는 추측이
                    // 틀렸음(메뉴 팝업의 안내종료도 화면 위쪽에 뜨는 경우가 있어서 똑같이
                    // 걸려버림 - 다시 글자만 눌리는 걸로 좁아짐). 추측이 아니라, 우리 앱이
                    // 실제로 그리는 상단바(binding.llTopBarRow)의 화면 좌표를 직접 구해서
                    // "그 자리랑 진짜 겹치는지"로만 판단함. 진짜 상단바랑 겹칠 때만 제외하고,
                    // 그 외(메뉴 팝업 등)는 크기·위치 상관없이 원래 카카오 SDK가 잡아준
                    // 영역 그대로 씀. #문제시 원복
                    val topBarRect = android.graphics.Rect()
                    val topBarLoc = IntArray(2)
                    try {
                        binding.llTopBarRow.getLocationOnScreen(topBarLoc)
                        topBarRect.set(
                            topBarLoc[0], topBarLoc[1],
                            topBarLoc[0] + binding.llTopBarRow.width,
                            topBarLoc[1] + binding.llTopBarRow.height
                        )
                    } catch (e: Exception) {
                        NavLogger.e(this, "[안내종료훅] 상단바 좌표 조회 예외: ${e.message}")
                    }
                    val screenLoc = IntArray(2)
                    while (cursor is android.view.View && depth < 15) {
                        val c = cursor
                        val bg = c.background
                        val color = unwrapColor(bg)
                        if (color != null) {
                            if (isBlue(color)) {
                                c.getLocationOnScreen(screenLoc)
                                val cRect = android.graphics.Rect(
                                    screenLoc[0], screenLoc[1],
                                    screenLoc[0] + c.width, screenLoc[1] + c.height
                                )
                                val overlapsRealTopBar = !topBarRect.isEmpty && android.graphics.Rect.intersects(cRect, topBarRect)
                                if (!overlapsRealTopBar) {
                                    blueHost = c
                                    break
                                }
                            }
                        }
                        if ((c.width > host.width || c.height > host.height) &&
                            c.width <= maxFallbackSize && c.height <= maxFallbackSize) {
                            host = c
                        }
                        cursor = c.parent
                        depth++
                    }
                    if (blueHost != null) {
                        host = blueHost
                    }
                    // v10.2: "160dp로 넓혀도 여전히 글자에서만 눌린다"는 재억 실차 재확인 -
                    // 원인 재파악: android.view.TouchDelegate는 "타겟 뷰의 바로 위 부모"에
                    // 걸어야만 내부 좌표 변환(view.left/top 기준 단순 오프셋)이 맞게 동작함.
                    // host는 여러 단계 위 조상이라 이 좌표 변환 자체가 어긋나서, 겉보기엔
                    // 넓은 rect가 잡혀도 실제로는 원래 글자 부근만 반응했던 것. TouchDelegate의
                    // 좌표 변환에 기대지 않고, host에 직접 터치리스너를 달아 "host 영역 안에서
                    // 손을 뗐으면(ACTION_UP) view.performClick() 직접 호출"로 대체 - 몇 단계
                    // 위 조상이든 좌표 오차 없이 확실하게 클릭이 전달됨. #문제시 원복
                    host.setOnTouchListener { _, event ->
                        when (event.action) {
                            android.view.MotionEvent.ACTION_DOWN -> true
                            android.view.MotionEvent.ACTION_UP -> {
                                if (event.x >= 0 && event.x <= host.width &&
                                    event.y >= 0 && event.y <= host.height
                                ) {
                                    view.performClick()
                                }
                                true
                            }
                            else -> true
                        }
                    }
                } catch (e: Exception) {
                    NavLogger.e(this, "[안내종료훅] 델리게이트 재계산 예외: ${e.message}")
                }
            }
        }

        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                scanAndHookExitButton(view.getChildAt(i))
            }
        }
    }

    // KNNaviView 내장 "안내종료" 버튼은 우리 finishGuidance()와 안 이어져 있어서, 리플렉션으로
    // 델리게이트 세터를 찾아 프록시를 걸고 exit/end 계열 콜백이 오면 finish() 처리. #문제시 원복
    private fun attachExitHook(naviView: KNNaviView) {
        if (exitHookAttached) return
        try {
            val setterCandidates = naviView.javaClass.methods.filter {
                it.name.contains("Delegate", ignoreCase = true) &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].isInterface
            }
            for (setter in setterCandidates) {
                val ifaceClass = setter.parameterTypes[0]
                val proxy = java.lang.reflect.Proxy.newProxyInstance(
                    ifaceClass.classLoader,
                    arrayOf(ifaceClass)
                ) { _, method, args ->
                    val argsText = args?.joinToString { it?.toString() ?: "null" } ?: ""
                    NavLogger.d(this, "[KNNaviView ${ifaceClass.simpleName}] ${method.name}($argsText)")
                    if (argsText.contains("exit", true) || argsText.contains("end", true) ||
                        method.name.contains("exit", true) || method.name.contains("finish", true)
                    ) {
                        runOnUiThread { finishGuidance() }
                    }
                    if (method.returnType == Boolean::class.javaPrimitiveType) true else null
                }
                try {
                    setter.invoke(naviView, proxy)
                    NavLogger.d(this, "KNNaviView 델리게이트 후킹 성공: ${setter.name}(${ifaceClass.simpleName})")
                } catch (e: Exception) {
                    NavLogger.e(this, "KNNaviView 델리게이트 후킹 실패(${setter.name}): ${e.message}")
                }
            }
            exitHookAttached = true
        } catch (e: Exception) {
            NavLogger.e(this, "KNNaviView exit hook 예외: ${e.message}")
        }
    }

    // v1.0.94: 별도 Activity라 MapActivity 좌측 HUD가 구조적으로 안 비치는 문제를,
    // MapActivity와 동일한 앱 전역 싱글턴(OpenpilotStateRepository/SdiDataRepository)을
    // 그대로 관찰해서 자체 미니 HUD로 복제하는 방식으로 해결. #문제시 원복
    private val hudPollHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // v19.3.30: 재억 제보 - "화면을 축소해서 전체 경로를 보면 회전 화살표가 제대로 나오는데,
    // 평소(확대) 상태에선 잘린 것처럼 얇게 나온다"는 관찰. logNaviViewDiagnostics는 기존엔
    // 길안내 시작 시점에만 찍혀서, 이렇게 나중에(주행 중 줌 상태 바뀔 때) 재현되는 경우를
    // 못 잡았음. 아래 sdiRunnable(1초 주기)에 얹어서 15초마다 한 번씩 이 진단을 같이
    // 찍음 - 카카오 SDK가 그리는 회전 박스(KNComponentCurDirectionView 등)의 실제
    // 가로/세로 픽셀 크기가 그대로 로그에 남아서, 다음에 짤린 순간의 스크린샷+로그를
    // 같이 받으면 "박스 자체가 비정상적으로 큰 건지 vs 아이콘 모양만 저런 건지" 바로 구분 가능. #문제시 원복
    private var naviViewDiagnosticTick = 0
    private fun startMiniHudBinding() {
        // v: 사용자 최종 확정(2026-08-10) - 화면 문구는 딱 4개만: "Cruise On"/"Cruise Off",
        // "콤마 연결 중"/"콤마 연결 대기". "콤마 연결됨"이나 빈 칸 상태는 없음. #문제시 원복
        fun updateConnectionUi() {
            val state = OpenpilotStateRepository.state.value
            val mainConnected = state != null && state.ip.isNotEmpty() && state.ip != "-"
            val ndaConnected = OpenpilotStateRepository.ndaConnected.value == true
            if (mainConnected || ndaConnected) {
                binding.tvConnectionStatus?.text = "Comma 연결됨"
                // v: 사용자 요청(재억, 2026-08-12) - MapActivity와 동일하게 연결됨 상태를
                // 초록색으로 강조(Cruise On의 파란색 #4FC3F7과 구분). #문제시 원복
                binding.tvConnectionStatus?.setTextColor(android.graphics.Color.parseColor("#4CAF50"))
                binding.vConnectionDot?.setBackgroundResource(R.drawable.shape_circle_green)
            } else {
                // v19.4.97: 신호는 보내는데 회신이 없으면 "연결 대기" 대신 "회신 없음" 한 줄. #문제시 원복
                binding.tvConnectionStatus?.text =
                    if (OpenpilotStateRepository.opkrConnected) "OPKR 연결됨" else if (OpenpilotStateRepository.isNoReply()) "Comma 회신 없음" else "Comma 연결 대기"
                binding.tvConnectionStatus?.setTextColor(android.graphics.Color.parseColor(if (OpenpilotStateRepository.opkrConnected) "#4CAF50" else "#C8C8C8"))
                binding.vConnectionDot?.setBackgroundResource(R.drawable.shape_circle_gray)
            }
        }
        OpenpilotStateRepository.ndaConnected.observe(this) { updateConnectionUi() }
        OpenpilotStateRepository.sending.observe(this) {
            updateConnectionUi()
            OpenpilotStateRepository.state.value?.let { s -> if (OpenpilotStateRepository.isNoReply()) binding.tvActiveStatus?.visibility = View.GONE }
        }

        OpenpilotStateRepository.state.observe(this) { state ->
            // v4.23: MapActivity와 동일 - 원본 active 대신 안정화된 displayActive 사용,
            // 진동이 심하면 "OP 불안정"으로 표시. #문제시 원복
            binding.tvActiveStatus?.visibility = View.VISIBLE
            when {
                state.isFlickering -> {
                    binding.tvActiveStatus?.text = "Cruise 불안정"
                    binding.tvActiveStatus?.setTextColor(android.graphics.Color.parseColor("#FFA726"))
                }
                state.displayActive -> {
                    binding.tvActiveStatus?.text = "Cruise On"
                    binding.tvActiveStatus?.setTextColor(android.graphics.Color.parseColor("#4FC3F7"))
                }
                OpenpilotStateRepository.isNoReply() -> binding.tvActiveStatus?.visibility = View.GONE
                // v: 재억 요청(2026-11-15) - 상태(active) 회신을 안 보내는 콤마(npilot 등)는 크루즈 줄을 숨김. #문제시 원복
                OpenpilotStateRepository.ndaConnected.value == true && (state.ip.isEmpty() || state.ip == "-") -> {
                    binding.tvActiveStatus?.visibility = View.GONE
                }
                else -> {
                    binding.tvActiveStatus?.text = "Cruise Off"
                    binding.tvActiveStatus?.setTextColor(android.graphics.Color.parseColor("#C8C8C8"))
                }
            }
            updateConnectionUi()
            binding.tvCarrotVersion?.text = state.carrot2
            binding.tvCarrotIp?.text = if (state.ip.isNotEmpty() && state.ip != "-") "IP: ${state.ip}" else "IP: -"
            when (state.trafficState) {
                1 -> binding.vTrafficLight?.setBackgroundResource(R.drawable.shape_circle_red)
                2 -> binding.vTrafficLight?.setBackgroundResource(R.drawable.shape_circle_green)
                else -> binding.vTrafficLight?.setBackgroundResource(R.drawable.shape_circle_gray)
            }
        }

        // MapActivity의 extractAndDisplaySdiInfo()가 SdiDataRepository에 실제 값을 채워주도록
        // 고쳐놨음(예전엔 아무데서도 안 채워서 "300m 고정" 문제가 있었음) - 여기선 그 값을
        // 그대로 폴링해서 MapActivity HUD와 동일한 규칙으로 표시. #문제시 원복
        val sdiRunnable = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                binding.tvRoadSpeedLimit?.text = if (SdiDataRepository.roadLimitSpeed >= 30) SdiDataRepository.roadLimitSpeed.toString() else "--"

                if (SdiDataRepository.isBlockSection && SdiDataRepository.sdiBlockDist > 0) {
                    binding.llBlockInfo?.visibility = View.VISIBLE
                    binding.tvBlockAvgSpeed?.text = "평균: ${SdiDataRepository.sdiBlockSpeed}km/h"
                    binding.tvBlockDist?.text = "거리: ${SdiDataRepository.sdiBlockDist}m"
                    val bt = SdiDataRepository.sdiBlockTime
                    binding.tvBlockTime?.text = String.format("시간: %d:%02d", bt / 60, bt % 60)
                } else {
                    binding.llBlockInfo?.visibility = View.GONE
                }

                val sdiType = SdiDataRepository.sdiType
                val sdiSpeedLimit = SdiDataRepository.sdiSpeedLimit
                val sdiDist = SdiDataRepository.sdiDistance
                if (sdiType > 0 || (sdiSpeedLimit > 0 && sdiDist > 0)) {
                    binding.tvSdiSpeedLimit?.text = if (sdiSpeedLimit > 0) "${sdiSpeedLimit}km" else "-"
                    binding.tvSdiDist?.text = if (sdiDist >= 1000) String.format("%.1fkm", sdiDist / 1000.0) else "${sdiDist}m"
                    // v: MapActivity(티맵 화면)와 동일한 버그 수정 + 타입/아이콘 확장 - 두
                    // 화면 항상 동일하게 유지하는 원칙에 따라 그대로 반영. #문제시 원복
                    val typeName = when (sdiType) {
                        0 -> "신호+과속 단속"
                        1 -> "과속 단속"
                        2 -> "구간단속 시작"
                        3 -> "구간단속 종료"
                        4 -> "구간단속 중"
                        6 -> "신호 단속"
                        7 -> "이동식 단속"
                        8 -> "과속위험구간"
                        9 -> "버스전용차로"
                        11 -> "갓길감시"
                        12 -> "끼어들기 금지"
                        13 -> "교통정보수집"
                        15 -> "과적차량 단속"
                        16 -> "적재불량 단속"
                        17 -> "주차단속"
                        19 -> "철길건널목"
                        20 -> "어린이보호구역"
                        22 -> "과속방지턱"
                        25 -> "휴게소"
                        26 -> "톨게이트"
                        27 -> "안개주의"
                        29 -> "사고다발구간"
                        30 -> "급커브 주의"
                        32 -> "급경사 주의"
                        33 -> "야생동물 사고구간"
                        else -> if (sdiSpeedLimit > 0) "단속 카메라" else "주의 구간"
                    }
                    val iconRes = when (sdiType) {
                        0, 1, 7, 2, 3, 4, 8 -> R.drawable.ic_event_camera
                        6 -> R.drawable.ic_event_traffic_lights
                        9 -> R.drawable.ic_event_bus
                        11 -> R.drawable.ic_event_shoulder
                        12 -> R.drawable.ic_event_cutin
                        13 -> R.drawable.ic_event_antenna
                        15, 16 -> R.drawable.ic_event_truck
                        17 -> R.drawable.ic_event_parking
                        19 -> R.drawable.ic_event_railroad
                        20 -> R.drawable.ic_event_school_zone
                        22 -> R.drawable.ic_event_hump
                        25 -> R.drawable.ic_event_rest_area
                        26 -> R.drawable.ic_event_toll
                        27 -> R.drawable.ic_event_fog
                        29 -> R.drawable.ic_event_accident
                        30 -> R.drawable.ic_event_curve
                        32 -> R.drawable.ic_event_downhill
                        33 -> R.drawable.ic_event_animal
                        else -> null
                    }
                    binding.tvSdiDescr?.text = typeName
                    updateTopBarEventDisplay(typeName, binding.tvSdiDist?.text?.toString(), iconRes)
                } else {
                    binding.tvSdiSpeedLimit?.text = ""
                    binding.tvSdiDist?.text = "--"
                    binding.tvSdiDescr?.text = "--"
                    updateTopBarEventDisplay(null, null, null)
                }
                // v: 사용자 최종 확정(2026-08-10)으로 연결 상태 텍스트는 updateConnectionUi()가
                // 상태 변경 즉시 처리하므로, 여기서 1초마다 따로 갱신할 필요가 없어짐(중복
                // 갱신은 예전에 실제로 버그를 냈던 패턴이라 아예 제거). #문제시 원복
                // v: 재억 제보(2026-08-30, "경유지 지나갔는데 취소 버튼이 그대로 남아있다") -
                // 경유지가 추가돼 있는 상태에서, 카카오가 "이제 최종목적지로 향하고 있다"
                // (경유지를 이미 지남)고 알려주면 자동으로 취소 버튼을 숨기고 상태를 정리.
                // 명시적으로 "경유지 취소"를 눌렀을 때와 똑같이 처리하되, 경로 재계산은
                // 필요 없음(이미 지나갔으니 그대로 진행). #문제시 원복
                // v: 재억 요청(2026-09-02) - 경유지 여러 개 지원. 전부 지난 경우(최종목적지로
                // 향함)뿐 아니라 "앞의 몇 개만 지난" 경우도 처리해야 해서, 델리게이트가
                // 계산해둔 passedViaCount만큼 목록 앞에서 지움. #문제시 원복
                // v: 재억 요청(2026-09-06, 실기기 로그로 확인) - 위 headingToFinalDestination/
                // passedViaCount는 카카오의 getLocationsOfPois()가 계속 pois.size=1을 돌려주는
                // 버그(경유지가 실제로 있는데도 "없다"고 판단)에 의존하고 있어서 계속 안 됐음.
                // "티맵처럼 일정 범위에 들어가면 경유지 완료 처리해달라"는 요청대로, 카카오 API에
                // 의존하지 않고 저희가 이미 갖고 있는 경유지 좌표 + 현재 GPS 위치의 거리로 직접
                // 판정하도록 교체(50m 이내면 통과로 간주). #문제시 원복
                if (activeWaypoints.isNotEmpty()) {
                    val (curLat, curLon) = resolveCurrentWgs84LatLonForSearch()
                    if (curLat != null && curLon != null) {
                        val next = activeWaypoints.first()
                        val distToNext = distanceMeters(curLat, curLon, next.lat, next.lon)
                        if (distToNext < WAYPOINT_ARRIVAL_RADIUS_M) {
                            activeWaypoints.removeAt(0)
                            syncWaypointsToIntent()
                            NavLogger.d(this@KakaoNaviActivity, "[경유지] 거리기반 통과 감지(${distToNext.toInt()}m): '${next.name}' 목록에서 제거 (남은 ${activeWaypoints.size}개)")
                            if (activeWaypoints.isEmpty()) {
                                binding.btnCancelWaypoint?.visibility = View.GONE
                            }
                            removePassedViaFromKakaoTrip(next.name)
                        }
                    }
                }
                // v: 재억 제보(2026-09-02) - 카카오 메뉴 음량과의 동기화. 이 1초 루프는
                // 진단 로그용으로만 남기고, 실제 동기화는 아래 250ms 루프가 담당함. #문제시 원복
                logKakaoVolumeDiagnostics()
                naviViewDiagnosticTick++
                // 2026-12-04 재억 지시: 15초마다 찍던 진단 덤프는 로그 14%를 차지해 제거. #문제시 원복: 아래 주석 해제
                if (naviViewDiagnosticTick >= 15) {
                    naviViewDiagnosticTick = 0
                    // logNaviViewDiagnostics("주기(15초)")
                }
                hudPollHandler.postDelayed(this, 1000)
                renderLaneSignalBar(this@KakaoNaviActivity, binding.llLaneSignalBar, binding.llLaneBoxes, binding.tvTrafficLightCountdown, "kakao")
                renderAlertBanners(this@KakaoNaviActivity, binding.llAccidentAlert, binding.tvAccidentAlert, binding.llEmergencyAlert, binding.tvEmergencyAlert)
                updateNavNotification()
            }
        }
        hudPollHandler.postDelayed(sdiRunnable, 1000)

        // v: 재억 요청(2026-09-02) - "카카오 길안내 화면에서 카카오 자체 음량이랑 실시간
        // 동기화도 가능한가?" -> 가능. 1초 주기 진단 루프에 얹어두면 최대 1초까지 늦어서
        // "실시간"으로 안 느껴지므로, 카카오 쪽 음량 값만 따로 250ms마다 확인해서 바뀐 게
        // 보이면 즉시 앱 저장값에 반영하고 화면에도 표시함. 값을 읽기만 하는 가벼운 작업이라
        // 부담이 거의 없음. #문제시 원복
        val kakaoVolumeSyncRunnable = object : Runnable {
            override fun run() {
                syncGuideVolumeFromKakaoNow()
                hudPollHandler.postDelayed(this, 250)
            }
        }
        hudPollHandler.postDelayed(kakaoVolumeSyncRunnable, 250)

        try {
            val vn = BuildConfig.VERSION_NAME
            binding.tvAppVersion?.text = "v$vn"
        } catch (e: Exception) { /* 무시 */ }
        binding.btnGpsStatus?.text = "GPS 확인 중"
        // 재억 요청(2026-11-09): GPS/콤마 연결 상태를 누르면 새로고침. #문제시 원복
        binding.btnGpsStatus?.setOnClickListener {
            try { locationManager?.removeUpdates(this) } catch (_: Exception) {}
            startRealtimeGpsForwarding()
            Toast.makeText(this, "GPS 새로고침", Toast.LENGTH_SHORT).show()
        }
        binding.tvConnectionStatus?.setOnClickListener {
            requestUdpRefresh(this)
            Toast.makeText(this, "콤마 연결 새로고침", Toast.LENGTH_SHORT).show()
        }
    }

    // v1.0.97: MapActivity와 동일한 스타일의 티맵음소거/카카오음소거/검색/로그전송 버튼과
    // 최근 목적지 패널(5개+더보기)을 KakaoNaviActivity에도 추가. 검색/더보기는 자체 검색
    // UI를 새로 만들지 않고, MapActivity가 finish() 이후 백스택에서 그대로 재개될 때
    // PendingMapAction 신호로 처리하도록 함(중복 구현 회피). #문제시 원복
    // v1.7: nMirror(안드로이드오토 미러링 앱) 분석 결과, BIND_NOTIFICATION_LISTENER_SERVICE +
    // androidx.car.app.NAVIGATION_TEMPLATES 권한을 갖고 있어서, 표준 안드로이드 내비게이션
    // 알림(CarAppExtender + CATEGORY_NAVIGATION)을 감지해 실제 차량
    // 클러스터/HUD로 전달해주는 것으로 추정됨(Tmap/카카오내비 원본 앱이 이 방식으로 이미
    // 뜨고 있었을 가능성). 루트 권한이나 nMirror 전용 프로토콜 없이, 표준 알림만 올려서
    // 시도해봄 - 안 잡히면 그냥 일반 알림 하나 뜨는 것 외엔 부작용 없음. #문제시 원복
    private val NAV_NOTIFICATION_CHANNEL_ID = "kakao_nav_channel"
    private val NAV_NOTIFICATION_ID = 8420

    private fun ensureNavNotificationChannel() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                NAV_NOTIFICATION_CHANNEL_ID,
                "카카오 길안내",
                android.app.NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNavNotification() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            val kr = KakaoRouteDataRepository
            val distText = if (kr.tbtDist in 1..9998) "${kr.tbtDist}m 앞" else "안내 중"
            val mainText = kr.tbtMainText.ifEmpty { kr.roadName.ifEmpty { "카카오 안내" } }

            val builder = NotificationCompat.Builder(this, NAV_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setContentTitle(distText)
                .setContentText(mainText)
                .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .extend(
                    CarAppExtender.Builder()
                        .setImportance(NotificationManagerCompat.IMPORTANCE_LOW)
                        .build()
                )

            NotificationManagerCompat.from(this).notify(NAV_NOTIFICATION_ID, builder.build())
        } catch (e: Exception) {
            NavLogger.e(this, "[HUD?] 내비게이션 알림 갱신 예외: ${e.message}")
        }
    }

    private fun cancelNavNotification() {
        try {
            NotificationManagerCompat.from(this).cancel(NAV_NOTIFICATION_ID)
        } catch (e: Exception) { /* 무시 */ }
    }

    private fun updateMuteButtonStyle() {
        binding.ivKakaoMuteToggleIcon?.setImageResource(
            if (kakaoMuted) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off
        )
        binding.btnKakaoMuteToggle?.setBackgroundResource(
            if (kakaoMuted) R.drawable.shape_rounded_gray else R.drawable.shape_rounded_blue
        )
        binding.tvKakaoMuteToggleLabel?.text = if (kakaoMuted) "무음" else "켜짐"
    }

    private fun setupHudActionButtons() {
        updateMuteButtonStyle()

        // v3.0: Tmap 화면과 동일한 ≡ 메뉴 - 이벤트상세/신호등/최근검색 등을 열고 닫음
        binding.btnMoreMenu?.setOnClickListener { anchorView ->
            NavLogger.d(this, "[더보기메뉴] 버튼 클릭됨(카카오화면)")
            val panel = binding.svSecondaryPanel ?: return@setOnClickListener
            // v19.3.79: 재억 요청 - 메뉴도 다른 팝업들과 같은 카드 형식으로. 기존 세로 목록
            // 패널은 숨겨둔 채 그 안의 버튼들을 읽어서 카드로 보여주고, 누르면 원래 버튼의
            // 클릭을 대신 실행함. #문제시 원복
            panel.visibility = View.GONE
            PopupCard.showMenuFromPanel(this, binding.root as ViewGroup, panel as ViewGroup)
        }

        // v3.8: 티맵 화면과 동일한 동작 - 업데이트확인/도움말은 화면과 무관한 앱 전체
        // 기능이라 그대로 재사용, 앱종료는 이 화면부터 전체 태스크 종료. #문제시 원복
        binding.btnCheckUpdate?.setOnClickListener {
            NavLogger.d(this, "[업데이트확인] 버튼 클릭됨(카카오화면)")
            binding.svSecondaryPanel?.visibility = View.GONE
            Toast.makeText(this, "업데이트 확인 중...", Toast.LENGTH_SHORT).show()
            AutoUpdater.checkForUpdates(this, isManual = true)
        }
        // v3.10: GitHub 브라우저 대신 앱 안 팝업으로 (사용자 지적 2번). #문제시 원복
        binding.btnHelp?.setOnClickListener {
            binding.svSecondaryPanel?.visibility = View.GONE
            AutoUpdater.showChangelogDialog(this)
        }
        // v4.9: 진짜 "도움말" - README 웹페이지로 (티맵 화면과 동일). #문제시 원복
        binding.btnGuideHelp?.setOnClickListener {
            binding.svSecondaryPanel?.visibility = View.GONE
            try {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://github.com/Rusiperso/RusiWay/blob/openpilot/README.md")
                    )
                )
            } catch (e: Exception) {
                Toast.makeText(this, "도움말을 열 수 없습니다: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnDeleteAllLogs?.setOnClickListener {
            binding.svSecondaryPanel?.visibility = View.GONE
            android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
                .setTitle("로그 전체 삭제")
                .setMessage("저장된 로그 파일을 전부 삭제할까요? 되돌릴 수 없습니다.")
                .setPositiveButton("삭제") { _, _ ->
                    NavLogger.deleteAllLogFiles(this)
                    Toast.makeText(this, "로그를 전부 삭제했습니다.", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("취소", null)
                .show()
                .let { PanelDragHelper.tintDestructivePositiveButton(it) }
        }
        binding.btnExitApp?.setOnClickListener {
            // v4.23: MapActivity.onDestroy()가 더 이상 자동으로 서비스를 안 멈추게 바꿔서
            // (카카오 화면 중 OS가 MapActivity만 강제로 destroy하는 경우에도 UDP 서비스가
            // 안 죽게 하려고), 카카오 화면의 "앱 종료"에서도 명시적으로 멈춰줘야
            // finishAffinity() 후에도 서비스가 고아 상태로 계속 도는 걸 방지함. #문제시 원복
            // v: 재억 제보(2026-09-23) - "앱 종료"를 눌러도 백그라운드에 프로세스가 살아있음
            // (finishAffinity()는 화면만 닫지 프로세스는 안 죽임). 명시적으로 프로세스를
            // 죽여서 확실히 종료되게 함. 단, 알림 접근 권한이 켜져 있으면 그 서비스는 시스템이
            // 자체적으로 다시 띄울 수 있음(설정에서 권한을 꺼야 완전히 막힘 - 앱 코드로는
            // 제어 불가). #문제시 원복
            stopService(Intent(this, UdpSenderService::class.java))
            finishAffinity()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        // v: 재억 요청(2026-09-20) - "UI 편집" 모드 삭제(Tmap 화면과 동일). 상단바를 꾹 눌러 끌어서 옮김. #문제시 원복
        binding.btnEditPanelPosition?.visibility = View.GONE
        binding.llLeftHudPanel?.let { panel ->
            topBarDrag = PanelDragHelper.TopBarLongPressDrag(this, panel, "llLeftHudPanel",
                resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                applyMapOffsetForBarPosition()
            }
        }
        binding.btnParkedLocation?.setOnClickListener {
            binding.svSecondaryPanel?.visibility = View.GONE
            ParkedLocationPopup.show(this) { lat, lon, at -> startParkedCarView(lat, lon, at) }
        }

        binding.btnEditKey?.setOnClickListener {
            binding.svSecondaryPanel?.visibility = View.GONE
            // v: 재억 제보(2026-08-26) - 경유지/카테고리 버튼 표시를 꺼도 화면에서 바로
            // 안 사라지던 문제. onSaved 콜백을 안 넘겨줘서 저장 즉시 반영이 안 되고
            // 다음 onResume(다른 화면 갔다 오기)에야 적용됐음. 저장 직후 바로 반영. #문제시 원복
            PanelDragHelper.showAppSettingsDialog(
                this, null,
                onRestoreRequested = { restoreBackupLauncher.launch("application/json") },
                onDayNightChanged = { applyKakaoDayNight() }
            ) {
                applyKakaoDayNight()
                val showWaypointButton = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                    .getBoolean("show_waypoint_button", true)
                val showCategoryButton = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                    .getBoolean("show_category_button", true)
                val showCancelWaypointButton = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                    .getBoolean("show_cancel_waypoint_button", true)
                // v: 재억 제보(2026-08-26) - 최신버전에서도 여전히 안 사라진다는 지적 -
                // 콜백이 실제로 실행되는지, 읽은 값이 뭔지 확실히 확인하기 위한 로그. #문제시 원복
                NavLogger.d(this, "[버튼표시설정] 저장직후 적용: 경유지=$showWaypointButton 카테고리=$showCategoryButton 경유지취소=$showCancelWaypointButton")
                binding.btnAddWaypoint?.visibility = if (showWaypointButton) View.VISIBLE else View.GONE
                binding.btnNearbyCategory?.visibility = if (showCategoryButton) View.VISIBLE else View.GONE
                binding.btnFavorites?.visibility = if (getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                        .getBoolean("show_favorites_button", true)) View.VISIBLE else View.GONE
                CarrotSettingsLink.sync(this@KakaoNaviActivity, binding.btnCarrotSettings)
                syncMenuButtonDetach()
                binding.btnCancelWaypoint?.visibility = if (showCancelWaypointButton && activeWaypoints.isNotEmpty()) View.VISIBLE else View.GONE
                // v19.3.44: 재억 요청 - 상단바 표시/숨김 플로팅 버튼은 기본 안 보이고, 설정에서
                // 켰을 때만 보이게. 다른 설정들처럼 저장 즉시 반영. #문제시 원복
                binding.btnToggleTopPanel?.visibility = if (getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                        .getBoolean("show_toggle_top_panel_button", false)) View.VISIBLE else View.GONE
                binding.flMiniPlayerContainer?.let { outer ->
                    com.tmap.nda.miniplayer.MiniPlayerManager.refresh(
                        this, outer,
                        binding.ivMiniPlayerArt, binding.tvMiniPlayerTitle, binding.tvMiniPlayerArtist,
                        binding.btnMiniPlayerPlayPause
                    )
                }
                // v: 재억 제보(2026-08-26) - 경유지취소 버튼이 저장한 위치에 안 있고 계속
                // 움직이던 문제 - 처음엔 GONE 상태라 크기가 0이라 위치복원이 제대로 안 됐고,
                // 그 뒤 VISIBLE로 바뀔 때마다 저장된 위치를 다시 안 불러서 기본위치로 돌아갔음.
                // VISIBLE 되는 시점마다 위치를 다시 복원. #문제시 원복
                if (showCancelWaypointButton && activeWaypoints.isNotEmpty()) {
                    binding.btnCancelWaypoint?.post {
                        QuickIconGrid.restore(this, binding.btnCancelWaypoint!!)
                    }
                }
            }
        }

        binding.btnKakaoMuteToggle?.setOnClickListener {
            kakaoMuted = !kakaoMuted
            getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).edit()
                .putBoolean("kakao_muted", kakaoMuted).apply()
            updateMuteButtonStyle()
            Toast.makeText(this, if (kakaoMuted) "카카오 안내음성 음소거" else "카카오 안내음성 켜짐", Toast.LENGTH_SHORT).show()
        }

        binding.btnOpenSearch?.setOnClickListener {
            // 인터넷이 없으면 음성인식(구글 서버)이 안 되니 글자 검색창을 바로 연다.
            if (com.tmap.nda.naver.OfflineRouter.shouldUse(this) && com.tmap.nda.naver.OfflinePlaceSearch.available(this)) {
                showInPlaceSearchDialog()
            } else {
                startVoiceSearch()
            }
        }
        binding.btnOpenSearch?.setOnLongClickListener {
            showInPlaceSearchDialog()
            true
        }

        // v3.11: 티맵 화면과 완전히 동일하게 - 상단바 인라인 검색창(키보드 검색 액션)과
        // 최근검색 아이콘 연결 (사용자: "티맵꺼 그대로 카카오에 마춰"). #문제시 원복
        binding.etDestination?.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                val query = binding.etDestination?.text?.toString()?.trim().orEmpty()
                if (query.isNotEmpty()) performInPlaceSearch(query)
                true
            } else {
                false
            }
        }
        binding.btnVoiceSearch?.setOnClickListener {
            showFullSearchHistoryDialog()
        }

        // v11.9: MapActivity와 동일 - 집/회사를 상단바 고정 버튼으로 뺌(재억 요청). #문제시 원복
        wireTopBarQuickSlotButton(binding.btnHomeQuickSlot, QuickSlotStore.SLOT_HOME)
        wireTopBarQuickSlotButton(binding.btnWorkQuickSlot, QuickSlotStore.SLOT_WORK)
        // v: 재억 요청(2026-09-20) - 집/회사 칸 글자를 저장한 이름으로 표시. #문제시 원복
        topBarSlotLabelListener = QuickSlotStore.watchTopBarLabels(
            this, binding.root.findViewById(R.id.tvHomeSlotLabel), binding.root.findViewById(R.id.tvWorkSlotLabel)
        )

        renderRecentDestinationsPanel()
    }

    // v12.3: MapActivity와 동일 - 등록된 칸을 길게 누르면 바로 재검색하지 않고
    // "다시 검색 / 이름 변경 / 삭제 / 취소" 선택창을 먼저 보여줌. #문제시 원복
    private fun showQuickSlotLongPressMenu(slot: String) {
        val existing = QuickSlotStore.get(this, slot)
        if (existing == null) {
            pendingQuickSlotRegistration = slot
            showInPlaceSearchDialog()
            return
        }
        android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
            .setTitle(existing.name)
            // v14.10: MapActivity와 동일 - 순서를 "다시 검색 -> 이름 변경 -> 경로 방식 변경
            // -> 삭제 -> 취소"로 재변경, "안내 방법 변경"을 "경로 방식 변경"으로 이름도 변경(재억 요청). #문제시 원복
            // v: 재억 요청(2026-08-22) - "경로추가"(지금 안내 중인 목적지는 그대로 두고
            // 이 즐겨찾기를 경유지로 끼워넣기) 항목 추가. #문제시 원복
            .setItems(arrayOf("다시 검색", "이름 변경", "경로 방식 변경", "경로추가", "삭제", "취소")) { _, which ->
                when (which) {
                    0 -> {
                        pendingQuickSlotRegistration = slot
                        showInPlaceSearchDialog()
                    }
                    1 -> {
                        val input = android.widget.EditText(this).apply {
                            setText(existing.name)
                            setTextColor(android.graphics.Color.WHITE)
                        }
                        android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
                            .setTitle("이름 변경")
                            .setView(input)
                            .setPositiveButton("저장") { _, _ ->
                                val newName = input.text.toString().trim()
                                if (newName.isNotEmpty()) {
                                    QuickSlotStore.save(this, slot, existing.copy(name = newName))
                                }
                            }
                            .setNegativeButton("취소", null)
                            .show()
                    }
                    // v13.2-3: MapActivity와 동일 - 저장해둔 이동 방식만 바꾸고 싶을 때(재억 요청).
                    // v13.10부터 저장만 되고 바로 안내를 시작하지는 않음. #문제시 원복
                    2 -> showRoutePriorityDialog(existing, saveToSlot = slot)
                    3 -> addWaypointToActiveGuidance(existing)
                    4 -> QuickSlotStore.delete(this, slot)
                }
            }
            .show()
    }

    // v: 재억 제보(2026-09-02) - "안내 중에 즐겨찾기(집/회사/하트)를 누르면 바로 안내할지
    // 경유지로 추가할지 물어봐야 하는데 곧바로 목적지를 갈아치운다". 짧게 누르는 경로가
    // 화면마다 여러 군데 흩어져 있어서, "등록된 칸을 눌렀을 때"의 처리를 이 함수 하나로
    // 모음. 이미 카테고리 검색 결과 선택에 쓰던 확인창(경유지 추가 / 새 목적지)과 같은
    // 방식이고, 안내 중이 아닐 땐 예전과 완전히 동일하게 바로 안내를 시작함. #문제시 원복
    private fun handleQuickSlotTap(existing: HistoryEntry) {
        if (isGuidanceRunningNow()) {
            PopupCard.showChoice(
                this, binding.root as ViewGroup, "경유지 추가", "경유지로 추가할까요?",
                "'${existing.name}'을(를) 지금 안내(${currentDestName})의 경유지로 추가할까요, 아니면 새 목적지로 바꿀까요?",
                listOf(
                    PopupCard.Option("경유지 추가", true) { addWaypointToActiveGuidance(existing) },
                    PopupCard.Option("새 목적지로") { startGuidanceToQuickSlot(existing) }
                )
            )
        } else {
            startGuidanceToQuickSlot(existing)
        }
    }

    /** 즐겨찾기 칸의 장소로 새 안내 시작(예전 동작 그대로). #문제시 원복 */
    private fun startGuidanceToQuickSlot(existing: HistoryEntry) {
        // v13.5: 재억 지적 - 저장 안 됐으면 매번 물어보되 그 선택은 이번 한 번만,
        // 자동 저장 안 함. #문제시 원복
        if (existing.routePriorityName == null) {
            showRoutePriorityDialog(existing)
        } else {
            val saved = try {
                KNRoutePriority.valueOf(existing.routePriorityName)
            } catch (e: Exception) {
                KNRoutePriority.KNRoutePriority_Recommand
            }
            applyRouteOption(saved, existing.routeAvoidOption)
            KakaoRouteDataRepository.reset()
            activeWaypoints.clear()
            syncWaypointsToIntent()
            resolveCurrentPositionThenRequestRoute(existing.name, existing.lat, existing.lon, finishOnFailure = false)
        }
    }

    private fun wireTopBarQuickSlotButton(button: View?, slot: String) {
        button?.setOnClickListener {
            val existing = QuickSlotStore.get(this, slot)
            if (existing != null) {
                handleQuickSlotTap(existing)
            } else {
                pendingQuickSlotRegistration = slot
                showInPlaceSearchDialog()
            }
        }
        button?.setOnLongClickListener {
            showQuickSlotLongPressMenu(slot)
            true
        }
    }

    // MapActivity가 쓰는 것과 동일한 SharedPreferences 키("search_history_json")를 그대로
    // 읽어서 최근 목적지 최대 5개를 직접 표시. 나머지는 "+더보기"로 MapActivity의 전체
    // 이력 다이얼로그를 열도록 신호만 넘김. #문제시 원복
    private fun renderRecentDestinationsPanel() {
        val history = SearchHistoryStore.get(this)

        if (history.isEmpty()) {
            binding.llRecentSearchPanel?.visibility = View.GONE
            return
        }
        binding.llRecentSearchPanel?.visibility = View.VISIBLE
        val rowsContainer = binding.llRecentSearchRows ?: return
        rowsContainer.removeAllViews()
        history.take(5).forEach { entry ->
            // v: 재억 요청(2026-08-29) - "최근검색 더보기" 큰 목록에는 이미 있던 "경로추가"
            // (지금 안내 중인 목적지는 그대로 두고 경유지로 끼워넣기) 버튼이, 화면에 상시
            // 떠있는 이 작은 5줄짜리 패널에는 없었음. 동일한 스타일로 같이 추가. 안내 중이
            // 아니면(currentDestName 비어있음) 끼워넣을 대상 자체가 없으니 버튼을 숨김. #문제시 원복
            val rowContainer = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val tv = android.widget.TextView(this).apply {
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                text = entry.name
                setTextColor(android.graphics.Color.parseColor("#DDDDDD"))
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(24, 20, 24, 20)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
                setOnClickListener {
                    // v2.5: 재검색이 아니라 저장된 좌표로 바로 길안내 시작
                    // v4.17: 최근목적지 패널에서 "이미 있는" 항목을 다시 탭했을 때도
                    // save()를 안 불러서 순서가 안 바뀌던 문제(사용자 요청: 최신순 정렬) -
                    // 다시 탭해도 맨 위로 올라오게 재저장. #문제시 원복
                    SearchHistoryStore.save(this@KakaoNaviActivity, entry)
                    renderRecentDestinationsPanel()
                    // v: 재억 재지적(2026-08-28) - 길안내 화면 안의 "최근 목적지" 상시 패널도
                    // MapActivity의 동일 패널과 똑같이 팝업을 안 거치고 있었음. #문제시 원복
                    showRoutePriorityDialog(entry)
                }
            }
            rowContainer.addView(tv)
            if (isGuidanceRunningNow()) {
                val addBtn = android.widget.TextView(this).apply {
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    text = "추가"
                    textSize = 12f
                    setTextColor(android.graphics.Color.parseColor("#A0E8B0"))
                    setBackgroundResource(R.drawable.bg_chip_addroute_rounded)
                    setPadding(20, 10, 20, 10)
                    val marginParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    marginParams.marginStart = 12
                    marginParams.marginEnd = 12
                    layoutParams = marginParams
                    setOnClickListener {
                        addWaypointToActiveGuidance(entry)
                    }
                }
                rowContainer.addView(addBtn)
            }
            rowsContainer.addView(rowContainer)
        }
        binding.btnMoreHistory?.setOnClickListener {
            // v1.8: 여기서 finishGuidance()를 불러서 MapActivity로 돌아가 다이얼로그를 띄웠는데,
            // 그러면 진행 중이던 카카오 안내 자체가 끝나버림(사용자 지적 2번: "더보기 누르면
            // 안내 중 뒤로 나옴"). 안내를 끊지 않고 이 화면 안에서 그대로 전체 이력을 보여줌. #문제시 원복
            showFullSearchHistoryDialog()
        }
    }

    // v: 재억 요청(2026-08-22) - 티맵 화면(MapActivity)에만 있던 "즐겨찾기 저장" 기능을
    // 카카오 화면에도 이식. 티맵 쪽처럼 카드+그리드로 꾸미는 대신, 목록형으로 간단히
    // 구현(같은 QuickSlotStore를 공유하므로 저장 결과는 동일). #문제시 원복
    private fun showKakaoQuickSlotPickerForSave(entry: HistoryEntry) {
        // v: 재억 요청(2026-09-02) - 즐겨찾기 10칸까지 동적 생성. #문제시 원복
        val favoriteCount = QuickSlotStore.favoriteCount(this)
        val slotLabels = mutableListOf("집" to QuickSlotStore.SLOT_HOME, "회사" to QuickSlotStore.SLOT_WORK)
        val favoriteSlots = QuickSlotStore.favoriteSlots(favoriteCount)
            .mapIndexed { index, slot -> "즐겨찾기 ${index + 1}" to slot }
        slotLabels.addAll(favoriteSlots)

        val items = slotLabels.map { (label, slot) ->
            val existing = QuickSlotStore.get(this, slot)
            if (existing != null) "$label (현재: ${existing.name})" else "$label (비어있음)"
        }.toTypedArray()

        android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
            .setTitle("어디에 저장할까요? - ${entry.name}")
            .setItems(items) { _, which ->
                val (_, slot) = slotLabels[which]
                QuickSlotStore.save(this, slot, entry)
                Toast.makeText(this, "'${entry.name}' 저장됨", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showFullSearchHistoryDialog() {
        var history = SearchHistoryStore.get(this)
        if (history.isEmpty()) {
            Toast.makeText(this, "최근 목적지가 없습니다", Toast.LENGTH_SHORT).show()
            return
        }

        lateinit var dialog: PopupCard.CardDialog
        lateinit var listView: android.widget.ListView
        // v13.9: MapActivity와 동일 - 시간 계산으로 줄 높이가 바뀌면서 목록이 다시
        // 그려지고, 다시 그려질 때마다 계산을 새로 시작하는 게 끝없이 반복되던 문제
        // (재억 지적, 영상으로 확인 - 느린 안내/느린 검색의 진짜 원인). 계산 결과를
        // 저장해뒀다가 재사용해서 반복을 끊음. #문제시 원복
        // v14.1: MapActivity와 동일 - 캐시를 "몇 번째 줄인지"(position)로 저장하면, 검색을
        // 새로 해서 목록 순서가 바뀔 때 엉뚱한 목적지의 값이 잘못 표시됨(재억 지적, 스샷으로
        // 확인 - "노블워시가 2시간 48분이었다가 22분으로 바뀜"). 순번이 아니라 목적지
        // 좌표를 키로 써서, 순서가 바뀌어도 항상 그 목적지 고유의 값만 표시되게 함. #문제시 원복
        fun etaCacheKey(entry: HistoryEntry) = "${entry.lat},${entry.lon}"
        val etaResultCache = HashMap<String, String?>()
        // v13.10: MapActivity와 동일 - 목록이 처음 뜰 때 보이는 줄 전부가 동시에 계산
        // 요청을 던지던 문제(재억 지적, 영상+로그로 재확인). 동시 최대 2개까지만 나가도록
        // 대기열을 둠. #문제시 원복
        val etaPendingQueue = ArrayDeque<Int>()
        val etaCallbacks = HashMap<String, MutableList<(String?) -> Unit>>()
        var etaActiveCount = 0
        val etaMaxConcurrent = 2
        val etaMyGeneration = etaQueueGeneration
        fun etaPump() {
            while (etaQueueGeneration == etaMyGeneration && etaActiveCount < etaMaxConcurrent && etaPendingQueue.isNotEmpty()) {
                val pos = etaPendingQueue.removeFirst()
                val entry = history.getOrNull(pos) ?: continue
                val key = etaCacheKey(entry)
                if (etaResultCache.containsKey(key)) continue
                val (curLat, curLon) = resolveCurrentWgs84LatLonForSearch()
                if (curLat == null || curLon == null) {
                    etaResultCache[key] = null
                    runOnUiThread { etaCallbacks.remove(key)?.forEach { it(null) } }
                    continue
                }
                etaActiveCount++
                var settled = false
                val timeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
                val timeoutRunnable = Runnable {
                    if (!settled) {
                        settled = true
                        NavLogger.e(this, "[이력소요시간] 8초 타임아웃 - 포기하고 다음으로: ${entry.name}")
                        etaResultCache[key] = null
                        etaActiveCount--
                        runOnUiThread { etaCallbacks.remove(key)?.forEach { it(null) } }
                        etaPump()
                    }
                }
                timeoutHandler.postDelayed(timeoutRunnable, 8000L)
                KakaoSdkState.computeEta(this, curLat, curLon, entry.lat, entry.lon) { minutes, _ ->
                    if (settled) return@computeEta
                    settled = true
                    timeoutHandler.removeCallbacks(timeoutRunnable)
                    val etaText = SearchRanking.formatEtaMinutes(minutes)
                    etaResultCache[key] = etaText
                    etaActiveCount--
                    runOnUiThread { etaCallbacks.remove(key)?.forEach { it(etaText) } }
                    etaPump()
                }
            }
        }
        fun requestEta(position: Int, onResult: (String?) -> Unit) {
            val entry = history.getOrNull(position) ?: return
            val key = etaCacheKey(entry)
            if (etaResultCache.containsKey(key)) {
                onResult(etaResultCache[key])
                return
            }
            etaCallbacks.getOrPut(key) { mutableListOf() }.add(onResult)
            if (!etaPendingQueue.contains(position)) {
                etaPendingQueue.addLast(position)
            }
            etaPump()
        }

        fun buildAdapter(): android.widget.BaseAdapter = object : android.widget.BaseAdapter() {
            override fun getCount() = history.size
            override fun getItem(position: Int) = history[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val entry = history[position]
                val row = android.widget.LinearLayout(this@KakaoNaviActivity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    // v19.3.61: Tmap 화면과 동일 - 줄마다 따로 불투명 배경 씌우던 것 투명으로. #문제시 원복
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    setPadding(24, 20, 16, 20)
                }
                val nameText = android.widget.TextView(this@KakaoNaviActivity).apply {
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    text = if (entry.addr.isNotBlank()) "${entry.name}\n${entry.addr}" else entry.name
                    setTextColor(android.graphics.Color.WHITE)
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                // v13.8: MapActivity와 동일 - 시간이 흰색으로만 나오던 문제 수정(재억 지적). #문제시 원복
                fun applyHistoryLabel(etaText: String?, isFinal: Boolean) {
                    val base = if (etaText != null) "${entry.name} · $etaText" else entry.name
                    val label = if (entry.addr.isNotBlank()) "$base\n${entry.addr}" else base
                    nameText.text = if (isFinal) highlightEta(label, etaText) else label
                }
                val entryKey = etaCacheKey(entry)
                if (etaResultCache.containsKey(entryKey)) {
                    // v13.9: 이미 계산해둔 값이 있으면 바로 보여주고 끝 - 재계산 없음. #문제시 원복
                    applyHistoryLabel(etaResultCache[entryKey], isFinal = true)
                } else {
                    applyHistoryLabel("검색 중", isFinal = false)
                    requestEta(position) { etaText ->
                        applyHistoryLabel(etaText, isFinal = true)
                    }
                }
                // v: 재억 요청(2026-08-22) - 이 화면(카카오)에는 원래 없었던 "저장"
                // 버튼(티맵 화면 v14.4에만 있었음)을 이식하고, 새로 "경로추가"(지금 안내
                // 중인 목적지는 그대로 두고 경유지로 끼워넣기) 버튼도 같이 추가. #문제시 원복
                val saveText = android.widget.TextView(this@KakaoNaviActivity).apply {
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    text = "저장"
                    textSize = 14f
                    setTextColor(android.graphics.Color.parseColor("#A0C8F0"))
                    setBackgroundResource(R.drawable.bg_chip_save_rounded)
                    setPadding(36, 20, 36, 20)
                    val marginParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    marginParams.marginStart = 16
                    layoutParams = marginParams
                    setOnClickListener {
                        FavoriteSaveDialog.show(this@KakaoNaviActivity, entry)
                    }
                }
                val addWaypointText = android.widget.TextView(this@KakaoNaviActivity).apply {
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    text = "경로추가"
                    textSize = 14f
                    setTextColor(android.graphics.Color.parseColor("#A0E8B0"))
                    setBackgroundResource(R.drawable.bg_chip_addroute_rounded)
                    setPadding(36, 20, 36, 20)
                    val marginParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    marginParams.marginStart = 16
                    layoutParams = marginParams
                    setOnClickListener {
                        dialog.dismiss()
                        addWaypointToActiveGuidance(entry)
                    }
                }
                // v10.9-5: MapActivity와 동일 - "✕" 작은 글자 대신 배경 있는 "삭제" 버튼으로
                // 바꾸고 누르는 영역도 넓힘(재억 지적). #문제시 원복
                val deleteText = android.widget.TextView(this@KakaoNaviActivity).apply {
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    text = "삭제"
                    textSize = 14f
                    setTextColor(android.graphics.Color.parseColor("#F0A0A0"))
                    setBackgroundResource(R.drawable.bg_chip_delete_rounded)
                    setPadding(36, 20, 36, 20)
                    val marginParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    marginParams.marginStart = 16
                    layoutParams = marginParams
                    setOnClickListener {
                        SearchHistoryStore.delete(this@KakaoNaviActivity, entry)
                        renderRecentDestinationsPanel()
                        history = SearchHistoryStore.get(this@KakaoNaviActivity)
                        if (history.isEmpty()) {
                            dialog.dismiss()
                        } else {
                            listView.adapter = buildAdapter()
                        }
                    }
                }
                PopupCard.arrangeHistoryRow(row, nameText, listOf(saveText, addWaypointText, deleteText), PopupCard.isCompact(this@KakaoNaviActivity))
                return row
            }
        }

        listView = android.widget.ListView(this)
        listView.adapter = buildAdapter()
        listView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        listView.divider = android.graphics.drawable.ColorDrawable(android.graphics.Color.parseColor("#333333"))
        listView.dividerHeight = 1

        val titleView = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_title_top_rounded)
            setPadding(24, 24, 24, 20)
            addView(android.widget.TextView(this@KakaoNaviActivity).apply {
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                text = "최근 목적지"
                textSize = 18f
                setTextColor(android.graphics.Color.WHITE)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            })
        }

        // v19.3.79: 재억 요청 - 검색이력 창도 다른 팝업들과 같은 카드 형식으로. #문제시 원복
        dialog = PopupCard.CardDialog(this, binding.root as ViewGroup).apply {
            setCustomTitle(titleView)
            setContent(listView)
            setButton(PopupCard.CardDialog.BUTTON_POSITIVE, "전체 삭제", destructive = true) {
                android.app.AlertDialog.Builder(this@KakaoNaviActivity, R.style.RoundedDialogTheme)
                    .setTitle("최근 목적지 전체 삭제")
                    .setMessage("최근 목적지를 전부 삭제할까요?")
                    .setPositiveButton("삭제") { _, _ ->
                        SearchHistoryStore.clear(this@KakaoNaviActivity)
                        renderRecentDestinationsPanel()
                    }
                    .setNegativeButton("취소", null)
                    .show()
                    .let { PanelDragHelper.tintDestructivePositiveButton(it) }
            }
            setButton(PopupCard.CardDialog.BUTTON_NEGATIVE, "닫기")
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = history[position]
            dialog.dismiss()
            // v2.5: 재검색이 아니라 저장된 좌표로 바로 길안내 시작
            // v4.17: 다시 탭해도 최신순 맨 위로 올라오게. #문제시 원복
            // v13.6: MapActivity와 동일 - 최근검색 항목도 경로 선택 팝업을 거치도록 함. #문제시 원복
            SearchHistoryStore.save(this, picked)
            showRoutePriorityDialog(picked)
        }
        dialog.show()
    }

    // v19.3.80: 재억 요청 - 검색이력 창 제목 옆의 좁은 즐겨찾기 줄을 떼어내서, 끌어 옮길 수
    // 있는 "즐겨찾기" 아이콘을 누르면 뜨는 카드로 분리. #문제시 원복
    private fun showFavoritesCard(folderId: String? = null) {
        // 재억 요청(2026-11-08): 먼저 폴더 목록, 폴더를 누르면 그 폴더의 장소 카드. #문제시 원복
        // 설정의 "즐겨찾기 폴더 사용"을 끄면 예전처럼 정해진 개수의 칸을 바로 보여줌.
        val folderMode = QuickSlotStore.isFolderMode(this)
        val folder = if (folderMode) folderId?.let { FavoriteFolderStore.get(this, it) } else null
        if (folderMode && folder == null) {
            FavoriteFolderCard.show(this) { id -> showFavoritesCard(id) }
            return
        }
        lateinit var dialog: PopupCard.CardDialog
        // v11.3: MapActivity와 동일 - 집/회사/즐겨찾기1/2/3 다섯 칸 빠른등록 아이콘 행. #문제시 원복
        fun buildQuickSlotButton(slot: String, emoji: String): Pair<View, android.widget.TextView> {
            val etaText = android.widget.TextView(this).apply {
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                textSize = 9f
                gravity = android.view.Gravity.CENTER
                setTextColor(android.graphics.Color.parseColor("#FFD54F"))
                // v13.0-3: MapActivity와 동일 - 시간 잘리던 문제(재억 지적), 최대 2줄로
                // 자연스럽게 줄바꿈, 말줄임표 없음. #문제시 원복
                maxLines = 2
            }
            // v12.2: MapActivity와 동일 - 등록된 즐겨찾기 칸은 하트 대신 등록된 장소
            // 이름을 보여줌(재억 요청). #문제시 원복
            val registeredEntry = QuickSlotStore.get(this@KakaoNaviActivity, slot)
            val iconText = android.widget.TextView(this).apply {
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                if (registeredEntry != null) {
                    text = registeredEntry.name
                    textSize = 12f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(android.graphics.Color.parseColor("#EEEEEE"))
                } else {
                    text = emoji
                    textSize = 20f
                }
                gravity = android.view.Gravity.CENTER
            }
            if (registeredEntry == null) {
                etaText.text = "미등록"
                etaText.setTextColor(android.graphics.Color.parseColor("#C8C8C8"))
                etaText.textSize = 9f
            }
            val container = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_quickslot_chip_rounded)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = 12 }
                setPadding(8, 20, 8, 20)
                addView(iconText)
                addView(etaText)
                setOnClickListener {
                    val existing = QuickSlotStore.get(this@KakaoNaviActivity, slot)
                    dialog.dismiss()
                    if (existing != null) {
                        // v: 재억 제보(2026-09-02) - 상단바 버튼과 동일하게, 안내 중이면
                        // "경유지 추가 / 새 목적지"를 먼저 물어봄. #문제시 원복
                        handleQuickSlotTap(existing)
                    } else {
                        pendingQuickSlotRegistration = slot
                        showInPlaceSearchDialog()
                    }
                }
                setOnLongClickListener {
                    dialog.dismiss()
                    showQuickSlotLongPressMenu(slot)
                    true
                }
            }
            return Pair(container, etaText)
        }
        // v13.0-4: MapActivity와 동일 - 설정에서 정한 개수(0~5)만큼만 보여줌(재억 요청). #문제시 원복
        // v: \uC7AC\uC5B5 \uC694\uCCAD(2026-09-02) - \uCD5C\uB300 5\uAC1C \uD558\uB4DC\uCF54\uB529\uC744 10\uAC1C\uAE4C\uC9C0 \uB3D9\uC801 \uC0DD\uC131\uC73C\uB85C \uBCC0\uACBD. #\uBB38\uC81C\uC2DC \uC6D0\uBCF5
        val quickSlotButtons = (if (folderMode) folder!!.slots.filter { QuickSlotStore.get(this, it) != null } else QuickSlotStore.favoriteSlots(QuickSlotStore.favoriteCount(this)))
            .map { slot -> slot to buildQuickSlotButton(slot, "\u2764\uFE0F") }
        val addCell = android.widget.TextView(this).apply {
            text = "\uFF0B \uC7A5\uC18C \uCD94\uAC00"
            textSize = 12f
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.parseColor("#AAAAAA"))
            setBackgroundResource(R.drawable.bg_quickslot_chip_rounded)
            setPadding(8, 20, 8, 20)
            setOnClickListener {
                dialog.dismiss()
                pendingQuickSlotRegistration = FavoriteFolderStore.newSlot(this@KakaoNaviActivity, folder!!.id)
                showInPlaceSearchDialog()
            }
        }
        // v11.9: MapActivity와 동일 - 집/회사는 상단바로 빠져서 즐겨찾기 3칸만 남음,
        // 제목과 같은 줄 오른쪽에 고정폭으로 배치(재억 요청). #문제시 원복
        // v11.4: MapActivity와 동일 - 팝업이 뜨자마자 등록된 칸들만 조용히 카카오
        // 경로계산을 돌려서 "OO분"으로 채움(재억 요청). #문제시 원복
        // v14.1: MapActivity와 동일 - 세 군데(즐겨찾기/이력/검색결과)를 전부 "동시 최대
        // 2개" + "8초 타임아웃"으로 통일(재억 지적, 로그+스샷으로 재확인). #문제시 원복
        val quickSlotEntries = quickSlotButtons.mapNotNull { (slot, pair) ->
            val entry = QuickSlotStore.get(this, slot) ?: return@mapNotNull null
            Pair(pair.second, entry)
        }
        val (quickSlotCurLat, quickSlotCurLon) = resolveCurrentWgs84LatLonForSearch()
        quickSlotEntries.forEach { (etaText, _) ->
            etaText.text = "검색 중"
            etaText.setTextColor(android.graphics.Color.parseColor("#FFD54F"))
            etaText.textSize = 9f
        }
        val quickSlotPendingQueue = ArrayDeque<Int>()
        var quickSlotActiveCount = 0
        val quickSlotMaxConcurrent = 2
        val quickSlotMyGeneration = etaQueueGeneration
        fun quickSlotPump() {
            while (etaQueueGeneration == quickSlotMyGeneration && quickSlotActiveCount < quickSlotMaxConcurrent && quickSlotPendingQueue.isNotEmpty()) {
                val index = quickSlotPendingQueue.removeFirst()
                val (etaText, entry) = quickSlotEntries[index]
                if (quickSlotCurLat == null || quickSlotCurLon == null) {
                    etaText.text = ""
                    continue
                }
                quickSlotActiveCount++
                var settled = false
                val timeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
                val timeoutRunnable = Runnable {
                    if (!settled) {
                        settled = true
                        NavLogger.e(this, "[즐겨찾기소요시간] 8초 타임아웃 - 포기하고 다음으로: ${entry.name}")
                        etaText.text = ""
                        quickSlotActiveCount--
                        quickSlotPump()
                    }
                }
                timeoutHandler.postDelayed(timeoutRunnable, 8000L)
                KakaoSdkState.computeEta(this, quickSlotCurLat, quickSlotCurLon, entry.lat, entry.lon) { minutes, _ ->
                    if (settled) return@computeEta
                    settled = true
                    timeoutHandler.removeCallbacks(timeoutRunnable)
                    runOnUiThread {
                        etaText.text = SearchRanking.formatEtaMinutes(minutes) ?: ""
                    }
                    quickSlotActiveCount--
                    quickSlotPump()
                }
            }
        }
        quickSlotEntries.indices.forEach { quickSlotPendingQueue.addLast(it) }
        quickSlotPump()
        val cols = 4
        val grid = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        (quickSlotButtons.map { it.second.first } + listOfNotNull(addCell.takeIf { folderMode })).chunked(cols).forEachIndexed { r, rowItems ->
            val row = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            for (i in 0 until cols) {
                val cell = rowItems.getOrNull(i) ?: android.widget.Space(this)
                cell.layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = if (i < cols - 1) PopupCard.dp(this@KakaoNaviActivity, 8) else 0
                }
                row.addView(cell)
            }
            grid.addView(row, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (r > 0) topMargin = PopupCard.dp(this@KakaoNaviActivity, 8) })
        }
        val scroll = android.widget.ScrollView(this).apply { addView(grid) }
        dialog = PopupCard.CardDialog(this, binding.root as ViewGroup).apply {
            setTitle(folder?.name ?: "즐겨찾기")
            // 즐겨찾기 줄 수에 맞춰 카드 높이를 딱 맞게(빈 공간 제거). #문제시 원복
            val folderRows = ((quickSlotButtons.size + 1 + 3) / 4).coerceAtLeast(1)
            setContent(scroll, maxDp = folderRows * 70 + (folderRows - 1) * 8 + 8, reserveDp = 160)
            if (folderMode) setButton(PopupCard.CardDialog.BUTTON_NEUTRAL, "‹ 폴더") { showFavoritesCard() }
            setButton(PopupCard.CardDialog.BUTTON_NEGATIVE, "닫기")
        }
        dialog.show()
    }

    // v1.6: 검색 버튼 누르면 화면이 티맵으로 나갔다 다시 들어오던 문제 - 굳이 MapActivity로
    // 안 돌아가고 이 화면 안에서 그대로 재검색하도록 함(Kakao 로컬 검색 API를 MapActivity와
    // 동일한 방식으로 여기서도 직접 호출). #문제시 원복
    private val searchHttpClient by lazy { OkHttpClient.Builder().addInterceptor(KakaoToTmapInterceptor(applicationContext)).build() }
    // v13.1-2: 재억 요청 - 검색결과에서 고른 경로 우선순위/회피옵션을 실제 안내 시작
    // 시점(guideNewDestinations)까지 들고 있기 위한 클래스 필드. #문제시 원복
    private var activeRoutePriority: KNRoutePriority = KNRoutePriority.KNRoutePriority_Recommand
    private var activeRouteAvoidOption: Int = 0

    // v: 재억 제보(2026-09-04) - "무료도로로 가던 안내가 추천 경로로 바뀐다". 지금 고른
    // 경로 방식은 위 두 변수에만 들고 있었는데, 이 값은 화면이 다시 만들어지면 같이
    // 사라짐. 그리고 onCreate는 매번 "이 화면을 처음 열 때 넘겨받은 값"(인텐트)에서
    // 경로 방식을 다시 읽기 때문에, 안내 도중에 무료도로로 바꿔놨어도 화면이 다시
    // 만들어지는 순간 처음 값(보통 추천)으로 되돌아갔음. 방식을 바꿀 때마다 인텐트에도
    // 같이 적어둬서, 화면이 다시 만들어져도 고른 방식 그대로 이어가게 함. #문제시 원복
    private fun applyRouteOption(priority: KNRoutePriority, avoidOption: Int) {
        activeRoutePriority = priority
        activeRouteAvoidOption = avoidOption
        intent.putExtra("route_priority_name", priority.name)
        intent.putExtra("route_avoid_option", avoidOption)
    }
    // v: 재억 요청(2026-11-20) - "맨날 막히는 길로만 간다". 카카오 SDK가 5분마다 확인은 하지만
    // 거의 항상 "경로 변경 없음"이라서, 앱이 직접 5분마다 같은 출발·도착으로 경로를 새로 계산해
    // (고른 방식 + 최소시간) 지금 경로의 남은 시간보다 3분 이상 짧으면 갈아탐. 경유지가 있으면
    // 건너뜀(경유지 포함 비교는 아직 안 함). #문제시 원복
    private val fasterRouteHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val fasterRouteTask = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            try { checkFasterRoute() } catch (e: Exception) { NavLogger.e(this@KakaoNaviActivity, "[빠른길확인] 예외: ${e.message}") }
            fasterRouteHandler.postDelayed(this, FASTER_ROUTE_INTERVAL_MS)
        }
    }
    private var fasterRouteWatching = false
    private var fasterRoutePopupShown = false
    private val FASTER_ROUTE_INTERVAL_MS = 5 * 60_000L
    private val FASTER_ROUTE_MIN_GAIN_MIN = 3

    private var fasterTts: android.speech.tts.TextToSpeech? = null
    private var fasterTtsReady = false
    private fun speakFasterRoute(text: String) {
        try {
            if (fasterTts == null) {
                fasterTts = android.speech.tts.TextToSpeech(applicationContext) { st ->
                    if (st == android.speech.tts.TextToSpeech.SUCCESS) {
                        fasterTtsReady = true
                        fasterTts?.language = java.util.Locale.KOREAN
                        fasterTts?.let { GuideVoice.applySaved(this, it) }
                        pendingFasterSpeech?.let { fasterTts?.speak(it, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "faster") }
                        pendingFasterSpeech = null
                    }
                }
            }
            if (!fasterTtsReady) { pendingFasterSpeech = text; return }
            val params = android.os.Bundle().apply {
                putFloat(android.speech.tts.TextToSpeech.Engine.KEY_PARAM_VOLUME, (VolumeHelper.guideVolumePercent(this@KakaoNaviActivity) / 100f).coerceIn(0.05f, 1f))
            }
            fasterTts?.speak(text, android.speech.tts.TextToSpeech.QUEUE_ADD, params, "faster")
        } catch (e: Exception) { NavLogger.e(this, "[빠른길확인] 음성 실패: ${e.message}") }
    }
    private var pendingFasterSpeech: String? = null

    private fun startFasterRouteWatch() {
        if (fasterRouteWatching) return
        fasterRouteWatching = true
        fasterRouteHandler.postDelayed(fasterRouteTask, FASTER_ROUTE_INTERVAL_MS)
    }

    private fun checkFasterRoute() {
        if (!getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean("kakao_faster_route_check", true)) return
        if (currentDestLat.isNaN() || currentDestLon.isNaN()) return
        if (activeWaypoints.isNotEmpty() || fasterRoutePopupShown) return
        val remainSec = KakaoRouteDataRepository.remainTime
        if (remainSec <= 0) return
        val gps = KNSDK.sharedGpsManager()?.recentGpsData ?: return
        if (gps.pos.x <= 0 || gps.pos.y <= 0) return
        val w = try { KNSDK.convertKATECToWGS84(gps.pos.x.toInt(), gps.pos.y.toInt()) } catch (_: Exception) { null } ?: return
        val avoid = RouteAvoidSettings.applySchoolZoneAvoid(this, activeRouteAvoidOption)
        val options = ArrayList<Pair<KNRoutePriority, Int>>()
        options.add(activeRoutePriority to avoid)
        if (activeRoutePriority == KNRoutePriority.KNRoutePriority_Recommand) {
            options.add(KNRoutePriority.KNRoutePriority_Time to avoid)
        }
        val remainMin = (remainSec + 30) / 60
        val results = arrayOfNulls<Int>(options.size)
        val done = BooleanArray(options.size)
        var tripRef: Any? = null
        KakaoUsage.countCall(this)
        KakaoSdkState.computeEtaForOptions(
            this, w.y, w.x, currentDestLat, currentDestLon, options,
            onTripReady = { tripRef = it }, reportFailures = false
        ) { idx, eta, _, _, _ ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                results[idx] = eta
                done[idx] = true
                if (!done.all { it }) return@runOnUiThread
                var best = -1
                for (i in results.indices) {
                    val e = results[i] ?: continue
                    if (best < 0 || e < (results[best] ?: Int.MAX_VALUE)) best = i
                }
                val bestEta = if (best >= 0) results[best] else null
                NavLogger.d(this, "[빠른길확인] 지금 남은=${remainMin}분 / 새 계산=${results.joinToString { it?.toString() ?: "실패" }}분")
                val trip = tripRef
                if (bestEta == null || trip == null || remainMin - bestEta < FASTER_ROUTE_MIN_GAIN_MIN) return@runOnUiThread
                val gain = remainMin - bestEta
                val prio = options[best].first
                val av = options[best].second
                fasterRoutePopupShown = true
                speakFasterRoute("더 빠른 경로가 있어요. 약 ${gain}분 빨라요. 경로를 바꿀까요?")
                val close = PopupCard.showChoice(
                    this, binding.root as ViewGroup, "더 빠른 경로", "더 빠른 경로가 있어요",
                    "지금 경로보다 약 ${gain}분 빨라요(남은 시간 ${remainMin}분 → ${bestEta}분). 경로를 바꿀까요?",
                    listOf(PopupCard.Option("바꾸기", true) {
                        fasterRoutePopupShown = false
                        try {
                            val tripObj = trip as com.kakaomobility.knsdk.trip.kntrip.KNTrip
                            tripObj.setRouteConfig(CarFuelSettings.buildRouteConfiguration(this))
                            // 안내 방식(추천 등) 표시는 그대로 두고 이번 경로만 교체 - 다음 확인도 추천+최소시간 비교
                            naviView.guideNewDestinations(tripObj, prio, av)
                            naviView.requestLayout()
                            naviView.invalidate()
                            applyKakaoSdkVolume()
                            NavLogger.d(this, "[빠른길확인] 갈아탐: ${remainMin}분 → ${bestEta}분 (${prio.name})")
                            showKakaoStatusBox("더 빠른 경로로 안내합니다 (${gain}분 단축)")
                            speakFasterRoute("더 빠른 경로로 안내합니다")
                        } catch (e: Exception) {
                            NavLogger.e(this, "[빠른길확인] 갈아타기 실패: ${e.message}")
                        }
                    }),
                    cancelLabel = "유지",
                    onCancel = { fasterRoutePopupShown = false }
                )
                // 15초 안에 안 고르면 그대로 유지(운전 방해 최소화)
                fasterRouteHandler.postDelayed({
                    if (fasterRoutePopupShown) { fasterRoutePopupShown = false; try { close() } catch (_: Exception) {} }
                }, 15_000L)
            }
        }
    }

    // v: 재억 요청(2026-08-22) - 안내 중 경유지 추가 기능. 현재 목적지 좌표/이름을
    // guideNewDestinations() 호출 시 그대로 재사용해야 해서 클래스 필드로 보관. #문제시 원복
    private var currentDestName: String = ""
    // v: 신규기능(주변검색 진행/역방향 표시) - Tmap 화면과 동일. #문제시 원복
    private var lastKnownBearing: Float? = null
    // v: 재억 요청(2026-09-06) - 경유지 통과 판정을 카카오 API가 아닌 거리 기반으로
    // 바꾸면서 필요해진 값. 티맵도 목적지 도착을 반경 기준으로 판단하는 것과 동일한
    // 방식(재억님 확인). 50m로 잡음 - 너무 넓으면 아직 안 도착했는데 통과 처리될 수
    // 있고, 너무 좁으면 GPS 오차로 안 잡힐 수 있어 절충. #문제시 원복
    private val WAYPOINT_ARRIVAL_RADIUS_M = 50.0

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0 // 지구 반지름(m)
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }

    // v: 신규기능(경유지 취소 버튼) - 경유지가 추가돼 있는지, 그 경유지 정보가 뭔지 기억.
    // 취소 버튼은 이 목록이 비어있지 않을 때만 보임.
    // v: 재억 요청(2026-09-02) - 예전엔 단일 변수(activeWaypoint)라서 경유지를 하나만
    // 들고 있었고, 두 번째 경유지를 추가하면 첫 번째가 조용히 사라졌음(makeTripWithStart에
    // 새 경유지 1개만 넘겼기 때문). 목록으로 바꿔서 추가할 때마다 기존 경유지 뒤에
    // 이어붙이고, 지나간 것만 자동으로 앞에서 지움. #문제시 원복
    private val activeWaypoints: MutableList<HistoryEntry> = mutableListOf()

    // v: 경유지 목록도 화면이 다시 만들어지면 사라지던 값 - 경로 방식과 같은 방식으로
    // 인텐트에 적어둬서(분할화면 전환 등으로) 화면이 다시 만들어져도 경유지를 그대로
    // 이어감. 목록이 바뀌는 곳마다 이 함수를 불러줌. #문제시 원복
    // 재억 요청(2026-09-30, 내 폰 시험): 경유지를 지나도 카카오 지도의 경유 표시가 남던 것을
    // 카카오 trip의 경유지 목록에서 직접 빼서 지워봄. 결과는 [경유지표시제거] 로그로 확인. #문제시 원복
    private fun removePassedViaFromKakaoTrip(name: String) {
        try {
            val g = KNSDK.sharedGuidance() ?: return
            val trip = g.javaClass.methods.firstOrNull { it.name.equals("getCurTrip", true) || it.name.equals("getTrip", true) }?.invoke(g)
            if (trip == null) { NavLogger.d(this, "[경유지표시제거] trip 없음"); return }
            val getVias = trip.javaClass.methods.firstOrNull { it.name == "getVias" }
            val before = (getVias?.invoke(trip) as? List<*>)?.size
            val passed = (trip.javaClass.methods.firstOrNull { it.name == "passedVias" }?.invoke(trip) as? List<*>)?.size
            NavLogger.d(this, "[경유지표시제거] '$name' 통과: 카카오 경유지 ${before}개, 카카오가 아는 통과분 ${passed}개")
            if (before != null && before > 0) {
                trip.javaClass.methods.firstOrNull { it.name == "removeViaAtIdx" }?.invoke(trip, 0)
                val after = (getVias?.invoke(trip) as? List<*>)?.size
                NavLogger.d(this, "[경유지표시제거] removeViaAtIdx(0) 호출 후 카카오 경유지 ${after}개")
            }
        } catch (e: Exception) {
            NavLogger.e(this, "[경유지표시제거] 실패: ${e.javaClass.simpleName} ${e.cause?.message ?: e.message}")
        }
    }

    /** 지금 경유지 목록을 JSON 문자열로(화면 재생성 복원·안내 이어가기 저장에 같이 쓴다). */
    private fun waypointsJsonNow(): String {
        val arr = org.json.JSONArray()
        activeWaypoints.forEach {
            arr.put(
                org.json.JSONObject()
                    .put("name", it.name)
                    .put("addr", it.addr)
                    .put("lat", it.lat)
                    .put("lon", it.lon)
            )
        }
        return arr.toString()
    }

    private fun syncWaypointsToIntent() {
        val json = waypointsJsonNow()
        intent.putExtra("active_waypoints_json", json)
        // 앱이 꺼졌다 켜져도(크래시·업데이트·엔진 전환) 경유지를 이어가도록 안내 이어가기 저장소에도 같이 갱신
        ResumeGuidanceStore.updateWaypointsJson(this, json)
    }

    private fun restoreWaypointsFromIntent() {
        val raw = intent.getStringExtra("active_waypoints_json") ?: return
        try {
            val arr = org.json.JSONArray(raw)
            activeWaypoints.clear()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                activeWaypoints.add(
                    HistoryEntry(o.optString("name"), o.optString("addr"), o.optDouble("lat"), o.optDouble("lon"))
                )
            }
        } catch (e: Exception) {
            NavLogger.e(this, "[경유지] 저장해둔 경유지 목록 읽기 실패: ${e.message}")
        }
    }
    private var currentDestLat: Double = Double.NaN
    private var currentDestLon: Double = Double.NaN
    // v11.3: MapActivity와 동일 - 집/회사/즐겨찾기 칸 등록용 검색을 여는 중이면 어느 칸인지 담아둠. #문제시 원복
    private var pendingQuickSlotRegistration: String? = null

    // v: 재억 요청(2026-08-22) - 안내 중 경유지 추가. 검색 결과 선택 시 목적지를
    // 갈아끼우는(resolveCurrentPositionThenRequestRoute) 대신, 기존 목적지는 그대로 두고
    // "현재위치 -> 경유지 -> 기존목적지" 순서로 경로를 다시 짜서 guideNewDestinations()로
    // 갈아끼움. 기존 "재탐색" 메커니즘을 그대로 재사용하는 거라 안전함. #문제시 원복
    private var pendingWaypointAddition: Boolean = false

    private fun setupWaypointAddButton() {
        binding.btnAddWaypoint?.setOnClickListener {
            pendingWaypointAddition = true
            showWaypointSearchModeChooser()
        }
        binding.btnCancelWaypoint?.setOnClickListener {
            // v: 재억 요청(2026-09-02) - 경유지가 여러 개일 수 있으므로, 하나만 있을 땐
            // 예전처럼 바로 물어보고, 여러 개면 어느 걸 뺄지(또는 전부 뺄지) 고르게 함. #문제시 원복
            when {
                activeWaypoints.isEmpty() -> {
                    Toast.makeText(this, "등록된 경유지가 없습니다", Toast.LENGTH_SHORT).show()
                }
                activeWaypoints.size == 1 -> {
                    android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
                        .setTitle("경유지 취소")
                        .setMessage("'${activeWaypoints[0].name}'를 경로에서 뺄까요?")
                        .setPositiveButton("취소하기") { _, _ -> rebuildRouteWithWaypoints(emptyList(), "경유지취소") }
                        .setNegativeButton("아니요", null)
                        .show()
                }
                else -> {
                    val labels = activeWaypoints.mapIndexed { i, w -> "${i + 1}. ${w.name} 빼기" } + "경유지 전부 빼기"
                    android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
                        .setTitle("경유지 취소 (${activeWaypoints.size}개)")
                        .setItems(labels.toTypedArray()) { _, which ->
                            if (which == activeWaypoints.size) {
                                rebuildRouteWithWaypoints(emptyList(), "경유지취소")
                            } else {
                                val remaining = activeWaypoints.filterIndexed { i, _ -> i != which }
                                rebuildRouteWithWaypoints(remaining, "경유지취소")
                            }
                        }
                        .setNegativeButton("아니요", null)
                        .show()
                }
            }
        }
    }

    // v: 신규기능(주변 카테고리 검색) - 경유지 버튼 옆 카테고리 버튼. NearbyCategoryPopup
    // 공용 헬퍼를 그대로 씀. 안내 중일 때는 경유지 추가/목적지 교체 중 고르게 확인창을
    // 띄움(재억 요청) - 이미 있는 addWaypointToActiveGuidance()를 그대로 재사용. #문제시 원복
    private fun setupNearbyCategoryButton() {
        binding.btnNearbyCategory?.setOnClickListener {
            val restKey = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                .getString("kakao_rest_api_key", null) ?: return@setOnClickListener
            val (curLat, curLon) = resolveCurrentWgs84LatLonForSearch()
            if (curLat == null || curLon == null) {
                Toast.makeText(this, "현재 위치를 확인할 수 없습니다", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // v: 재억 제보(2026-08-26) - 안내 중일 때 진행/역방향 표시가 안 뜬다는 지적 -
            // lastKnownBearing이 실제로 채워지는지 확인용 로그. #문제시 원복
            NavLogger.d(this, "[주변카테고리검색] 카카오화면 열림 - lastKnownBearing=$lastKnownBearing")
            // v: 재억 재지적(2026-08-28) - 카테고리(주변) 검색 결과를 골랐을 때도 팝업 없이
            // 곧바로 안내가 시작되고 있었음. #문제시 원복
            NearbyCategoryPopup.show(this, searchHttpClient, restKey, curLat, curLon, lastKnownBearing) { picked ->
                if (isGuidanceRunningNow()) {
                    PopupCard.showChoice(
                        this, binding.root as ViewGroup, "경유지 추가", "경유지로 추가할까요?",
                        "'${picked.name}'을(를) 지금 안내(${currentDestName})의 경유지로 추가할까요, 아니면 새 목적지로 바꿀까요?",
                        listOf(
                            PopupCard.Option("경유지 추가", true) { addWaypointToActiveGuidance(picked) },
                            PopupCard.Option("새 목적지로") { showRoutePriorityDialog(picked) }
                        )
                    )
                } else {
                    showRoutePriorityDialog(picked)
                }
            }
        }
    }

    // v: 재억 요청(2026-08-22) - 경유지 추가할 때 텍스트 입력창부터 뜨지 말고, "음성으로
    // 찾기 / 텍스트로 찾기" 중 먼저 고르게 함. 운전 중엔 음성이 더 편해서 그쪽을 앞에 둠. #문제시 원복
    private fun showWaypointSearchModeChooser() {
        // v: 재억 요청(2026-08-29) - 경유지 검색이 음성/텍스트 두 가지뿐이라, 최근에 갔던
        // 곳을 경유지로 넣고 싶어도 매번 다시 검색해야 했음. "최근 검색" 옵션을 추가해서
        // 기존 "최근검색 더보기" 목록으로 바로 이동 - 그 목록엔 줄마다 이미 "경로추가"
        // 버튼이 따로 있어서(addWaypointToActiveGuidance 직접 호출), 그걸 누르면 확실하게
        // 경유지로 들어감. #문제시 원복
        val history = SearchHistoryStore.get(this)
        val items = if (history.isNotEmpty()) {
            arrayOf("음성으로 찾기", "텍스트로 찾기", "최근 검색에서 찾기")
        } else {
            arrayOf("음성으로 찾기", "텍스트로 찾기")
        }
        // v19.3.79: 재억 요청 - 목록형 AlertDialog 대신, 목적지 정보 팝업과 같은 반투명 카드
        // 스타일(같은 위치·드래그 이동·위치 자동저장 공유)로 바꿈. 바깥을 눌러 닫는 개념이
        // 없어져서, 어떤 방식으로 닫히든 취소 버튼 하나로 pendingWaypointAddition을 정리함. #문제시 원복
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val root = binding.root as ViewGroup
        activeChoiceCard?.let { root.removeView(it) }
        activeChoiceScrim?.let { root.removeView(it) }

        // v19.3.79: 재억 요청 - 카드 바깥 아무 곳이나 눌러도 닫히게(취소와 동일). 카드 뒤에
        // 화면 전체를 덮는 투명한 뷰를 깔아서 바깥 터치를 받음. #문제시 원복
        val scrim = View(this).apply { isClickable = true }
        root.addView(scrim, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        ))
        activeChoiceScrim = scrim

        val card = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#B328282C"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        fun closeCard() {
            root.removeView(card)
            root.removeView(scrim)
            if (activeChoiceCard === card) activeChoiceCard = null
            if (activeChoiceScrim === scrim) activeChoiceScrim = null
        }
        scrim.setOnClickListener {
            closeCard()
            pendingWaypointAddition = false
        }
        card.addView(android.widget.TextView(this).apply {
            text = "경유지 추가"
            setTextColor(android.graphics.Color.parseColor("#FFD54F"))
            textSize = 12f
            setPadding(0, 0, 0, dp(4))
        })
        card.addView(android.widget.TextView(this).apply {
            text = "경유지 검색 방법"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(14))
        })
        items.forEachIndexed { which, label ->
            card.addView(android.widget.TextView(this).apply {
                text = label
                gravity = android.view.Gravity.CENTER
                textSize = 14f
                setPadding(0, dp(13), 0, dp(13))
                if (which == 0) {
                    setTextColor(android.graphics.Color.parseColor("#212121"))
                    setTypeface(null, android.graphics.Typeface.BOLD)
                } else {
                    setTextColor(android.graphics.Color.parseColor("#DDDDDD"))
                }
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor(if (which == 0) "#FFD54F" else "#1AFFFFFF"))
                    cornerRadius = dp(12).toFloat()
                }
                isClickable = true
                setOnClickListener {
                    closeCard()
                    when (which) {
                        0 -> startVoiceSearch()
                        1 -> showInPlaceSearchDialog()
                        2 -> {
                            // v: 재억 요청(2026-08-29) - 이 경로(최근검색 더보기)는 pickEntry를
                            // 안 거치고 목록의 전용 "경로추가" 버튼으로 바로 처리되니, 여기서
                            // 플래그를 안 꺼주면 나중에 무관한 음성/텍스트 검색까지 경유지
                            // 모드로 잘못 처리될 수 있음. #문제시 원복
                            pendingWaypointAddition = false
                            showFullSearchHistoryDialog()
                        }
                    }
                }
            }, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) })
        }
        card.addView(android.widget.TextView(this).apply {
            text = "취소"
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.parseColor("#DDDDDD"))
            textSize = 14f
            setPadding(0, dp(13), 0, dp(13))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1AFFFFFF"))
                cornerRadius = dp(12).toFloat()
            }
            isClickable = true
            setOnClickListener {
                closeCard()
                pendingWaypointAddition = false
            }
        })

        val cardWidth = minOf(dp(360), (resources.displayMetrics.widthPixels * 0.42).toInt())
        val frameParams = android.widget.FrameLayout.LayoutParams(cardWidth, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            marginStart = dp(170)
            topMargin = dp(76)
        }
        root.addView(card, frameParams)
        activeChoiceCard = card
        attachPopupCardDrag(card, root)
    }

    private var activeChoiceCard: View? = null
    private var activeChoiceScrim: View? = null

    // v: 재억 요청(2026-09-02) - 경유지 여러 개 지원. 예전엔 "경유지 추가"와 "경유지 취소"가
    // 거의 똑같은 코드를 각자 들고 있으면서 via 목록만 (새 경유지 1개) / (비움)으로 달랐고,
    // 그래서 두 번째 경유지를 추가하면 첫 번째가 조용히 사라졌음. 이제 "지금 유지할 경유지
    // 목록 전체"를 받아서 한 번에 경로를 다시 짜는 함수 하나로 합침 - 추가는 기존 목록 +
    // 새 경유지, 취소는 뺄 것만 제외한 목록을 넘기면 됨. #문제시 원복
    // 경로 요청을 실제로 보냈으면 true. 위치를 아직 못 잡아 시작조차 못 한 경우 false를
    // 돌려줘서, 화면 재생성처럼 자동으로 부르는 쪽이 다른 방법으로 이어갈 수 있게 함. #문제시 원복
    private fun rebuildRouteWithWaypoints(
        waypoints: List<HistoryEntry>,
        logTag: String,
        addedName: String? = null
    ): Boolean {
        if (currentDestLat.isNaN() || currentDestLon.isNaN()) {
            NavLogger.e(this, "[$logTag] 현재 목적지 정보가 없어 취소")
            Toast.makeText(this, "$logTag 실패: 목적지 정보 없음", Toast.LENGTH_SHORT).show()
            return false
        }
        var startPoi: KNPOI? = null
        val currentGps = KNSDK.sharedGpsManager()?.recentGpsData
        if (currentGps != null && currentGps.pos.x > 0 && currentGps.pos.y > 0) {
            startPoi = KNPOI("현 위치", currentGps.pos.x.toInt(), currentGps.pos.y.toInt(), "")
        } else {
            try {
                val locationManager = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
                val loc = locationManager.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                    ?: locationManager.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                if (loc != null) {
                    val katec = KNSDK.convertWGS84ToKATEC(loc.longitude, loc.latitude)
                    startPoi = KNPOI("현 위치", katec.x.toInt(), katec.y.toInt(), "")
                }
            } catch (e: SecurityException) {
                NavLogger.e(this, "[$logTag] 위치 권한 없음: ${e.message}")
            }
        }
        if (startPoi == null) {
            com.tmap.nda.naver.FreshLocation.startQuickFix(this)
            com.tmap.nda.naver.FreshLocation.recentQuickFix()?.let { q ->
                val katec = KNSDK.convertWGS84ToKATEC(q.longitude, q.latitude)
                startPoi = KNPOI("현 위치", katec.x.toInt(), katec.y.toInt(), "")
            }
        }
        if (startPoi == null) {
            Toast.makeText(this, "GPS 확인 중입니다. 잠시 후 다시 시도해주세요", Toast.LENGTH_SHORT).show()
            return false
        }

        val viaPois = waypoints.map { w ->
            val katec = KNSDK.convertWGS84ToKATEC(w.lon, w.lat)
            KNPOI(w.name, katec.x.toInt(), katec.y.toInt(), "")
        }.toMutableList()
        val goalKatec = KNSDK.convertWGS84ToKATEC(currentDestLon, currentDestLat)
        val goalPoi = KNPOI(currentDestName, goalKatec.x.toInt(), goalKatec.y.toInt(), "")

        val routeDesc = (listOf("현재위치") + waypoints.map { it.name } + currentDestName).joinToString(" -> ")
        NavLogger.d(this, "[$logTag] 요청: $routeDesc (경유지 ${waypoints.size}개)")
        if (addedName != null) {
            Toast.makeText(this, "'$addedName' 경유지로 추가 중...", Toast.LENGTH_SHORT).show()
        }

        // v: 재억 제보(2026-08-22) - 리플렉션 방식이 실제 기기에서 "메서드를 못 찾음"으로
        // 매번 조용히 실패하고 있었음. 확인해보니 애초에 리플렉션이 필요 없었음 - 이 앱
        // 다른 곳에서 이미 검증된 것과 동일하게 직접 호출. #문제시 원복
        KakaoUsage.countCall(this)
        KNSDK.makeTripWithStart(startPoi, goalPoi, viaPois) { error, trip ->
            runOnUiThread {
                if (error != null || trip == null) {
                    NavLogger.e(this, "[$logTag] 경로 재계산 실패: ${error?.msg ?: "알 수 없는 오류"}")
                    Toast.makeText(this, "$logTag 실패: ${error?.msg ?: "알 수 없는 오류"}", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                try {
                    trip.setRouteConfig(CarFuelSettings.buildRouteConfiguration(this))
                    naviView.guideNewDestinations(trip, activeRoutePriority, RouteAvoidSettings.applySchoolZoneAvoid(this, activeRouteAvoidOption))
                    naviView.requestLayout()
                    naviView.invalidate()
                    NavLogger.d(this, "[$logTag] 성공 (경유지 ${waypoints.size}개)")
                    activeWaypoints.clear()
                    activeWaypoints.addAll(waypoints)
                    syncWaypointsToIntent()
                    Toast.makeText(
                        this,
                        when {
                            addedName != null -> "'$addedName' 경유지로 추가됨 (총 ${waypoints.size}개)"
                            waypoints.isEmpty() -> "경유지가 취소됐습니다"
                            else -> "경유지가 ${waypoints.size}개 남았습니다"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                    if (waypoints.isEmpty()) {
                        binding.btnCancelWaypoint?.visibility = View.GONE
                        return@runOnUiThread
                    }
                    // v: 재억 재제보(2026-08-30, "경유지 도착 전인데 벌써 없어졌다") -
                    // resolveNextStopInfo()가 실패하면 headingToFinalDestination을 안 건드리는데
                    // 기본값이 true라서, 판단이 한 번이라도 실패하면 곧바로 "이미 최종목적지로
                    // 향함"으로 오인해 버튼이 즉시 사라졌음. 경유지가 남아있는 이 순간 명시적으로
                    // false로 잡아둬서, 진짜로 통과했다는 게 확인될 때까지는 안 지워지게 함. #문제시 원복
                    KakaoRouteDataRepository.headingToFinalDestination = false
                    KakaoRouteDataRepository.passedViaCount = -1
                    val showCancelBtn = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                        .getBoolean("show_cancel_waypoint_button", true)
                    binding.btnCancelWaypoint?.visibility = if (showCancelBtn) View.VISIBLE else View.GONE
                    if (showCancelBtn) {
                        binding.btnCancelWaypoint?.post {
                            QuickIconGrid.restore(this, binding.btnCancelWaypoint!!)
                        }
                    }
                } catch (e: Exception) {
                    NavLogger.e(this, "[$logTag] guideNewDestinations 예외: ${e.message}")
                    Toast.makeText(this, "$logTag 실패(화면 반영 오류)", Toast.LENGTH_SHORT).show()
                }
            }
        }
        return true
    }

    // ---- 내 차 위치 보기(카카오 화면) ----
    // 지도에 차 위치(주황 "차")와 내 위치(파란 점)를 보여주고, GPS 버튼으로
    // [현재 위치 보기] -> [따라가기] 전환. GPS 버튼은 끌어서 옮기면 위치 저장.
    // 카카오 길안내 중에는 위치 전달을 끊어야 하는 기능이라 막음. #문제시 원복
    private var parkedActive = false
    private var parkedLaunchedFromTmap = false
    private var parkedOverlay: ParkedCarOverlayView? = null
    private var parkedCloseButton: android.widget.TextView? = null
    private var parkedBackCallback: androidx.activity.OnBackPressedCallback? = null
    private var parkedGpsButton: android.widget.TextView? = null
    private var parkedGpsStep = 0 // 0=차 위치 보는 중, 1=현재 위치 보는 중, 2=따라가는 중
    private val parkedHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var parkedRefresh: Runnable? = null

    // 돌발상황(사고·공사·기상) 표시: 지도 바로 위에 투명 덮개를 얹고, 서버에서 받은 목록을 그린다. #문제시 원복
    private var incidentOverlay: IncidentOverlayView? = null
    private fun startIncidentOverlay(tries: Int) {
        if (isFinishing || isDestroyed) return
        try {
            if (naviView.mapComponent.mapView == null || binding.root.width <= 0) {
                if (tries < 20) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ startIncidentOverlay(tries + 1) }, 500L)
                return
            }
            if (incidentOverlay == null) {
                val v = IncidentOverlayView(this) { try { naviView.mapComponent.mapView } catch (e: Throwable) { null } }
                val parent = (naviView.parent as? ViewGroup) ?: (binding.root as ViewGroup)
                val idx = parent.indexOfChild(naviView).let { if (it >= 0) it + 1 else parent.childCount }
                parent.addView(v, idx, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                incidentOverlay = v
            }
            IncidentRepository.alertCallback = { text, sound -> IncidentAlertPopup.show(this, binding.root as ViewGroup, text, sound) }
            IncidentRepository.start(this, this) {
                val (a, b) = resolveCurrentWgs84LatLonForSearch()
                if (a != null && b != null) Triple(a, b, lastKnownBearing) else null
            }
        } catch (e: Throwable) {
            // 화면 뷰가 아직 안 만들어졌으면(lateinit) 잠시 뒤 다시 시도
            if (tries < 20) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ startIncidentOverlay(tries + 1) }, 500L)
            else NavLogger.e(this, "[돌발] 카카오 덮개 시작 실패: ${e.message}")
        }
    }

    private fun parkedKatec(lat: Double, lon: Double): FloatPoint {
        val k = KNSDK.convertWGS84ToKATEC(lon, lat)
        return FloatPoint(k.x.toFloat(), k.y.toFloat())
    }

    // 카카오 지도 화면이 아직 준비 안 됐으면 0.3초마다 다시 시도(최대 20번)
    private fun startParkedCarViewWhenReady(lat: Double, lon: Double, savedAt: Long, tries: Int) {
        if (isFinishing || isDestroyed) return
        if (naviView.mapComponent.mapView != null && binding.root.width > 0) {
            startParkedCarView(lat, lon, savedAt)
        } else if (tries < 20) {
            naviView.postDelayed({ startParkedCarViewWhenReady(lat, lon, savedAt, tries + 1) }, 300L)
        } else {
            NavLogger.e(this, "[내차위치] 지도가 준비되지 않아 표시 못 함")
        }
    }

    private fun startParkedCarView(lat: Double, lon: Double, savedAt: Long) {
        if (isGuidanceRunningNow()) {
            Toast.makeText(this, "길안내 중에는 쓸 수 없어요", Toast.LENGTH_SHORT).show()
            return
        }
        naviView.mapComponent.mapView ?: return
        closeParkedCarView(finishIfFromTmap = false)
        parkedActive = true
        try {
            if (savedMapViewMode == null) savedMapViewMode = naviView.mapViewMode
            naviView.mapViewMode = com.kakaomobility.knsdk.ui.component.MapViewCameraMode.Top
            kakaoGuidanceDelegate?.suppressLocationForward = true
        } catch (e: Exception) {
            NavLogger.e(this, "[내차위치] 지도모드 전환 실패: ${e.message}")
        }
        val root = binding.root as ViewGroup
        val carPt = parkedKatec(lat, lon)
        val overlay = ParkedCarOverlayView(this) { naviView.mapComponent.mapView }.apply { car = carPt }
        parkedOverlay = overlay
        root.addView(overlay, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))

        val timeText = java.text.SimpleDateFormat("M월 d일 a h:mm", java.util.Locale.KOREAN).format(java.util.Date(savedAt))
        Toast.makeText(this, "내 차 위치 ($timeText 저장)", Toast.LENGTH_LONG).show()
        val (btnW, btnH) = parkedButtonSize()
        val close = android.widget.TextView(this).apply {
            text = "닫기"; textSize = 14f; gravity = android.view.Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.parseColor("#DDDDDD"))
            background = parkedButtonBackground("#CC28282C")
        }
        parkedCloseButton = close
        root.addView(close, android.widget.FrameLayout.LayoutParams(btnW, btnH).apply {
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
            marginEnd = PopupCard.dp(this@KakaoNaviActivity, 84) + btnW + PopupCard.dp(this@KakaoNaviActivity, 12)
            bottomMargin = PopupCard.dp(this@KakaoNaviActivity, 84)
        })
        PopupCard.attachDrag(this, close, root, "parkedCloseButton") { closeParkedCarView(finishIfFromTmap = true) }
        val back = object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { closeParkedCarView(finishIfFromTmap = true) }
        }
        parkedBackCallback = back
        onBackPressedDispatcher.addCallback(this, back)

        addParkedGpsButton()

        val (meLat, meLon) = resolveCurrentWgs84LatLonForSearch()
        if (meLat != null && meLon != null) overlay.me = parkedKatec(meLat, meLon)
        parkedHandler.postDelayed({ if (parkedActive && parkedGpsStep == 0) moveParkedCamera(carPt) }, 500L)
        val tick = object : Runnable {
            override fun run() {
                if (!parkedActive) return
                val (la, lo) = resolveCurrentWgs84LatLonForSearch()
                if (la != null && lo != null) parkedOverlay?.me = if (parkedGpsStep == 2) null else parkedKatec(la, lo)
                parkedHandler.postDelayed(this, 3_000L)
            }
        }
        parkedRefresh = tick
        parkedHandler.postDelayed(tick, 3_000L)
    }

    // 대상 지점을 화면 가운데로, 화면 세로가 대략 300m 정도 보이게 확대해서 이동
    private fun moveParkedCamera(target: FloatPoint) {
        try {
            val mapView = naviView.mapComponent.mapView ?: return
            var update = KNMapCameraUpdate.Creator.targetTo(target).anchorTo(FloatPoint(0.5f, 0.5f)).tiltTo(0f).bearingTo(0f)
            val h = mapView.height.toDouble()
            if (h > 10) {
                val a = mapView.katecToScreen(target)
                val b = mapView.katecToScreen(FloatPoint(target.x + 100f, target.y))
                val pxPer100 = Math.abs(b.x - a.x).toDouble()
                if (pxPer100 >= 1.0) {
                    val wantedPxPer100 = h / 300.0 * 100.0
                    val z = (mapView.zoom * pxPer100 / wantedPxPer100).toFloat().coerceAtLeast(0.5f)
                    update = update.zoomTo(z)
                }
            }
            mapView.moveCamera(update, false, false)
        } catch (e: Exception) {
            NavLogger.e(this, "[내차위치] 카메라 이동 실패: ${e.message}")
        }
    }

    private fun addParkedGpsButton() {
        if (parkedGpsButton != null) return
        parkedGpsStep = 0
        val root = binding.root as ViewGroup
        val (btnW, btnH) = parkedButtonSize()
        val gps = android.widget.TextView(this).apply {
            text = "GPS"; textSize = 14f; gravity = android.view.Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        parkedGpsButton = gps
        root.addView(gps, android.widget.FrameLayout.LayoutParams(btnW, btnH).apply {
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
            marginEnd = PopupCard.dp(this@KakaoNaviActivity, 84)
            bottomMargin = PopupCard.dp(this@KakaoNaviActivity, 84)
        })
        // 짧게 누르면 GPS 동작, 끌면 옮겨지고 위치가 저장됨
        PopupCard.attachDrag(this, gps, root, "parkedGpsButton") { onParkedGpsPressed() }
        updateParkedGpsStyle()
    }

    // 즐겨찾기/주변 버튼과 같은 크기(못 재면 기본값)와 같은 둥근 모서리
    private fun parkedButtonSize(): Pair<Int, Int> {
        // 즐겨찾기/주변 버튼은 QuickIconGrid가 이 기준 뷰 크기에 맞춰 잡으므로 같은 뷰를 따라감
        val ref = binding.tvConnectionStatus?.parent?.parent as? View
        val w = ref?.width ?: 0
        val h = ref?.height ?: 0
        return if (w > 0 && h > 0) Pair(w, h) else Pair(PopupCard.dp(this, 96), PopupCard.dp(this, 46))
    }

    private fun parkedButtonBackground(colorHex: String): android.graphics.drawable.Drawable =
        PopupCard.roundedFill(this, colorHex)

    private fun removeParkedGpsButton() {
        parkedGpsButton?.let { (binding.root as ViewGroup).removeView(it) }
        parkedGpsButton = null
    }

    private fun updateParkedGpsStyle() {
        val gps = parkedGpsButton ?: return
        gps.background = parkedButtonBackground(if (parkedGpsStep == 2) "#FFD54F" else "#CC28282C")
        gps.setTextColor(android.graphics.Color.parseColor(when (parkedGpsStep) {
            2 -> "#212121"
            1 -> "#FFD54F"
            else -> "#DDDDDD"
        }))
    }

    // 1번 누름: 현재 위치로 이동해서 보기 / 2번 누름: 움직임을 따라가기(카카오 원래 추적 모드 복원)
    private fun onParkedGpsPressed() {
        if (parkedGpsButton == null) return
        if (parkedGpsStep == 1) {
            parkedGpsStep = 2
            parkedOverlay?.me = null
            try {
                kakaoGuidanceDelegate?.suppressLocationForward = false
                savedMapViewMode?.let { naviView.mapViewMode = it }
            } catch (e: Exception) {
                NavLogger.e(this, "[내차위치] 따라가기 전환 실패: ${e.message}")
            }
            Toast.makeText(this, "내 위치를 따라가요", Toast.LENGTH_SHORT).show()
        } else {
            val (la, lo) = resolveCurrentWgs84LatLonForSearch()
            if (la == null || lo == null) {
                Toast.makeText(this, "현재 위치를 아직 못 받았어요", Toast.LENGTH_SHORT).show()
                return
            }
            parkedGpsStep = 1
            try {
                naviView.mapViewMode = com.kakaomobility.knsdk.ui.component.MapViewCameraMode.Top
                kakaoGuidanceDelegate?.suppressLocationForward = true
            } catch (e: Exception) {
                NavLogger.e(this, "[내차위치] 현재위치 전환 실패: ${e.message}")
            }
            val p = parkedKatec(la, lo)
            parkedOverlay?.me = p
            parkedHandler.postDelayed({ if (parkedActive && parkedGpsStep == 1) moveParkedCamera(p) }, 500L)
            parkedHandler.postDelayed({ if (parkedActive && parkedGpsStep == 1) moveParkedCamera(p) }, 1300L)
            Toast.makeText(this, "현재 위치로 이동", Toast.LENGTH_SHORT).show()
        }
        updateParkedGpsStyle()
    }

    private fun closeParkedCarView(finishIfFromTmap: Boolean) {
        val wasActive = parkedActive
        parkedActive = false
        parkedRefresh?.let { parkedHandler.removeCallbacks(it) }
        parkedRefresh = null
        val root = binding.root as ViewGroup
        parkedOverlay?.let { root.removeView(it) }
        parkedCloseButton?.let { root.removeView(it) }
        parkedBackCallback?.remove()
        removeParkedGpsButton()
        parkedOverlay = null; parkedCloseButton = null; parkedBackCallback = null
        if (wasActive) {
            kakaoGuidanceDelegate?.suppressLocationForward = false
            savedMapViewMode?.let {
                try { naviView.mapViewMode = it } catch (e: Exception) {
                    NavLogger.e(this, "[내차위치] 지도모드 복원 실패: ${e.message}")
                }
                savedMapViewMode = null
            }
        }
        if (finishIfFromTmap && parkedLaunchedFromTmap) finish()
    }

    // v19.3.72: 신규기능(재억 요청 2026-09-18) - 검색 결과를 고르면 추천/고속/무료
    // 팝업이 뜨기 전에, 그 목적지 위치에 지도 핀을 찍고 카메라를 그쪽으로 이동시켜
    // "여기 맞아?" 확인할 수 있게 함. 카카오 SDK(KNMapView)가 addMarker/moveCamera를
    // 공개 API로 제공해서 가능(aar 안에서 확인). 좌표는 다른 곳과 동일하게
    // KNSDK.convertWGS84ToKATEC로 변환. #문제시 원복
    /**
     * 지도를 한 번 터치하면 "여기로 길 안내 할까요?" 하고 묻는다. SDK가 이미 달아 둔 지도 이벤트 처리는 그대로 두고
     * (모든 이벤트를 원래 것에 먼저 넘기고) 한 번 터치만 얹는다. 지도가 아직 준비 안 됐으면 0.3초마다 다시 시도.
     */
    private fun installMapTapPrompt(tries: Int) {
        if (isFinishing || isDestroyed) return
        val mapView = try { naviView.mapComponent.mapView } catch (e: Throwable) { null }
        if (mapView == null) {
            if (tries < 30) naviView.postDelayed({ installMapTapPrompt(tries + 1) }, 300L)
            return
        }
        try {
            val orig = mapView.mapViewEventListener
            val proxy = java.lang.reflect.Proxy.newProxyInstance(
                com.kakaomobility.knsdk.map.knmapview.idl.KNMapViewEventListener::class.java.classLoader,
                arrayOf(com.kakaomobility.knsdk.map.knmapview.idl.KNMapViewEventListener::class.java)
            ) { self, method, args ->
                // equals/hashCode/toString은 여기서 직접 처리한다(원래 처리기에 넘기면 SDK 안에서 서로 부르다 무한 반복됨).
                when (method.name) {
                    "equals" -> return@newProxyInstance self === args?.getOrNull(0)
                    "hashCode" -> return@newProxyInstance System.identityHashCode(self)
                    "toString" -> return@newProxyInstance "MapTapProxy"
                }
                val result = try {
                    if (orig != null) method.invoke(orig, *(args ?: emptyArray())) else null
                } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
                if (method.name == "onSingleTapped" && args != null && args.size >= 3) {
                    val katec = args[2] as? FloatPoint
                    if (katec != null) {
                        val w = katecToWgs(katec.x.toDouble(), katec.y.toDouble())
                        runOnUiThread {
                            com.tmap.nda.naver.MapTapPrompt.ask(this, w[1], w[0],
                                onAddWaypoint = if (isGuidanceRunningNow()) ({ e -> addWaypointToActiveGuidance(e) }) else null,
                onRemoveWaypoint = if (isGuidanceRunningNow() && activeWaypoints.isNotEmpty()) ({ binding.btnCancelWaypoint?.performClick(); Unit }) else null
                            ) { showRoutePriorityDialog(it) }
                        }
                    }
                }
                result
            } as com.kakaomobility.knsdk.map.knmapview.idl.KNMapViewEventListener
            mapView.mapViewEventListener = proxy
            NavLogger.d(this, "[지도터치] 카카오 지도 터치 질문 연결됨(기존 처리기=${orig != null})")
        } catch (e: Throwable) {
            NavLogger.e(this, "[지도터치] 카카오 지도 연결 실패: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun showDestinationPinOnMap(lat: Double, lon: Double) {
        try {
            val mapView = naviView.mapComponent.mapView ?: return
            // v19.3.72: 재억 실기기 제보 - mapViewMode=Top만으로는 자동 추적이 다 안 막혀서
            // "경로가 잠깐 보였다가 내 위치로 도로 확 줌인된다"는 문제가 남아있었음. 지도
            // 모드 전환에 더해 위치 포워딩도 같이 끊어서 확실히 고정되게 함. #문제시 원복
            if (savedMapViewMode == null) {
                savedMapViewMode = naviView.mapViewMode
            }
            naviView.mapViewMode = com.kakaomobility.knsdk.ui.component.MapViewCameraMode.Top
            kakaoGuidanceDelegate?.suppressLocationForward = true
            mapView.removeRoutesAll()
            mapView.removeMarkersAll()
            val katec = KNSDK.convertWGS84ToKATEC(lon, lat)
            val point = FloatPoint(katec.x.toFloat(), katec.y.toFloat())
            val marker = KNMapMarker(point)
            mapView.addMarker(marker)
            destinationPinMarker = marker
            // v19.3.72: 카드가 다시 왼쪽 위로 돌아왔으니, 핀이 카드에 안 가리게 화면
            // 오른쪽 아래로 살짝 치우친 지점에 오도록 조정. #문제시 원복
            val cameraUpdate = KNMapCameraUpdate.Creator.targetTo(point)
                .anchorTo(FloatPoint(0.62f, 0.55f))
                .tiltTo(0f)
                .bearingTo(0f)
            mapView.moveCamera(cameraUpdate, false, false)
            NavLogger.d(this, "[목적지핀][진단] point=(${point.x},${point.y}) mapViewMode=${naviView.mapViewMode} moveCamera 호출완료")
            addParkedGpsButton()
        } catch (e: Exception) {
            NavLogger.e(this, "[목적지핀] 표시 실패: ${e.message}")
        }
    }

    // v19.3.80: 재억 요청(2026-09-19) - 출발~목적지 전체가 화면 중앙에 꽉 차게 보이도록
    // 카메라를 맞춤. fitTo/거리 계산은 카카오 내부 규칙을 몰라 어제 계속 어긋났으니, 대신
    // "카메라를 움직이고 → 두 점이 화면 어디 찍히는지(katecToScreen) 실측 → 줌 보정"을
    // 몇 번 반복해서 실제 화면 기준으로 맞춤. #문제시 원복
    private fun fitViewToEndpoints(
        startLat: Double, startLon: Double, goalLat: Double, goalLon: Double,
        stillActive: () -> Boolean
    ) {
        try {
            val mapView = naviView.mapComponent.mapView ?: return
            val a = KNSDK.convertWGS84ToKATEC(startLon, startLat)
            val b = KNSDK.convertWGS84ToKATEC(goalLon, goalLat)
            val center = FloatPoint(((a.x + b.x) / 2.0).toFloat(), ((a.y + b.y) / 2.0).toFloat())
            val pa = FloatPoint(a.x.toFloat(), a.y.toFloat())
            val pb = FloatPoint(b.x.toFloat(), b.y.toFloat())
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            // 실측 결과 zoom 값은 "확대 단계"가 아니라 화면 1픽셀당 길이 같은 값이어서,
            // 두 점 사이 화면 거리가 zoom에 정확히 반비례함(zoom 1→93435px, 2→46717px,
            // 8→11679px). 그래서 새 zoom = 현재 zoom ÷ (필요 배율)로 한 번에 계산. #문제시 원복
            fun apply(zoom: Float?) {
                var u = KNMapCameraUpdate.Creator.targetTo(center)
                    .anchorTo(FloatPoint(0.5f, 0.5f)).tiltTo(0f).bearingTo(0f)
                if (zoom != null) u = u.zoomTo(zoom)
                mapView.moveCamera(u, false, false)
            }
            fun step(n: Int) {
                if (!stillActive()) return
                val w = mapView.width.toDouble()
                val h = mapView.height.toDouble()
                if (w < 10 || h < 10) { if (n < 8) handler.postDelayed({ step(n + 1) }, 150); return }
                val sa = mapView.katecToScreen(pa)
                val sb = mapView.katecToScreen(pb)
                val sx = Math.abs(sa.x - sb.x).toDouble()
                val sy = Math.abs(sa.y - sb.y).toDouble()
                val tw = w * 0.70
                val th = h * 0.55
                val scale = minOf(if (sx < 1) 1e9 else tw / sx, if (sy < 1) 1e9 else th / sy)
                val zoom = mapView.zoom
                NavLogger.d(this, "[전체경로맞춤] n=$n zoom=$zoom span=(${sx.toInt()},${sy.toInt()}) view=(${w.toInt()},${h.toInt()}) scale=$scale")
                if (n >= 5 || Math.abs(Math.log(scale)) < 0.06) return
                apply((zoom / scale).toFloat().coerceAtLeast(0.5f))
                handler.postDelayed({ step(n + 1) }, 200)
            }
            apply(null)
            handler.postDelayed({ step(0) }, 250)
        } catch (e: Exception) {
            NavLogger.e(this, "[전체경로맞춤] 실패: ${e.message}")
        }
    }

    // v19.3.72: 신규기능(재억 요청 2026-09-18) - "목적지 고르면 지도 위에 핀 찍고, 그
    // 아래에 우리 앱 기존 다이얼로그 스타일(반투명 검정 카드 #28282C 70%, 20dp 라운드,
    // 골드 강조색)로 경로 선택 카드가 뜨게" 만든 새 오버레이. AlertDialog 목록 대신
    // naviView 위에 코드로 뷰를 직접 얹는 방식이라 레이아웃 xml은 안 건드림. #문제시 원복
    private fun showRouteChoicePanel(
        picked: HistoryEntry,
        optionLabels: List<String>,
        minutesArr: Array<Int?>,
        costArr: Array<Int?>,
        routesArr: Array<Any?>,
        startLat: Double,
        startLon: Double,
        goDirectly: (Int) -> Unit,
        // v19.3.78: 재억 요청 - 경유지 추가 흐름도 이 카드를 그대로 재사용하게 되면서,
        // "안내 시작" 버튼 문구와 위쪽 라벨을 상황에 맞게 바꿀 수 있게 함. #문제시 원복
        startButtonLabel: String = "안내 시작",
        topLabel: String? = null
    ): () -> Unit {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        // v: 재억 재제보(2026-09-19) - "계산 중" 카운트다운 문제 수정용 추적 변수. #문제시 원복
        var countdownStartedForIndex = -1
        // 재억 요청(2026-09-28): 이동방식 칸을 하나라도 직접 누르면 그 뒤로는 자동 시작 안 함
        // (비교 중인데 저절로 출발하면 안 되므로). 아무것도 안 눌렀을 때만 10초 후 자동 시작. #문제시 원복
        var userTouched = false
        var startBtnRef: android.widget.TextView? = null
        val root = binding.root as ViewGroup
        // v19.3.72: 재억 요청(2026-09-18) - fitTo 자동 맞춤을 포기하고 거리 기반 줌
        // 계산으로 바꿨으니, 카드 위치가 지도 표시 영역 모양에 영향을 주는 이유가 없어짐.
        // 원래 요청대로 왼쪽 위(경유지 버튼 오른쪽/GPS 아래)로 되돌림. #문제시 원복
        val cardWidthForFit = minOf(dp(360), (resources.displayMetrics.widthPixels * 0.42).toInt())
        val panelMarginStart = dp(170).toFloat()
        val panelMarginTop = dp(76).toFloat()

        // 칸 자리 순서(저장됨). 첫 칸의 방식이 처음 선택되고 자동 시작 때 쓰임.
        val displayOrder = RouteChoiceOptions.loadOrder(this).toMutableList()
        var layoutTabs: () -> Unit = {}
        var selectedIndex = displayOrder[0]
        var panelView: View? = null
        // v19.3.72: 재억 실기기 제보 - 계산 결과가 옵션별로 하나씩 도착할 때마다 매번
        // fitTo로 카메라를 다시 움직였더니, 전환이 끝나기 전에 또 새로 움직이는 일이
        // 반복돼서 화면이 어중간한 상태로 찍히는 경우가 있었음("목적지가 잘려 보인다").
        // 같은 옵션에 대해선 카메라를 한 번만 맞추도록 기록. #문제시 원복
        val fittedIndices = mutableSetOf<Int>()
        val tabViews = mutableListOf<android.widget.TextView>()
        lateinit var timeText: android.widget.TextView
        lateinit var etaText: android.widget.TextView
        lateinit var distText: android.widget.TextView

        fun removePanel() {
            panelView?.let { root.removeView(it) }
            panelView = null
            activeRouteChoicePanel = null
            activeRouteChoicePanelCancel = null
        }

        // v19.3.78: 새 카드를 만들기 전에, 아직 안 지워진 이전 카드가 있으면 먼저 지우고
        // 그 카드의 카운트다운 타이머도 같이 멈춤. (이전 카드 위치를 그대로 이어받게
        // 해봤는데, 카드가 화면에 자리잡기도 전에 위치값을 읽어버려서 오히려 왼쪽 위로
        // 튀는 문제가 생겨 그 부분은 뺌 - 재억 확인) #문제시 원복
        activeRouteChoicePanelCancel?.invoke()
        activeRouteChoicePanel?.let { root.removeView(it) }

        // v19.3.74: 신규기능(재억 요청 2026-09-18) - 티맵 순정 화면처럼, 이 패널이 뜬
        // 채로 아무것도 안 누르면 일정 시간 뒤 자동으로 안내가 시작되게 함(티맵은 15초,
        // 재억 요청대로 10초로). 탭을 눌러 방식을 바꾸면 그 사이엔 급하게 시작되면 안
        // 되니 다시 10초로 리셋됨. #문제시 원복
        val countdownHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var countdownRunnable: Runnable? = null
        lateinit var startClick: () -> Unit
        lateinit var startCountdown: () -> Unit

        fun stopCountdown() {
            countdownRunnable?.let { countdownHandler.removeCallbacks(it) }
            countdownRunnable = null
        }

        // v19.3.72: 재억 요청(2026-09-18) - "전체 경로를 화면에 자동으로 맞추기"는
        // 완전히 폐기함. fitTo/거리기반 zoomTo 둘 다 카카오 비공식 API 특성상 예측 가능한
        // 결과를 못 만들어서(로그로 여러 번 확인) 계속 튀는 값이 나왔음. 이제 목적지
        // 핀(showDestinationPinOnMap에서 이미 안정적으로 찍고 카메라도 그쪽으로 이동시켜
        // "여기 맞아?" 확인하는 기능)만 남기고, 경로 전체를 화면에 맞추는 시도는 하지
        // 않음 - 필요하면 사용자가 손으로 확대/축소. #문제시 원복
        // v19.3.80: 재억 요청 - 경로선은 다시 그려주되(카메라는 안 건드림), 화면 맞춤은 위
        // fitViewToEndpoints가 따로 담당. 선택한 탭의 경로가 아직 계산 전이면 그리지 않음. #문제시 원복
        fun drawRouteAndFit() {
            try {
                val route = routesArr.getOrNull(selectedIndex) as? com.kakaomobility.knsdk.trip.kntrip.knroute.KNRoute ?: return
                val mv = naviView.mapComponent.mapView ?: return
                mv.removeRoutesAll()
                mv.setRoute(route)
            } catch (e: Exception) {
                NavLogger.e(this, "[경로선] 표시 실패: ${e.message}")
            }
        }

        // 재억 요청(2026-10-05): 추천 경로와 시간·거리가 똑같은 방식 칸은 흐리게 표시(고르나 마나 같은 길). #문제시 원복
        fun routeKey(r: Any?): Pair<Int, Int>? {
            if (r == null) return null
            val t = (r.javaClass.methods.firstOrNull { it.name == "getTotalTime" && it.parameterCount == 0 }?.invoke(r) as? Number)?.toInt()
            val d = (r.javaClass.methods.firstOrNull { it.name == "getTotalDist" && it.parameterCount == 0 }?.invoke(r) as? Number)?.toInt()
            return if (t != null && d != null) t to d else null
        }
        fun sameAsRecommend(i: Int): Boolean {
            if (i == 0) return false
            val base = routeKey(routesArr.getOrNull(0)) ?: return false
            return routeKey(routesArr.getOrNull(i)) == base
        }
        fun applySameDim() {
            tabViews.forEachIndexed { i, tv -> tv.alpha = if (i != selectedIndex && sameAsRecommend(i)) 0.45f else 1f }
        }

        fun updateSelection() {
            tabViews.forEachIndexed { i, tv ->
                // v19.3.74: 재억 제보 - setBackgroundColor()가 처음에 만들어둔 둥근 모서리
                // GradientDrawable을 각진 배경으로 통째로 덮어써서, 탭만 계속 각진 모서리로
                // 보였음. 배경 드로어블은 그대로 두고 색만 바꾸도록 수정. #문제시 원복
                val bg = tv.background as android.graphics.drawable.GradientDrawable
                if (i == selectedIndex) {
                    bg.setColor(android.graphics.Color.parseColor("#FFD54F"))
                    tv.setTextColor(android.graphics.Color.parseColor("#212121"))
                    tv.setTypeface(null, android.graphics.Typeface.BOLD)
                } else {
                    bg.setColor(android.graphics.Color.parseColor("#14FFFFFF"))
                    tv.setTextColor(android.graphics.Color.parseColor("#E6E6E6"))
                    tv.setTypeface(null, android.graphics.Typeface.NORMAL)
                }
            }
            // 재억 요청(2026-10-05): 계산이 실패/시간초과된 칸(-1)은 "계산 중..."에 계속 머물지 않고 "계산 실패"로 표시. #문제시 원복
            val rawMinutes = minutesArr[selectedIndex]
            val failed = rawMinutes != null && rawMinutes < 0
            val minutes = if (failed) null else rawMinutes
            val etaLine = SearchRanking.formatEtaMinutes(minutes)
            // v19.3.72: 재억 실기기 제보 - "계산실패?" - 실제로는 실패한 게 아니라, 거리가
            // 멀어서(평택-대구 등) 계산이 3초 넘게 걸린 것뿐이었는데 "계산 실패"라고 써놔서
            // 영영 안 되는 것처럼 보였음. 아직 값이 안 왔을 때는 "계산 중..."으로 바꾸고,
            // 값이 도착하면(아래 refresh 참고) 다시 그려서 실제 값으로 바뀌게 함. #문제시 원복
            timeText.text = etaLine ?: if (failed) "계산 실패" else "계산 중..."
            etaText.text = if (minutes != null && sameAsRecommend(selectedIndex)) "추천 경로와 같음" else ""
            // v: 재억 재제보(2026-09-19) - "계산 중..."인 동안에도 안내시작 카운트다운이
            // 이미 돌고 있었음(패널 열리자마자 무조건 10초 시작). 이 탭의 실제 소요시간이
            // 도착(minutes != null)했을 때 딱 한 번만 시작하도록 바꿈 - 계산 끝나기 전엔
            // 카운트다운 자체를 시작 안 함. countdownStartedForIndex로 같은 탭에 대해
            // 중복 시작 안 하게 막음(다른 탭 ETA가 나중에 도착해도 여기서 재시작 안 됨). #문제시 원복
            if (minutes != null && countdownStartedForIndex != selectedIndex && !userTouched) {
                countdownStartedForIndex = selectedIndex
                startCountdown()
            }
            val toll = costArr.getOrNull(selectedIndex)?.takeIf { it > 0 }
            distText.text = when {
                minutes == null -> ""
                toll != null -> "통행료 %,d원".format(toll)
                else -> "통행료 무료"
            }
            drawRouteAndFit()
            applySameDim()
        }

        val card = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                // v19.3.74: 재억 요청 - 다른 팝업들과 통일성 있게 다시 70% 반투명(#B3)으로.
                setColor(android.graphics.Color.parseColor("#B328282C"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }

        if (topLabel != null) {
            card.addView(android.widget.TextView(this).apply {
                text = topLabel
                setTextColor(android.graphics.Color.parseColor("#FFD54F"))
                textSize = 12f
                setPadding(0, 0, 0, dp(4))
            })
        }
        card.addView(android.widget.TextView(this).apply {
            text = picked.name
            setTextColor(android.graphics.Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        if (picked.addr.isNotBlank()) {
            card.addView(android.widget.TextView(this).apply {
                text = picked.addr
                setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
                textSize = 12f
                setPadding(0, dp(2), 0, dp(14))
            })
        } else {
            card.addView(View(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, dp(10))
            })
        }

        val tabsRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        val tabsRow2 = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        // 끌어서 자리 바꿀 때 들린 칸이 자기 줄 밖(다른 줄 위)으로 나가도 잘리지 않고 보이게 함. #문제시 원복
        tabsRow.clipChildren = false
        tabsRow2.clipChildren = false
        card.clipChildren = false
        card.clipToPadding = false
        optionLabels.forEachIndexed { i, label ->
            val tab = android.widget.TextView(this).apply {
                text = label
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding(dp(4), dp(9), dp(4), dp(9))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                }
                isClickable = true
                // 재억 요청(2026-09-28): 칸을 꾹 누른 채 다른 칸 위로 끌어다 놓으면 서로 자리가 바뀌고,
                // 그 순서는 저장돼서 다음에도 유지됨. #문제시 원복
                val longPressHandler = android.os.Handler(android.os.Looper.getMainLooper())
                var lifting = false
                var downRawX = 0f
                var downRawY = 0f
                val liftRunnable = Runnable {
                    lifting = true
                    userTouched = true
                    stopCountdown()
                    startBtnRef?.text = startButtonLabel
                    elevation = dp(8).toFloat()
                    (parent as? View)?.elevation = dp(8).toFloat() // 다른 줄 위로 지나갈 때 위에 그려지게
                    animate().scaleX(1.12f).scaleY(1.12f).setDuration(120).start()
                    alpha = 1f
                    (parent as? ViewGroup)?.requestDisallowInterceptTouchEvent(true)
                }
                setOnTouchListener { v, e ->
                    when (e.action) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            downRawX = e.rawX
                            downRawY = e.rawY
                            lifting = false
                            longPressHandler.postDelayed(liftRunnable, 450L)
                            false
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            if (!lifting) {
                                if (Math.hypot((e.rawX - downRawX).toDouble(), (e.rawY - downRawY).toDouble()) > dp(10)) {
                                    longPressHandler.removeCallbacks(liftRunnable)
                                }
                                false
                            } else {
                                v.translationX = e.rawX - downRawX
                                v.translationY = e.rawY - downRawY
                                // 놓으면 자리가 바뀔 칸을 흐리게 표시
                                tabViews.forEachIndexed { idx, tv ->
                                    if (idx == i) return@forEachIndexed
                                    val loc = IntArray(2)
                                    tv.getLocationOnScreen(loc)
                                    val over = e.rawX >= loc[0] && e.rawX <= loc[0] + tv.width &&
                                        e.rawY >= loc[1] && e.rawY <= loc[1] + tv.height
                                    tv.alpha = if (over) 0.4f else 1f
                                }
                                true
                            }
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                            longPressHandler.removeCallbacks(liftRunnable)
                            if (lifting) {
                                lifting = false
                                // 놓는 순간 모든 칸의 화면 위치를 기억해뒀다가, 자리가 정리된 뒤 그 위치에서
                                // 새 자리로 미끄러지듯 움직이게 함(끌린 칸은 놓은 곳에서 제자리로). #문제시 원복
                                val before = tabViews.map { tv -> IntArray(2).also { tv.getLocationOnScreen(it) } }
                                v.translationX = 0f
                                v.translationY = 0f
                                v.scaleX = 1f
                                v.scaleY = 1f
                                v.alpha = 1f
                                v.elevation = 0f
                                (v.parent as? View)?.elevation = 0f
                                tabViews.forEach { it.alpha = 1f }
                                v.isPressed = false
                                val target = tabViews.indices.firstOrNull { idx ->
                                    if (idx == i) return@firstOrNull false
                                    before[idx][0].let { lx ->
                                        e.rawX >= lx && e.rawX <= lx + tabViews[idx].width &&
                                            e.rawY >= before[idx][1] && e.rawY <= before[idx][1] + tabViews[idx].height
                                    }
                                }
                                if (target != null && e.action == android.view.MotionEvent.ACTION_UP) {
                                    val a = displayOrder.indexOf(i)
                                    val b = displayOrder.indexOf(target)
                                    displayOrder[a] = target
                                    displayOrder[b] = i
                                    RouteChoiceOptions.saveOrder(this@KakaoNaviActivity, displayOrder)
                                    layoutTabs()
                                }
                                applySameDim()
                                card.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                                    override fun onPreDraw(): Boolean {
                                        card.viewTreeObserver.removeOnPreDrawListener(this)
                                        tabViews.forEachIndexed { idx, tv ->
                                            val now = IntArray(2)
                                            tv.getLocationOnScreen(now)
                                            val dx = before[idx][0] - now[0]
                                            val dy = before[idx][1] - now[1]
                                            if (dx != 0 || dy != 0) {
                                                tv.translationX = dx.toFloat()
                                                tv.translationY = dy.toFloat()
                                                tv.animate().translationX(0f).translationY(0f).setDuration(220).start()
                                            }
                                        }
                                        return true
                                    }
                                })
                                true
                            } else false
                        }
                        else -> false
                    }
                }
                setOnClickListener {
                    selectedIndex = i
                    // v: 재억 재제보(2026-09-19, "계산 중일 때도 카운트가 이미 가고 있다") -
                    // 탭을 누르면 그 탭의 계산이 아직 안 끝났어도 무조건 카운트다운을 다시
                    // 시작했음. countdownStartedForIndex를 초기화해서, updateSelection()이
                    // 실제로 그 탭의 소요시간(minutes)이 도착했을 때만 시작하도록 넘김. #문제시 원복
                    countdownStartedForIndex = -1
                    userTouched = true
                    stopCountdown()
                    startBtnRef?.text = startButtonLabel
                    updateSelection()
                }
            }
            tabViews.add(tab)
        }
        // 2줄 x 3칸: 저장된 순서(displayOrder)의 앞 3개는 위 줄, 나머지 3개는 아래 줄
        layoutTabs = {
            tabsRow.removeAllViews()
            tabsRow2.removeAllViews()
            displayOrder.forEachIndexed { slot, optionIndex ->
                val lp = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                if (slot % 3 > 0) lp.marginStart = dp(8)
                (if (slot < 3) tabsRow else tabsRow2).addView(tabViews[optionIndex], lp)
            }
        }
        layoutTabs()
        card.addView(tabsRow, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })
        card.addView(tabsRow2, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) })

        // v19.3.76: 재억 실기기 제보(세로모드) - distText가 metaRow 안에서 weight로 남는
        // 폭만 억지로 나눠 받다 보니, 화면이 좁아지면(세로모드) 그 남는 폭이 글자 하나보다도
        // 작아져서 "통행료 8,200원"이 한 글자씩 세로로 쪼개져 보였음. 시간 줄과 통행료 줄을
        // 아예 분리된 두 줄로 나눠서, 어떤 화면 폭에서도 각자 필요한 만큼만 차지하고 줄바꿈
        // 없이 한 줄로 표시되게 함. #문제시 원복
        val metaCol = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val timeRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        timeText = android.widget.TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            maxLines = 1
        }
        etaText = android.widget.TextView(this).apply {
            setTextColor(android.graphics.Color.parseColor("#FFD54F"))
            textSize = 13f
            setPadding(dp(8), 0, 0, 0)
            maxLines = 1
        }
        distText = android.widget.TextView(this).apply {
            setTextColor(android.graphics.Color.parseColor("#FFB74D"))
            textSize = 13f
            setPadding(0, dp(4), 0, 0)
            maxLines = 1
        }
        timeRow.addView(timeText)
        timeRow.addView(etaText)
        metaCol.addView(timeRow)
        metaCol.addView(distText)
        card.addView(metaCol, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(16) })

        val btnRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        val cancelBtn = android.widget.TextView(this).apply {
            text = "취소"
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.parseColor("#DDDDDD"))
            textSize = 14f
            setPadding(0, dp(13), 0, dp(13))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1AFFFFFF"))
                cornerRadius = dp(12).toFloat()
            }
            isClickable = true
            setOnClickListener {
                stopCountdown()
                removePanel()
                clearDestinationPin()
                // v19.3.72: 재억 요청(2026-09-18) - "취소 누르면 다시 티맵으로 돌아오기".
                // isFirstTimeDestinationChoice로 판단 - 이미 안내 중이던 걸 "새 목적지로
                // 바꿀까요?"에서 취소한 경우는 기존 안내를 그대로 이어가야 하므로 안 나감.
                // v19.3.72(2차): 재억 실기기 제보 - 그냥 finish()만 하니 ResumeGuidanceStore/
                // KakaoRouteDataRepository에 "안내 중" 상태가 안 지워진 채로 남아서, 다음에
                // 목적지를 다시 검색하면 "경유지 추가/새 목적지로" 팝업이 엉뚱하게 떴음.
                // 원래 "안내종료" 버튼이 쓰는 finishGuidance()로 정식으로 정리하고 나가도록
                // 교체(이 시점엔 아직 실제 안내가 시작 전이라 stop()을 불러도 안전함). #문제시 원복
                if (isFirstTimeDestinationChoice) {
                    finishGuidance()
                }
            }
        }
        val startBtn = android.widget.TextView(this).apply {
            text = startButtonLabel
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.parseColor("#212121"))
            setTypeface(null, android.graphics.Typeface.BOLD)
            textSize = 14f
            setPadding(0, dp(13), 0, dp(13))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#FFD54F"))
                cornerRadius = dp(12).toFloat()
            }
            isClickable = true
        }
        startBtnRef = startBtn
        startClick = {
            stopCountdown()
            removePanel()
            // 전체 경로가 보이던 화면에서 안내 화면으로 한 번에 확 넘어가지 않게, 먼저 내 위치로
            // 부드럽게 확대한 다음 안내를 시작함. #문제시 원복
            zoomToMyPositionThen(1500L) {
                clearDestinationPin()
                goDirectly(selectedIndex)
            }
        }
        startBtn.setOnClickListener { startClick() }

        startCountdown = {
            stopCountdown()
            var secondsLeft = 10
            val runnable = object : Runnable {
                override fun run() {
                    if (secondsLeft <= 0) {
                        startClick()
                        return
                    }
                    startBtn.text = "$startButtonLabel ($secondsLeft)"
                    secondsLeft--
                    countdownHandler.postDelayed(this, 1000L)
                }
            }
            countdownRunnable = runnable
            countdownHandler.post(runnable)
        }
        btnRow.addView(cancelBtn, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(startBtn, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        card.addView(btnRow)

        // v19.3.72: 재억 요청(2026-09-18) - 왼쪽 위(경유지 버튼 오른쪽/GPS 아래)로 원복. #문제시 원복
        val frameParams = android.widget.FrameLayout.LayoutParams(cardWidthForFit, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            marginStart = panelMarginStart.toInt()
            topMargin = panelMarginTop.toInt()
        }
        root.addView(card, frameParams)
        panelView = card
        activeRouteChoicePanel = card
        activeRouteChoicePanelCancel = { stopCountdown() }
        attachPopupCardDrag(card, root)
        updateSelection()
        // 재억 요청(2026-10-05): 25초가 지나도 안 온 칸은 실패로 보고 "계산 실패" 표시(계속 "계산 중..."이던 문제). #문제시 원복
        countdownHandler.postDelayed({
            if (activeRouteChoicePanel === card) {
                var changed = false
                for (i in minutesArr.indices) if (minutesArr[i] == null) { minutesArr[i] = -1; changed = true }
                if (changed) updateSelection()
            }
        }, 25_000L)
        // v19.3.80: 패널이 뜬 뒤 화면 크기가 잡히면 출발~목적지 전체를 중앙에 맞춤. #문제시 원복
        card.post {
            fitViewToEndpoints(startLat, startLon, picked.lat, picked.lon) { activeRouteChoicePanel === card }
        }
        // v19.3.74: 패널이 처음 뜬 시점에 카운트다운 시작 - 단, v19.3.89부터는 그 탭의
        // 소요시간이 실제로 도착했을 때만 시작하도록 updateSelection() 안으로 옮김(바로 위
        // updateSelection() 최초 호출에서 이미 시도됨. 아직 계산 중이면 여기선 아무 것도
        // 안 하고, 나중에 refresh()로 값이 도착하면 그때 시작됨). #문제시 원복
        return ::updateSelection
    }

    // v19.3.79: 재억 요청 - 팝업 카드를 끌어서 옮겨놓으면 위치를 자동 저장(공용 PopupCard). #문제시 원복
    private fun attachPopupCardDrag(card: View, root: ViewGroup) {
        PopupCard.attachDrag(this, card, root, "kakaoPopupCard")
    }

    // v19.3.79: 재억 제보 - 안내 종료 후 새 목적지를 찾는데 "경유지로 추가할까요?"가 뜸.
    // 원인: 카카오 화면은 열리는 순간 currentDestName이 채워지기 때문에, 이 값만 보고
    // "안내 중"으로 착각하는 곳(주변검색 결과, 최근목적지 "추가" 칩)이 있었음. 실제로 안내가
    // 돌아가고 있는지(KakaoRouteDataRepository)까지 같이 확인. 터널 등으로 갱신이 잠깐
    // 끊겨도 안내 중으로 보도록 여유(30초)를 둠 - 안내가 끝나면 reset()으로 바로 꺼짐. #문제시 원복
    private fun isGuidanceRunningNow(): Boolean =
        currentDestName.isNotBlank() && KakaoRouteDataRepository.isFresh(30_000L)

    // 지금 보이는 지도(전체 경로)에서 내 위치까지 durationMs 동안 부드럽게 확대한 뒤 action 실행.
    // 못 하면 바로 action 실행. 안내 배율(약 1.3)보다 조금 넓게(3)까지만 - 나머지는 카카오가 이어받음.
    private fun zoomToMyPositionThen(durationMs: Long, action: () -> Unit) {
        try {
            val mapView = naviView.mapComponent.mapView
            val pos = KNSDK.sharedGpsManager()?.recentGpsData?.pos
            if (mapView == null || pos == null) { action(); return }
            val target = FloatPoint(pos.x.toFloat(), pos.y.toFloat())
            val update = KNMapCameraUpdate.Creator.targetTo(target).zoomTo(3f).tiltTo(0f).bearingTo(0f)
                .anchorTo(FloatPoint(0.5f, 0.6f))
            mapView.animateCamera(update, durationMs, false, false)
            NavLogger.d(this, "[안내시작모션] 내 위치로 ${durationMs}ms 동안 확대 시작")
            naviView.postDelayed({ if (!isFinishing && !isDestroyed) action() }, durationMs + 100L)
        } catch (e: Exception) {
            NavLogger.e(this, "[안내시작모션] 실패: ${e.message}")
            action()
        }
    }

    private fun clearDestinationPin() {
        if (!parkedActive) removeParkedGpsButton()
        kakaoGuidanceDelegate?.suppressLocationForward = false
        // v19.3.72: CarrotNavi 원본과 동일 - 저장해둔 지도 모드로 복원. #문제시 원복
        savedMapViewMode?.let {
            try {
                naviView.mapViewMode = it
            } catch (e: Exception) {
                NavLogger.e(this, "[경로선택] 지도모드 복원 실패: ${e.message}")
            }
            savedMapViewMode = null
        }
        try {
            naviView.mapComponent.mapView?.removeRoutesAll()
        } catch (e: Exception) {
            NavLogger.e(this, "[경로선택] 미리보기 경로선 제거 실패: ${e.message}")
        }
        val marker = destinationPinMarker ?: return
        destinationPinMarker = null
        try {
            naviView.mapComponent.mapView?.removeMarker(marker)
        } catch (e: Exception) {
            NavLogger.e(this, "[목적지핀] 제거 실패: ${e.message}")
        }
    }

    // 안내 중 경유지 추가 - 기존 경유지는 그대로 두고 맨 뒤에 이어붙임. #문제시 원복
    // v: 재억 요청(2026-09-02) - "경유지로 추가할 때는 저장된 방식이 있어도 그냥 물어보게
    // 할 수 있나?" -> 가능. 즐겨찾기에 저장된 경로 방식은 "그 목적지로 새로 갈 때" 쓰라고
    // 저장해둔 것이고, 경유지를 끼워넣는 건 경로 전체를 다시 짜는 일이라 그때그때 다를 수
    // 있음. 그래서 경유지 추가할 때는 저장값과 무관하게 매번 물어봄.
    //
    // 참고(카카오 SDK 한계): 경로 방식은 guideNewDestinations(trip, priority, avoidOption)처럼
    // **경로 전체에 하나만** 지정할 수 있음. "A까지는 고속도로, B까지는 무료도로"처럼 구간별로
    // 다르게는 카카오가 지원하지 않아서, 여기서 고르는 값도 경로 전체에 적용됨. #문제시 원복
    // v19.3.78: 신규기능(재억 요청 2026-09-18) - 경유지 추가할 때도 검색/즐겨찾기로 목적지
    // 고를 때와 똑같이, 목록형 AlertDialog 대신 지도 위 지도+경로선택 카드(showRouteChoicePanel,
    // 소요시간/통행료/자동시작 카운트다운/드래그 이동 다 포함)를 그대로 재사용. #문제시 원복
    private fun addWaypointToActiveGuidance(picked: HistoryEntry) {
        val optionLabels = RouteChoiceOptions.labels
        val optionPriorities = RouteChoiceOptions.priorities
        val optionAvoidOptions = RouteChoiceOptions.avoidOptions

        showDestinationPinOnMap(picked.lat, picked.lon)

        fun goDirectly(index: Int) {
            applyRouteOption(optionPriorities[index], optionAvoidOptions[index])
            NavLogger.d(this, "[경유지추가] 경로 방식 선택: ${optionLabels[index]}")
            rebuildRouteWithWaypoints(activeWaypoints + picked, "경유지추가", addedName = picked.name)
        }

        val (curLat, curLon) = resolveCurrentWgs84LatLonForSearch()
        if (curLat == null || curLon == null) {
            clearDestinationPin()
            goDirectly(0)
            return
        }

        val minutesArr = arrayOfNulls<Int>(RouteChoiceOptions.count)
        val costArr = arrayOfNulls<Int>(RouteChoiceOptions.count)
        val routesArr = arrayOfNulls<Any>(RouteChoiceOptions.count)
        val refresh = showRouteChoicePanel(picked, optionLabels, minutesArr, costArr, routesArr, curLat, curLon, ::goDirectly, startButtonLabel = "경유지 추가", topLabel = "경유지로 추가")
        KakaoSdkState.computeEtaForOptions(
            this, curLat, curLon, picked.lat, picked.lon,
            options = optionPriorities.zip(optionAvoidOptions)
        ) { index, minutes, _, tollCostWon, route ->
            runOnUiThread {
                minutesArr[index] = minutes ?: -1
                costArr[index] = tollCostWon
                routesArr[index] = route
                refresh()
            }
        }
    }

    private fun showInPlaceSearchDialog() {
        // v1.7: 기본 AlertDialog.Builder(this)는 앱 라이트 테마를 상속해서 다이얼로그
        // 배경이 밝은데 입력창 글자색은 흰색으로 박아놔서 "흰 배경에 흰 글씨"로 안 보이던
        // 문제였음(사용자 지적 7번). Theme_Material_Dialog_Alert(다크)로 통일해서 해결. #문제시 원복
        val input = android.widget.EditText(this).apply {
            hint = "목적지를 입력하세요 (예: 서울역)"
            setTextColor(android.graphics.Color.WHITE)
            setHintTextColor(android.graphics.Color.parseColor("#C8C8C8"))
        }
        android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
            .setTitle(if (pendingWaypointAddition) "경유지 검색" else "목적지 재검색")
            .setView(input)
            .setPositiveButton("검색") { _, _ ->
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) performInPlaceSearch(q)
            }
            // v: 재억 요청(2026-08-22) - 운전 중엔 타이핑보다 음성이 편해서, 특히 경유지
            // 추가할 때 유용함. 이미 있던 상단바 음성검색(startVoiceSearch)을 그대로 재사용 -
            // 인식 결과는 voiceSearchLauncher -> performInPlaceSearch -> pickEntry() 순으로
            // 흘러가는데, pickEntry()가 이미 pendingWaypointAddition 플래그를 보고 "경유지
            // 추가"인지 "목적지 변경"인지 알아서 구분하므로 별도 처리 없이도 맞게 동작함. #문제시 원복
            .setNeutralButton("음성으로 검색") { _, _ -> startVoiceSearch() }
            .setNegativeButton("취소", null)
            .show()
    }

    // v1.7: 검색결과 목록을 다크 테마 다이얼로그로 보여주고 사용자가 직접 고르게 함. #문제시 원복
    // v12.9: MapActivity와 동일 - "· N분" 부분을 SpannableString으로 색을 다르게
    // 입힐 수 있도록 String -> CharSequence로 확장(재억 요청). #문제시 원복
    private fun darkTextAdapter(items: List<CharSequence>): android.widget.ArrayAdapter<CharSequence> {
        return object : android.widget.ArrayAdapter<CharSequence>(
            this, android.R.layout.simple_list_item_1, android.R.id.text1, items
        ) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val tv = view.findViewById<android.widget.TextView>(android.R.id.text1)
                tv.setTextColor(android.graphics.Color.WHITE)
                tv.setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                tv.setPadding(24, 20, 24, 20)
                return view
            }
        }
    }

    // v13.2-2: MapActivity와 동일 - 즐겨찾기/집/회사 등록된 칸을 눌렀을 때도 검색 결과와
    // 동일하게 "추천/고속도로우선/무료도로우선" 경로 선택 팝업이 뜨도록 함(재억 지적). #문제시 원복
    // v13.6: MapActivity와 동일 - 무료도로 우선이 추천 경로랑 거리가 똑같으면 톨게이트가
    // 아예 없는 구간으로 보고 안 물어보고 바로 감(재억 요청). #문제시 원복
    private fun showRoutePriorityDialog(picked: HistoryEntry, saveToSlot: String? = null) {
        // v: (2026-09-05) 경유지 추가 모드면 이 선택창을 띄우지 않고 바로
        // addWaypointToActiveGuidance로 넘김 - 그쪽이 자체적으로 경로 방식을 물어보므로
        // 여기서도 물으면 두 번 묻게 됨. #문제시 원복
        if (pendingWaypointAddition && saveToSlot == null) {
            pendingWaypointAddition = false
            addWaypointToActiveGuidance(picked)
            return
        }
        // 인터넷이 없고 폰에 오프라인 도로망이 있으면 카카오 서버로는 길을 못 받으니, 폰 안에서 길을 계산하는 안내 화면으로 넘긴다.
        // 카카오 화면 그대로 쓰도록, 폰 안에서 만든 길을 카카오 SDK에 넣는 방식(KakaoRouteSynth)을 먼저 쓴다. 이 분기는 꺼 둠.
        if (false && saveToSlot == null && com.tmap.nda.naver.OfflineRouter.shouldUse(this)) {
            NavLogger.d(this, "[오프라인길찾기] 카카오 화면에서 인터넷 없음 - 오프라인 안내 화면으로 넘김: ${picked.name}")
            Toast.makeText(this, "인터넷이 없어서 폰 안에서 길을 찾아요(오프라인)", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, NaverNaviActivity::class.java).apply {
                putExtra("dest_name", picked.name)
                putExtra("dest_lat", picked.lat)
                putExtra("dest_lon", picked.lon)
            })
            finish()
            return
        }
        // v14.2: MapActivity와 동일 - 배경 계산 그만두기(재억 아이디어). #문제시 원복
        etaQueueGeneration++
        // v19.3.72: 신규기능(재억 요청 2026-09-18) - 팝업에서 방식을 고르기 전에, 지금
        // 고른 목적지가 실제로 지도 어디인지 먼저 핀으로 보여줌. saveToSlot으로 "이동방식만
        // 저장"하러 들어온 경우는 실제로 그 목적지로 가는 게 아니라서 핀을 찍지 않음. #문제시 원복
        if (saveToSlot == null) {
            showDestinationPinOnMap(picked.lat, picked.lon)
        }
        val optionLabels = RouteChoiceOptions.labels
        val optionPriorities = RouteChoiceOptions.priorities
        val optionAvoidOptions = RouteChoiceOptions.avoidOptions

        // v: 재억 요청(2026-08-22) - 티맵 화면(MapActivity)에만 있던 "저장된 방식 삭제"
        // 메뉴를 카카오 화면에도 이식. #문제시 원복
        val CLEAR_OPTION_INDEX = RouteChoiceOptions.count

        fun goDirectly(index: Int) {
            if (index == CLEAR_OPTION_INDEX && saveToSlot != null) {
                QuickSlotStore.clearRoutePreference(this, saveToSlot)
                Toast.makeText(this, "${picked.name}의 저장된 이동방식을 지웠어요.", Toast.LENGTH_SHORT).show()
                return
            }
            if (saveToSlot != null) {
                // v13.10: MapActivity와 동일 - "이동방식 저장" 메뉴로 들어왔을 때도 옵션을
                // 고르면 저장과 동시에 무조건 경로 변경까지 실행해버렸음(재억 지적). 저장
                // 전용으로 들어온 경우엔 저장만 하고 지금 안내 중인 경로는 그대로 둠. #문제시 원복
                QuickSlotStore.updateRoutePreference(this, saveToSlot, optionPriorities[index].name, optionAvoidOptions[index])
                Toast.makeText(this, "${picked.name}의 이동방식을 \"${optionLabels[index]}\"로 저장했어요.", Toast.LENGTH_SHORT).show()
                return
            }
            applyRouteOption(optionPriorities[index], optionAvoidOptions[index])
            KakaoRouteDataRepository.reset()
            resolveCurrentPositionThenRequestRoute(picked.name, picked.lat, picked.lon, finishOnFailure = false)
        }

        // v19.3.72: showRouteChoicePanel이 전체 경로를 보여주려면 출발점 좌표가 필요해서,
        // 원래 뒤쪽에 있던 이 계산을 goDirectly 정의 뒤 · showPickerWithResults 정의
        // 앞으로 끌어올림(코틀린은 지역함수가 자기보다 뒤에 선언된 지역변수를 못 씀). #문제시 원복
        val (curLat, curLon) = resolveCurrentWgs84LatLonForSearch()
        if (curLat == null || curLon == null) {
            clearDestinationPin()
            goDirectly(0)
            return
        }

        // v19.3.72: 신규기능(재억 요청 2026-09-18) - "목적지 고르면 지도+경로선택이 한
        // 화면에 같이 보여야 하는 거 아니냐"는 요청으로, 실제로 그 목적지로 안내를 시작하는
        // 경우(saveToSlot == null)는 목록형 AlertDialog 대신 지도 위에 뜨는 반투명 카드형
        // 패널로 대체함. v19.3.72(2차): 처음엔 3초 계산을 기다렸다가 한 번에 그렸는데,
        // 거리가 먼 목적지(평택-대구 등, 재억 실기기 제보)는 3초 안에 계산이 다 안 끝나서
        // "계산 실패"로 굳어버리는 문제가 있었음 - 이제 계산을 기다리지 않고 핀 찍자마자
        // 바로 패널부터 띄우고, 옵션별 계산 결과가 하나씩 도착할 때마다 그 값으로 다시
        // 그려서(refresh) 자연스럽게 채워지게 함. "이동방식 저장" 전용 메뉴(saveToSlot != null,
        // 실제로 안 감)는 굳이 지도가 필요없어서 기존 목록 팝업을 그대로 둠. #문제시 원복
        if (saveToSlot == null) {
            val minutesArr = arrayOfNulls<Int>(RouteChoiceOptions.count)
            val costArr = arrayOfNulls<Int>(RouteChoiceOptions.count)
            val routesArr = arrayOfNulls<Any>(RouteChoiceOptions.count)
            val refresh = showRouteChoicePanel(picked, optionLabels, minutesArr, costArr, routesArr, curLat, curLon, ::goDirectly)
            KakaoSdkState.computeEtaForOptions(
                this, curLat, curLon, picked.lat, picked.lon,
                options = optionPriorities.zip(optionAvoidOptions)
            ) { index, minutes, _, tollCostWon, route ->
                runOnUiThread {
                    minutesArr[index] = minutes ?: -1
                    costArr[index] = tollCostWon
                    routesArr[index] = route
                    refresh()
                }
            }
            return
        }

        fun showPickerWithResults(minutesArr: Array<Int?>, costArr: Array<Int?> = arrayOfNulls(RouteChoiceOptions.count)) {
            val labels = optionLabels.mapIndexed { i, label ->
                // v: 신규기능(예상 통행료 표시, 재억 요청 2026-09-15) - 통행료 값을 못 구했으면
                // (SDK가 안 주거나 무료도로라 0원인 경우 포함) 그냥 시간만 보여주고 생략. #문제시 원복
                val etaLine = SearchRanking.formatEtaMinutes(minutesArr[i]) ?: "계산 실패"
                val costLine = costArr.getOrNull(i)?.takeIf { it > 0 }?.let { " · 통행료 %,d원".format(it) } ?: ""
                "$label\n$etaLine$costLine"
            }.toMutableList()
            // v: 재억 요청(2026-08-22) - MapActivity와 동일 - "경로 방식 변경" 메뉴로
            // 들어왔을 때만 맨 아래에 "저장된 방식 삭제" 추가. #문제시 원복
            labels.add("저장된 방식 삭제")
            val listView = android.widget.ListView(this)
            val adapter = darkTextAdapter(ArrayList<CharSequence>(labels))
            listView.adapter = adapter
            val routeDialog = android.app.AlertDialog.Builder(this, R.style.RoundedDialogTheme)
                .setTitle("${picked.name}\n어떻게 갈까요?")
                .setView(listView)
                .setNegativeButton("취소", null)
                .create()
            listView.setOnItemClickListener { _, _, position, _ ->
                routeDialog.dismiss()
                goDirectly(position)
            }
            routeDialog.show()
            routeDialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_212121_rounded)
        }

        val minutesArr = arrayOfNulls<Int>(RouteChoiceOptions.count)
        val distArr = arrayOfNulls<Int>(RouteChoiceOptions.count)
        val costArr = arrayOfNulls<Int>(RouteChoiceOptions.count)
        var receivedCount = 0
        // v: 재억 제보(2026-08-31, 실기기로 확인 - "길안내 중 경유지 추가할 때 추천/고속/
        // 무료 목록이 안 뜨고 취소 버튼만 덩그러니 있다") - 이 선택창은 3개 옵션의 예상
        // 시간 계산이 전부(receivedCount==3) 끝나야만 목록을 채워 보여주는 구조였음.
        // 이미 안내 중인 상태에서 경유지를 추가할 땐 이 계산이 실패하거나 3개를 다 못
        // 채우는 경우가 있어서, showPickerWithResults가 아예 호출되지 않고 제목/취소만
        // 있는 빈 껍데기가 떴던 것. 재억님 지적대로 "A는 고속, 경유지 B는 무료도로"처럼
        // 경유지마다 이동방식을 새로 고를 수 있어야 의미가 있으므로, 계산이 실패하거나
        // 3초 안에 안 끝나도 목록은 무조건 뜨도록 안전장치 추가(예상 시간만 "계산 실패"로
        // 표시되고 선택 자체는 정상 동작). #문제시 원복
        var pickerShown = false
        fun showPickerOnce() {
            if (pickerShown) return
            pickerShown = true
            showPickerWithResults(minutesArr, costArr)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (!pickerShown) {
                NavLogger.d(this, "[경로선택] ETA 계산이 3초 안에 안 끝나 목록을 먼저 표시(받은개수=$receivedCount)")
                showPickerOnce()
            }
        }, 3000L)
        // v13.6: MapActivity와 동일 - "출발-도착 연결"을 한 번만 하고 그 위에서 3개
        // 우선순위만 각각 계산(재억 지적 - 계산 느림). #문제시 원복
        KakaoSdkState.computeEtaForOptions(
            this, curLat, curLon, picked.lat, picked.lon,
            options = optionPriorities.zip(optionAvoidOptions)
        ) { index, minutes, distanceMeters, tollCostWon, _ ->
            runOnUiThread {
                minutesArr[index] = minutes
                distArr[index] = distanceMeters
                costArr[index] = tollCostWon
                receivedCount++
                if (receivedCount == RouteChoiceOptions.count) {
                    showPickerOnce()
                }
            }
        }
    }

    // v12.9: MapActivity와 동일 - "· N분"(소요시간) 부분만 파란색으로 강조. #문제시 원복
    private fun highlightEta(label: String, etaText: String?): CharSequence {
        if (etaText.isNullOrBlank()) return label
        val marker = " · $etaText"
        val start = label.lastIndexOf(marker)
        if (start < 0) return label
        val spannable = android.text.SpannableString(label)
        spannable.setSpan(
            android.text.style.ForegroundColorSpan(android.graphics.Color.parseColor("#FFD54F")),
            start + 3, start + marker.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return spannable
    }

    // v4.0: 상단바 이벤트(카메라/구간단속/방지턱) 표시 - 설정에서 끄면 안 보이게 함
    // (사용자 지적 5·6번, 티맵과 동일). #문제시 원복
    private fun updateTopBarEventDisplay(typeName: String?, distText: String?, iconRes: Int? = null) {
        val enabled = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
            .getBoolean("topbar_event_enabled", true)
        if (!enabled || typeName == null) {
            topBarCameraActive = false
            refreshTopBarIncident()
            return
        }
        topBarCameraActive = true
        topBarCameraText = "$typeName $distText"
        binding.tvTopBarEvent?.visibility = View.VISIBLE
        if (iconRes != null) {
            binding.ivTopBarEvent?.setImageResource(iconRes)
            binding.ivTopBarEvent?.visibility = View.VISIBLE
        } else {
            binding.ivTopBarEvent?.visibility = View.GONE
        }
        refreshTopBarIncident()
    }

    // "돌발상황 상단바에 표시"를 켠 경우에만, 상단바 맨 오른쪽 이벤트 자리에 돌발상황("2.4km 앞 사고발생!")을 보여준다.
    // 카메라·어린이보호구역 같은 이벤트가 같이 있으면 그 문구 뒤에 이어 붙여 한 줄로 같이 띄운다. #문제시 원복
    private var topBarCameraActive = false
    private var topBarCameraText = ""
    private fun refreshTopBarIncident() {
        val prefs = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean("topbar_event_enabled", true)
        val incident = if (enabled && IncidentRepository.isTopBar(this) && AccidentAlertRepository.incidentVisible)
            AccidentAlertRepository.incidentTitle else null
        if (topBarCameraActive) {
            binding.tvTopBarEvent?.text = if (incident != null) "$topBarCameraText · $incident" else topBarCameraText
            return
        }
        binding.ivTopBarEvent?.visibility = View.GONE
        if (incident != null) {
            binding.tvTopBarEvent?.text = incident
            binding.tvTopBarEvent?.visibility = View.VISIBLE
        } else {
            binding.tvTopBarEvent?.visibility = View.GONE
        }
    }

    // v9.5: 검색 결과 거리순 정렬용 현재 위치(WGS84 위도/경도) 조회.
    // resolveCurrentPositionThenRequestRoute()와 동일한 우선순위(KNSDK GPS →
    // 시스템 LocationManager)로 재사용하되, KNSDK GPS는 KATEC 좌표라 역변환
    // 함수가 없어 검색용으론 LocationManager 값만 사용. #문제시 원복
    private fun resolveCurrentWgs84LatLonForSearch(): Pair<Double?, Double?> {
        return try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            val loc = lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
            if (loc != null) Pair(loc.latitude, loc.longitude) else Pair(null, null)
        } catch (e: SecurityException) {
            NavLogger.e(this, "위치 권한 없음(검색 거리순 정렬용): ${e.message}")
            Pair(null, null)
        }
    }

    private fun performInPlaceSearch(query: String, page: Int = 1, accumulatedDocuments: MutableList<JSONObject> = mutableListOf()) {
        if (page == 1) {
            val (aLat, aLon) = resolveCurrentWgs84LatLonForSearch()
            offlineAddrHits = com.tmap.nda.naver.OfflinePlaceSearch.addressHits(this, query, aLat, aLon)
            // 1순위: 폰 안 자료(행안부 주소 + 장소 목록), 2순위: 온라인(티맵) 검색. 결과 목록에 폰 안 것이 위로, 티맵 것이 뒤로 합쳐진다.
            // 폰 안에서 찾았으면 그 결과만 보여주고 티맵은 부르지 않는다. 못 찾았을 때만 티맵이 백업으로 나선다.
            val local = com.tmap.nda.naver.OfflinePlaceSearch.localFirst(this, query, aLat, aLon)
            if (local != null) {
                if (com.tmap.nda.naver.OfflinePlaceSearch.hasExact(query, local)) {
                    offlineAddrHits = emptyList()
                    NavLogger.d(this, "[검색] 폰 안에 이름이 똑같은 곳 있음 - 티맵 검색 생략: $query")
                    showInPlaceSearchResultsDialog(local)
                    return
                }
                // 비슷한 것만 있으면 폰 안 결과를 위에 두고, 티맵 결과도 뒤에 붙인다.
                offlineAddrHits = local
                NavLogger.d(this, "[검색] 폰 안에 비슷한 곳 ${local.size}건만 있음 - 티맵도 같이 검색: $query")
            }
        }
        // 인터넷이 없고 폰에 장소 목록이 있으면 서버 대신 폰 안의 목록에서 찾는다.
        if (page == 1 && com.tmap.nda.naver.OfflineRouter.shouldUse(this) && com.tmap.nda.naver.OfflinePlaceSearch.available(this)) {
            val (offLat, offLon) = resolveCurrentWgs84LatLonForSearch()
            val offHits = com.tmap.nda.naver.OfflinePlaceSearch.search(this, query, offLat, offLon)
            if (offHits.isEmpty()) {
                Toast.makeText(this, "오프라인 목록에 '$query'이(가) 없어요", Toast.LENGTH_LONG).show()
            } else {
                showInPlaceSearchResultsDialog(offHits)
            }
            return
        }
        val restKey = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
            .getString("kakao_rest_api_key", "") ?: ""
        if (restKey.isBlank()) {
            Toast.makeText(this, "카카오 REST API 키가 없어 - 티맵 화면에서 검색을 한 번 먼저 설정해줘.", Toast.LENGTH_LONG).show()
            return
        }
        if (page == 1) {
            Toast.makeText(this, "검색 중: $query", Toast.LENGTH_SHORT).show()
        }
        // v9.5: 재억 요청 - MapActivity(Tmap화면)와 동일한 이유로 현재 위치 기준
        // 거리순 정렬 추가. 위치를 못 구하면 좌표 없이 기존처럼 검색. #문제시 원복
        // v9.9: radius=20000이 검색 "범위"까지 20km로 제한해버려서 먼 지역이
        // 아예 검색 결과에서 빠지는 문제 발견. radius 제거하여 전국 대상으로 검색.
        // v9.9-2: sort=distance만 쓰면 이름 일치 여부와 무관하게 가까운 순으로만 나열돼서
        // 정작 검색한 이름의 장소가 목록 아래로 밀리는 문제(재억 지적) - sort=accuracy로
        // 바꾸고, 이름 일치+거리 기반 재정렬은 아래에서 처리.
        val (curLat, curLon) = resolveCurrentWgs84LatLonForSearch()

        // v10.9-4: MapActivity와 동일 - "편의점", "주유소"처럼 종류로 찾는 검색은 카카오
        // 종류 전용 검색으로 대체(재억 요청). #문제시 원복
        if (page == 1) {
            val categoryCode = SearchRanking.categoryGroupCodeFor(query)
            if (categoryCode != null && curLat != null && curLon != null) {
                performInPlaceCategorySearch(categoryCode, restKey, curLat, curLon)
                return
            }
        }

        val locationParams = if (curLat != null && curLon != null) {
            "&x=$curLon&y=$curLat"
        } else {
            ""
        }
        val url = "https://dapi.kakao.com/v2/local/search/keyword.json?query=" +
            java.net.URLEncoder.encode(query, "UTF-8") + locationParams + "&page=$page"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "KakaoAK $restKey")
            .build()
        searchHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                NavLogger.e(this@KakaoNaviActivity, "인라인 재검색 실패: ${e.message}")
                // 티맵 검색이 안 되면(인터넷이 약하거나 끊김) 폰 안의 장소 목록으로 대신 찾는다.
                val offFallback = if (com.tmap.nda.naver.OfflinePlaceSearch.available(this@KakaoNaviActivity)) {
                    val (fLat, fLon) = resolveCurrentWgs84LatLonForSearch()
                    com.tmap.nda.naver.OfflinePlaceSearch.search(this@KakaoNaviActivity, query, fLat, fLon)
                } else emptyList()
                runOnUiThread {
                    if (offFallback.isNotEmpty()) {
                        Toast.makeText(this@KakaoNaviActivity, "검색이 안 돼서 폰 안의 목록으로 찾았어요", Toast.LENGTH_SHORT).show()
                        showInPlaceSearchResultsDialog(offFallback)
                    } else {
                        Toast.makeText(this@KakaoNaviActivity, "검색 실패: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                response.use {
                    if (!it.isSuccessful) {
                        runOnUiThread { Toast.makeText(this@KakaoNaviActivity, "검색 실패(${it.code})", Toast.LENGTH_SHORT).show() }
                        return@use
                    }
                    val json = JSONObject(it.body?.string() ?: "{}")
                    val documents = json.optJSONArray("documents")
                    if ((documents == null || documents.length() == 0) && accumulatedDocuments.isEmpty()) {
                        NavLogger.d(this@KakaoNaviActivity, "카카오 키워드검색 결과 없음, 주소검색으로 재시도: query=$query")
                        performAddressSearchFallback(query, restKey)
                        return@use
                    }

                    // v10.9-4: MapActivity와 동일 - 카카오가 한 번에 최대 15건만 주는데,
                    // 원하는 곳이 16번째 이후 순위면 후보에도 못 들어오던 문제(재억 지적) -
                    // 더 있으면 최대 4쪽(최대 60건)까지 자동으로 더 받아와서 합침. #문제시 원복
                    if (documents != null) {
                        for (i in 0 until documents.length()) {
                            accumulatedDocuments.add(documents.getJSONObject(i))
                        }
                    }
                    val meta = json.optJSONObject("meta")
                    val isEnd = meta?.optBoolean("is_end", true) ?: true
                    if (!isEnd && page < 4) {
                        performInPlaceSearch(query, page + 1, accumulatedDocuments)
                        return@use
                    }
                    // v2.5: 이력은 검색 시도가 아니라 실제로 고른 결과에만 저장(아래 클릭 시). #문제시 원복
                    // v1.8: "성심당 검색하면 성심당 본점/대전역점/케익부띠끄/롯데백화점점 처럼
                    // 여러 지점이 나와야 하는데 documents[0]으로 바로 안내가 시작됨" 지적(3번) -
                    // 결과 목록을 다이얼로그로 보여주고 사용자가 직접 골라서 시작하도록 변경. #문제시 원복
                    // v10.9-4: MapActivity와 동일 - 정렬 규칙은 SearchRanking.kt로 모아서
                    // 공통으로 씀(완전일치/부속시설류/순서만지키며포함/그외 4단계 + DT 우선).
                    // #문제시 원복
                    val rawHits = accumulatedDocuments.map { d ->
                        val placeName = d.optString("place_name", query)
                        val distance = d.optString("distance").toDoubleOrNull() ?: Double.MAX_VALUE
                        Pair(
                            HistoryEntry(
                                placeName,
                                d.optString("road_address_name", d.optString("address_name", "")),
                                d.optDouble("y"),
                                d.optDouble("x"),
                                d.optString("distance").toDoubleOrNull()
                            ),
                            SearchRanking.rankKey(query, placeName, distance)
                        )
                    }
                    val hits = rawHits
                        .sortedWith(compareBy { it.second })
                        .map { it.first }
                        .take(50)
                    NavLogger.d(this@KakaoNaviActivity, "인라인 재검색 결과 ${hits.size}건: query=$query")
                    runOnUiThread { showInPlaceSearchResultsDialog(hits) }
                }
            }
        })
    }

    // v10.9-4: MapActivity와 동일 - 카카오 종류 전용 검색. 이미 sort=distance로 가까운
    // 순 정렬돼서 오므로 재정렬 없이 그대로 보여줌. #문제시 원복
    private fun performInPlaceCategorySearch(categoryCode: String, restKey: String, lat: Double, lon: Double) {
        val url = "https://dapi.kakao.com/v2/local/search/category.json?category_group_code=$categoryCode" +
            "&x=$lon&y=$lat&radius=20000&sort=distance"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "KakaoAK $restKey")
            .build()
        searchHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                NavLogger.e(this@KakaoNaviActivity, "카카오 종류검색 요청 실패: ${e.message}")
                runOnUiThread { Toast.makeText(this@KakaoNaviActivity, "검색 실패: ${e.message}", Toast.LENGTH_SHORT).show() }
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                response.use {
                    if (!it.isSuccessful) {
                        runOnUiThread { Toast.makeText(this@KakaoNaviActivity, "검색 실패(${it.code})", Toast.LENGTH_SHORT).show() }
                        return@use
                    }
                    val json = JSONObject(it.body?.string() ?: "{}")
                    val documents = json.optJSONArray("documents")
                    if (documents == null || documents.length() == 0) {
                        runOnUiThread { if (offlineAddrHits.isNotEmpty()) showInPlaceSearchResultsDialog(offlineAddrHits) else Toast.makeText(this@KakaoNaviActivity, "검색 결과 없음", Toast.LENGTH_SHORT).show() }
                        return@use
                    }
                    val hits = (0 until documents.length()).map { idx ->
                        val d = documents.getJSONObject(idx)
                        HistoryEntry(
                            d.optString("place_name", "이름 없음"),
                            d.optString("road_address_name", d.optString("address_name", "")),
                            d.optDouble("y"),
                            d.optDouble("x"),
                            d.optString("distance").toDoubleOrNull()
                        )
                    }
                    NavLogger.d(this@KakaoNaviActivity, "카카오 종류검색 결과 ${hits.size}건: category=$categoryCode")
                    runOnUiThread { showInPlaceSearchResultsDialog(hits) }
                }
            }
        })
    }

    // v7.8: Tmap 화면(MapActivity)과 동일한 이유·로직 - 키워드검색이 지번(번지) 주소를
    // 잘 못 찾는 문제 대응. 결과 0건이면 주소 전용 API로 재시도. #문제시 원복
    private fun performAddressSearchFallback(query: String, restKey: String) {
        val url = "https://dapi.kakao.com/v2/local/search/address.json?query=" +
            java.net.URLEncoder.encode(query, "UTF-8")
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "KakaoAK $restKey")
            .build()

        searchHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                NavLogger.e(this@KakaoNaviActivity, "카카오 주소검색 요청 실패: ${e.message}")
                runOnUiThread { if (offlineAddrHits.isNotEmpty()) showInPlaceSearchResultsDialog(offlineAddrHits) else Toast.makeText(this@KakaoNaviActivity, "검색 결과 없음: $query", Toast.LENGTH_SHORT).show() }
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                response.use {
                    if (!it.isSuccessful) {
                        NavLogger.e(this@KakaoNaviActivity, "카카오 주소검색 실패 code=${it.code}")
                        runOnUiThread { if (offlineAddrHits.isNotEmpty()) showInPlaceSearchResultsDialog(offlineAddrHits) else Toast.makeText(this@KakaoNaviActivity, "검색 결과 없음: $query", Toast.LENGTH_SHORT).show() }
                        return@use
                    }
                    val json = JSONObject(it.body?.string() ?: "{}")
                    val documents = json.optJSONArray("documents")
                    if (documents == null || documents.length() == 0) {
                        NavLogger.d(this@KakaoNaviActivity, "카카오 주소검색도 결과 없음: query=$query")
                        runOnUiThread { if (offlineAddrHits.isNotEmpty()) showInPlaceSearchResultsDialog(offlineAddrHits) else Toast.makeText(this@KakaoNaviActivity, "검색 결과 없음: $query", Toast.LENGTH_SHORT).show() }
                        return@use
                    }
                    val hits = (0 until documents.length()).map { idx ->
                        val d = documents.getJSONObject(idx)
                        val roadAddr = d.optJSONObject("road_address")
                        HistoryEntry(
                            d.optString("address_name", query),
                            roadAddr?.optString("address_name").orEmpty(),
                            d.optDouble("y"),
                            d.optDouble("x")
                        )
                    }
                    NavLogger.d(this@KakaoNaviActivity, "카카오 주소검색 결과 ${hits.size}건: query=$query")
                    runOnUiThread { showInPlaceSearchResultsDialog(hits) }
                }
            }
        })
    }

    // v11.2: MapActivity와 동일 - 10개씩 페이지로 끊어서 보여주고 "이전/다음/취소" 버튼으로
    // 넘기도록 함(재억 요청). #문제시 원복
    // 온라인 검색 결과에 폰 안 도로명주소 결과를 보탠다(번지 주소가 온라인에서 안 나오는 문제 보완).
    private var offlineAddrHits: List<HistoryEntry> = emptyList()

    private fun showInPlaceSearchResultsDialog(onlineHits: List<HistoryEntry>) {
        val hits = com.tmap.nda.naver.OfflinePlaceSearch.mergeAddress(offlineAddrHits, onlineHits)
        val pageSize = 10
        var currentPage = 0
        val lastPage = (hits.size - 1) / pageSize

        val listView = android.widget.ListView(this@KakaoNaviActivity)
        listView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        listView.divider = android.graphics.drawable.ColorDrawable(android.graphics.Color.parseColor("#333333"))
        listView.dividerHeight = 1

        // v19.3.79: 재억 요청 - 검색결과 목록도 카드 형식으로. 이전/다음은 눌러도 안 닫힘. #문제시 원복
        val pickDialog = PopupCard.CardDialog(this@KakaoNaviActivity, binding.root as ViewGroup).apply {
            setContent(listView)
            setButton(PopupCard.CardDialog.BUTTON_NEGATIVE, "취소")
            setButton(PopupCard.CardDialog.BUTTON_NEUTRAL, "이전", autoClose = false)
            setButton(PopupCard.CardDialog.BUTTON_POSITIVE, "다음", autoClose = false)
        }

        fun pickEntry(picked: HistoryEntry) {
            pickDialog.dismiss()
            // v: 재억 요청(2026-08-22) - 경유지 추가 모드였으면 목적지를 갈아끼우지 않고
            // 경유지로만 추가. 다른 분기(즐겨찾기 등록 등)보다 먼저 체크. #문제시 원복
            if (pendingWaypointAddition) {
                pendingWaypointAddition = false
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
                binding.etDestination?.apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    clearFocus()
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setText("")
                }
                addWaypointToActiveGuidance(picked)
                return
            }
            // v11.3: MapActivity와 동일 - 집/회사/즐겨찾기 칸 등록 목적이었으면 저장만 하고
            // 안내는 시작하지 않음(재억 지적 - 등록할 땐 안내까지 필요 없음). #문제시 원복
            val registeringSlot = pendingQuickSlotRegistration
            if (registeringSlot != null) {
                QuickSlotStore.save(this@KakaoNaviActivity, registeringSlot, picked)
                pendingQuickSlotRegistration = null
                Toast.makeText(this@KakaoNaviActivity, "'${picked.name}' 등록 완료", Toast.LENGTH_SHORT).show()
                binding.etDestination?.apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    clearFocus()
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setText("")
                }
                return
            }
            // v4.13: 카카오 화면 인라인 검색도 티맵 화면과 같은 커서 잔류
            // 문제가 있었음(사용자 8번) - 동일한 방식으로 포커스 강제 정리. #문제시 원복
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
            binding.etDestination?.apply {
                isFocusable = false
                isFocusableInTouchMode = false
                clearFocus()
                isFocusable = true
                isFocusableInTouchMode = true
                setText("")
            }
            SearchHistoryStore.save(this@KakaoNaviActivity, picked)
            renderRecentDestinationsPanel()
            // v: 재억 지적(2026-08-28) - "추천/고속도로/무료도로 고르는 팝업이 왜 안 뜨고
            // 바로 추천 경로로 안내가 시작되냐" - 티맵 화면(MapActivity)에서 검색했을 땐
            // showRoutePriorityDialog를 거치는데, 길안내 화면(KakaoNaviActivity)에서 직접
            // 검색했을 땐(주행 중 목적지 변경 등) 이 팝업 함수 자체는 있으면서도 정작
            // 여기서 안 부르고 곧바로 경로 요청을 해버리고 있었음. MapActivity와 동일하게
            // 팝업을 거치도록 수정. #문제시 원복
            showRoutePriorityDialog(picked)
        }

        fun renderPage() {
            val start = currentPage * pageSize
            val end = minOf(start + pageSize, hits.size)
            val pageHits = hits.subList(start, end)
            // v11.1: MapActivity와 동일 - 검색 결과 각 항목 옆에 거리도 같이 보여줌(재억 요청).
            // v12.7: MapActivity와 동일 - 거리 옆에 소요시간도 같이 표시(재억 요청).
            // 지금 페이지에 보이는 것만 계산. #문제시 원복
            fun buildLabel(h: HistoryEntry, etaText: String?): String {
                val distanceText = SearchRanking.formatDistance(h.distanceMeters)
                val distanceAndEta = listOfNotNull(distanceText, etaText).joinToString(" · ")
                val nameWithExtra = if (distanceAndEta.isNotEmpty()) "${h.name} · $distanceAndEta" else h.name
                return if (h.addr.isNotBlank()) "$nameWithExtra\n${h.addr}" else nameWithExtra
            }
            val currentLabels: MutableList<CharSequence> = pageHits.map { buildLabel(it, "검색 중") as CharSequence }.toMutableList()
            // v12.8: MapActivity와 동일 - ArrayAdapter가 원본 리스트를 그대로 참조해서
            // adapter.clear()가 currentLabels까지 같이 비워버려 크래시나던 문제(재억
            // 지적). 복사본(toList())을 넘겨서 분리. #문제시 원복
            // v13.0-2: MapActivity와 동일 - .toList()가 0/1개일 때 수정불가 리스트를
            // 돌려줘서 크래시나던 문제(재억 지적). ArrayList(...)로 감싸서 방지. #문제시 원복
            val adapter = darkTextAdapter(ArrayList(currentLabels))
            listView.adapter = adapter
            listView.setOnItemClickListener { _, _, position, _ -> pickEntry(pageHits[position]) }
            // v: 재억 요청(2026-08-22) - 검색 결과에서도 길게 누르면 목적지를 갈아끼우지
            // 않고 바로 경유지로 추가. pendingWaypointAddition 모드로 들어와 있었으면
            // (이미 경유지 검색 중이었으면) 짧게 눌러도 되니 굳이 롱프레스 안내 불필요. #문제시 원복
            listView.setOnItemLongClickListener { _, _, position, _ ->
                val target = pageHits[position]
                pickDialog.dismiss()
                addWaypointToActiveGuidance(target)
                true
            }
            pickDialog.setTitle("검색 결과 ${hits.size}건 (${start + 1}-$end) - 탭:목적지 선택 / 길게누르기:경유지 추가")
            pickDialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.isEnabled = currentPage > 0
            pickDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = currentPage < lastPage

            val (curLat, curLon) = resolveCurrentWgs84LatLonForSearch()
            if (curLat != null && curLon != null) {
                // v14.1: MapActivity와 동일 - 검색 결과 목록도 즐겨찾기/이력과 같은
                // 문제였음(재억 지적, 로그로 재확인). 동시 최대 2개까지만 요청. #문제시 원복
                val etaPendingQueue = ArrayDeque<Int>()
                var etaActiveCount = 0
                val etaMaxConcurrent = 2
                val etaMyGeneration = etaQueueGeneration
                fun etaPump() {
                    while (etaQueueGeneration == etaMyGeneration && etaActiveCount < etaMaxConcurrent && etaPendingQueue.isNotEmpty()) {
                        val index = etaPendingQueue.removeFirst()
                        val h = pageHits.getOrNull(index) ?: continue
                        etaActiveCount++
                        var settled = false
                        val timeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
                        val timeoutRunnable = Runnable {
                            if (!settled) {
                                settled = true
                                NavLogger.e(this@KakaoNaviActivity, "[검색결과소요시간] 8초 타임아웃 - 포기하고 다음으로: ${h.name}")
                                etaActiveCount--
                                runOnUiThread {
                                    currentLabels[index] = buildLabel(h, null)
                                    adapter.clear()
                                    adapter.addAll(currentLabels)
                                    adapter.notifyDataSetChanged()
                                }
                                etaPump()
                            }
                        }
                        timeoutHandler.postDelayed(timeoutRunnable, 8000L)
                        KakaoSdkState.computeEta(this@KakaoNaviActivity, curLat, curLon, h.lat, h.lon) { minutes, _ ->
                            if (settled) return@computeEta
                            settled = true
                            timeoutHandler.removeCallbacks(timeoutRunnable)
                            val etaFormatted = SearchRanking.formatEtaMinutes(minutes)
                            etaActiveCount--
                            runOnUiThread {
                                currentLabels[index] = highlightEta(buildLabel(h, etaFormatted), etaFormatted)
                                adapter.clear()
                                adapter.addAll(currentLabels)
                                adapter.notifyDataSetChanged()
                            }
                            etaPump()
                        }
                    }
                }
                pageHits.indices.forEach { etaPendingQueue.addLast(it) }
                etaPump()
            } else {
                pageHits.forEachIndexed { index, h ->
                    currentLabels[index] = buildLabel(h, null)
                }
                adapter.clear()
                adapter.addAll(currentLabels)
                adapter.notifyDataSetChanged()
            }
        }

        pickDialog.show()
        pickDialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (currentPage > 0) {
                currentPage--
                renderPage()
            }
        }
        pickDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (currentPage < lastPage) {
                currentPage++
                renderPage()
            }
        }
        renderPage()
    }

    // v12.9: 안내 이어가기 - 정상 도착(SDK가 스스로 안내종료를 알려줄 때)일 때만
    // 저장된 이어가기 목적지를 지움. 사용자가 "안내종료" 버튼으로 중간에 끈 경우는
    // 계속 남겨둬서 다음에 앱 열 때 "이어서 안내할까요?" 물어볼 수 있게 함(재억 요청). #문제시 원복
    // v12.9-2: 재억 지적 - "안내종료" 버튼으로 끈 것도 명백히 "그만 가겠다"는 의사라서,
    // 정상 도착이든 수동 종료든 상관없이 finishGuidance()가 불리는 모든 경우에 이어가기
    // 저장값을 지움. 앱이 강제종료/업데이트로 finishGuidance()를 거치지 않고 죽는
    // 경우에만 저장값이 남아서 다음에 "이어서 안내할까요?"가 뜸(이게 진짜 의도한
    // 시나리오). #문제시 원복
    // v14.4: 재억 요청 - 재안내(경로 변경) 시 3초간 문구를 보여줬다 자동으로 감춤.
    // 배너를 여러 번 빠르게 다시 띄우면(연속 재안내) 먼저 걸어둔 숨김 타이머가
    // 나중 타이머보다 먼저 실행돼 배너가 일찍 꺼져버릴 수 있어서, 이전 타이머는
    // 취소하고 새로 하나만 건다. #문제시 원복
    private var rerouteBannerHideRunnable: Runnable? = null
    private fun showRerouteBanner() {
        val banner = findViewById<android.widget.TextView?>(
            resources.getIdentifier("tvRerouteBanner", "id", packageName)
        ) ?: return
        runOnUiThread {
            rerouteBannerHideRunnable?.let { banner.removeCallbacks(it) }
            banner.visibility = View.VISIBLE
            val hideRunnable = Runnable { banner.visibility = View.GONE }
            rerouteBannerHideRunnable = hideRunnable
            banner.postDelayed(hideRunnable, 3000L)
        }
    }

    private fun finishGuidance() {
        ResumeGuidanceStore.clear(this)
        KakaoRouteDataRepository.reset()
        cancelNavNotification()
        try {
            KNSDK.sharedGuidance()?.stop()
        } catch (e: Exception) {
            NavLogger.e(this, "카카오 안내 중지 예외: ${e.message}")
        }
        if (!isFinishing) finish()
    }

    override fun onStart() {
        super.onStart()
        NavLogger.d(this, "[lifecycle] onStart")
        NavOverlayManager.activityStarted()
    }

    // v2.4: MapActivity와 동일한 이유 - mute 순간에만 볼륨을 캡처하던 구조라 사용자가
    // mute 없이 볼륨만 바꾸면 저장이 안 되고 예전 값으로 복원되던 문제. 실제 주행 중엔
    // 이 화면(카카오 안내)이 주로 떠있으므로 여기서도 실시간 캡처가 특히 중요함. #문제시 원복
    private val volumeChangeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val muted = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                .getBoolean("tmap_muted", false)
            if (!muted) {
                VolumeHelper.captureCurrentVolumePercent(this@KakaoNaviActivity)
                // v4.16: 하드웨어 볼륨버튼으로 조절할 때마다 카카오 SDK 자체 볼륨
                // (naviView.sndVolume)도 실시간으로 같이 맞춤. PR#9 병합 때 유실됐던 것 복원. #문제시 원복
                if (::naviView.isInitialized) applyKakaoSdkVolume()
            }
        }
    }

    // v4.15: "티맵은 되는데 카카오 화면은 아무리 딴 데를 찍어도 검색창에서 안 빠져나온다"는
    // 사용자 지적 - 코드는 Tmap과 동일한데 실제로 다르게 동작한다는 건, dispatchTouchEvent가
    // 이 화면에서 아예 안 불리거나, currentFocus가 기대와 다르거나, KNNaviView 쪽에서 뭔가
    // 되돌리고 있다는 뜻. 추측으로 또 고치지 말고 원인을 확정할 수 있게 매 판정마다
    // 로그를 남김(스팸 방지 없이 - 이 화면은 어차피 탭이 잦지 않음). #문제시 원복
    // v4.15: "더보기"(btnMoreMenu) 눌러서 뜨는 svSecondaryPanel 팝업이 바깥을 찍어도
    // 안 닫히고 버튼을 다시 눌러야만 닫힘 - 각 메뉴 버튼 클릭 시에만 GONE 처리했지 "바깥
    // 탭"에 대한 처리가 없었음. PR#9 병합 때 이 블록이 실수로 같이 삭제됐었음 - 복원. #문제시 원복
    private var topBarDrag: PanelDragHelper.TopBarLongPressDrag? = null
    private var topBarSlotLabelListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    private var lastPinchMoveLogMs = 0L

    // v: 재억 제보(2026-09-22, [핀치진단] 로그 분석) - 엔미러 환경에서 두 손가락 터치가 SDK까지
    // 오기 전에 계속 끊김("눌림→2개로 늘어남→살짝 움직임→1개로 줄어듦→뗌" 반복). 카카오 SDK
    // 내장 핀치 처리(useZoomGesture)는 진짜 제스처가 끊기지 않고 쭉 이어진다고 가정하고 만들어져
    // 있어서, 매번 새 제스처로 리셋되며 줌이 "조금씩 조금씩"만 반영됨. SDK 내장 핀치는 꺼두고
    // (ensurePinchZoomBridge에서 useZoomGesture=false), 대신 우리가 직접 ScaleGestureDetector로
    // 배율을 추적하면서 짧게 다시 잡히면 새 제스처로 리셋하지 않고 이전 배율에 이어붙임.
    // v: 재억 제보(2026-09-22, 2차) - 400ms 기준으로 처음 만들었는데, 실제 로그(김반장님 기기)로
    // 끊기는 간격을 재보니 대부분 0.5~1.6초였음(400ms보다 훨씬 김) - 그래서 다리 잇기가 거의
    // 안 먹혀서 여전히 매번 리셋됐음. 기준을 1800ms로 크게 늘림. #문제시 원복
    private var pinchZoomBase = 0f
    private var pinchZoomLastEndAt = 0L
    private val PINCH_BRIDGE_MS = 1800L
    private var lastPinchScaleLogMs = 0L
    // v: 재억 요청(2026-09-22, 3차, 김반장님 로그) - ScaleGestureDetector는 손가락 사이 거리가
    // 일정 이상(터치 여유값) 벌어진 뒤에야 시작하는데, 엔미러에서 두 손가락이 20~500ms만 잡혔다
    // 끊겨서 20번 넘게 집어도 시작된 게 2번뿐이었음. 그래서 거리 비율을 우리가 직접 계산해서
    // 움직일 때마다 바로 반영함. 또 카카오 zoom 값은 "화면 1픽셀당 거리"라 클수록 멀리 보이는데
    // 배율을 곱하고 있어서 벌리면 오히려 축소되던 방향 반대 버그도 같이 고침(나누기로). #문제시 원복
    private var pinchLastSpan = 0f
    // v: 재억 지시(2026-09-24, 재적용) - MOVE마다 "직전 값" 대비로 배율을 계산해서 나누기를
    // 반복 적용하다 보니, 이벤트가 짧은 시간에 몰리면 작은 오차가 나누기 위에 나누기로 겹겹이
    // 쌓여 실제 손가락 움직임보다 훨씬 크게 zoom이 튀었음("울컥울컥", 로그 예시: 0.7초 만에
    // zoom 1.4→12.58). 매번 "핀치 시작 시점"의 손가락 거리/zoom을 기준으로 새로 비율을 계산하게
    // 바꿔서 오차가 누적되지 않게 함. #문제시 원복
    private var pinchStartSpan = 0f
    private var pinchStartZoom = 0f
    private fun pinchSpan(ev: android.view.MotionEvent): Float {
        if (ev.pointerCount < 2) return 0f
        val dx = ev.getX(0) - ev.getX(1)
        val dy = ev.getY(0) - ev.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun handlePinch(ev: android.view.MotionEvent) {
        val mv = runCatching { naviView.mapComponent.mapView }.getOrNull() ?: return
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount == 2) {
                    val bridging = System.currentTimeMillis() - pinchZoomLastEndAt <= PINCH_BRIDGE_MS
                    // 재억 제보(2026-10-05, 폰 로그): 손 뗀 직후 지도가 스스로 줌을 되돌려(우리 7.92 / 지도 2.22) 다음
                    // 핀치 때 낡은 값으로 이어붙이면 한 번에 점프("갈까말까"). 우리 값과 지도 실제 값이 25% 넘게 다르면
                    // 지도 실제 값에서 시작. #문제시 원복
                    val mapZoomNow = mv.zoom
                    val drifted = pinchZoomBase > 0f && kotlin.math.abs(mapZoomNow - pinchZoomBase) > pinchZoomBase * 0.25f
                    if (!bridging || pinchZoomBase == 0f || drifted) pinchZoomBase = mapZoomNow
                    pinchZoomFrameCallback?.let { android.view.Choreographer.getInstance().removeFrameCallback(it) }
                    pinchZoomFrameCallback = null
                    kakaoGuidanceDelegate?.suppressForPinch = true
                    pinchEndScheduler.postDelayed({
                        if (pinchLastSpan == 0f && pinchZoomFrameCallback == null) kakaoGuidanceDelegate?.suppressForPinch = false
                    }, 15000L)
                    pinchLastSpan = pinchSpan(ev)
                    pinchStartSpan = pinchLastSpan
                    pinchStartZoom = pinchZoomBase
                    pinchEndGeneration++ // 재입력 감지 - 예약해둔 "유지 모드 시작"을 무효화
                    NavLogger.d(this, "[핀치줌브릿지] 시작 이어붙임=$bridging base=$pinchZoomBase 지도zoom=${mv.zoom}")
                }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount < 2 || pinchLastSpan < 1f) return
                val span = pinchSpan(ev)
                if (span < 1f) return
                // v: 재억 제보(2026-09-23, 4차) - 완충장치 없이 두 손가락 거리를 매 이벤트마다 그대로
                // 반영해서, 손 떨림 수준의 몇 픽셀짜리 미세한 움직임까지도 확대/축소 방향이 뒤집힌 걸로
                // 잡아버림("줌인 할까 말까" 버벅임). 4픽셀 미만 변화는 무시(손 떨림으로 보고 그냥
                // 넘어감 - pinchLastSpan도 안 바꿔서 다음 이벤트에서 다시 비교됨). #문제시 원복
                if (kotlin.math.abs(span - pinchLastSpan) < 4f) return
                pinchLastSpan = span
                if (pinchZoomBase == 0f) pinchZoomBase = mv.zoom
                if (pinchStartSpan < 1f) { pinchStartSpan = span; pinchStartZoom = pinchZoomBase }
                val factor = span / pinchStartSpan
                // v: 재억 제보(2026-09-23, 6차) - 0.3까지 허용했는데, SDK가 그 근처 값은 받아주지
                // 않는 듯 화면에 반영이 안 됐음(우리 변수만 줄어들고 실제 지도는 그대로). SDK 진짜
                // 하한선을 정확히 특정하긴 어려워서(자동 재조정 때문에 측정이 흔들림), 실측으로
                // 확실히 잘 되는 범위(0.4~1.4)보다 여유 있게 좁힘. #문제시 원복
                pinchZoomBase = (pinchStartZoom / factor).coerceIn(0.5f, 20f)
                // v: 재억 제보(2026-09-23, 5차) - zoomTo()만 부르고 tiltTo()를 안 불러서, SDK가
                // "기울기 지정 안 했으니 0(수평, 위에서 내려다보는 평면)으로 리셋"해버림 - 핀치
                // 몇 번 하고 나면 운전 중 비스듬한 3D 시점이 사라지고 평면 뷰로 바뀌어 있었음
                // ("비율이 달라 보인다"의 정체). 지금 기울기 값을 같이 넣어서 안 지워지게 함. #문제시 원복
                runCatching { mv.moveCamera(KNMapCameraUpdate().zoomTo(pinchZoomBase).tiltTo(mv.tilt), false, false) }
                val now = System.currentTimeMillis()
                if (now - lastPinchScaleLogMs > 300) {
                    lastPinchScaleLogMs = now
                    NavLogger.d(this, "[핀치줌브릿지] 배율=$factor 결과zoom=$pinchZoomBase")
                }
            }
            android.view.MotionEvent.ACTION_POINTER_UP -> {
                if (ev.pointerCount == 2) {
                    pinchLastSpan = 0f
                    pinchZoomLastEndAt = System.currentTimeMillis()
                    NavLogger.d(this, "[핀치줌브릿지] 종료 최종zoom=$pinchZoomBase, ${PINCH_BRIDGE_MS}ms 안에 재입력 없으면 유지 모드 시작")
                    // v: 재억 제보(2026-09-23, 3차) - 엔미러 환경에서 두 손가락이 계속 짧게 끊겼다
                    // 재접촉하는데(이어붙이기로 원래 처리하던 상황), 손을 뗄 때마다 곧바로 "매 프레임
                    // 유지 모드"가 켜져서 그 짧은 끊긴 순간마다 강하게 끼어들며 다음 재접촉과 충돌 -
                    // "줌인 할까 말까" 버벅임으로 보였음. 진짜로 손을 뗀 게 맞는지(이어붙이기 시간 동안
                    // 재입력이 없었는지) 확인한 뒤에만 유지 모드를 시작하도록 지연시킴. #문제시 원복
                    // 재억 제보(2026-10-05): 1.8초 기다린 뒤에야 유지하면 그 사이 지도가 줌을 되돌려 "풀림". 손을 뗀
                    // 즉시 유지 시작 - 새 손가락이 닿으면 POINTER_DOWN에서 바로 멈추고 이어받음. #문제시 원복
                    pinchEndGeneration++
                    startPinchZoomHold(pinchZoomBase)
                }
            }
        }
    }

    private val pinchEndScheduler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pinchEndGeneration = 0

    private var pinchZoomGestureDisabled = false
    private var lastPinchBridgeFailLogMs = 0L
    private fun ensurePinchZoomBridge() {
        if (pinchZoomGestureDisabled) return
        val result = runCatching { naviView.mapComponent.mapView }
        val mv = result.getOrNull()
        if (mv == null) {
            // v: 재억 제보(2026-09-22) - 이전 버전에서 이 지점이 왜 실패하는지 로그가 없어서
            // 원인 확정이 안 됐음. 1초에 한 번만 남겨서 도배 방지. #문제시 원복
            val now = System.currentTimeMillis()
            if (now - lastPinchBridgeFailLogMs > 1000) {
                lastPinchBridgeFailLogMs = now
                NavLogger.d(this, "[핀치줌브릿지] 실패: naviView초기화=${::naviView.isInitialized} 예외=${result.exceptionOrNull()?.javaClass?.simpleName}:${result.exceptionOrNull()?.message} mapView=null")
            }
            return
        }
        mv.useZoomGesture = false
        pinchZoomGestureDisabled = true
        NavLogger.d(this, "[핀치줌브릿지] SDK 내장 핀치 끄고 자체 처리로 전환")
    }

    // v: 재억 제보(2026-09-22, 4차, 영상) - 손을 떼자마자 지도가 원래 확대 상태로 즉시
    // 되돌아감. 원인은 카카오 SDK가 운전 중 위치가 갱신될 때마다(1초에 한 번꼴) 카메라
    // zoom을 자체적으로 다시 계산해서 덮어쓰기 때문 - 우리가 zoomTo()로 바꿔놔도 다음 위치
    // 갱신 틱에서 SDK가 그냥 지워버림. SDK에 "잠깐만 자동 줌 건들지 마" 같은 API가 없어서,
    // 손을 뗀 뒤 일정 시간 동안 우리가 짧은 간격으로 계속 같은 zoom을 다시 밀어넣어(SDK가
    // 덮어써도 바로 다음 틱에 우리가 또 덮어씀) 사용자 눈에는 몇 초간 유지되는 것처럼 보이게
    // 함. 그 시간이 지나면 손을 놓고, SDK가 원래 하던 자동 추적으로 돌아감. #문제시 원복
    private val PINCH_HOLD_MS = 10000L

    // v: 재억 제보(2026-09-23, 2차) - 0.15초 간격으로는 그 사이에 SDK가 자기 내부 애니메이션으로
    // 줌을 슬금슬금 움직이고 있어서(우리가 부르는 함수를 거치지 않는 자체 루프), "우리가 고정 →
    // SDK가 그 사이 이동 → 우리가 또 홱 되돌림"이 반복되며 줌인/줌아웃을 반복하는 톱니 떨림으로
    // 보였음(재억 확인). 0.15초마다 대신 화면이 그려질 때마다(Choreographer, 1초에 ~60번) 계속
    // 눌러줘서 SDK가 움직일 틈 자체를 거의 없앰. #문제시 원복
    private var pinchZoomFrameCallback: android.view.Choreographer.FrameCallback? = null

    private fun startPinchZoomHold(zoom: Float) {
        val choreographer = android.view.Choreographer.getInstance()
        pinchZoomFrameCallback?.let { choreographer.removeFrameCallback(it) }
        val until = System.currentTimeMillis() + PINCH_HOLD_MS
        val cb = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (System.currentTimeMillis() >= until) { pinchZoomFrameCallback = null; kakaoGuidanceDelegate?.suppressForPinch = false; return }
                // 그 사이에 새 핀치가 시작됐으면(pinchZoomLastEndAt이 갱신 안 되고 base만 바뀜) 멈춤
                if (pinchLastSpan != 0f) { pinchZoomFrameCallback = null; return }
                val mv = runCatching { naviView.mapComponent.mapView }.getOrNull()
                // v: 재억 제보(2026-09-23, 7차) - 값이 안 어긋났는데도 프레임마다(초당 60번) 계속
                // 같은 값을 다시 쓰고 있어서, 그 반복 자체가 미세한 떨림을 만들었음(재억 확인). 매
                // 프레임 확인은 하되(SDK가 몰래 바꾸면 바로 잡아야 하니까), 실제로 어긋났을 때만
                // 다시 씀. #문제시 원복
                if (mv != null && kotlin.math.abs(mv.zoom - zoom) > 0.005f) {
                    // v: 재억 제보(2026-09-23, 5차) - 여기서도 zoomTo()만 부르면 기울기가 0으로
                    // 리셋됨(위와 동일 원인). 기울기값도 같이 넣음. #문제시 원복
                    runCatching { mv.moveCamera(KNMapCameraUpdate().zoomTo(zoom).tiltTo(mv.tilt), false, false) }
                }
                choreographer.postFrameCallback(this)
            }
        }
        pinchZoomFrameCallback = cb
        choreographer.postFrameCallback(cb)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        // v: 재억 제보(2026-09-13, 크래시 로그) - 화면 회전으로 액티비티가 재구성되는
        // 타이밍에 이전 인스턴스로 터치 이벤트가 마저 전달되면서 binding이 아직
        // 초기화되기 전에 접근해 UninitializedPropertyAccessException으로 강제종료됨.
        // 그 타이밍의 터치는 어차피 곧 사라질 화면에 대한 것이니 그냥 무시. #문제시 원복
        if (!::binding.isInitialized) return super.dispatchTouchEvent(ev)
        // 핀치 줌 진단(엔미러 환경): 두 번째 손가락이 앱까지 오는지 확인용. 이동 이벤트는 0.5초에 한 번만 기록.
        val touchAct = ev.actionMasked
        if (touchAct != android.view.MotionEvent.ACTION_MOVE) {
            NavLogger.d(this, "[핀치진단] action=$touchAct 손가락수=${ev.pointerCount} source=0x${Integer.toHexString(ev.source)} device=${ev.deviceId}")
        } else if (ev.pointerCount >= 2 && ev.eventTime - lastPinchMoveLogMs > 500) {
            lastPinchMoveLogMs = ev.eventTime
            NavLogger.d(this, "[핀치진단] MOVE 손가락수=${ev.pointerCount}")
        }
        ensurePinchZoomBridge()
        if (pinchZoomGestureDisabled) {
            handlePinch(ev)
            if (ev.pointerCount >= 2) return true
        }
        if (topBarDrag?.dispatch(ev) { super@KakaoNaviActivity.dispatchTouchEvent(it) } == true) return true
        if (ev.action == android.view.MotionEvent.ACTION_DOWN) {
            val panel = binding.svSecondaryPanel
            if (panel != null && panel.visibility == View.VISIBLE) {
                val panelRect = android.graphics.Rect()
                panel.getGlobalVisibleRect(panelRect)
                val touchInPanel = panelRect.contains(ev.rawX.toInt(), ev.rawY.toInt())
                var touchOnToggleButton = false
                binding.btnMoreMenu?.let { btn ->
                    val btnRect = android.graphics.Rect()
                    btn.getGlobalVisibleRect(btnRect)
                    touchOnToggleButton = btnRect.contains(ev.rawX.toInt(), ev.rawY.toInt())
                }
                if (!touchInPanel && !touchOnToggleButton) {
                    panel.visibility = View.GONE
                }
            }
            val focused = currentFocus
            NavLogger.d(this, "[검색창포커스진단] ACTION_DOWN currentFocus=${focused?.javaClass?.simpleName}(id=${focused?.id}) etDestinationId=${binding.etDestination?.id}")
            if (focused is android.widget.EditText) {
                val outRect = android.graphics.Rect()
                focused.getGlobalVisibleRect(outRect)
                val outside = !outRect.contains(ev.rawX.toInt(), ev.rawY.toInt())
                NavLogger.d(this, "[검색창포커스진단] EditText 포커스중 rect=$outRect touch=(${ev.rawX},${ev.rawY}) outside=$outside")
                if (outside) {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    imm?.hideSoftInputFromWindow(focused.windowToken, 0)
                    focused.apply {
                        isFocusable = false
                        isFocusableInTouchMode = false
                        clearFocus()
                        isFocusable = true
                        isFocusableInTouchMode = true
                    }
                    NavLogger.d(this, "[검색창포커스진단] 포커스 해제 실행함, 실행직후 currentFocus=${currentFocus?.javaClass?.simpleName}")
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // v19.3.80(조사용 로그): 지도에서 주차장(실내 층별 지도) 데이터가 오는지 확인 - 지도를 움직여
    // 큰 주차장/휴게소로 가면 카카오가 "포커스된 주차장" 목록을 이 받는이로 넘겨줌. #문제시 원복
    private fun setupParkingLotProbe() {
        try {
            val mv = naviView.mapComponent.mapView ?: return
            val props = mv.parkingLotProperties ?: return
            props.isVisibleParkingLot = true
            props.parkingLotReceiver = object : com.kakaomobility.knsdk.map.knmaploader.parking.idl.KNMapParkingLotReceiver {
                override fun onReceiveFocusedParkingLots(
                    mapView: com.kakaomobility.knsdk.map.knmapview.KNMapView?,
                    parkingLots: List<com.kakaomobility.knsdk.map.knmaploader.parking.settings.deliver.KNMapParkingLot>
                ) {
                    NavLogger.d(this@KakaoNaviActivity, "[주차장] 수신 ${parkingLots.size}곳: " +
                        parkingLots.joinToString { "${it.name}(id=${it.parkingLotId}, 층=${it.floors.size})" })
                }
            }
            NavLogger.d(this, "[주차장] 조사 받는이 등록 완료")
        } catch (e: Exception) {
            NavLogger.e(this, "[주차장] 조사 등록 실패: ${e.message}")
        }
    }

    // 재억 요청(2026-10-05): 길안내 중 지도 중심(내 차 위치)을 화면 가운데가 아니라 운전자 쪽(왼쪽)으로 약간 치우치게.
    // 카카오 SDK가 정한 위치(왼쪽 정보패널 오른쪽 영역의 가운데, 약 0.56)를 카메라 앵커로 덮어씀. 가로 화면·분할화면 아님·
    // 길안내 중일 때만 적용하고, SDK가 앵커를 되돌리면 1초 안에 다시 맞춤. #문제시 원복(이 블록과 onResume/onPause 호출부만 지우면 됨)
    // 2026-10-09 재억 요청: 0.45 -> 0.32 (더 운전자 쪽으로)
    // 2026-10-10 재억 요청: 카카오는 너무 왼쪽이라 0.32 -> 0.40 (네이버는 0.32 그대로)
    private val DRIVER_SIDE_ANCHOR_X: Float
        get() = if (getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean("map_center_exact", false)) 0.5f else 0.40f
    // 재억 제보: 1초마다 확인하면 SDK가 되돌린 뒤 0.6초쯤 "갔다가 빠졌다가" 보임 -> 매 프레임 확인해서 한 프레임 안에 바로 되돌림.
    private val driverAnchorFrame = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            applyDriverSideAnchor()
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private fun applyDriverSideAnchor() {
        try {
            if (isFinishing || isDestroyed || !::naviView.isInitialized) return
            if (!isGuidanceRunningNow() || activeRouteChoicePanel != null || parkedActive) return
            val exact = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean("map_center_exact", false)
            if (resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE && !exact) return // 세로는 정중앙 켰을 때만
            if (android.os.Build.VERSION.SDK_INT >= 24 && isInMultiWindowMode) return
            val mv = naviView.mapComponent.mapView ?: return
            val a = mv.anchor
            val ty = if (exact) 0.5f else 1f - a.y
            if (kotlin.math.abs(a.x - DRIVER_SIDE_ANCHOR_X) < 0.01f && kotlin.math.abs((1f - a.y) - ty) < 0.01f) return
            // getAnchor()의 y는 아래쪽 기준, anchorTo()의 y는 위쪽 기준이라 뒤집어 넣음(안 그러면 차가 위로 튐).
            mv.moveCamera(
                KNMapCameraUpdate().zoomTo(mv.zoom).tiltTo(mv.tilt).bearingTo(mv.bearing)
                    .anchorTo(FloatPoint(DRIVER_SIDE_ANCHOR_X, ty)), false, false
            )
        } catch (e: Exception) {
            NavLogger.e(this, "[운전자쪽중심] 적용 실패: ${e.message}")
        }
    }

    override fun onResume() {
        android.view.Choreographer.getInstance().removeFrameCallback(driverAnchorFrame); android.view.Choreographer.getInstance().postFrameCallback(driverAnchorFrame)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ setupParkingLotProbe() }, 3000L)
        super.onResume()
        NavLogger.d(this, "[lifecycle] onResume")
        startIncidentOverlay(0)
        // v: 재억 제보(2026-09-02) - 티맵 화면에서 즐겨찾기를 눌러 "경유지 추가"를 고른 경우,
        // 그쪽엔 경로를 다시 짜는 코드가 없어서 요청만 남기고 화면을 닫음. 이 화면이 다시
        // 올라오는 지금 그걸 집어서 실제 경유지 추가를 수행. #문제시 원복
        // v: (2026-09-05) v19.3.11에서 여기에 showRoutePriorityDialog를 한 번 더 띄우도록
        // 했었는데, addWaypointToActiveGuidance가 이미 자체적으로 경로 방식을 물어보므로
        // 중복이라 되돌림. 목록이 안 보이던 진짜 원인은 그쪽의 setMessage+setItems
        // 동시 사용 문제였음. #문제시 원복
        PendingWaypointRequest.take()?.let { pending ->
            NavLogger.d(this, "[경유지추가] 티맵 화면에서 넘어온 요청 처리: ${pending.name}")
            addWaypointToActiveGuidance(pending)
        }
        // v: 재억 제보(2026-08-26) - "lateinit property binding has not been initialized"
        // 크래시 발생. KNSDK 초기화(비동기)가 끝나서 setupContentAndStart()가 binding을
        // 실제로 만들기 전에 onResume이 먼저 호출될 수 있는데, 이 코드가 그 순간 즉시
        // binding에 접근해서 죽었음. isInitialized로 방어. #문제시 원복
        if (::binding.isInitialized) {
            val showWaypointButton = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                .getBoolean("show_waypoint_button", true)
            val showCategoryButton = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                .getBoolean("show_category_button", true)
            val showCancelWaypointButton = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                .getBoolean("show_cancel_waypoint_button", true)
            binding.btnAddWaypoint?.visibility = if (showWaypointButton) View.VISIBLE else View.GONE
            binding.btnNearbyCategory?.visibility = if (showCategoryButton) View.VISIBLE else View.GONE
            binding.btnFavorites?.visibility = if (getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                    .getBoolean("show_favorites_button", true)) View.VISIBLE else View.GONE
            CarrotSettingsLink.sync(this@KakaoNaviActivity, binding.btnCarrotSettings)
            syncMenuButtonDetach()
            binding.btnCancelWaypoint?.visibility = if (showCancelWaypointButton && activeWaypoints.isNotEmpty()) View.VISIBLE else View.GONE
            if (showCancelWaypointButton && activeWaypoints.isNotEmpty()) {
                binding.btnCancelWaypoint?.post {
                    QuickIconGrid.restore(this, binding.btnCancelWaypoint!!)
                }
            }
        }
        // v: 재억 요청(2026-08-22) - MapActivity와 동일한 패턴. 카카오 화면이 앞으로
        // 오는 순간 최신 차선정보를 바로 그려주고, 이후 새 데이터가 들어올 때마다
        // 곧바로 반영되도록 "지금 활성화된 화면" 자리에 이 화면을 등록. #문제시 원복
        LaneSignalRepository.activeRenderer = {
            renderLaneSignalBar(this@KakaoNaviActivity, binding.llLaneSignalBar, binding.llLaneBoxes, binding.tvTrafficLightCountdown, "kakao")
        }
        LaneSignalRepository.notifyChanged()
        AccidentAlertRepository.activeRenderer = {
            renderAlertBanners(this@KakaoNaviActivity, binding.llAccidentAlert, binding.tvAccidentAlert, binding.llEmergencyAlert, binding.tvEmergencyAlert)
            refreshTopBarIncident()
        }
        EmergencyAlertRepository.activeRenderer = AccidentAlertRepository.activeRenderer
        AccidentAlertRepository.notifyChanged()
        // v: 재억 제보(2026-08-30) - MapActivity와 대칭으로, 이 화면이 다시 보일 때마다
        // (예: 티맵 화면에서 잠깐 설정을 열었다 닫는 등으로 이 화면이 일시정지-재개될
        // 때) 미니플레이어를 이 화면 것으로 재부착. #문제시 원복
        if (::binding.isInitialized) {
            binding.flMiniPlayerContainer?.let { outer ->
                com.tmap.nda.miniplayer.MiniPlayerManager.attach(
                    this, outer, binding.llMiniPlayer!!,
                    binding.ivMiniPlayerArt, binding.tvMiniPlayerTitle, binding.tvMiniPlayerArtist,
                    binding.btnMiniPlayerPlayPause, binding.btnMiniPlayerPrev, binding.btnMiniPlayerNext,
                    binding.btnMiniPlayerConfirm, binding.vMiniPlayerResizeHandle,
                    "llMiniPlayer", resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                )
            }
        }
        try {
            registerReceiver(
                volumeChangeReceiver,
                android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            )
        } catch (e: Exception) {
            NavLogger.e(this, "볼륨 리시버 등록 예외: ${e.message}")
        }
    }

    override fun onPause() {
        android.view.Choreographer.getInstance().removeFrameCallback(driverAnchorFrame)
        super.onPause()
        kakaoGuidanceDelegate?.suppressForPinch = false
        NavLogger.d(this, "[lifecycle] onPause")
        IncidentRepository.stop(this)
        LaneSignalRepository.activeRenderer = null
        AccidentAlertRepository.activeRenderer = null
        EmergencyAlertRepository.activeRenderer = null
        try {
            unregisterReceiver(volumeChangeReceiver)
        } catch (e: Exception) {
            // 등록 안 된 상태에서 해제 시도하면 예외 - 무시해도 안전
        }
    }

    override fun onStop() {
        super.onStop()
        NavLogger.d(this, "[lifecycle] onStop")
        NavOverlayManager.activityStopped(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        NavLogger.d(this, "[lifecycle] onWindowFocusChanged hasFocus=$hasFocus")
        // v: 재억 요청(2026-09-03) - 여기서 화면 전체 뷰트리를 통째로 덤프하고 있었는데
        // 한 번에 4.7KB짜리 한 줄이라, 앱을 들락날락할 때마다 로그가 급격히 불어났음
        // (실기기 로그 1MB 중 38KB를 이 네 줄이 차지). 뷰트리 덤프는 길안내 시작 시점
        // 3곳에만 남기고 포커스 전환 때는 생략. #문제시 원복
    }

    // v: 재억 제보(2026-09-03, 사진) - 분할화면을 쓰다가 전체화면으로 돌아오면 지도 안의
    // 글자/표지판이 통째로 확대돼 겹쳐 보이던 문제. 자세한 원인은 MapSurfaceRefresher 참고.
    // #문제시 원복: 아래 두 함수만 지우면 됨
    // 가로용/세로용 배치 파일이 따로라, 실제로 가로<->세로가 바뀐 경우에만 화면을 다시
    // 만들어 올바른 배치를 쓰게 함(자세한 설명은 MapActivity의 같은 함수 주석 참고). #문제시 원복
    private var inflatedOrientation = 0

    // v: 재억 제보(2026-09-04, 사진) - v19.3.4에서 "분할화면일 때는 다시 만들지 않음"으로
    // 바꿨더니, 카카오 SDK가 전체화면 때 만들어둔 큰 배치를 좁은 창에서 그대로 쓰는 바람에
    // 설정 메뉴의 전체경로/다른경로/경로취소 줄이 화면 밖으로 밀려 아예 안 보였음.
    // 다시 만드는 원래 방식으로 되돌리고, 대신 지금 안내 중인 목적지/경로 방식/경유지를
    // 인텐트에 계속 적어둬서 다시 만들어도 같은 안내를 그대로 이어가게 함. #문제시 원복
    // v19.3.33: MapActivity와 동일 - 폴드4 외부화면(Discord 자동 크래시 제보)에서 이 재생성이
    // 몇 초~몇십 초 간격으로 반복되는 게 확인됨(티맵 화면 쪽에서 그 재생성 겹침이
    // "Fragment already added" 크래시까지 일으킴). 카카오 화면은 Fragment를 안 써서 같은
    // 크래시는 안 나지만, 재생성이 겹칠 이유가 없으니 똑같이 디바운스 적용. #문제시 원복
    companion object {
        private var lastOrientationRecreateAtMs = 0L
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation != inflatedOrientation) {
            val now = System.currentTimeMillis()
            val sinceLast = now - lastOrientationRecreateAtMs
            if (sinceLast < 1500) {
                NavLogger.e(this, "[화면방향] 가로<->세로 변경 감지했지만 직전 재생성 후 ${sinceLast}ms밖에 안 지나서 무시함(연속 오탐 의심)")
                return
            }
            lastOrientationRecreateAtMs = now
            NavLogger.d(this, "[화면방향] 가로<->세로가 바뀌어 화면 배치를 다시 만듦")
            recreate()
            return
        }
        if (::naviView.isInitialized) {
            MapSurfaceRefresher.onWindowResized(this, naviView, "카카오")
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        NavLogger.d(this, "[lifecycle] 분할화면 ${if (isInMultiWindowMode) "진입" else "해제"}")
        if (::naviView.isInitialized) {
            MapSurfaceRefresher.onWindowResized(this, naviView, "카카오")
        }
    }

    private fun handleBackPress() {
        if (kakaoMenuSheet?.isShowing == true) { kakaoMenuSheet?.dismiss(); return }
        finishGuidance()
    }

    // 안드로이드 16 기준 앱은 onBackPressed()가 호출되지 않고 곧바로 화면이 닫히므로, 뒤로 가기 콜백을 직접 등록한다.
    private val backCallback = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() { handleBackPress() }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { handleBackPress() }

    // v1.0.90: KNSDK.sharedGpsManager()는 안드로이드 실시간 GPS를 자동으로 받지 않음 -
    // 앱이 LocationManager로 직접 구독해서 매번 gpsManager.onLocationChanged(location)을
    // 리플렉션으로 찔러줘야 갱신됨(CarrotNavi 실제 코드에서 확인된 패턴). #문제시 원복
    // v1.0.91: NETWORK_PROVIDER(기지국 기반) 위치는 정확도가 낮고 캐시된 값이 그대로
    // 반복돼서(예: 매초 완전히 동일한 좌표) GPS_PROVIDER의 정확한 실시간 값과 번갈아
    // KNSDK로 들어가는 바람에 위치가 오락가락했음(사용자 - "평택인데 용인으로 잡힘").
    // GPS_PROVIDER만 반영하고, 정확도가 너무 나쁜 픽스(accuracy > 50m)는 무시함. #문제시 원복
    // v: 재억 재제보 - 카카오 화면 자체 경고음(checkOverSpeedWarning, 300~500m/100m 반복
    // "띵띵")은 judgeOverSpeedAlert를 다시 켜서 카카오 SDK가 직접 음성 안내를 하게 되면서
    // 중복이라 지웠음. MapActivity(티맵 화면)에는 동명의 함수가 그대로 남아있음(카카오 SDK가
    // 없는 화면이라 대체 수단이 없어서 유지). #문제시 원복

    // v14.4: GPS 위치가 들어올 때마다(제한 없이, 최대한 빠르게) 매번 새로 메서드를
    // 찾던 것을 한 번만 찾아서 저장해두고 재사용하도록 캐싱. MapActivity.kt의
    // sdkManagerCompanion/getInstanceMethod 캐싱 방식과 동일한 패턴. #문제시 원복
    private var gpsOnLocationChangedMethod: java.lang.reflect.Method? = null

    // 길안내 시작 후 GPS가 처음 잡히기까지 걸린 시간을 재기 위한 기록용(동작에는 영향 없음). #문제시 원복
    private var gpsWatchStartAt = 0L
    private var gpsFirstAnyLogged = false
    private var gpsFirstGoodLogged = false
    private var gpsRejectedBeforeGood = 0

    // ===== 추측 주행(터널·지하차도 등 GPS가 끊길 때) =====
    // GPS가 3초 넘게 안 들어오면 끊기기 직전 속도·방향으로 앞으로 간다고 보고 만든 위치를 카카오 SDK에 넣어 준다.
    // SDK가 경로에 맞춰 주므로 안내(콜백)가 이어지고 클러스터/HUD 전송도 계속 나간다. GPS가 돌아오면 실제 위치로 바로 맞춘다. #문제시 원복
    private var kDrLastRealFixAt = 0L
    private var kDrLastRealLoc: Location? = null
    private var kDrCur: Location? = null
    private var kDrActive = false
    private var kDrStartAt = 0L
    private var kDrLastAt = 0L
    // 길 따라가기: 끊긴 시점 위치부터 앞쪽 경로선 (위도,경도) 목록. null이면 직선. 재억 요청(2026-11-26). #문제시 원복: kDrAhead 관련 코드 제거
    private var kDrAhead: ArrayList<DoubleArray>? = null
    private val kDrCurve = DrCurve()
    private var kDrCurveBearing = 0.0
    private var kDrCurveDeg = 0.0
    private val kDrHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val kDrTick = object : Runnable {
        override fun run() {
            try { kakaoDeadReckon() } catch (e: Exception) { NavLogger.e(this@KakaoNaviActivity, "[추측주행] 예외: ${e.message}") }
            kDrHandler.postDelayed(this, 500L)
        }
    }

    private fun kDrMeters(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dy = (bLat - aLat) * 111_320.0
        val dx = (bLon - aLon) * 111_320.0 * Math.cos(Math.toRadians(aLat))
        return Math.hypot(dx, dy)
    }

    private fun kDrBrg(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dy = (bLat - aLat) * 111_320.0
        val dx = (bLon - aLon) * 111_320.0 * Math.cos(Math.toRadians(aLat))
        return (Math.toDegrees(Math.atan2(dx, dy)) + 360.0) % 360.0
    }

    /** 카카오 경로선(경도,위도)에서 현재 위치에 가장 가까운 선분 이후를 [현재위치, 다음 꼭짓점...] (위도,경도)로. 못 만들면 null. */
    private fun kDrBuildAhead(real: Location, bearing: Float): ArrayList<DoubleArray>? {
        try {
            val arr = KakaoRouteDataRepository.routeCoordinates
            if (arr.size < 2) return null
            val lat0 = real.latitude
            val lon0 = real.longitude
            val cosLat = Math.cos(Math.toRadians(lat0))
            var bestI = -1
            var bestD = Double.MAX_VALUE
            var bestT = 0.0
            for (i in 0 until arr.size - 1) {
                val ax = (arr[i].first - lon0) * 111_320.0 * cosLat
                val ay = (arr[i].second - lat0) * 111_320.0
                val bx = (arr[i + 1].first - lon0) * 111_320.0 * cosLat
                val by = (arr[i + 1].second - lat0) * 111_320.0
                val dx = bx - ax
                val dy = by - ay
                val l2 = dx * dx + dy * dy
                if (l2 < 0.01) continue
                val t = (-(ax * dx + ay * dy) / l2).coerceIn(0.0, 1.0)
                val dd = Math.hypot(ax + t * dx, ay + t * dy)
                if (dd < bestD) { bestD = dd; bestI = i; bestT = t }
            }
            if (bestI < 0 || bestD > 40.0) {
                NavLogger.d(this, "[추측주행] 현재 위치가 경로에서 ${bestD.toInt()}m 떨어져 있어 직선으로 진행")
                return null
            }
            val a = arr[bestI]
            val b = arr[bestI + 1]
            val segB = kDrBrg(a.second, a.first, b.second, b.first)
            var diff = Math.abs(segB - bearing) % 360.0
            if (diff > 180.0) diff = 360.0 - diff
            // 경로에서 15m 넘게 떨어져 있으면 방향이 30도 안으로 거의 같을 때만 경로를 따라간다. 재억 요청(2026-11-26)
            if (bestD > 15.0 && diff > 30.0) {
                NavLogger.d(this, "[추측주행] 경로에서 ${bestD.toInt()}m 떨어져 있고 방향도 ${diff.toInt()}도 달라 직선으로 진행")
                return null
            }
            if (diff > 70.0) {
                NavLogger.d(this, "[추측주행] 경로 방향(${segB.toInt()}도)과 차 방향(${bearing.toInt()}도)이 달라 직선으로 진행")
                return null
            }
            val out = ArrayList<DoubleArray>()
            out.add(doubleArrayOf(a.second + bestT * (b.second - a.second), a.first + bestT * (b.first - a.first)))
            for (i in bestI + 1 until arr.size) out.add(doubleArrayOf(arr[i].second, arr[i].first))
            return out
        } catch (e: Throwable) {
            NavLogger.e(this, "[추측주행] 경로 읽기 실패: ${e.message} - 직선으로 진행")
            return null
        }
    }

    /** path를 distM만큼 전진시키고 (위도, 경도, 방향)을 돌려준다. 끝이면 끝점에 머무름. */
    private fun kDrAdvance(path: ArrayList<DoubleArray>, distM: Double, fallbackBearing: Double): DoubleArray {
        var left = distM
        var lastBrg = fallbackBearing
        while (path.size >= 2) {
            val a = path[0]
            val b = path[1]
            val len = kDrMeters(a[0], a[1], b[0], b[1])
            lastBrg = if (len < 0.01) lastBrg else kDrBrg(a[0], a[1], b[0], b[1])
            if (left < len || path.size == 2) {
                val t = if (len < 0.01) 1.0 else (left / len).coerceAtMost(1.0)
                val lat = a[0] + t * (b[0] - a[0])
                val lon = a[1] + t * (b[1] - a[1])
                path[0] = doubleArrayOf(lat, lon)
                return doubleArrayOf(lat, lon, lastBrg)
            }
            left -= len
            path.removeAt(0)
        }
        return doubleArrayOf(path[0][0], path[0][1], lastBrg)
    }

    private fun kakaoDeadReckon() {
        val now = System.currentTimeMillis()
        val real = kDrLastRealLoc ?: return
        val gap = now - kDrLastRealFixAt
        if (gap < 1_600L || gap > 15 * 60_000L || kakaoGuidanceDelegate?.isGuiding != true) { kDrActive = false; GpsLossState.kakaoDr = false; kDrAhead = null; return }
        val speed = (OpenpilotStateRepository.freshVehicleSpeedMs()?.toFloat() ?: real.speed).coerceAtMost(45f)
        val bearing = (if (real.hasBearing()) real.bearing else lastKnownBearing) ?: return
        val gpsManager = KNSDK.sharedGpsManager() ?: return
        // v19.4.88: 재억 요청(2026-11-22) - GPS가 끊길 때 화면이 툭 멈췄다가 뒤늦게 따라가던 문제.
        // 3초→1.6초 만에 알아채고 0.5초 단위로 확인하며, 시작할 때 첫 위치도 바로 넣고
        // 이미 끊겨 있던 시간만큼의 거리를 한 번에 앞으로 옮겨 시작해 뒤처지지 않게 함. #문제시 원복
        val d: Double
        if (!kDrActive) {
            if (speed < 3f) return
            kDrActive = true
            GpsLossState.kakaoDr = true
            kDrStartAt = now
            kDrLastAt = now
            kDrCur = Location(real)
            kDrAhead = kDrBuildAhead(real, bearing)
            kDrCurveBearing = bearing.toDouble()
            kDrCurveDeg = kDrCurve.degPerMeter()
            NavLogger.d(this, "[추측주행] 경로 따라가기=${kDrAhead != null}")
            d = speed * (gap / 1000.0)
            NavLogger.d(this, "[추측주행] GPS ${gap / 1000.0}초째 없음 - 속도 ${(speed * 3.6).toInt()}km/h, 방향 ${bearing.toInt()}도로 안내 이어감")
        } else {
            if (now - kDrLastAt < 900L) return
            d = speed * ((now - kDrLastAt) / 1000.0)
            kDrLastAt = now
        }
        val cur = kDrCur ?: return
        val path = kDrAhead
        val nextLoc = Location(LocationManager.GPS_PROVIDER)
        if (path != null && path.isNotEmpty()) {
            val r = kDrAdvance(path, d, bearing.toDouble())
            nextLoc.latitude = r[0]
            nextLoc.longitude = r[1]
            nextLoc.bearing = r[2].toFloat()
        } else {
            // 따라갈 경로선이 없으면 끊기기 직전의 휘어짐(커브/직선)을 그대로 이어서 간다
            val r = DrCurve.step(cur.latitude, cur.longitude, kDrCurveBearing, d, kDrCurveDeg)
            kDrCurveBearing = r[2]
            nextLoc.latitude = r[0]
            nextLoc.longitude = r[1]
            nextLoc.bearing = r[2].toFloat()
        }
        nextLoc.speed = speed
        nextLoc.accuracy = 20f
        nextLoc.time = now
        nextLoc.elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
        kDrCur = nextLoc
        if (gpsOnLocationChangedMethod == null) {
            gpsOnLocationChangedMethod = gpsManager.javaClass.getMethod("onLocationChanged", Location::class.java)
        }
        gpsOnLocationChangedMethod?.invoke(gpsManager, nextLoc)
    }

    private fun startRealtimeGpsForwarding() {
        kDrHandler.removeCallbacks(kDrTick)
        kDrHandler.postDelayed(kDrTick, 500L)
        gpsWatchStartAt = android.os.SystemClock.elapsedRealtime()
        gpsFirstAnyLogged = false
        gpsFirstGoodLogged = false
        gpsRejectedBeforeGood = 0
        try {
            locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, this)
            NavLogger.d(this, "[GPS] LocationManager GPS_PROVIDER 실시간 구독 시작(KNSDK GPS 매니저로 전달용)")
        } catch (e: SecurityException) {
            NavLogger.e(this, "[GPS] 위치 권한 없음: ${e.message}")
        } catch (e: Exception) {
            NavLogger.e(this, "[GPS] LocationManager 구독 시작 예외: ${e.message}")
        }
    }

    private var lastCompLogAt = 0L

    // 재억 요청(2026-11-03): GPS 좌표는 찍힌 뒤 0.3~1초 늦게 도착해 심볼·안내가 실제 차보다 뒤처짐(네이버는 앞서 보이던 것과 같은 박자 문제).
    // 콤마 차속 × GPS가 찍힌 뒤 지난 시간(최대 0.7초)만큼 진행 방향으로 옮긴 사본을 SDK에 넣는다. 콤마 속도가 없거나 3m/s 미만이면 원본 그대로. #문제시 원복
    private fun ageCompensated(loc: Location): Location {
        val spd = OpenpilotStateRepository.freshVehicleSpeedMs() ?: return loc
        if (spd < 3.0 || !loc.hasBearing()) return loc
        val age = ((android.os.SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1e9).coerceIn(0.0, 0.7)
        val d = spd * age
        if (d < 0.5) return loc
        val rad = Math.toRadians(loc.bearing.toDouble())
        val out = Location(loc)
        out.latitude = loc.latitude + d * Math.cos(rad) / 111_320.0
        out.longitude = loc.longitude + d * Math.sin(rad) / (111_320.0 * Math.cos(Math.toRadians(loc.latitude)))
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastCompLogAt >= 30_000L) {
            lastCompLogAt = nowMs
            NavLogger.d(this, "[카카오위치보정] 콤마속도=${(spd * 3.6).toInt()}km/h GPS나이=${(age * 1000).toInt()}ms -> ${d.toInt()}m 앞으로 옮겨 SDK에 전달(GPS속도=${if (loc.hasSpeed()) (loc.speed * 3.6).toInt() else -1}km/h)")
        }
        return out
    }

    override fun onLocationChanged(location: Location) {
        try {
            if (!gpsFirstAnyLogged) {
                gpsFirstAnyLogged = true
                NavLogger.d(this, "[GPS시작지연] 구독 후 ${android.os.SystemClock.elapsedRealtime() - gpsWatchStartAt}ms에 첫 위치 수신: " +
                    "provider=${location.provider} accuracy=${if (location.hasAccuracy()) location.accuracy else -1f}m")
            }
            if (location.provider != LocationManager.GPS_PROVIDER) {
                // 나중에 카메라/경로 오탐 분석용으로는 남겨두되, 매번 찍히면 로그가
                // 금방 커지니 몇 초에 한 번만 기록. #문제시 원복
                NavLogger.dThrottled(this, "gps_provider_ignored", 5000L, "[GPS] provider=${location.provider} 무시(GPS_PROVIDER만 사용)")
                return
            }
            if (location.hasAccuracy() && location.accuracy > 50f) {
                if (!gpsFirstGoodLogged) gpsRejectedBeforeGood++
                NavLogger.dThrottled(this, "gps_low_accuracy", 5000L, "[GPS] 정확도 낮아 무시: accuracy=${location.accuracy}m")
                return
            }
            if (!gpsFirstGoodLogged) {
                gpsFirstGoodLogged = true
                NavLogger.d(this, "[GPS시작지연] 구독 후 ${android.os.SystemClock.elapsedRealtime() - gpsWatchStartAt}ms에 쓸 만한 GPS 확보: " +
                    "accuracy=${if (location.hasAccuracy()) location.accuracy else -1f}m (그 전에 정확도 때문에 버린 횟수=$gpsRejectedBeforeGood)")
            }
            val speedKph = (location.speed * 3.6).toInt()
            binding.tvCurrentSpeed?.text = speedKph.toString()
            // v: 재억 재제보 - judgeOverSpeedAlert를 다시 켜서 카카오 자체 음성 안내(+ 카카오
            // 자체 경고음)가 살아났으므로, 우리 자체 경고음(checkOverSpeedWarning, 300~500m/100m
            // "띵띵" 반복 톤)을 카카오 화면에서 같이 울리면 중복이라 꺼둠(호출 자체를 뺌). 티맵
            // 화면(MapActivity) 쪽 checkOverSpeedWarning은 그대로 유지(카카오 SDK가 없어 대체
            // 수단이 없음). #문제시 원복
            if (location.hasBearing() && location.speed > 0.5f) { // v: 화면이 자주 재시작돼서 bearing이 쌓일 시간이 부족했음 - 조건 완화(1.0->0.5) #문제시 원복
                lastKnownBearing = location.bearing
            }
            binding.btnGpsStatus?.text = "GOOD (정확도 ${location.accuracy.toInt()}m)"
            binding.btnGpsStatus?.setTextColor(android.graphics.Color.parseColor("#4CAF50"))
            val gpsManager = KNSDK.sharedGpsManager()
            if (gpsManager != null) {
                if (gpsOnLocationChangedMethod == null) {
                    gpsOnLocationChangedMethod = gpsManager.javaClass.getMethod("onLocationChanged", Location::class.java)
                }
                gpsOnLocationChangedMethod?.invoke(gpsManager, ageCompensated(location))
                kDrLastRealFixAt = System.currentTimeMillis()
                kDrLastRealLoc = Location(location)
                kDrCurve.record(location)
                if (kDrActive) {
                    kDrActive = false
                    GpsLossState.kakaoDr = false
                    NavLogger.d(this, "[추측주행] GPS 복귀 - 추측 ${(System.currentTimeMillis() - kDrStartAt) / 1000}초 종료")
                }
                NavLogger.trace(
                    "gps",
                    "[GPS] KNSDK로 전달됨: lat=${location.latitude} lon=${location.longitude} " +
                        "speed=${location.speed} bearing=${location.bearing} accuracy=${location.accuracy}"
                )
            }
        } catch (e: Exception) {
            NavLogger.e(this, "[GPS] KNSDK GPS 매니저 전달 예외: ${e.message}")
        }
    }

    // v: 신규기능(물리 볼륨버튼으로 안내음량 조절) - 카카오 안내 화면에서만 가로챔.
    // (티맵 화면에서는 재억 요청으로 가로채지 않고 음악 볼륨이 조절됨)
    // v: 재억 제보(2026-09-02) - 길게 누르고 있을 때(event.repeatCount > 0) 더 촘촘하게
    // 움직이도록 반복 여부를 같이 넘김. #문제시 원복
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            VolumeHelper.adjustGuideVolumeByHardwareKey(
                this,
                keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP,
                isRepeat = (event?.repeatCount ?: 0) > 0
            )
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        GuideExclusive.unregisterKakaoActivity(this)
        // v4.24: MapActivity와 동일 이유로 추가. #문제시 원복
        NavLogger.d(this, "[KakaoNaviActivity lifecycle] onDestroy (isFinishing=$isFinishing, isChangingConfigurations=$isChangingConfigurations)")
        try { voiceAssistant.shutdown() } catch (e: Exception) { }
        fasterRouteHandler.removeCallbacksAndMessages(null)
        try { fasterTts?.shutdown() } catch (_: Exception) { }
        // v: 재억 지시(2026-09-27, GPS끊김워치독 추가하면서) - 델리게이트가 자체 Handler
        // 루프를 갖게 됐으니, 화면 종료 시 반드시 멈춰야 액티비티 재생성될 때마다 중복으로
        // 계속 도는 걸 막을 수 있음. #문제시 원복
        try { kakaoGuidanceDelegate?.stopGpsWatchdog() } catch (e: Exception) { }
        kDrHandler.removeCallbacks(kDrTick)
        cancelNavNotification()
        parkedRefresh?.let { parkedHandler.removeCallbacks(it) }
        hudPollHandler.removeCallbacksAndMessages(null)
        // v: 재억 요청(2026-09-02, A안) - 화면이 사라지면 카카오 음량 적용 함수도 해제.
        // (이미 없어진 naviView를 붙잡고 있으면 안 됨) #문제시 원복
        VolumeHelper.kakaoGuideVolumeApplier = null
        VolumeHelper.guideVolumeIndicator = null
        guideVolumeIndicatorHandler.removeCallbacksAndMessages(null)
        com.tmap.nda.miniplayer.MiniPlayerManager.detach()
        try {
            locationManager?.removeUpdates(this)
        } catch (e: Exception) {
            NavLogger.e(this, "[GPS] LocationManager 구독 해제 예외: ${e.message}")
        }
        try {
            val sharedPref = getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
            VolumeHelper.tmapForcedMute = false
            val muted = sharedPref.getBoolean("tmap_muted", false)
            val vol = if (muted) 0 else VolumeHelper.guideVolumePercent(this)
            VolumeHelper.setTmapVolume(this, vol)
            KakaoSdkState.lastAppliedTmapVolume = vol
            NavLogger.d(this, "[음소거] KakaoNaviActivity 종료 - 티맵 볼륨 복원(muted=$muted, vol=$vol)")
        } catch (e: Exception) {
            NavLogger.e(this, "티맵 볼륨 복원 예외: ${e.message}")
        }
        // v: 재억 제보(2026-08-28, 실기기 로그 분석) - 화면 크기 변화 등으로 이 액티비티가
        // 짧은 시간에 여러 번 destroy/recreate되면, 예전 인스턴스의 onDestroy()가 뒤늦게
        // 실행되면서 방금 새로 뜬 인스턴스가 막 등록한 델리게이트까지 같이 지워버릴 수
        // 있었음(무조건 null 처리). 지금 SDK에 등록된 델리게이트가 진짜 "나 자신"일 때만
        // 지우도록 바꿔서, 다른(더 최신) 인스턴스가 등록해놓은 델리게이트를 실수로
        // 지우지 않게 함. #문제시 원복
        try {
            KNSDK.sharedGuidance()?.apply {
                if (guideStateDelegate === kakaoGuidanceDelegate) guideStateDelegate = null
                if (routeGuideDelegate === kakaoGuidanceDelegate) routeGuideDelegate = null
                if (safetyGuideDelegate === kakaoGuidanceDelegate) safetyGuideDelegate = null
                if (voiceGuideDelegate === kakaoGuidanceDelegate) voiceGuideDelegate = null
                if (citsGuideDelegate === kakaoGuidanceDelegate) citsGuideDelegate = null
                if (locationGuideDelegate === kakaoGuidanceDelegate) locationGuideDelegate = null
            }
        } catch (e: Exception) {
            // KNSDK 상태에 따라 델리게이트 해제가 실패해도 앱 동작엔 영향 없음.
        }
    }
}
