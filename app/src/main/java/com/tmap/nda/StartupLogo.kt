package com.tmap.nda

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/** 앱 시작할 때 지나가는 로고 화면. 안드로이드 기본 시작 화면은 로고 크기를 못 키워서 직접 그린다. */
object StartupLogo {
    private const val FADE_IN_MS = 1000L
    /** 안드로이드 기본 시작 화면의 로고 크기에 맞춰 시작해서 끊김 없이 이어지게 함 */
    private const val SPLASH_MATCH_SCALE = 0.72f
    private const val GAP_MS = 0L
    private const val HOLD_MS = 1000L
    private const val LOGO_OUT_MS = 1000L
    private const val WHITE_OUT_MS = 1000L

    /** 로고가 처음 화면에 그려진 시각(0이면 아직 안 그려짐). 로딩이 오래 걸려도 효과가 이 시각부터 시작됨. */
    private var firstDrawMs = 0L

    fun show(activity: Activity) {
        // 이미 한 번 다 보여준 뒤라면 다시 안 띄움
        if (firstDrawMs != 0L && android.os.SystemClock.uptimeMillis() > firstDrawMs + FADE_IN_MS + HOLD_MS) return
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val dm = activity.resources.displayMetrics
        // 화면 짧은 쪽의 45%, 단 너무 커 보이지 않게 최대 260dp, 너무 작지 않게 최소 140dp
        val size = (minOf(dm.widthPixels, dm.heightPixels) * 0.45f).coerceIn(140f * dm.density, 260f * dm.density).toInt()
        val logo = ImageView(activity).apply {
            setImageResource(R.drawable.icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#F8F8FA"))
            isClickable = true
            elevation = 1000f
            addView(logo, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        }
        val first = firstDrawMs == 0L
        if (first) { logo.alpha = 0f; logo.scaleX = 0.92f; logo.scaleY = 0.92f }
        content.addView(overlay, ViewGroup.LayoutParams(-1, -1))

        // 첫 화면이 실제로 그려지는 순간부터 효과를 시작(그 전 로딩 시간은 세지 않음)
        overlay.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                overlay.viewTreeObserver.removeOnPreDrawListener(this)
                val now = android.os.SystemClock.uptimeMillis()
                if (firstDrawMs == 0L) firstDrawMs = now
                if (first) {
                    logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(FADE_IN_MS)
                        .setInterpolator(AccelerateDecelerateInterpolator()).start()
                }
                val outAt = firstDrawMs + FADE_IN_MS + HOLD_MS
                overlay.postDelayed({
                    // 로고가 살짝 커지며 사라짐
                    logo.animate().withLayer().alpha(0f).scaleX(1.08f).scaleY(1.08f).setDuration(LOGO_OUT_MS)
                        .setInterpolator(AccelerateDecelerateInterpolator()).start()
                    // 흰 배경도 같이 빠지면서 지도 화면이 드러남
                    overlay.animate().withLayer().alpha(0f).setStartDelay(0).setDuration(WHITE_OUT_MS)
                        .setInterpolator(AccelerateDecelerateInterpolator())
                        .withEndAction { content.removeView(overlay) }.start()
                }, (outAt - now).coerceAtLeast(0L))
                return true
            }
        })
    }
}
