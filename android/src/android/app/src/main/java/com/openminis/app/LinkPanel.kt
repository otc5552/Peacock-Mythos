package com.openminis.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executor

/** Neutral professional card: live connection state, automatic retry, owner mode buttons. */
class LinkPanel(
    context: Context,
    private val io: Executor,
    private val fetch: () -> String,
    onEnable: () -> Unit,
    onDisable: () -> Unit,
) : LinearLayout(context) {
    private val gold = Color.rgb(110, 168, 254)
    private val main = Handler(Looper.getMainLooper())
    private val tick = Runnable { check() }
    private var failures = 0
    private var busy = false

    private val status = TextView(context).apply { textSize = 16f; setTextColor(gold) }
    private val enable = button("تفعيل وضع المالك", true, onEnable)
    private val disable = button("إيقاف وضع المالك", false, onDisable)
    private val retry = button("حاول دلوقتي", false) { check() }

    init {
        orientation = VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        val p = dp(14)
        setPadding(p, p, p, p)
        background = shape(Color.BLACK)
        listOf(status, enable, disable, retry).forEach { addView(it) }
        show(null)
    }

    private fun check() {
        main.removeCallbacks(tick)
        if (busy || !isAttachedToWindow || windowVisibility != View.VISIBLE) return
        busy = true
        io.execute {
            val owner: Boolean? = try {
                JSONObject(fetch()).getBoolean("owner_mode")
            } catch (e: Exception) {
                null
            }
            main.post {
                busy = false
                failures = if (owner == null) failures + 1 else 0
                show(owner)
                main.removeCallbacks(tick)
                if (isAttachedToWindow && windowVisibility == View.VISIBLE) {
                    main.postDelayed(tick, LinkState.nextDelayMs(failures))
                }
            }
        }
    }

    private fun show(owner: Boolean?) {
        status.text = LinkState.title(owner, failures)
        enable.visibility = if (owner == false) View.VISIBLE else View.GONE
        disable.visibility = if (owner == true) View.VISIBLE else View.GONE
        retry.visibility = if (owner == null) View.VISIBLE else View.GONE
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        main.post(tick)
    }

    override fun onDetachedFromWindow() {
        main.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        main.removeCallbacks(tick)
        if (visibility == View.VISIBLE) main.post(tick)
    }

    private fun button(label: String, filled: Boolean, action: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        setTextColor(if (filled) Color.BLACK else gold)
        background = shape(if (filled) gold else Color.BLACK)
        setOnClickListener { action() }
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
    }

    private fun shape(fill: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), gold)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
