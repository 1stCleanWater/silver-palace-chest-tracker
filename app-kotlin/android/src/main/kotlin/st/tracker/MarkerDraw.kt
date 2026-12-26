package st.tracker

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import st.core.GameData
import st.core.Marker
import st.core.Shape

/** 지도 점 그리기 (게임 위 지도·지도 탭·설정 목록이 같이 씀): 그룹마다 모양, 안에 종류 글자 한 자 */
object MarkerDraw {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.argb(235, 16, 16, 16) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val path = Path()
    private val rect = RectF()

    /** 점 하나. color 는 ARGB, alpha 0~255. 반지름이 작으면 글자는 생략 */
    fun draw(c: Canvas, x: Float, y: Float, color: Int, alpha: Int, shape: Shape, r: Float, glyph: String, dark: Boolean, density: Float) {
        fill.color = color; fill.alpha = alpha
        edge.strokeWidth = 1.5f * density; edge.alpha = (235 * alpha / 255)
        when (shape) {
            Shape.CIRCLE -> { c.drawCircle(x, y, r, fill); c.drawCircle(x, y, r, edge) }
            Shape.SQUARE -> { c.drawRect(x - r, y - r, x + r, y + r, fill); c.drawRect(x - r, y - r, x + r, y + r, edge) }
            Shape.ROUND -> {
                rect.set(x - r, y - r, x + r, y + r)
                c.drawRoundRect(rect, r * 0.45f, r * 0.45f, fill); c.drawRoundRect(rect, r * 0.45f, r * 0.45f, edge)
            }
            Shape.DIAMOND, Shape.TRIANGLE -> {
                path.reset()
                if (shape == Shape.DIAMOND) {
                    val k = r * 1.3f
                    path.moveTo(x, y - k); path.lineTo(x + k, y); path.lineTo(x, y + k); path.lineTo(x - k, y)
                } else {
                    val k = r * 1.35f
                    path.moveTo(x, y - k); path.lineTo(x + k, y + r * 0.85f); path.lineTo(x - k, y + r * 0.85f)
                }
                path.close()
                c.drawPath(path, fill); c.drawPath(path, edge)
            }
        }
        if (glyph.isNotEmpty() && r >= 5.5f * density) {
            text.textSize = r * 1.15f
            text.color = if (dark) Color.rgb(17, 17, 17) else Color.WHITE
            text.alpha = alpha
            val dy = if (shape == Shape.TRIANGLE) r * 0.2f else 0f
            c.drawText(glyph, x, y + dy - (text.descent() + text.ascent()) / 2, text)
        }
    }

    /** 표시(Marker) 하나: 종류에서 색·모양·글자를 가져옴. 금고는 주황 */
    fun draw(c: Canvas, x: Float, y: Float, m: Marker, alpha: Int, r: Float, density: Float, flashing: Boolean = false) {
        val kd = GameData.kindOf(m)
        val color = when {
            flashing -> Color.rgb(90, 220, 120)
            else -> (GameData.colorOf(m) ?: kd?.color ?: 0xFFFFFFFF).toInt()
        }
        draw(c, x, y, color, alpha, kd?.shape ?: Shape.CIRCLE, r, GameData.glyphOf(m), m.s != "safe" && kd?.glyphDark == true, density)
        if (m.underground) {   // 지하 표시: 파란 점선 테두리
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE; strokeWidth = 1.6f * density
                this.color = Color.rgb(96, 165, 250); this.alpha = alpha
                pathEffect = android.graphics.DashPathEffect(floatArrayOf(3f * density, 2.5f * density), 0f)
            }
            c.drawCircle(x, y, r * 1.75f, p)
        }
    }
}
