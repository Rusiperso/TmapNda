package com.tmap.nda

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** 접속 중인 콤마 ip:7000(당근파일럿 설정 페이지)을 브라우저로 연다. */
object CarrotSettingsLink {
    fun open(context: Context) {
        val ip = OpenpilotStateRepository.state.value?.ip?.takeIf { it.isNotBlank() && it != "-" }
        if (ip == null) {
            showNotConnectedPage(context)
            return
        }
        val host = if (ip.contains(':')) "[$ip]" else ip
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://$host:7000")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(context, "브라우저를 열 수 없어요", Toast.LENGTH_SHORT).show()
        }
    }

    /** 설정값에 맞춰 버튼을 보이거나 숨기고, 보일 때 격자 자리를 다시 잡는다. */
    fun sync(context: Context, btn: android.view.View?) {
        btn ?: return
        val on = context.getSharedPreferences("TmapNdaPrefs", Context.MODE_PRIVATE).getBoolean("show_carrot_button", false)
        btn.visibility = if (on) android.view.View.VISIBLE else android.view.View.GONE
        if (on) QuickIconGrid.restore(context, btn)
    }

    /** 콤마 주소가 없을 때: 다른 팝업 카드와 같은 작은 창으로 안내 문구를 띄운다. */
    private fun showNotConnectedPage(context: Context) {
        val activity = context as? android.app.Activity ?: return
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content) ?: return
        val msg = android.widget.TextView(activity).apply {
            text = "콤마에 연결되어 있지 않아요"
            textSize = 16f
            setTextColor(android.graphics.Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setPadding(0, PopupCard.dp(activity, 24), 0, PopupCard.dp(activity, 24))
        }
        val dialog = PopupCard.CardDialog(activity, root)
        dialog.setTitle("당근 설정")
        dialog.setContent(msg, 120, 200)
        dialog.show()
        // 5초 뒤 저절로 닫힘 (바깥을 눌러도 닫힘)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ dialog.dismiss() }, 5000)
    }
}
