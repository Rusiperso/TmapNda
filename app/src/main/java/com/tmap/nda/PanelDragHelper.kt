package com.tmap.nda

import android.content.Context
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 상단 HUD 바 등을 드래그로 옮기는 편집모드 로직. Tmap 화면(MapActivity)과 카카오
 * 화면(KakaoNaviActivity)이 완전히 동일하게 동작해야 한다는 요청(사용자: "기본 UI는
 * 티맵/카카오맵 차등을 주지 말고 동일하게 적용해야돼")에 따라, 원래 MapActivity에만
 * private로 있던 로직을 여기로 옮겨서 두 화면이 같이 씀. #문제시 원복
 */
object PanelDragHelper {
    // 재억 요청 - 앱 전체 팝업을 애플(iOS) 스타일로 맞추면서, "삭제"처럼 되돌릴 수 없는
    // 버튼은 iOS 알림창처럼 빨간 글씨로 구분. RoundedDialogTheme의 colorAccent(파란색)는
    // 모든 버튼에 공통 적용되므로, 위험한 버튼만 이 함수로 show() 직후 개별 덮어씀. #문제시 원복
    fun tintDestructivePositiveButton(dialog: android.app.AlertDialog) {
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(android.graphics.Color.parseColor("#FF453A"))
    }

    // 편집모드는 앱 전체에서 하나만 존재 - 화면(Activity)이 바뀌어도 같은 상태 유지
    var isEditMode = false

    // v19.3.42: 실기기(재억 폰) 직접 붙여서 확인함 - 상단바 표시/숨김 버튼, 주변검색 버튼이
    // 둘 다 화면에서 완전히 사라지고 터치도 안 먹혔던 진짜 원인. bringToFront()만 단독으로
    // 부르면 이 기기/빌드 조합에서는 실제로 다시 그려지지도, 터치 히트테스트가 갱신되지도
    // 않는 것으로 확인됨(reassertKakaoOverlayVisible()에 이미 있던 bringToFront()+
    // requestLayout()+invalidate() 세트만 항상 정상 동작하는 걸 보고 알아냄). bringToFront()를
    // 쓰는 자리는 전부 이 함수로 통일해서 같은 문제가 또 생기지 않게 함. #문제시 원복
    fun forceToFront(view: View) {
        view.bringToFront()
        view.requestLayout()
        view.invalidate()
    }

    // v19.3.30: 재억 요청 - "상단바를 아래로 내리면 지도가 위로 올라와서 자리를 맞바꿔야
    // 하는 거 아니냐, 위에 여백이 남는다". 상단바가 지금 화면 상단/하단 중 어디에
    // 붙어있는지(자석 스냅 결과와 같은 기준) 판정해서, 호출부(MapActivity/KakaoNaviActivity)가
    // 지도 여백을 그에 맞게 다시 계산하게 함. #문제시 원복
    enum class SnapEdge { TOP, BOTTOM, OTHER }

    fun currentSnapEdge(view: View): SnapEdge {
        val parent = view.parent as? View ?: return SnapEdge.OTHER
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val minY = (insets?.top ?: 0).toFloat()
        val maxY = (parent.height - (insets?.bottom ?: 0) - view.height).toFloat().coerceAtLeast(minY)
        val snapPx = 20f * view.resources.displayMetrics.density
        return when {
            view.y - minY < snapPx -> SnapEdge.TOP
            maxY - view.y < snapPx -> SnapEdge.BOTTOM
            else -> SnapEdge.OTHER
        }
    }

    // v19.3.36: 재억 제보(스크린샷) - 상단바를 화면 맨 아래에 붙여두면, 나중에 바 안의
    // 내용(GPS 상태 글자, 검색창 등)이 늘어나 바 자체의 높이가 커질 때 아래쪽(검색창/
    // 안내종료 버튼/≡메뉴)이 화면 밖으로 밀려나 안 보이는 문제. 원인 - 드래그를 놓는
    // "그 순간"의 높이 기준으로만 한 번 클램프(clampAndPreventOverlap)하고 끝이라서, 그 뒤
    // 바 높이가 바뀌어도 위치를 다시 계산하지 않았음(맨 아래 붙어있을 때만 해당 - 맨 위는
    // 위쪽 좌표가 고정이라 아래로만 늘어나서 문제없음). 바 높이가 바뀔 때마다 호출해서,
    // 지금 맨 아래에 붙어있는 상태라면 새 높이 기준으로 Y좌표를 다시 계산해 화면 안으로
    // 되돌리고, 그 위치를 저장해 다음에도 유지되게 함. #문제시 원복
    fun reclampBottomEdgeIfNeeded(context: Context, view: View, keyPrefix: String, isLandscape: Boolean) {
        if (currentSnapEdge(view) != SnapEdge.BOTTOM) return
        val parent = view.parent as? View ?: return
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val minY = (insets?.top ?: 0).toFloat()
        val correctY = (parent.height - (insets?.bottom ?: 0) - view.height).toFloat().coerceAtLeast(minY)
        if (kotlin.math.abs(view.y - correctY) < 1f) return
        view.y = correctY
        val sharedPref = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        val suffix = if (isLandscape) "land" else "port"
        sharedPref.edit().putFloat("${keyPrefix}_y_${suffix}", correctY).apply()
    }

    // v19.3.28: 재억 제보 - 상단바를 맨 위/맨 아래로 끝까지 끌면 NDA 화면(=상태바/제스처
    // 영역 뺀 실제 쓰는 영역) 밖으로 넘어감. 원인 - 기존엔 parent.width/height(화면 전체
    // 물리적 크기, 상태바/네비게이션 바 영역까지 포함)만 기준으로 클램프해서, 그 시스템
    // 영역까지 파고들 수 있었음. 미니플레이어는 안 그런다길래 비교해보니 미니플레이어도
    // 사실 같은 방식이라 원래도 잠재적으로 같은 문제가 있었을 자리 - 이번엔 시스템 바
    // 인셋(WindowInsetsCompat)만큼 클램프 범위를 더 좁혀서 안전 영역 안에만 있게 함. #문제시 원복
    private fun clampAndPreventOverlap(v: View, targetX: Float, targetY: Float, otherViews: List<View>): Pair<Float, Float> {
        var x = targetX
        var y = targetY

        val parent = v.parent as? View
        if (parent != null) {
            val insets = ViewCompat.getRootWindowInsets(v)
                ?.getInsets(WindowInsetsCompat.Type.systemBars())
            val minX = (insets?.left ?: 0).toFloat()
            val minY = (insets?.top ?: 0).toFloat()
            val maxX = (parent.width - (insets?.right ?: 0) - v.width).toFloat().coerceAtLeast(minX)
            val maxY = (parent.height - (insets?.bottom ?: 0) - v.height).toFloat().coerceAtLeast(minY)
            x = x.coerceIn(minX, maxX)
            y = y.coerceIn(minY, maxY)

            // v19.3.28: 재억 요청 - "자석처럼 상단에 착 붙는 기능". 가장자리(안전영역 기준)
            // 근처까지 끌고 오면 몇 픽셀 오차를 무시하고 정확히 그 가장자리에 딱 붙게 함.
            // #문제시 원복
            val snapPx = 20f * v.resources.displayMetrics.density
            if (x - minX < snapPx) x = minX
            if (maxX - x < snapPx) x = maxX
            if (y - minY < snapPx) y = minY
            if (maxY - y < snapPx) y = maxY
        }

        val targetRect = android.graphics.RectF(x, y, x + v.width, y + v.height)
        for (other in otherViews) {
            if (other.visibility == View.VISIBLE) {
                val otherRect = android.graphics.RectF(other.x, other.y, other.x + other.width, other.y + other.height)
                if (android.graphics.RectF.intersects(targetRect, otherRect)) {
                    val rectX = android.graphics.RectF(x, v.y, x + v.width, v.y + v.height)
                    val rectY = android.graphics.RectF(v.x, y, v.x + v.width, y + v.height)

                    val canMoveX = !android.graphics.RectF.intersects(rectX, otherRect)
                    val canMoveY = !android.graphics.RectF.intersects(rectY, otherRect)

                    if (canMoveX && !canMoveY) {
                        y = v.y
                    } else if (!canMoveX && canMoveY) {
                        x = v.x
                    } else {
                        x = v.x
                        y = v.y
                    }
                    targetRect.set(x, y, x + v.width, y + v.height)
                }
            }
        }
        return Pair(x, y)
    }

    // v19.3.26: 재억 제보 확인(로그로 확정) - "UI 편집" 버튼 자체는 정상 토글되는데, 상단바를
    // 눌러도 makeDraggable의 터치리스너에 ACTION_DOWN이 아예 안 찍힘. 원인 - llLeftHudPanel
    // 안에는 글자 잘림 방지용으로 넣어둔 HorizontalScrollView(llTopBarRow) 하나가 거의 전체
    // 면적을 차지하는데, 이 스크롤뷰가 편집모드에서도(비활성화해도) 가로 드래그 제스처를
    // 자기가 먼저 가로채서, 정작 부모인 llLeftHudPanel까지 터치가 "떨어져 나오지" 않음.
    // 그래서 touchSource(실제로 리스너를 붙일 뷰, 기본은 view 자신)와 view(실제로 움직일
    // 대상)를 분리 - 호출부에서 touchSource로 llTopBarRow를 넘기면, 거기서 받은 터치로
    // llLeftHudPanel을 움직이게 함. #문제시 원복
    fun makeDraggable(
        context: Context,
        view: View,
        keyPrefix: String,
        isLandscape: Boolean,
        otherViews: List<View> = emptyList(),
        touchSource: View = view,
        // v19.3.30: 재억 요청 - 상단바를 옮기고 손을 떼는 순간(위치가 확정되는 순간)
        // 호출부가 반응해서 지도 여백을 다시 계산할 수 있게 하는 콜백. #문제시 원복
        onSettled: (() -> Unit)? = null
    ) {
        var dX = 0f
        var dY = 0f

        touchSource.setOnTouchListener { _, event ->
            // v19.3.25: 재억 제보(카카오/티맵 둘 다 "UI 편집" 눌러도 안 움직임) 진단용 임시
            // 로그 - 터치가 이 뷰까지 아예 도달하는지, 그 시점 isEditMode가 뭔지 확인.
            // 원인 확인되면 지워도 됨. #문제시 원복
            if (event.action == MotionEvent.ACTION_DOWN) {
                NavLogger.d(context, "[UI편집진단] $keyPrefix 터치다운 도달(source=${touchSource.javaClass.simpleName}), isEditMode=$isEditMode")
            }
            if (!isEditMode) return@setOnTouchListener false

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dX = view.x - event.rawX
                    dY = view.y - event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val rawX = event.rawX + dX
                    val rawY = event.rawY + dY
                    val (clampedX, clampedY) = clampAndPreventOverlap(view, rawX, rawY, otherViews)

                    view.animate()
                        .x(clampedX)
                        .y(clampedY)
                        .setDuration(0)
                        .start()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val sharedPref = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                    val suffix = if (isLandscape) "land" else "port"
                    sharedPref.edit()
                        .putFloat("${keyPrefix}_x_${suffix}", view.x)
                        .putFloat("${keyPrefix}_y_${suffix}", view.y)
                        .apply()
                    onSettled?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    // v19.3.37: 재억 요청 - 상단바 표시/숨김 플로팅 버튼은 "UI 편집" 모드를 따로 켜지 않아도
    // 언제든 그 자리에서 길게(1초) 누르면 바로 드래그해서 옮길 수 있어야 함(짧게 누르면
    // 원래 기능 = 토글). isEditMode에 안 걸리는 별도 함수 - 버튼을 누르고 1초 안에 손을 떼거나
    // 손가락이 크게 움직이면(=드래그 시도로 간주) 탭으로 안 치고 그냥 취소. 1초가 차면 그때부터
    // 드래그 시작, 손을 뗄 때 위치 저장(다른 플로팅 버튼과 같은 키 형식이라 restorePosition을
    // 그대로 재사용 가능). #문제시 원복
    fun makeLongPressDraggable(
        context: Context,
        view: View,
        keyPrefix: String,
        isLandscape: Boolean,
        // v19.3.42: 재억 실기기에서 확인 - 이 버튼을 상단바(llLeftHudPanel) 위로 끌어다 놓으면
        // forceToFront()로도 안 풀리는 터치 우선순위 문제가 남아있었음(상단바 쪽이 계속
        // 터치를 먼저 가져감). 근본적으로 애초에 겹치는 자리로 못 가게 막는 게 더 확실해서,
        // 경유지/카테고리 버튼처럼 otherViews(겹치면 안 되는 뷰 목록)를 받아 여기서도
        // 충돌 회피(clampAndPreventOverlap)에 그대로 활용. #문제시 원복
        otherViews: List<View> = emptyList(),
        longPressMs: Long = 1000L,
        onTap: () -> Unit
    ) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var dX = 0f
        var dY = 0f
        var downX = 0f
        var downY = 0f
        var dragging = false
        var longPressRunnable: Runnable? = null
        val touchSlop = 12f * view.resources.displayMetrics.density

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    // v19.3.41: 재억 제보 - 이 버튼을 상단바 쪽으로 옮기면 상단바 "뒤"로
                    // 숨어버리고, 안 보이는데도 그 자리 터치를 계속 이 버튼이 먼저 가져가서
                    // 상단바 가로스크롤이 그 부분만 안 먹히는 문제까지 같이 생겼음(elevation을
                    // 더 높게 줘도 형제 뷰 사이의 실제 그리기 순서까지는 보장 안 됐던 것으로
                    // 보임). 터치가 닿는 즉시 무조건 맨 앞으로 올려서 항상 보이고 항상
                    // 눌리게 함. #문제시 원복
                    forceToFront(view)
                    dragging = false
                    downX = event.rawX
                    downY = event.rawY
                    dX = view.x - event.rawX
                    dY = view.y - event.rawY
                    longPressRunnable = Runnable {
                        dragging = true
                        view.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120).start()
                        // v19.3.40: 재억 제보 - 버튼이 커지는 것만으론 지금 이동모드로
                        // 들어갔는지 잘 안 느껴짐. 토스트로 명확하게 알려줌. #문제시 원복
                        android.widget.Toast.makeText(context, "이동 모드 - 원하는 위치에서 손을 떼세요", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    handler.postDelayed(longPressRunnable!!, longPressMs)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) {
                        val moved = kotlin.math.hypot((event.rawX - downX).toDouble(), (event.rawY - downY).toDouble())
                        if (moved > touchSlop) {
                            longPressRunnable?.let { handler.removeCallbacks(it) }
                        }
                        return@setOnTouchListener true
                    }
                    val rawX = event.rawX + dX
                    val rawY = event.rawY + dY
                    val (clampedX, clampedY) = clampAndPreventOverlap(view, rawX, rawY, otherViews)
                    view.x = clampedX
                    view.y = clampedY
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressRunnable?.let { handler.removeCallbacks(it) }
                    if (dragging) {
                        view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        val sharedPref = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
                        val suffix = if (isLandscape) "land" else "port"
                        sharedPref.edit()
                            .putFloat("${keyPrefix}_x_${suffix}", view.x)
                            .putFloat("${keyPrefix}_y_${suffix}", view.y)
                            .apply()
                    } else if (event.action == MotionEvent.ACTION_UP) {
                        onTap()
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    // v: 재억 요청(2026-09-20) - "UI 편집" 모드를 없애고, 상단바를 꾹 눌러 끌면 바로 옮겨지게 함.
    // 상단바 안의 버튼/스크롤이 터치를 먼저 가져가서 뷰 자체 리스너로는 안 되므로, 액티비티의
    // dispatchTouchEvent 맨 앞에서 호출해 씀 - 상단바 안을 0.7초 가만히 누르고 있으면 그때부터
    // 이동 모드(자식들에겐 취소 신호를 보내 버튼이 눌리지 않게 함). 손을 떼면 위/아래 가까운 가장자리에
    // 붙고 위치가 저장됨(기존 restorePosition과 같은 키). #문제시 원복
    class TopBarLongPressDrag(
        private val context: Context,
        private val panel: View,
        private val keyPrefix: String,
        private val isLandscape: Boolean,
        private val onSettled: () -> Unit
    ) {
        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        private val slop = 10f * panel.resources.displayMetrics.density
        private var armed = false
        private var dragging = false
        private var downY = 0f
        private var startY = 0f
        private var lastEvent: MotionEvent? = null
        private var superDispatch: ((MotionEvent) -> Boolean)? = null
        private val fire = Runnable {
            if (!armed) return@Runnable
            dragging = true
            lastEvent?.let { e ->
                val cancel = MotionEvent.obtain(e)
                cancel.action = MotionEvent.ACTION_CANCEL
                superDispatch?.invoke(cancel)
                cancel.recycle()
            }
            panel.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            panel.animate().alpha(0.8f).setDuration(120).start()
        }

        private fun bounds(): Pair<Float, Float> {
            val parent = panel.parent as? View
            val insets = ViewCompat.getRootWindowInsets(panel)?.getInsets(WindowInsetsCompat.Type.systemBars())
            val minY = (insets?.top ?: 0).toFloat()
            val maxY = ((parent?.height ?: 0) - (insets?.bottom ?: 0) - panel.height).toFloat().coerceAtLeast(minY)
            return minY to maxY
        }

        /** 이 터치를 이동 모드가 가져갔으면 true(호출한 쪽은 그대로 끝내야 함). */
        fun dispatch(ev: MotionEvent, superDispatch: (MotionEvent) -> Boolean): Boolean {
            this.superDispatch = superDispatch
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val rect = android.graphics.Rect()
                    val inside = panel.visibility == View.VISIBLE && panel.getGlobalVisibleRect(rect) &&
                        rect.contains(ev.rawX.toInt(), ev.rawY.toInt())
                    armed = inside
                    dragging = false
                    if (inside) {
                        downY = ev.rawY
                        startY = panel.y
                        lastEvent?.recycle()
                        lastEvent = MotionEvent.obtain(ev)
                        handler.postDelayed(fire, 700L)
                    }
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging) {
                        val (minY, maxY) = bounds()
                        panel.y = (startY + (ev.rawY - downY)).coerceIn(minY, maxY)
                        return true
                    }
                    if (armed && kotlin.math.abs(ev.rawY - downY) > slop) {
                        handler.removeCallbacks(fire)
                        armed = false
                    }
                    lastEvent?.recycle()
                    lastEvent = MotionEvent.obtain(ev)
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(fire)
                    armed = false
                    if (!dragging) return false
                    dragging = false
                    panel.animate().alpha(1f).setDuration(120).start()
                    val (minY, maxY) = bounds()
                    val toTop = panel.y + panel.height / 2f < (minY + maxY + panel.height) / 2f
                    val targetY = if (toTop) minY else maxY
                    panel.y = targetY
                    panel.x = 0f
                    val suffix = if (isLandscape) "land" else "port"
                    context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).edit()
                        .putFloat("${keyPrefix}_x_${suffix}", 0f)
                        .putFloat("${keyPrefix}_y_${suffix}", targetY)
                        .apply()
                    onSettled()
                    return true
                }
            }
            return false
        }
    }

    // v19.3.39: 재억 요청 - 상단바(llLeftHudPanel)는 폭이 화면 전체(match_parent)라 좌우로는
    // 움직일 데가 없고, 위/아래 딱 두 자리 중 하나로만 쓰이는 게 실제 사용 패턴("지도 한가운데
    // 걸쳐두고 쓸 사람은 없다"는 재억 지적). 그래서 자유 드래그 대신, "이동" 핸들을 누르면
    // 지금 반대쪽 가장자리로 한 번에 옮겨주는 버튼으로 바꿈. #문제시 원복
    fun snapPanelToOppositeEdge(context: Context, view: View, keyPrefix: String, isLandscape: Boolean, onSettled: (() -> Unit)? = null) {
        val parent = view.parent as? View ?: return
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val minY = (insets?.top ?: 0).toFloat()
        val maxY = (parent.height - (insets?.bottom ?: 0) - view.height).toFloat().coerceAtLeast(minY)
        // 지금 아래쪽에 있으면 위로, 그 외(위쪽/애매한 위치)는 아래로 - 기본값은 아래쪽
        val movingToTop = currentSnapEdge(view) == SnapEdge.BOTTOM
        val targetY = if (movingToTop) minY else maxY
        view.x = 0f
        view.y = targetY
        val sharedPref = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        val suffix = if (isLandscape) "land" else "port"
        sharedPref.edit()
            .putFloat("${keyPrefix}_x_${suffix}", 0f)
            .putFloat("${keyPrefix}_y_${suffix}", targetY)
            .apply()
        // v19.3.43: 재억 요청 - 플로팅 버튼 이동할 때처럼, 상단바가 실제로 옮겨졌다는 걸
        // 짧은 문구로 알려줌. #문제시 원복
        android.widget.Toast.makeText(
            context,
            if (movingToTop) "상단바를 위로 옮겼습니다" else "상단바를 아래로 옮겼습니다",
            android.widget.Toast.LENGTH_SHORT
        ).show()
        onSettled?.invoke()
    }

    /** 이동 핸들에 표시할 화살표 - 지금 눌렀을 때 어느 방향으로 움직일지를 보여줌. */
    fun dragHandleArrow(view: View): String =
        if (currentSnapEdge(view) == SnapEdge.BOTTOM) "▲" else "▼"

    fun restorePosition(context: Context, view: View, keyPrefix: String, isLandscape: Boolean, otherViews: List<View> = emptyList()) {
        val sharedPref = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        val suffix = if (isLandscape) "land" else "port"
        val x = sharedPref.getFloatSafe("${keyPrefix}_x_${suffix}", -1f)
        val y = sharedPref.getFloatSafe("${keyPrefix}_y_${suffix}", -1f)

        if (x != -1f && y != -1f) {
            val (clampedX, clampedY) = clampAndPreventOverlap(view, x, y, otherViews)
            view.x = clampedX
            view.y = clampedY
        }
    }

    // v3.9: "UI 편집" 버튼 클릭 처리를 공용화 - Tmap/카카오 화면이 완전히 동일하게 동작.
    // v3.10: confirmButton(항상 화면에 떠있는 체크 버튼) 추가 - 편집모드 켜지면 더보기
    // 패널이 닫히고 ≡ 버튼도 비활성화돼서 "편집 끝내기"를 누를 방법이 아예 없어지는
    // 버그가 있었음(사용자 지적). 이 체크 버튼은 항상 최상단에 떠서 언제든 편집을 끝낼
    // 수 있게 함 - toggleButton과 confirmButton 둘 다 같은 종료 로직을 공유. #문제시 원복
    // v4.6: 더보기 팝업을 항상 메뉴(≡) 버튼 근처에 붙임 - 상단바가 가로스크롤
    // 구조로 바뀌면서, 버튼의 실제 화면 위치가 "화면 오른쪽 끝"이 아닐 수 있는데
    // 팝업은 고정 마진(top|end)으로 화면 끝에 떠서 서로 멀리 떨어져 보이던 문제
    // (사용자 지적: "메뉴 옆에 붙이라니까 화면 구석에 떠있다"). 버튼을 누르는 그
    // 순간의 실제 화면 좌표를 계산해서 팝업을 거기 맞춰 이동시킴. #문제시 원복
    fun positionPopupNearAnchor(root: View, anchor: View, popup: View) {
        // v8.8: 로그 전송 버튼이 메뉴 왼쪽에 추가되면서 팝업이 버튼 아래가 아니라 살짝
        // 왼쪽에 뜨는 문제 제보(재억) - popup.post{} 한 번만으로는 팝업이 GONE에서
        // VISIBLE로 막 전환된 직후라 measuredWidth가 실제 최종 레이아웃 폭과 다를 수
        // 있었음(특히 ScrollView는 UNSPECIFIED 측정 시 내부 LinearLayout 폭을 그대로
        // 못 반영하는 경우가 있음). doOnPreDraw로 실제 레이아웃이 한 번 더 확정된
        // 뒤의 진짜 width/height를 쓰도록 변경. #문제시 원복
        popup.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                popup.viewTreeObserver.removeOnPreDrawListener(this)
                val anchorLoc = IntArray(2)
                val rootLoc = IntArray(2)
                anchor.getLocationOnScreen(anchorLoc)
                root.getLocationOnScreen(rootLoc)

                val popupWidth = popup.width.takeIf { it > 0 } ?: popup.measuredWidth
                val popupHeight = popup.height.takeIf { it > 0 } ?: popup.measuredHeight

                var targetX = (anchorLoc[0] - rootLoc[0] + anchor.width - popupWidth).toFloat()
                var targetY = (anchorLoc[1] - rootLoc[1] + anchor.height + 8).toFloat()

                val maxX = (root.width - popupWidth).toFloat().coerceAtLeast(0f)
                val maxY = (root.height - popupHeight).toFloat().coerceAtLeast(0f)
                targetX = targetX.coerceIn(0f, maxX)
                targetY = targetY.coerceIn(0f, maxY)

                popup.x = targetX
                popup.y = targetY
                return true
            }
        })
    }

    fun wireEditToggleButton(
        context: android.content.Context,
        button: android.widget.Button,
        secondaryPanel: View?,
        moreMenuButton: View?,
        confirmButton: View? = null,
        draggablePanel: android.view.ViewGroup? = null,
        dragHandle: View? = null
    ) {
        fun setEditMode(enabled: Boolean) {
            // v19.3.25: 위 makeDraggable 진단 로그와 짝 - 버튼이 실제로 눌렸는지, 그때
            // isEditMode가 어느 값에서 어느 값으로 바뀌는지 확인용. #문제시 원복
            NavLogger.d(context, "[UI편집진단] 버튼 클릭, isEditMode ${isEditMode} -> $enabled")
            isEditMode = enabled
            // 편집모드일 때 보조패널이 열려있으면 패널 전체 높이가 커져서 드래그 가능
            // 범위가 줄어드는 문제 방지 - 편집모드 켤 때도 강제로 접음
            secondaryPanel?.visibility = View.GONE
            moreMenuButton?.isEnabled = !isEditMode
            moreMenuButton?.alpha = if (isEditMode) 0.4f else 1.0f
            confirmButton?.visibility = if (isEditMode) View.VISIBLE else View.GONE
            // v19.3.27: 재억 제보 - 상단바 안 가로스크롤이 드래그 터치를 계속 가로채서
            // makeDraggable의 touchSource 대응만으로는 안 풀림. 편집모드일 때만 뜨는
            // 별도 "이동" 핸들 버튼을 확인체크(✓) 버튼처럼 항상 최상단에 띄워서, 그걸
            // 누르고 끌면 확실하게 움직이게 함. #문제시 원복
            dragHandle?.visibility = if (isEditMode) View.VISIBLE else View.GONE
            // v4.0: 자식 버튼/입력창이 터치를 먼저 가로채서, 빈 공간(아이콘·글자가 없는
            // 곳)만 눌러야 드래그되던 문제(사용자 지적 3번). 편집모드 켤 때 안의 모든 뷰를
            // 비활성화해서 어디를 눌러도 상단바 자체의 드래그가 먹히게 함. #문제시 원복
            draggablePanel?.let { setDescendantsEnabled(it, !isEditMode) }
            // v19.3.29: 재억 제보 - v19.3.28에서 이동 핸들을 상단바(draggablePanel) 안으로
            // 옮기고 나니, 바로 위 setDescendantsEnabled가 상단바의 "모든" 자손을 비활성화할
            // 때 핸들도 같이 걸려서 편집모드에서 핸들 자체가 안 보임/안 눌림(비활성 상태라
            // 배경 드로어블이 제대로 안 그려짐). 핸들은 상단바의 일부이면서 동시에 항상
            // 눌려야 하는 예외라, 바로 뒤에서 다시 강제로 활성화함. #문제시 원복
            dragHandle?.isEnabled = true
            dragHandle?.isClickable = true
            if (isEditMode) {
                button.text = "UI 편집 종료"
                android.widget.Toast.makeText(context, "패널 아무 곳이나 눌러서 드래그하고, 우측 상단 체크(✓)를 눌러 확정하세요", android.widget.Toast.LENGTH_LONG).show()
            } else {
                button.text = "UI 편집"
                android.widget.Toast.makeText(context, "위치가 저장됐습니다", android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        button.setOnClickListener { setEditMode(!isEditMode) }
        confirmButton?.setOnClickListener { setEditMode(false) }
    }

    private fun setDescendantsEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        // enabled=false만으론 클릭 가능한 뷰가 터치를 여전히 소비해버려서(안드로이드
        // 표준 동작 - 비활성 상태여도 clickable이면 onTouchEvent가 true를 반환), 부모의
        // 드래그 리스너로 터치가 안 넘어감. clickable도 같이 꺼야 실제로 통과됨.
        if (view !is android.view.ViewGroup) {
            view.isClickable = enabled
            view.isLongClickable = enabled
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                setDescendantsEnabled(view.getChildAt(i), enabled)
            }
        }
    }

    // v3.9: 앱 설정 다이얼로그도 공용화. touchLockOverlay는 Tmap 화면에만 있는
    // 개념(카카오 화면은 자체 지도 제스처를 씀)이라 null이면 그 체크박스만 건너뜀. #문제시 원복
    // v19.3.32: 재억 요청 - 실기기 테스트(우리 쪽이든 재억이든) 도중 앱 데이터가 날아가는
    // 사고가 있었음("pm clear로 즐겨찾기/API키 전부 삭제됨" 사고). 언제든 복구할 수 있게
    // 설정/즐겨찾기/API키를 통째로 파일 하나로 내보내고(공유해서 구글드라이브/이메일 등에
    // 보관) 다시 불러오는 기능 추가. #문제시 원복
    fun showAppSettingsDialog(
        context: android.app.Activity,
        touchLockOverlay: View?,
        onRestoreRequested: (() -> Unit)? = null,
        onDayNightChanged: (() -> Unit)? = null,
        onSaved: (() -> Unit)? = null
    ) {
        val pref = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE)
        // v: 체크박스 -> 토글 스위치로 전환(재억 요청). 아울러 "체크=활성화, 빈칸=비활성화"로
        // 의미를 전부 통일. 이전엔 이름에 "끄기"가 들어간 두 항목(경고음, 이동식카메라 감속)이
        // 반대 의미였는데(체크할수록 기능이 꺼짐), 이게 혼란의 원인이었음. 저장되는 값(키 이름)은
        // 기존 코드와의 호환을 위해 그대로 두고, 화면에 보이는 스위치 상태/저장 시 대입만
        // 뒤집어서 "스위치 켜짐=그 줄 이름대로 작동"이 되도록 맞춤. #문제시 원복
        val checkBox = android.widget.Switch(context).apply {
            text = "속도 10% 초과 시 경고음"
            // v: 재억 요청 - 기본값을 켜짐으로 변경(기존 false -> true)
            isChecked = pref.getBoolean("over_speed_warning_enabled", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 16, 40, 32)
        }
        // v: 재억 요청("최소 안내") - 처음엔 항목별(과속카메라/신호위반 등) 토글 여러 개로
        // 만들었는데, 사람들이 헷갈릴 것 같다는 지적으로 다 걷어내고 스위치 하나로 단순화.
        // 카카오 음성을 종류(KNVoiceCode)별로 진짜 걸러내는 shouldPlayVoiceGuide에서 처리함
        // (자세한 내용은 KakaoGuidanceDelegate.shouldPlayVoiceGuide 참고). #문제시 원복
        val kakaoMinimalGuideCheckBox = android.widget.Switch(context).apply {
            text = "최소 안내 (회전/카메라 등 핵심만 안내)"
            isChecked = pref.getBoolean("kakao_minimal_guide_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // 자동 길안내 주행(시험): 켜면 고속도로 분기점·도시고속도로 진출 안내를 갈림길로 내보내고
        // 도로등급을 콤마로 보내서, 콤마가 80 이상 도로에서 2km 전부터 반응하게 함(시내는 제외). #문제시 원복
        val autoNaviDriveCheckBox = android.widget.Switch(context).apply {
            text = "자동 길안내 주행 (시험) - 갈림길·출구를 미리 따라가기"
            isChecked = pref.getBoolean("auto_navi_drive_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // 깜빡이 켜기 허용(시험): 켜면 콤마가 자동 차선변경 때 차량 깜빡이를 직접 켬. 확인된 차종만 동작. #문제시 원복
        val autoBlinkerCheckBox = android.widget.Switch(context).apply {
            text = "깜빡이 켜기 허용 (시험) - 자동 차선변경 때 깜빡이 먼저 켜기"
            isChecked = pref.getBoolean("auto_blinker_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val disableMobileCamCheckBox = android.widget.Switch(context).apply {
            text = "이동식카메라 감속"
            // 저장값(mobile_cam_slowdown_disabled)은 "꺼졌는지 여부"라 의미가 반대이므로
            // 화면에는 반전해서 보여줌(스위치 켜짐 = 감속 기능이 켜짐)
            isChecked = !pref.getBoolean("mobile_cam_slowdown_disabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v4.0: 상단바 이벤트(카메라/구간단속/방지턱) 표시 켜고 끄기 - 모바일 화면은
        // 좁아서 부담스러울 수 있어 옵션으로 제공 (사용자 지적 6번). #문제시 원복
        val showTopBarEventCheckBox = android.widget.Switch(context).apply {
            text = "상단바에 이벤트(카메라/구간단속/방지턱) 표시"
            isChecked = pref.getBoolean("topbar_event_enabled", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v4.13: 차선 안내(추천 차선 하이라이트) 오버레이 켜고 끄기 - 사용자 요청 3번.
        // v5.4: Tmap 쪽에서 켜고/끄기, 카카오 쪽에서 켜고/끄기를 각각 독립적으로 할 수
        // 있게(사용자 설명: 티맵 ON+카카오 OFF → 티맵 오버레이만, 티맵 OFF+카카오 ON →
        // 카카오 오버레이만, 둘 다 ON → 둘 다 가능 - 화면에 뜨는 오버레이 자체는 하나).
        // #문제시 원복
        // v: 사용자 요청(2026-08-10) - 카카오 화면에는 차선 오버레이를 아예 안 띄우기로 해서,
        // 이 체크박스(카카오용)는 UI에서 제거. Tmap용만 남김. #문제시 원복
        val showLaneOverlayTmapCheckBox = android.widget.Switch(context).apply {
            text = "차선 안내 오버레이 표시 (Tmap 화면 한정)"
            isChecked = pref.getBoolean("lane_overlay_tmap_enabled", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v: 재억 요청(2026-09-15) - 사고/공사구간, 긴급차량 접근 자동 알림 표시 켜고 끄기.
        // #문제시 원복
        val accidentAlertCheckBox = android.widget.Switch(context).apply {
            text = "사고/공사구간 알림 표시"
            isChecked = pref.getBoolean("accident_alert_enabled", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // 재억 요청(2026-11-08): 앱이 뒤에 있어도 앞쪽 사고를 팝업으로 알림(스위치를 켜면 알림이 계속 떠 있음). #문제시 원복
        val bgIncidentCheckBox = android.widget.Switch(context).apply {
            text = "앱이 뒤에 있어도 사고 팝업"
            isChecked = pref.getBoolean(IncidentRepository.PREF_BG, false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val emergencyAlertCheckBox = android.widget.Switch(context).apply {
            text = "긴급차량 접근 알림 표시"
            isChecked = pref.getBoolean("emergency_alert_enabled", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v: 재억 요청(2026-09-15) - 스쿨존(어린이보호구역) 회피. 추천/고속도로/무료도로
        // 중 뭘 고르든 항상 같이 적용됨(RouteAvoidSettings에서 avoidOption에 비트로 더해줌). #문제시 원복
        val avoidSchoolZoneCheckBox = android.widget.Switch(context).apply {
            text = "스쿨존(어린이보호구역) 회피"
            isChecked = RouteAvoidSettings.getAvoidSchoolZone(context)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v5.2: 초기 설정화면(MainActivity)에 있던 항목을 여기로 이동 - 매번 앱 처음 켤 때만
        // 보이는 화면이라 여기 있을 이유가 없었음(사용자 지적). SharedPreferences 키는
        // 그대로(USE_KM_DISTANCE_FORMAT) 써서 기존 저장값/읽는 쪽 코드는 안 건드림. #문제시 원복
        val distanceFormatKmCheckBox = android.widget.Switch(context).apply {
            text = "1000m 이상일 때 km 단위로 거리 표시"
            isChecked = pref.getBoolean("USE_KM_DISTANCE_FORMAT", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v: 신규기능(미니 플레이어) - 재억 요청(2026-08-28). 기본값 켜짐(true). #문제시 원복
        val showMiniPlayerCheckBox = android.widget.Switch(context).apply {
            text = "미니 플레이어 표시 (지금 재생 중인 음악)"
            isChecked = pref.getBoolean(com.tmap.nda.miniplayer.MiniPlayerManager.PREF_KEY_ENABLED, true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v19.3.44: 재억 요청 - 상단바 표시/숨김 플로팅 버튼을 기본적으로 안 보이게 해두고,
        // 필요한 사람만 여기서 켜서 쓰게 함. 기본값 꺼짐(false). #문제시 원복
        val showToggleTopPanelButtonCheckBox = android.widget.Switch(context).apply {
            text = "상단바 표시/숨김 플로팅 버튼 보이기"
            isChecked = pref.getBoolean("show_toggle_top_panel_button", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v: 재억 요청(2026-09-15) - 차량 USB(AA 액세서리 모드) 연결시 폰 화면을 검게
        // 덮는 기능. 엔미러 안 쓰는 사람에게도 적용될 수 있어서 기본값 꺼짐(false),
        // 필요한 사람만 켜서 쓰게 함. #문제시 원복
        val blackScreenOnUsbConnectCheckBox = android.widget.Switch(context).apply {
            text = "차량 연결시 폰 화면 블랙 처리"
            isChecked = pref.getBoolean("black_screen_on_usb_connect", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val unlockMapTouchCheckBox = if (touchLockOverlay != null) {
            android.widget.Switch(context).apply {
                text = "티맵 터치 잠금 해제 (핀치줌/드래그 허용)"
                isChecked = pref.getBoolean("map_touch_unlocked", false)
                setTextColor(android.graphics.Color.WHITE)
                setPadding(40, 0, 40, 32)
            }
        } else null

        // v: 신규기능(목적지 반경 도착알림) - 재억 요청으로 기본 기능에 바로 넣지 않고
        // 켜고 끄는 옵션으로 추가. ArrivalRadiusAlert.KEY_ENABLED와 동일한 키 사용. #문제시 원복
        val arrivalRadiusAlertCheckBox = android.widget.Switch(context).apply {
            text = "목적지 근처 도착 알림 (소리+진동)"
            isChecked = pref.getBoolean("arrival_radius_alert_enabled", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }

        // v: 신규기능(경유지/카테고리 버튼 표시) - 재억 요청으로 켜고 끄는 옵션 추가.
        // 기본값 켜짐(true). #문제시 원복
        // v: 재억 지적(2026-08-26) - 경유지/카테고리를 한 스위치로 묶어놓으면 하나만 끄고
        // 싶을 때 방법이 없음. 두 개로 분리. #문제시 원복
        val showWaypointButtonCheckBox = android.widget.Switch(context).apply {
            text = "경유지 버튼 표시"
            isChecked = pref.getBoolean("show_waypoint_button", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val showCategoryButtonCheckBox = android.widget.Switch(context).apply {
            text = "카테고리 버튼 표시"
            isChecked = pref.getBoolean("show_category_button", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // 재억 요청(2026-09-28): 상단바 ≡ 메뉴 버튼을 즐겨찾기/주변 같은 아이콘으로 떼어내 자유롭게
        // 옮기는 옵션. 기본값 꺼짐(false). #문제시 원복
        val detachMenuButtonCheckBox = android.widget.Switch(context).apply {
            text = "메뉴버튼 분리"
            isChecked = pref.getBoolean(MenuButtonDetach.PREF_KEY, false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // 재억 요청(2026-09-28): 즐겨찾기/주변/경유지/취소/메뉴 아이콘을 실수로 옮기지 않게 잠금. 기본 꺼짐. #문제시 원복
        val lockQuickIconsCheckBox = android.widget.Switch(context).apply {
            text = "아이콘 위치 잠금"
            isChecked = pref.getBoolean(QuickIconGrid.LOCK_PREF_KEY, false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // 재억 요청(2026-09-28): 길안내/메뉴/설정 등 모든 팝업 카드와 오버레이 창을 실수로 옮기지 않게 잠금. 기본 꺼짐. #문제시 원복
        val lockPopupsCheckBox = android.widget.Switch(context).apply {
            text = "팝업 위치 잠금"
            isChecked = pref.getBoolean(PopupCard.LOCK_PREF_KEY, false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val showFavoritesButtonCheckBox = android.widget.Switch(context).apply {
            text = "즐겨찾기 버튼 표시"
            isChecked = pref.getBoolean("show_favorites_button", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val showCarrotButtonCheckBox = android.widget.Switch(context).apply {
            text = "당근 접속 버튼 (콤마 ip:7000)"
            isChecked = pref.getBoolean("show_carrot_button", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val manualUpdateOnlyCheckBox = android.widget.Switch(context).apply {
            text = "수동 업데이트만 (메뉴에서 직접 눌러야 확인)"
            isChecked = pref.getBoolean("manual_update_only", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val mapCenterModeCheckBox = android.widget.Switch(context).apply {
            text = "내 차 위치 정중앙 (끄면 운전자 쪽)"
            isChecked = pref.getBoolean("map_center_exact", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        // v: 신규기능(경유지 취소 버튼) - 재억 요청으로 켜고끄기 옵션 추가. 꺼두면 경유지가
        // 있어도 취소 버튼 자체가 안 뜸. #문제시 원복
        val showCancelWaypointButtonCheckBox = android.widget.Switch(context).apply {
            text = "경유지 취소 버튼 표시"
            isChecked = pref.getBoolean("show_cancel_waypoint_button", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }

        // v8.7: v8.5 조사로 확인된 Tmap MapLayerType(Default/Aerial) API를 사용자가 켜고 끌 수
        // 있게 노출. 카카오 화면엔 이런 API 자체가 없어서 Tmap 화면 한정 문구를 명시. #문제시 원복
        val satelliteViewCheckBox = android.widget.Switch(context).apply {
            text = "티맵 위성지도 보기"
            isChecked = pref.getBoolean("tmap_satellite_view_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }

        // 네이버 길안내 지도를 위성지도로 볼지(기본 꺼짐). 티맵 위성지도 설정과는 별개.
        val naverSatelliteViewCheckBox = android.widget.Switch(context).apply {
            text = "네이버 지도 위성지도 보기"
            isChecked = pref.getBoolean("naver_satellite_view_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }

        val naverTrafficCheckBox = android.widget.Switch(context).apply {
            text = "네이버 지도 교통 정보 표시"
            isChecked = pref.getBoolean("naver_traffic_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val naverMinimalGuideCheckBox = android.widget.Switch(context).apply {
            text = "최소 안내 (말하는 횟수 줄이기)"
            isChecked = pref.getBoolean("naver_minimal_guide_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val naverFlatCheckBox = android.widget.Switch(context).apply {
            text = "네이버 지도 평면으로 보기"
            isChecked = pref.getBoolean("naver_flat_view_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }

        // 네이버/카카오 전용 옵션을 길안내 화면 메뉴(☰)에 묶을지. 켜면(기본) 옵션이 그 메뉴로 가고 설정 창은 단순해지며,
        // 끄면 옵션이 설정 창의 "네이버 설정"/"카카오 설정" 탭에 나온다.
        val naverBundleSwitch = android.widget.Switch(context).apply {
            text = "네이버 옵션을 길안내 메뉴(☰)에 묶기"
            isChecked = pref.getBoolean("naver_options_in_menu", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val kakaoBundleSwitch = android.widget.Switch(context).apply {
            text = "카카오 옵션을 길안내 메뉴(☰)에 묶기"
            isChecked = pref.getBoolean("kakao_options_in_menu", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }
        val bundleHint = android.widget.TextView(context).apply {
            text = "켜면 옵션을 안내 화면 메뉴에서 바꾸고, 끄면 설정 창의 네이버/카카오 설정 탭에서 바꿔요. 저장하면 적용돼요."
            setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(40, 0, 40, 24)
        }

        // v9.2: 재억 요청 - 도로 위 초록/주황/빨강 실시간 정체 표시 켜고 끄기. SDK 안에 실제
        // 스위치가 있는지는 아직 조사 중이라(dumpTrafficApiCandidates), 우선 체크박스와 저장값만
        // 만들어둠 - 조사 결과 나오면 applyTmapSatelliteViewSetting()처럼 실제로 연결 예정. #문제시 원복
        val trafficInfoCheckBox = android.widget.Switch(context).apply {
            text = "티맵 교통 정보 (도로 정체 색깔 표시)"
            isChecked = pref.getBoolean("tmap_traffic_info_enabled", true)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }

        // v: 신규기능(재억 요청) - 콤마 화면에 카카오 경로선을 표시할지 켜고 끄는 토글.
        // 기본값은 꺼짐(신규 기능이라 재억이 필요할 때만 켜도록). #문제시 원복
        val routeLineDisplayCheckBox = android.widget.Switch(context).apply {
            text = "경로선 콤마 화면에 표시"
            isChecked = pref.getBoolean("route_line_display_enabled", false)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
        }


        // v13.0-4: 재억 요청 - 즐겨찾기 5칸이 다 필요없는 사람도 있어서, 표시 개수를
        // -/+ 버튼으로 0~5까지 조절 가능하게 함. 집/회사는 상단바 고정이라 이 설정과
        // 무관하게 항상 보임. #문제시 원복
        // v: 재억 요청(2026-09-02) - 상한을 5 -> 10으로 확장(QuickSlotStore.MAX_FAVORITE_SLOTS). #문제시 원복
        // 설정을 바꾸는 즉시 저장·반영(저장 버튼 없음). doSave가 아래에서 정의된 뒤 여기에 연결됨. #문제시 원복
        var applyNow: () -> Unit = {}
        var favoriteCount = QuickSlotStore.favoriteCount(context)
        val favoriteCountValueText = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = favoriteCount.toString()
            setTextColor(android.graphics.Color.WHITE)
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            minWidth = 40
        }
        val favoriteMinusButton = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "−"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(android.graphics.Color.parseColor("#B328282C"))
            setPadding(24, 12, 24, 12)
            setOnClickListener {
                if (favoriteCount > 0) {
                    favoriteCount--
                    favoriteCountValueText.text = favoriteCount.toString()
                    applyNow()
                }
            }
        }
        val favoritePlusButton = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "+"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(android.graphics.Color.parseColor("#B328282C"))
            setPadding(24, 12, 24, 12)
            setOnClickListener {
                if (favoriteCount < QuickSlotStore.MAX_FAVORITE_SLOTS) {
                    favoriteCount++
                    favoriteCountValueText.text = favoriteCount.toString()
                    applyNow()
                }
            }
        }
        val favoriteCountRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(40, 10, 40, 30)
            addView(android.widget.TextView(context).apply {
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                text = "즐겨찾기 표시 개수"
                setTextColor(android.graphics.Color.WHITE)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            addView(favoriteMinusButton)
            addView(favoriteCountValueText, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 16; marginEnd = 16 })
            addView(favoritePlusButton)
        }

        // v13.8: 재억 요청 - "볼륨을 아무리 맞춰놔도 다음에 켜면 다시 돌아간다"는 지적에 대응.
        // 기존엔 마지막으로 잡힌 시스템 볼륨을 자동으로만 저장했는데(VolumeHelper), 이번엔
        // 여기서 슬라이더로 직접 값을 고르고 "지금 음량으로 저장" 눌러서 명시적으로 고정할
        // 수 있게 함. 저장한 값은 다음 안내부터 unmuteTmapVolume()/applySavedSystemVolume()이
        // 그대로 읽어감(기존 로직 그대로 재사용). #문제시 원복
        // v15.3: 재억 요청 - 음량은 따로 "지금 음량으로 저장" 버튼을 누를 필요 없이,
        // 다른 설정들처럼 슬라이더로 값만 정해두고 맨 아래 "저장" 버튼 누를 때 한 번에
        // 같이 저장되도록 통합. #문제시 원복
        val volumeSectionTitle = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "길안내 음량"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(40, 8, 40, 2)
        }
        // v: 재억 요청(2026-08-25) - 물리 볼륨버튼으로 실시간 조절/동기화가 되므로 슬라이더
        // 제거. "길안내 음량" 제목만 남기고 그 아래 안내 문구로 대체. #문제시 원복
        val volumeHintText = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "차량/헤드유닛 물리 볼륨버튼으로 조절하세요"
            setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(40, 0, 40, 4)
        }
        val container = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }

        // v: 재억 요청(2026-08-26) - 항목이 많아져서 4개 그룹으로 묶음(당시엔 아코디언).
        // v19.3.79: 재억 요청 - 아코디언 대신 주변탐색처럼 왼쪽에서 그룹을 고르면 오른쪽에 그
        // 그룹 항목이 나오는 2단 카드로 바꿈. 그룹별 항목만 여기서 모아두고 화면은 맨 아래에서
        // 만듦. 예전에 그룹 밖에 따로 빠져 있던 즐겨찾기 개수/음량/차종·연료/백업 항목은 "기타 설정"
        // 그룹으로 묶음. 각 그룹 안은 글자 길이 짧은 순 -> 긴 순 정렬 유지. #문제시 원복
        // 지도 낮/밤: 자동(해 뜨고 지는 시각) / 항상 낮 / 항상 밤. 저장 버튼 때 함께 저장. #문제시 원복
        var dayNightMode = DayNightHelper.mode(context)
        val dayNightRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 8, 40, 32)
            addView(android.widget.TextView(context).apply {
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                text = "지도 밝기 (낮/밤)"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14f
            })
            addView(android.widget.TextView(context).apply {
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                text = "누르면 바로 적용 · 자동은 해 뜨고 지는 시각에 맞춰 바뀜 (티맵 위성지도는 밤 모양이 없음)"
                setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
                textSize = 13f
                setPadding(0, 2, 0, 8)
            })
            val btnRow = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
            }
            val options = listOf(
                DayNightHelper.MODE_AUTO to "자동",
                DayNightHelper.MODE_DAY to "항상 낮",
                DayNightHelper.MODE_NIGHT to "항상 밤"
            )
            val buttons = ArrayList<Pair<String, android.widget.TextView>>()
            fun refresh() {
                buttons.forEach { (m, tv) ->
                    val sel = m == dayNightMode
                    tv.setTextColor(if (sel) android.graphics.Color.parseColor("#212121") else android.graphics.Color.WHITE)
                    tv.setTypeface(null, if (sel) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    tv.background = PopupCard.roundedFill(context, if (sel) AppAccent.hex(context) else "#1AFFFFFF")
                }
            }
            options.forEachIndexed { i, (m, label) ->
                val tv = android.widget.TextView(context).apply {
                    text = label
                    textSize = 14f
                    gravity = android.view.Gravity.CENTER
                    setPadding(0, PopupCard.dp(context, 10), 0, PopupCard.dp(context, 10))
                    isClickable = true
                    // 누르는 즉시 저장하고 지도에 반영(저장 버튼을 안 눌러도 됨)
                    setOnClickListener {
                        dayNightMode = m
                        pref.edit().putString(DayNightHelper.KEY_MODE, m).apply()
                        refresh()
                        onDayNightChanged?.invoke()
                    }
                }
                buttons.add(m to tv)
                btnRow.addView(tv, android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { if (i > 0) marginStart = PopupCard.dp(context, 8) })
            }
            refresh()
            addView(btnRow)
        }

        val settingGroups = LinkedHashMap<String, List<View>>()
        fun addAccordionGroup(title: String, items: List<View>) {
            settingGroups[title] = items
        }
        // 고른 길안내에 따라 그 길안내에만 해당하는 항목만 보이게 한다(공통·티맵 항목은 항상 표시).
        // 숨겨진 항목의 값은 그대로 저장돼 있어서 길안내를 바꿔도 설정이 남는다.
        val naverSelected = GuideEngine.isNaver(context)
        fun kakaoOnly(vararg v: View): List<View> = if (naverSelected) emptyList() else v.toList()
        fun naverOnly(vararg v: View): List<View> = if (naverSelected) v.toList() else emptyList()

        // 길안내 선택(카카오 / 네이버): 고르면 그 엔진의 키 입력 팝업이 뜨고, 저장하면 앱이 다시 시작된다.
        addAccordionGroup("길안내 선택", GuideEngineSettings.buildItems(context) + listOf<View>(naverBundleSwitch, kakaoBundleSwitch, bundleHint))
        // 공통 설정 안에 소제목으로 구역을 나눈다. 길안내(카카오/네이버)별 항목은 아래에서 따로 묶는다.
        fun sectionHeader(text: String) = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            this.text = text
            setTextColor(android.graphics.Color.parseColor("#FFD54F"))
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(40, 18, 40, 6)
        }
        val safetyItems = listOf<View>(
            disableMobileCamCheckBox,   // 이동식카메라 감속
            checkBox,                   // 속도 10% 초과 시 경고음
            arrivalRadiusAlertCheckBox, // 목적지 근처 도착 알림 (소리+진동)
            showTopBarEventCheckBox,    // 상단바에 이벤트(카메라/구간단속/방지턱) 표시
            accidentAlertCheckBox,      // 사고/공사구간 알림 표시
            bgIncidentCheckBox,         // 앱이 뒤에 있어도 사고 팝업
            emergencyAlertCheckBox      // 긴급차량 접근 알림 표시
        )
        val displayCommonItems = listOf<View>(
            dayNightRow,                    // 지도 밝기 (자동/항상 낮/항상 밤)
            distanceFormatKmCheckBox,       // 1000m 이상일 때 km 단위로 거리 표시
            showMiniPlayerCheckBox,          // 미니 플레이어 표시
            showToggleTopPanelButtonCheckBox, // 상단바 표시/숨김 플로팅 버튼 보이기
            mapCenterModeCheckBox,            // 내 차 위치 정중앙(끄면 운전자 쪽)
            blackScreenOnUsbConnectCheckBox   // 차량 연결시 폰 화면 블랙 처리
        )
        val tmapItems = listOfNotNull<View>(
            satelliteViewCheckBox,          // 티맵 위성지도 보기
            trafficInfoCheckBox,            // 티맵 교통 정보 (도로 정체 색깔 표시)
            unlockMapTouchCheckBox          // 티맵 터치 잠금 해제 (핀치줌/드래그 허용)
        )
        val buttonItems = listOf<View>(
            showWaypointButtonCheckBox,      // 경유지 버튼 표시
            showCategoryButtonCheckBox,      // 카테고리 버튼 표시
            showFavoritesButtonCheckBox,     // 즐겨찾기 버튼 표시
            showCarrotButtonCheckBox,        // 당근 접속 버튼 표시
            showCancelWaypointButtonCheckBox, // 경유지 취소 버튼 표시
            detachMenuButtonCheckBox,        // 메뉴버튼 분리
            lockQuickIconsCheckBox,          // 아이콘 위치 잠금
            lockPopupsCheckBox               // 팝업 위치 잠금
        )

        // v: 재억 요청(2026-08-26) - 즐겨찾기 개수/길안내 음량은 아코디언 안에 넣지 않고
        // 항상 바로 보이게 그룹들 아래에 고정 배치. #문제시 원복
        // v19.3.79: 이제 "기타 설정" 그룹 안에 같이 들어감(맨 아래에서 등록).
        val etcItems = ArrayList<View>()
        // 재억 요청(2026-11-08): 켜면 폴더형 즐겨찾기(폴더·장소 수 제한 없음), 끄면 예전처럼 아래 개수만큼 칸을 바로 보여줌. #문제시 원복
        val favFolderModeSwitch = android.widget.Switch(context).apply {
            text = "즐겨찾기 폴더 사용 (끄면 아래 개수만큼 칸으로)"
            isChecked = QuickSlotStore.isFolderMode(context)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 32)
            setOnCheckedChangeListener { _, c ->
                pref.edit().putBoolean(QuickSlotStore.PREF_FOLDER_MODE, c).apply()
            }
        }
        etcItems.add(favFolderModeSwitch)
        etcItems.add(manualUpdateOnlyCheckBox)   // 수동 업데이트만
        etcItems.add(favoriteCountRow)
        etcItems.add(volumeSectionTitle)
        etcItems.add(volumeHintText)

        // v: 재억 요청(2026-09-15) - 카카오 경로 계산에 쓸 차종/연료를 한 번 골라두면
        // 계속 그 값으로 경로가 계산되게(주유소 안내도 같은 연료 기준을 따라감). 값 자체는
        // CarFuelSettings에 저장하고, 실제 경로에 적용하는 부분은 KakaoNaviActivity의
        // makeTripWithStart 콜백에서 trip.routeConfig에 얹어줌. #문제시 원복
        var selectedCarType = CarFuelSettings.getCarType(context)
        var selectedCarFuel = CarFuelSettings.getCarFuel(context)
        val carFuelSectionTitle = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "차종 · 연료 설정"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(40, 10, 40, 2)
        }
        val carFuelHintText = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "길안내 경로 계산과 주유소 안내에 사용돼요"
            setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(40, 0, 40, 4)
        }
        val carFuelValueText = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "${CarFuelSettings.CAR_TYPE_LABELS[selectedCarType]} · ${CarFuelSettings.CAR_FUEL_LABELS[selectedCarFuel]}"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 13f
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val carFuelChangeButton = android.widget.Button(context).apply {
            text = "변경"
            setOnClickListener {
                val carTypeNames = CarFuelSettings.CAR_TYPE_LABELS.values.toTypedArray()
                val carTypeKeys = CarFuelSettings.CAR_TYPE_LABELS.keys.toList()
                android.app.AlertDialog.Builder(context, R.style.RoundedDialogTheme)
                    .setTitle("차종 선택")
                    .setSingleChoiceItems(carTypeNames, carTypeKeys.indexOf(selectedCarType)) { carTypeDialog, carTypeWhich ->
                        selectedCarType = carTypeKeys[carTypeWhich]
                        carTypeDialog.dismiss()
                        val fuelNames = CarFuelSettings.CAR_FUEL_LABELS.values.toTypedArray()
                        val fuelKeys = CarFuelSettings.CAR_FUEL_LABELS.keys.toList()
                        android.app.AlertDialog.Builder(context, R.style.RoundedDialogTheme)
                            .setTitle("연료 선택")
                            .setSingleChoiceItems(fuelNames, fuelKeys.indexOf(selectedCarFuel)) { fuelDialog, fuelWhich ->
                                selectedCarFuel = fuelKeys[fuelWhich]
                                carFuelValueText.text = "${CarFuelSettings.CAR_TYPE_LABELS[selectedCarType]} · ${CarFuelSettings.CAR_FUEL_LABELS[selectedCarFuel]}"
                                fuelDialog.dismiss()
                                applyNow()
                            }
                            .setNegativeButton("취소", null)
                            .show()
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
        val carFuelRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(40, 0, 40, 4)
            addView(carFuelValueText)
            addView(carFuelChangeButton)
        }
        // v: 재억 요청(2026-09-15) - 하이패스 차량이면 통행료가 하이패스 요금 기준으로
        // 계산되게. KNRouteConfiguration.useHipass 그대로 연결. #문제시 원복
        val useHipassCheckBox = android.widget.Switch(context).apply {
            text = "하이패스 장착 (통행료 하이패스 요금 적용)"
            isChecked = CarFuelSettings.getUseHipass(context)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(40, 0, 40, 6)
        }
        val naverVoiceItems: List<View> = if (naverSelected) GuideVoice.buildItems(context) else emptyList()
        etcItems.add(carFuelSectionTitle)
        etcItems.add(carFuelHintText)
        etcItems.add(carFuelRow)
        if (!naverSelected) etcItems.addAll(KakaoMapDownload.buildViews(context))
        etcItems.addAll(OfflineDataDownload.buildViews(context))
        // 하이패스 요금은 카카오 통행료 계산에만 있는 기능이라 네이버를 골랐을 때는 보이지 않게 한다.

        // 음성 보정: 폰이 자꾸 잘못 알아듣는 말을 직접 적어두는 표("틀린말=원래말" 한 줄에 하나).
        // 설정 왼쪽 목록의 독립 그룹이고, 적는 즉시 저장·적용됨(저장 버튼 없음). #문제시 원복
        val voiceFixTitle = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "음성 명령 보정"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(40, 10, 40, 2)
        }
        val voiceFixHint = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "음성 명령을 자꾸 잘못 알아들으면 \"틀린말=원래말\"로 한 줄에 하나씩 적어두세요. 예: 경비실=경유지"
            setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(40, 0, 40, 8)
        }
        val voiceFixInput = android.widget.EditText(context).apply {
            setText(VoiceCorrections.getText(context))
            hint = "경비실=경유지\n무료 돈=무료도로"
            setTextColor(android.graphics.Color.WHITE)
            setHintTextColor(android.graphics.Color.parseColor("#DADADA"))
            textSize = 13f
            minLines = 6
            gravity = android.view.Gravity.TOP
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = PopupCard.roundedFill(context, "#1AFFFFFF")
            setPadding(PopupCard.dp(context, 10), PopupCard.dp(context, 8), PopupCard.dp(context, 10), PopupCard.dp(context, 8))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    VoiceCorrections.setText(context, s?.toString() ?: "")
                }
            })
        }
        val voiceFixInputRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 0, 40, 6)
            addView(voiceFixInput, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val voiceFixItems = listOf<View>(voiceFixTitle, voiceFixHint, voiceFixInputRow)


        // v19.3.32: 재억 요청 - 설정 백업/복원. 공유 방식으로 내보내서 재억이 원하는 곳
        // (구글 드라이브/이메일/카카오톡 나에게 보내기 등)에 알아서 보관하게 하고,
        // 복원은 표준 파일 선택기(SAF)로 그 파일을 다시 골라 불러오게 함. #문제시 원복
        val backupSectionTitle = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "설정 백업/복원"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(40, 10, 40, 2)
        }
        val backupHintText = android.widget.TextView(context).apply {
            setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
            text = "즐겨찾기·API 키·화면 설정을 파일로 저장/복원"
            setTextColor(android.graphics.Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(40, 0, 40, 4)
        }
        val backupButtonRow = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(40, 0, 40, 4)
        }
        val backupButton = android.widget.Button(context).apply {
            text = "백업(공유)"
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = 10 }
            setOnClickListener {
                val shareIntent = SettingsBackup.exportAndShare(context)
                if (shareIntent != null) {
                    context.startActivity(android.content.Intent.createChooser(shareIntent, "설정 백업 공유"))
                } else {
                    android.widget.Toast.makeText(context, "백업 파일 생성에 실패했습니다", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        // v: 재억 요청(2026-09-15) - 공유 화면을 거치지 않고 다운로드 폴더에 바로 저장.
        // #문제시 원복
        val backupLocalButton = android.widget.Button(context).apply {
            text = "백업(로컬)"
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = 10 }
            setOnClickListener {
                val ok = SettingsBackup.exportToLocalDownloads(context)
                android.widget.Toast.makeText(
                    context,
                    if (ok) "다운로드 폴더에 저장했습니다" else "저장 실패",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        val restoreButton = android.widget.Button(context).apply {
            text = "복원"
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnClickListener { onRestoreRequested?.invoke() }
        }
        backupButtonRow.addView(backupLocalButton)
        backupButtonRow.addView(backupButton)
        backupButtonRow.addView(restoreButton)
        etcItems.add(backupSectionTitle)
        etcItems.add(backupHintText)
        etcItems.add(backupButtonRow)
        // 설정 탭: 길안내 선택 / 공통 설정 / 티맵 설정 / (카카오 또는 네이버) 설정.
        // 안 고른 길안내의 탭은 보이지 않는다(값은 그대로 저장돼 있다).
        // 공통 설정은 항목이 많아서 위쪽 작은 탭(안전운전 / 화면 / …)으로 나눠 보여준다.
        val commonSections = LinkedHashMap<String, List<View>>().apply {
            put("안전운전", safetyItems)
            put("화면", displayCommonItems)
            put("버튼", buttonItems)
            put("음성", voiceFixItems)
            put("기타", etcItems)
            put("자율주행", listOf<View>(
                android.widget.TextView(context).apply {
                    text = "⚠ 이 자율주행은 완전하지 않습니다. 사용에 따른 모든 책임은 본인에게 있습니다.\n방향지시등(깜빡이)도 켜지지 않을 수 있으니, 필요하면 직접 켜 주세요."
                    setTextColor(android.graphics.Color.parseColor("#FF8A80"))
                    textSize = 14f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                    setPadding(40, 14, 40, 14)
                },
                autoNaviDriveCheckBox, autoBlinkerCheckBox
            ))
        }
        var selectedCommonSection = commonSections.keys.first()
        // 공통 설정의 소제목(안전운전/화면/버튼/음성/기타/자율주행)을 위쪽 작은 탭 대신 왼쪽 목록에 하나씩 펼친다.
        // 네이버/카카오 전용 옵션은 길안내 화면의 메뉴(☰)로 옮겼으므로 여기서는 보여주지 않는다
        // (옵션 값은 같은 저장 위치를 그대로 쓴다).
        val engineItems: List<View> = if (naverSelected) {
            ArrayList<View>().apply {
                add(naverSatelliteViewCheckBox); add(naverTrafficCheckBox); add(naverFlatCheckBox); add(naverMinimalGuideCheckBox); add(routeLineDisplayCheckBox)
                addAll(naverVoiceItems)
            }
        } else {
            listOf<View>(
                avoidSchoolZoneCheckBox,    // 스쿨존(어린이보호구역) 회피
                kakaoMinimalGuideCheckBox,  // 최소 안내(카카오 음성 종류별 필터)
                routeLineDisplayCheckBox,   // 경로선 콤마 화면에 표시(카카오 경로 좌표만 전송됨)
                useHipassCheckBox           // 하이패스 장착(카카오 통행료 계산)
            )
        }
        // 고른 길안내의 "메뉴에 묶기" 스위치 상태에 따라 왼쪽 목록 구성이 바뀐다. 스위치를 누르는 즉시 다시 짠다.
        val currentBundleSwitch = if (naverSelected) naverBundleSwitch else kakaoBundleSwitch
        val fixedGroups = LinkedHashMap(settingGroups)   // "길안내 선택"
        fun rebuildGroups() {
            settingGroups.clear()
            settingGroups.putAll(fixedGroups)
            addAccordionGroup("티맵 설정", tmapItems)
            if (currentBundleSwitch.isChecked) {
                // 옵션이 길안내 메뉴에 묶여 있으면: 공통 설정의 소제목을 왼쪽 목록에 하나씩 펼치고, 네이버/카카오 탭은 없다.
                commonSections.forEach { (name, items) -> addAccordionGroup(name, items) }
            } else {
                // 묶지 않으면: 공통 설정(위쪽 작은 탭) + 네이버/카카오 설정 탭이 예전처럼 나온다.
                addAccordionGroup("공통 설정", commonSections.values.flatten())
                addAccordionGroup(if (naverSelected) "네이버 설정" else "카카오 설정", engineItems)
            }
        }
        rebuildGroups()

        // v19.3.79: 재억 요청 - 설정 창을 카드형 2단(왼쪽: 그룹 고르기 / 오른쪽: 그 그룹 항목)으로.
        // 켜진 스위치는 노란색으로 보이게 색을 입힘. 저장/취소 동작은 그대로. 바깥을 눌러
        // 닫으면 취소와 같음(저장 안 된 변경은 버려짐). #문제시 원복
        val gold = android.graphics.Color.parseColor("#FFD54F")
        val switchStates = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        (settingGroups.values.flatten() + engineItems + commonSections.values.flatten()).distinct().forEach { v ->
            if (v is android.widget.Switch) {
                // 켬: 초록 + 흰 손잡이 / 끔: 회색 + 연회색 손잡이(어두운 카드 위에서 잘 보이게, 재억 요청).
                // 기본 스위치는 트랙이 30% 투명으로 그려져 색을 입혀도 희미해서, 트랙/손잡이를
                // 직접 그려서 진하게 나오게 함. #문제시 원복
                val dens = context.resources.displayMetrics.density
                fun pill(color: String) = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor(color))
                    cornerRadius = 13 * dens
                    setSize((46 * dens).toInt(), (26 * dens).toInt())
                }
                fun dot(color: String): android.graphics.drawable.Drawable =
                    android.graphics.drawable.InsetDrawable(
                        android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(android.graphics.Color.parseColor(color))
                            setSize((22 * dens).toInt(), (22 * dens).toInt())
                        }, (2 * dens).toInt()
                    )
                v.trackTintList = null
                v.thumbTintList = null
                v.trackDrawable = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_checked), pill("#34C759"))
                    addState(intArrayOf(), pill("#636366"))
                }
                v.thumbDrawable = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_checked), dot("#FFFFFF"))
                    addState(intArrayOf(), dot("#E5E5EA"))
                }
            }
        }

        val headerLabel = android.widget.TextView(context).apply {
            text = "설정"
            setTextColor(gold)
            textSize = 12f
        }
        val headerTitle = android.widget.TextView(context).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(PopupCard.dp(context, 8), 0, 0, 0)
        }
        val customTitle = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(headerLabel)
            addView(headerTitle)
        }

        val leftList = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val leftScroll = android.widget.ScrollView(context).apply {
            addView(leftList)
        }
        val rightList = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val rightScroll = android.widget.ScrollView(context).apply {
            addView(rightList)
        }
        val twoPane = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            addView(leftScroll, android.widget.LinearLayout.LayoutParams(
                PopupCard.dp(context, 136), android.widget.LinearLayout.LayoutParams.MATCH_PARENT
            ))
            addView(rightScroll, android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1f
            ).apply { marginStart = PopupCard.dp(context, 12) })
        }

        var selectedGroup = settingGroups.keys.first()
        fun renderGroups() {
            if (selectedGroup !in settingGroups.keys) selectedGroup = settingGroups.keys.first()
            headerTitle.text = selectedGroup
            leftList.removeAllViews()
            settingGroups.keys.forEach { title ->
                val selected = title == selectedGroup
                leftList.addView(android.widget.TextView(context).apply {
                    text = title
                    textSize = 15f
                    setPadding(PopupCard.dp(context, 14), PopupCard.dp(context, 12), PopupCard.dp(context, 14), PopupCard.dp(context, 12))
                    if (selected) {
                        setTextColor(android.graphics.Color.WHITE)
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    } else {
                        setTextColor(android.graphics.Color.WHITE)
                    }
                    // 왼쪽 탭은 색 없이 반투명 회색(고른 탭만 조금 더 밝게). 화면 색은 위쪽 탭에만 쓴다.
                    val bgHex = if (selected) "#40FFFFFF" else "#1AFFFFFF"
                    background = PopupCard.roundedFill(context, bgHex)
                    isClickable = true
                    setOnClickListener {
                        selectedGroup = title
                        renderGroups()
                    }
                }, android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = PopupCard.dp(context, 6) })
            }
            rightList.removeAllViews()
            val shownItems: List<View>? = if (selectedGroup == "공통 설정") {
                val chipRow = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, PopupCard.dp(context, 6))
                }
                commonSections.keys.forEach { name ->
                    val on = name == selectedCommonSection
                    chipRow.addView(android.widget.TextView(context).apply {
                        text = name
                        textSize = 13f
                        setPadding(PopupCard.dp(context, 12), PopupCard.dp(context, 7), PopupCard.dp(context, 12), PopupCard.dp(context, 7))
                        setTextColor(if (on) android.graphics.Color.parseColor("#212121") else android.graphics.Color.WHITE)
                        if (on) setTypeface(null, android.graphics.Typeface.BOLD)
                        background = PopupCard.roundedFill(context, if (on) AppAccent.hex(context) else "#1AFFFFFF")
                        isClickable = true
                        setOnClickListener { selectedCommonSection = name; renderGroups() }
                    }, android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = PopupCard.dp(context, 6) })
                }
                rightList.addView(android.widget.HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(chipRow)
                })
                commonSections[selectedCommonSection]
            } else settingGroups[selectedGroup]
            shownItems?.forEach { v ->
                (v.parent as? android.view.ViewGroup)?.removeView(v)
                rightList.addView(v)
            }
            rightScroll.scrollTo(0, 0)
        }
        renderGroups()

        val doSave: () -> Unit = {
                CarFuelSettings.save(context, selectedCarType, selectedCarFuel, useHipassCheckBox.isChecked)
                pref.edit()
                    .putBoolean("over_speed_warning_enabled", checkBox.isChecked)
                    // 재억 제보(2026-11-09): 위 반복문이 모든 스위치의 리스너를 이 저장 함수로 갈아끼우는데, 폴더 스위치 값이 여기 빠져 있어 계속 꺼졌음. #문제시 원복
                    .putBoolean(QuickSlotStore.PREF_FOLDER_MODE, favFolderModeSwitch.isChecked)
                    // 저장 키(mobile_cam_slowdown_disabled)는 "꺼졌는지 여부"라 스위치 상태를
                    // 반전해서 저장(스위치 켜짐=감속 기능 켜짐이므로 disabled=!isChecked)
                    .putBoolean("mobile_cam_slowdown_disabled", !disableMobileCamCheckBox.isChecked)
                    .putBoolean("auto_navi_drive_enabled", autoNaviDriveCheckBox.isChecked)
                    .putBoolean("auto_blinker_enabled", autoBlinkerCheckBox.isChecked)
                    .putBoolean("topbar_event_enabled", showTopBarEventCheckBox.isChecked)
                    .putBoolean("accident_alert_enabled", accidentAlertCheckBox.isChecked)
                    .putBoolean(IncidentRepository.PREF_BG, bgIncidentCheckBox.isChecked)
                    .putBoolean("emergency_alert_enabled", emergencyAlertCheckBox.isChecked)
                    .putBoolean("kakao_avoid_school_zone", avoidSchoolZoneCheckBox.isChecked)
                    .putBoolean("USE_KM_DISTANCE_FORMAT", distanceFormatKmCheckBox.isChecked)
                    .putBoolean("arrival_radius_alert_enabled", arrivalRadiusAlertCheckBox.isChecked)
                    .putBoolean("black_screen_on_usb_connect", blackScreenOnUsbConnectCheckBox.isChecked)
                    .putBoolean("show_waypoint_button", showWaypointButtonCheckBox.isChecked)
                    .putBoolean("show_category_button", showCategoryButtonCheckBox.isChecked)
                    .putBoolean("show_favorites_button", showFavoritesButtonCheckBox.isChecked)
                    .putBoolean("show_carrot_button", showCarrotButtonCheckBox.isChecked)
                    .putBoolean("map_center_exact", mapCenterModeCheckBox.isChecked)
                    .putBoolean("manual_update_only", manualUpdateOnlyCheckBox.isChecked)
                    .putBoolean(MenuButtonDetach.PREF_KEY, detachMenuButtonCheckBox.isChecked)
                    .putBoolean(QuickIconGrid.LOCK_PREF_KEY, lockQuickIconsCheckBox.isChecked)
                    .putBoolean(PopupCard.LOCK_PREF_KEY, lockPopupsCheckBox.isChecked)
                    .putBoolean("show_cancel_waypoint_button", showCancelWaypointButtonCheckBox.isChecked)
                    .putBoolean("show_toggle_top_panel_button", showToggleTopPanelButtonCheckBox.isChecked)
                    .putBoolean("tmap_satellite_view_enabled", satelliteViewCheckBox.isChecked)
                    .putBoolean("naver_satellite_view_enabled", naverSatelliteViewCheckBox.isChecked)
                    .putBoolean("naver_options_in_menu", naverBundleSwitch.isChecked)
                    .putBoolean("kakao_options_in_menu", kakaoBundleSwitch.isChecked)
                    .putBoolean("naver_traffic_enabled", naverTrafficCheckBox.isChecked)
                    .putBoolean("naver_flat_view_enabled", naverFlatCheckBox.isChecked)
                    .putBoolean("naver_minimal_guide_enabled", naverMinimalGuideCheckBox.isChecked)
                    .putBoolean("tmap_traffic_info_enabled", trafficInfoCheckBox.isChecked)
                    .putBoolean("route_line_display_enabled", routeLineDisplayCheckBox.isChecked)
                    .putBoolean("kakao_minimal_guide_enabled", kakaoMinimalGuideCheckBox.isChecked)
                    .putBoolean(com.tmap.nda.miniplayer.MiniPlayerManager.PREF_KEY_ENABLED, showMiniPlayerCheckBox.isChecked)
                    .putInt("quickslot_favorite_count", favoriteCount)
                    .putString(DayNightHelper.KEY_MODE, dayNightMode)
                    .apply {
                        if (unlockMapTouchCheckBox != null) {
                            putBoolean("map_touch_unlocked", unlockMapTouchCheckBox.isChecked)
                        }
                    }
                    .apply()
                if (touchLockOverlay != null && unlockMapTouchCheckBox != null) {
                    if (unlockMapTouchCheckBox.isChecked) {
                        touchLockOverlay.setOnTouchListener { _, _ -> false }
                    } else {
                        touchLockOverlay.setOnTouchListener { _, _ -> true }
                    }
                }
                if (bgIncidentCheckBox.isChecked && !android.provider.Settings.canDrawOverlays(context)) {
                    try { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + context.packageName)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
                }
                IncidentWatchService.sync(context)
                onSaved?.invoke()
            }

        // 스위치·즐겨찾기 개수·차종/연료를 바꾸는 즉시 저장하고 화면에 반영(저장 버튼 없음).
        applyNow = doSave
        settingGroups.values.flatten().forEach { v ->
            if (v is android.widget.Switch) v.setOnCheckedChangeListener { _, _ -> doSave() }
        }
        // 묶기 스위치는 저장과 함께 왼쪽 목록도 바로 다시 짠다. (위 반복문은 길안내 선택 그룹 항목 전체에 저장 리스너를 달기 때문에,
        // 이 스위치는 그 뒤에 따로 달아야 목록 다시 짜기가 덮어써지지 않는다.)
        listOf(naverBundleSwitch, kakaoBundleSwitch).forEach { sw ->
            sw.setOnCheckedChangeListener { _, _ ->
                doSave()
                if (sw === currentBundleSwitch) { rebuildGroups(); renderGroups() }
            }
        }
        // v: 신규기능(미니 플레이어) - 켰는데 "알림 접근" 권한이 아직 없으면, 어디로 가서
        // 허용해야 하는지 바로 안내. 권한 자체는 런타임 요청이 안 되는 특수권한이라 시스템
        // 설정 화면으로 직접 보내야 함. #문제시 원복
        showMiniPlayerCheckBox.setOnCheckedChangeListener { _, checked ->
            doSave()
            if (checked && !com.tmap.nda.miniplayer.MiniPlayerManager.hasNotificationAccess(context)) {
                android.app.AlertDialog.Builder(context, R.style.RoundedDialogTheme)
                    .setTitle("알림 접근 권한 필요")
                    .setMessage("미니 플레이어가 지금 재생 중인 음악 정보를 읽으려면 '알림 접근' 권한이 필요합니다. 설정 화면에서 RusiWay를 찾아 허용해 주세요.")
                    .setPositiveButton("설정으로 이동") { _, _ ->
                        com.tmap.nda.miniplayer.MiniPlayerManager.openNotificationAccessSettings(context)
                    }
                    .setNegativeButton("나중에", null)
                    .show()
            }
        }

        // v19.3.79: 재억 요청 - 메뉴 카드에서 "설정"을 눌렀으면 별도 창을 띄우지 않고 그 카드 안에서
        // 화면이 바뀜(왼쪽 위 ← 로 메뉴 복귀, 저장하면 카드 전체 닫힘). 다른 경로로 열렸을 땐
        // 예전처럼 독립된 카드로 뜸. #문제시 원복
        val host = PopupCard.pendingEmbeddedHost
        PopupCard.pendingEmbeddedHost = null
        if (host != null) {
            host.showSubPage(
                customTitle, twoPane, maxDp = 440, reserveDp = 200, widthDp = 600,
                buttons = listOf(
                    PopupCard.SubButton("닫기", primary = true) { host.close() }
                )
            )
        } else {
            val settingsDialog = PopupCard.CardDialog(context, context.findViewById(android.R.id.content))
            settingsDialog.setCustomTitle(customTitle)
            settingsDialog.setContent(twoPane, maxDp = 420, reserveDp = 170)
            settingsDialog.setButton(PopupCard.CardDialog.BUTTON_POSITIVE, "닫기", primary = true)
            settingsDialog.show()
        }
    }
}
