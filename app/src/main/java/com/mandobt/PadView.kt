package com.mandobt

import android.content.Context
import android.graphics.*
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

class PadView(ctx: Context) : View(ctx) {
    var ctls: MutableList<Ctl> = Templates.build("xbox")
    var edit = false
        private set
    var selected: Ctl? = null
    var gain = 1f          // sensibilidad de la palanca izquierda (caminar)
    var gainRight = 1f     // sensibilidad de la palanca derecha (cámara)
    var dead = .08f
    var camSmooth = .35f   // suavizado de la cámara: 0 = directo, 1 = muy suave
    var camCurve = 1.5f    // curva de la cámara: 1 = lineal, más alto = más fino cerca del centro
    private var rsx = 0f   // salida suavizada de la cámara (-1..1)
    private var rsy = 0f
    private var lastT = 0L
    private var ticking = false
    private var dpadPtr = -1    // dedo que está sobre la cruceta
    private var dpadMask = 0   // 0 = ninguna, 1 arriba, 2 derecha, 4 abajo, 8 izquierda
    private var dragX = 0f     // último punto del dedo al mover la cruceta completa (edición)
    private var dragY = 0f
    private val ticker = Runnable { ticking = false; sendReport() }
    // false = orden estándar de Android y Linux; true = orden genérico para PC
    var pcMode = false
    var gyroOn = false
    var onToggleGyro: (() -> Unit)? = null
    private var gx = 0f
    private var gy = 0f

    /** El giroscopio mueve la palanca derecha (apuntar). Valores de -1 a 1. */
    fun setGyro(x: Float, y: Float) {
        gx = if (abs(x) < .02f) 0f else x
        gy = if (abs(y) < .02f) 0f else y
        sendReport()
    }
    var onReport: ((ByteArray) -> Unit)? = null

    private val down = HashMap<Int, Ctl>()
    private var lastRep = ByteArray(9)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    // id del botón en la pantalla -> bit del reporte HID
    private val androidMap = intArrayOf(0, 1, 3, 4, 6, 7, 8, 9, 10, 11, 13, 14, 12)
    private val pcMap = intArrayOf(0, 1, 2, 3, 4, 5, 11, 12, 6, 7, 8, 9, 10)
    // Los cuatro botones frontales se asignan por su letra (A, B, X, Y o ✕ ○ □ △), no por su posición.
    // Así, en el perfil de Switch, el botón que dice "B" envía la B aunque esté abajo.
    private fun logical(c: Ctl): Int {
        if (c.kind == 'b' && c.id in 0..3) when (c.label) {
            "A", "✕" -> return 0
            "B", "○" -> return 1
            "X", "□" -> return 2
            "Y", "△" -> return 3
        }
        return c.id
    }
    private fun bitOf(c: Ctl) = (if (pcMode) pcMap else androidMap)[logical(c)]

    private val REACH = 0.6f

    private fun rad(c: Ctl) = c.size * height

    private fun hit(c: Ctl, x: Float, y: Float): Boolean {
        val cx = c.cx * width
        val cy = c.cy * height
        val r = rad(c)
        return if (c.kind == 'r') abs(x - cx) <= r * 1.2f && abs(y - cy) <= r * .65f
        else hypot(x - cx, y - cy) <= r * (if (c.kind == 's') 1.2f else 1f)
    }

    /** Cambia el tamaño del control seleccionado. La cruceta se escala completa para no deformarse. */
    fun resizeSelected(f: Float) {
        val s = selected ?: return
        val ds = ctls.filter { it.kind == 'd' }
        if (s.kind == 'd' && ds.size == 4) {
            val mx = ds.map { it.cx }.average().toFloat()
            val my = ds.map { it.cy }.average().toFloat()
            val k = (s.size * f).coerceIn(.03f, .2f) / s.size
            for (c in ds) {
                c.cx = (mx + (c.cx - mx) * k).coerceIn(.03f, .97f)
                c.cy = (my + (c.cy - my) * k).coerceIn(.05f, .95f)
                c.size = c.size * k
            }
        } else {
            s.size = (s.size * f).coerceIn(.03f, .35f)
        }
        invalidate()
    }

    fun setEdit(v: Boolean) {
        edit = v
        down.clear()
        ctls.forEach { it.vx = 0f; it.vy = 0f }
        rsx = 0f; rsy = 0f
        dpadPtr = -1; dpadMask = 0
        if (!v) selected = null
        sendReport()
        invalidate()
    }

    override fun onDraw(cv: Canvas) {
        cv.drawColor(0xFF12151C.toInt())
        p.textAlign = Paint.Align.CENTER
        val dp4 = ctls.filter { it.kind == 'd' }
        if (dp4.size == 4) drawDpad(cv, dp4)
        for (c in ctls) {
            if (c.kind == 'd') continue
            val cx = c.cx * width
            val cy = c.cy * height
            val r = rad(c)
            val on = !edit && (down.values.contains(c) || (c.kind == 'g' && gyroOn))
            p.style = Paint.Style.FILL
            p.color = if (on) 0xFF4C7DFF.toInt() else 0xFF2C3447.toInt()
            when (c.kind) {
                'r' -> cv.drawRoundRect(cx - r * 1.2f, cy - r * .65f, cx + r * 1.2f, cy + r * .65f, r * .4f, r * .4f, p)
                's' -> {
                    p.color = 0xFF1E2431.toInt(); cv.drawCircle(cx, cy, r, p)
                    p.color = if (on) 0xFF4C7DFF.toInt() else 0xFF46506A.toInt()
                    cv.drawCircle(cx + c.vx * r * .45f, cy + c.vy * r * .45f, r * .55f, p)
                }
                else -> cv.drawCircle(cx, cy, r, p)
            }
            if (edit && c === selected) {
                p.style = Paint.Style.STROKE; p.strokeWidth = 5f; p.color = 0xFFFFD83B.toInt()
                if (c.kind == 'r') cv.drawRoundRect(cx - r * 1.2f, cy - r * .65f, cx + r * 1.2f, cy + r * .65f, r * .4f, r * .4f, p)
                else cv.drawCircle(cx, cy, r, p)
            }
            if (c.label.isNotEmpty()) {
                p.style = Paint.Style.FILL
                p.color = 0xFFEDF1FF.toInt()
                p.textSize = if (c.kind == 'r') r * .7f else r * .8f
                cv.drawText(c.label, cx, cy + p.textSize * .35f, p)
            }
        }
    }

    /** Centro, radio de brazo y radio del anillo de la cruceta; null si no están sus cuatro brazos. */
    private fun dpadInfo(): FloatArray? {
        val ds = ctls.filter { it.kind == 'd' }
        if (ds.size != 4) return null
        val mx = ds.map { it.cx * width }.average().toFloat()
        val my = ds.map { it.cy * height }.average().toFloat()
        val r = ds.map { rad(it) }.average().toFloat()
        var span = 0f
        for (c in ds) span = maxOf(span, hypot(c.cx * width - mx, c.cy * height - my))
        return floatArrayOf(mx, my, r, span + r * 1.15f)
    }

    /**
     * La cruceta es un solo control: la flecha se decide por dónde está el dedo respecto al centro.
     * Al deslizar, cambia de flecha sin soltar, pero solo cuando el dedo se va claramente a otro brazo
     * (histéresis), para que no parpadee entre dos flechas.
     */
    private fun dpadDir(x: Float, y: Float, prev: Int): Int {
        val g = dpadInfo() ?: return 0
        val dx = x - g[0]
        val dy = y - g[1]
        val d = g[3] * 1.85f                    // tamaño de la cruz
        if (abs(dx) < d * 0.16f && abs(dy) < d * 0.16f) return 0
        if (prev == 0) return if (abs(dy) >= abs(dx)) (if (dy < 0) 1 else 4) else (if (dx > 0) 2 else 8)
        val sw = d * 0.24f
        return when {
            abs(dy) >= sw && abs(dy) > abs(dx) * 1.6f -> if (dy < 0) 1 else 4
            abs(dx) >= sw && abs(dx) > abs(dy) * 1.6f -> if (dx > 0) 2 else 8
            else -> prev
        }
    }

    private fun setDpad(m: Int) {
        if (m == dpadMask) return
        dpadMask = m
        if (m != 0) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /** Cruceta en forma de cruz dentro de un anillo, con una flecha en cada brazo. */
    private fun drawDpad(cv: Canvas, ds: List<Ctl>) {
        val mx = ds.map { it.cx * width }.average().toFloat()
        val my = ds.map { it.cy * height }.average().toFloat()
        val r = ds.map { rad(it) }.average().toFloat()
        val half = r * 0.95f
        var span = 0f
        for (c in ds) span = maxOf(span, hypot(c.cx * width - mx, c.cy * height - my))
        // anillo
        p.style = Paint.Style.STROKE; p.strokeWidth = 3f; p.color = 0xFF5A6478.toInt()
        cv.drawCircle(mx, my, span + r * 1.15f, p)
        // cruz: centro y brazos
        p.style = Paint.Style.FILL; p.color = 0xFF3E4659.toInt()
        cv.drawRoundRect(mx - half, my - half, mx + half, my + half, half * .35f, half * .35f, p)
        for (c in ds) {
            val cx = c.cx * width
            val cy = c.cy * height
            val aligned = abs(cx - mx) < half || abs(cy - my) < half
            if (aligned) cv.drawRoundRect(minOf(mx, cx) - half, minOf(my, cy) - half, maxOf(mx, cx) + half, maxOf(my, cy) + half, half * .35f, half * .35f, p)
        }
        // brazo pulsado, flecha y selección al editar
        for (c in ds) {
            val cx = c.cx * width
            val cy = c.cy * height
            if (!edit && (dpadMask and c.id) != 0) {
                p.style = Paint.Style.FILL; p.color = 0xFF4C7DFF.toInt()
                cv.drawRoundRect(cx - half, cy - half, cx + half, cy + half, half * .35f, half * .35f, p)
            }
            p.style = Paint.Style.FILL; p.color = 0xFFB4BCD2.toInt()
            val t = maxOf(r * .38f, 7f)
            val ang = when (c.id) { 2 -> 90f; 4 -> 180f; 8 -> 270f; else -> 0f }
            cv.save(); cv.rotate(ang, cx, cy)
            val path = Path()
            path.moveTo(cx, cy - t); path.lineTo(cx + t * .95f, cy + t * .65f); path.lineTo(cx - t * .95f, cy + t * .65f); path.close()
            cv.drawPath(path, p)
            cv.restore()
        }
        if (edit && selected?.kind == 'd') {
            p.style = Paint.Style.STROKE; p.strokeWidth = 5f; p.color = 0xFFFFD83B.toInt()
            cv.drawCircle(mx, my, span + r * 1.15f, p)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val x = e.getX(i)
                val y = e.getY(i)
                val g = if (edit) null else dpadInfo()
                var c = ctls.lastOrNull { hit(it, x, y) && (it.kind != 'd' || g == null) }
                if (c == null && edit) {
                    val gi = dpadInfo()
                    if (gi != null && hypot(x - gi[0], y - gi[1]) <= gi[3]) c = ctls.first { it.kind == 'd' }
                }
                if (c != null) {
                    down[e.getPointerId(i)] = c
                    if (c.kind == 'd') { dragX = x; dragY = y }
                    if (edit) selected = c else {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        if (c.kind == 'g') onToggleGyro?.invoke()
                    }
                } else if (g != null && dpadPtr == -1 && hypot(x - g[0], y - g[1]) <= g[3]) {
                    dpadPtr = e.getPointerId(i)
                    setDpad(dpadDir(x, y, 0))
                } else if (edit) selected = null
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                val pid = e.getPointerId(i)
                if (pid == dpadPtr) { setDpad(dpadDir(e.getX(i), e.getY(i), dpadMask)); continue }
                val c = down[pid] ?: continue
                move(c, e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pid = e.getPointerId(e.actionIndex)
                if (pid == dpadPtr) { dpadPtr = -1; dpadMask = 0 }
                else down.remove(pid)?.let { it.vx = 0f; it.vy = 0f }
            }
            MotionEvent.ACTION_CANCEL -> { down.clear(); dpadPtr = -1; dpadMask = 0; ctls.forEach { it.vx = 0f; it.vy = 0f } }
        }
        sendReport()
        invalidate()
        return true
    }

    private fun move(c: Ctl, x: Float, y: Float) {
        if (edit) {
            if (c.kind == 'd') {
                val ds = ctls.filter { it.kind == 'd' }
                var dx = (x - dragX) / width
                var dy = (y - dragY) / height
                for (a in ds) {
                    dx = dx.coerceIn(.03f - a.cx, .97f - a.cx)
                    dy = dy.coerceIn(.05f - a.cy, .95f - a.cy)
                }
                for (a in ds) { a.cx += dx; a.cy += dy }
                dragX = x; dragY = y
                return
            }
            c.cx = (x / width).coerceIn(.03f, .97f)
            c.cy = (y / height).coerceIn(.05f, .95f)
        } else if (c.kind == 's') {
            // la palanca llega al máximo al recorrer el 60 % del círculo, no el 100 %
            var dx = (x - c.cx * width) / (rad(c) * REACH)
            var dy = (y - c.cy * height) / (rad(c) * REACH)
            val m = hypot(dx, dy)
            if (m > 1f) { dx /= m; dy /= m }
            c.vx = dx; c.vy = dy
        }
    }

    private fun sendReport() {
        var b = 0
        var mask = 0
        val ax = IntArray(4)
        var gas = 0
        var brk = 0
        var tx = 0f
        var ty = 0f
        if (!edit) for (c in down.values) when (c.kind) {
            'b', 'r' -> {
                b = b or (1 shl bitOf(c))
                if (c.id == 7) gas = 255
                if (c.id == 6) brk = 255
            }
            'd' -> mask = mask or c.id
            's' -> {
                val m = hypot(c.vx, c.vy)
                if (m > dead) {
                    val norm = ((m - dead) / (1f - dead)).coerceIn(0f, 1f)
                    if (c.id == 1) {
                        // cámara: curva (más fina cerca del centro) y luego sensibilidad
                        val curved = Math.pow(norm.toDouble(), camCurve.toDouble()).toFloat()
                        val k = (curved * gainRight).coerceAtMost(1f) / m
                        tx = c.vx * k
                        ty = c.vy * k
                    } else {
                        val k = (norm * gain).coerceAtMost(1f) / m
                        ax[0] = (c.vx * k * 127).roundToInt().coerceIn(-127, 127)
                        ax[1] = (c.vy * k * 127).roundToInt().coerceIn(-127, 127)
                    }
                }
            }
        }
        if (!edit) {
            // suavizado de la cámara según el tiempo real entre actualizaciones
            val now = System.nanoTime()
            val dt = if (lastT == 0L) 0.016f else ((now - lastT) / 1e9f).coerceIn(0.001f, 0.05f)
            lastT = now
            val idle = tx == 0f && ty == 0f
            val tau = camSmooth * 0.08f * (if (idle) 0.5f else 1f)
            val a = if (tau <= 0f) 1f else 1f - kotlin.math.exp(-dt / tau)
            rsx += (tx - rsx) * a
            rsy += (ty - rsy) * a
            if (idle) {
                if (abs(rsx) < .004f) rsx = 0f
                if (abs(rsy) < .004f) rsy = 0f
            }
            ax[2] = (rsx * 127).roundToInt().coerceIn(-127, 127)
            ax[3] = (rsy * 127).roundToInt().coerceIn(-127, 127)
            // mientras la cámara se está acomodando, se sigue enviando a la velocidad de la pantalla
            if ((abs(tx - rsx) > .003f || abs(ty - rsy) > .003f) && !ticking) { ticking = true; postOnAnimation(ticker) }
        } else { rsx = 0f; rsy = 0f; lastT = 0L }
        if (!edit && gyroOn) {
            ax[2] = (ax[2] + gx * 127).roundToInt().coerceIn(-127, 127)
            ax[3] = (ax[3] + gy * 127).roundToInt().coerceIn(-127, 127)
        }
        if (!edit) mask = mask or dpadMask
        val hat = when (mask) { 1 -> 1; 3 -> 2; 2 -> 3; 6 -> 4; 4 -> 5; 12 -> 6; 8 -> 7; 9 -> 8; else -> 0 }
        val r = byteArrayOf(b.toByte(), (b shr 8).toByte(), hat.toByte(),
            ax[0].toByte(), ax[1].toByte(), ax[2].toByte(), ax[3].toByte(),
            gas.toByte(), brk.toByte())
        if (!r.contentEquals(lastRep)) { lastRep = r; onReport?.invoke(r) }
    }

    fun toJson(): String {
        val a = JSONArray()
        for (c in ctls) a.put(JSONObject().put("k", c.kind.toString()).put("i", c.id)
            .put("x", c.cx.toDouble()).put("y", c.cy.toDouble()).put("s", c.size.toDouble()).put("l", c.label))
        return a.toString()
    }

    fun load(json: String) {
        val a = JSONArray(json)
        ctls = MutableList(a.length()) {
            val o = a.getJSONObject(it)
            Ctl(o.getString("k")[0], o.getInt("i"), o.getDouble("x").toFloat(), o.getDouble("y").toFloat(),
                o.getDouble("s").toFloat(), o.getString("l"))
        }
        selected = null
        invalidate()
    }
}
