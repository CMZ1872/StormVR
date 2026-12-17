package com.stormvr.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Joy-Con (Nintendo Switch) como controle 3DoF do StormVR, usando o GIROSCÓPIO e o acelerômetro do próprio Joy-Con.
 *
 * Como funciona: no Android 12+ (API 31) o sistema expõe os sensores de movimento de controles Bluetooth por
 * [InputDevice.getSensorManager] — no Joy-Con isso depende do driver hid-nintendo no kernel do celular (a maioria dos
 * aparelhos com Android 13+ tem). Fundimos giroscópio + acelerômetro (Madgwick, o mesmo filtro do firmware ESP32) e
 * entregamos ao [ControllerHub] como mais um controle: Joy-Con (L) = mão esquerda, Joy-Con (R) = mão direita.
 * Assim ele vale na Sala VR (laser), no StormSaber (sabre) e, com "Enviar controles ao PC", no SteamVR.
 *
 * Os eixos do sensor mudam de aparelho para aparelho, então há uma CALIBRAÇÃO de 2 passos (tela Configurações › Controles):
 *  1) segure o Joy-Con apontando para a frente, botões para cima  -> aprende o "para cima";
 *  2) aponte-o para o teto                                         -> aprende o "para a frente".
 *
 * Botões (quando o Joy-Con tem sensores e a opção está ligada, ele deixa de ser gamepad e vira controle VR):
 *  ZR/ZL = Trigger   R/L = Grip   A/B/X/Y (ou as setas do Joy-Con L) = A/B/X/Y   +/− = Start   analógico clicado = L3
 *  Home/Captura = Y (centrar a vista e o apontar).
 */
object JoyCon {
    private const val NINTENDO = 0x057E
    private const val PID_L = 0x2006
    private const val PID_R = 0x2007
    private const val SUBMIT_NS = 8_000_000L          // ~120 Hz para o hub

    class Dev(val id: Int, val left: Boolean, val name: String) {
        @Volatile var buttons = 0
        @Volatile var jx = 0f
        @Volatile var jy = 0f
        @Volatile var hasSensors = false
        val rawAcc = FloatArray(3)                    // último acelerômetro (referencial do sensor) — usado na calibração
        val accB = FloatArray(3)
        var haveAcc = false
        val bias = FloatArray(3)
        var lastGyroNs = 0L
        var lastSubmitNs = 0L
        var startNs = 0L
        // quaternion (w,x,y,z) do corpo: X = para onde aponta, Y = esquerda, Z = cima
        var q0 = 1f; var q1 = 0f; var q2 = 0f; var q3 = 0f
        @Volatile var roll = 0f; @Volatile var pitch = 0f; @Volatile var yaw = 0f
        var sm: SensorManager? = null
        var listener: SensorEventListener? = null
    }

    private val devs = HashMap<Int, Dev>()
    private var app: Context? = null
    private var im: InputManager? = null
    private var thread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var users = 0
    private val main = Handler(Looper.getMainLooper())

    /** Liga/desliga o uso do Joy-Con como controle VR (salvo). */
    var enabled: Boolean
        get() = app?.getSharedPreferences("joycon", Context.MODE_PRIVATE)?.getBoolean("on", true) ?: true
        set(v) { app?.getSharedPreferences("joycon", Context.MODE_PRIVATE)?.edit()?.putBoolean("on", v)?.apply() }

    // ------------------------------------------------------------------ calibração (por lado: 0 = L, 1 = R)
    private val up = Array(2) { floatArrayOf(0f, 0f, 1f) }
    private val fwd = Array(2) { floatArrayOf(0f, 1f, 0f) }
    private val rot = Array(2) { FloatArray(9) }        // linhas: frente, esquerda, cima (no referencial do sensor)
    private val calibrated = BooleanArray(2)

    private fun side(d: Dev) = if (d.left) 0 else 1

    private fun loadCal(c: Context) {
        val p = c.getSharedPreferences("joycon", Context.MODE_PRIVATE)
        for (s in 0..1) {
            val k = if (s == 0) "L" else "R"
            if (p.contains("up${k}0")) {
                for (i in 0..2) { up[s][i] = p.getFloat("up$k$i", up[s][i]); fwd[s][i] = p.getFloat("fw$k$i", fwd[s][i]) }
                calibrated[s] = true
            }
            buildR(s)
        }
    }

    private fun saveCal(s: Int) {
        val e = app?.getSharedPreferences("joycon", Context.MODE_PRIVATE)?.edit() ?: return
        val k = if (s == 0) "L" else "R"
        for (i in 0..2) { e.putFloat("up$k$i", up[s][i]); e.putFloat("fw$k$i", fwd[s][i]) }
        e.apply()
    }

    private fun norm(v: FloatArray): Boolean {
        val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]); if (n < 1e-6f) return false
        v[0] /= n; v[1] /= n; v[2] /= n; return true
    }

    /** Monta a rotação sensor -> corpo a partir de "cima" e "frente" (a frente é ortogonalizada em relação a cima). */
    private fun buildR(s: Int) {
        val u = up[s].copyOf(); val f = fwd[s].copyOf()
        if (!norm(u)) { u[0] = 0f; u[1] = 0f; u[2] = 1f }
        val dot = f[0] * u[0] + f[1] * u[1] + f[2] * u[2]
        for (i in 0..2) f[i] -= dot * u[i]
        if (!norm(f)) { // frente paralela a cima: escolhe qualquer eixo perpendicular
            val a = if (abs(u[0]) < 0.9f) floatArrayOf(1f, 0f, 0f) else floatArrayOf(0f, 1f, 0f)
            val d2 = a[0] * u[0] + a[1] * u[1] + a[2] * u[2]
            for (i in 0..2) f[i] = a[i] - d2 * u[i]
            norm(f)
        }
        val l = floatArrayOf(u[1] * f[2] - u[2] * f[1], u[2] * f[0] - u[0] * f[2], u[0] * f[1] - u[1] * f[0])   // esquerda = cima × frente
        val m = rot[s]
        m[0] = f[0]; m[1] = f[1]; m[2] = f[2]
        m[3] = l[0]; m[4] = l[1]; m[5] = l[2]
        m[6] = u[0]; m[7] = u[1]; m[8] = u[2]
    }

    /** Passo 1: Joy-Con apontando para a frente, botões para cima, PARADO. Devolve a mensagem para o usuário. */
    fun calibrateUp(): String = calibStep { d, s -> up[s] = d.rawAcc.copyOf() }

    /** Passo 2: Joy-Con apontando para o TETO, parado. */
    fun calibrateForward(): String = calibStep { d, s -> fwd[s] = d.rawAcc.copyOf(); calibrated[s] = true }

    private fun calibStep(op: (Dev, Int) -> Unit): String {
        val list = synchronized(devs) { devs.values.filter { it.hasSensors && it.haveAcc } }
        if (list.isEmpty()) return "Nenhum Joy-Con com sensores conectado."
        for (d in list) {
            val s = side(d)
            op(d, s); buildR(s); saveCal(s)
            d.q0 = 1f; d.q1 = 0f; d.q2 = 0f; d.q3 = 0f; d.startNs = 0L      // refaz a orientação com os eixos novos
        }
        return "Calibrado: " + list.joinToString { if (it.left) "Joy-Con (L)" else "Joy-Con (R)" }
    }

    // ------------------------------------------------------------------ ciclo de vida
    private val devListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(id: Int) { scan() }
        override fun onInputDeviceRemoved(id: Int) { removeDev(id) }
        override fun onInputDeviceChanged(id: Int) { removeDev(id); scan() }
    }

    /** Começa a ouvir (contador de uso: cada [acquire] precisa de um [release]). */
    @Synchronized
    fun acquire(c: Context) {
        users++
        if (users > 1) return
        val a = c.applicationContext
        app = a
        loadCal(a)
        val t = HandlerThread("JoyCon-imu").also { it.start() }
        thread = t
        sensorHandler = Handler(t.looper)
        im = (a.getSystemService(Context.INPUT_SERVICE) as InputManager).also { it.registerInputDeviceListener(devListener, main) }
        scan()
    }

    @Synchronized
    fun release() {
        if (users == 0) return
        users--
        if (users > 0) return
        try { im?.unregisterInputDeviceListener(devListener) } catch (_: Throwable) { }
        im = null
        synchronized(devs) { for (id in devs.keys.toList()) removeDev(id) }
        thread?.quitSafely(); thread = null; sensorHandler = null
    }

    private fun isJoyCon(d: InputDevice): Boolean? {
        val n = d.name ?: ""
        if (d.vendorId == NINTENDO && d.productId == PID_L) return true
        if (d.vendorId == NINTENDO && d.productId == PID_R) return false
        if (n.contains("Joy-Con", true)) {
            return n.contains("(L)", true) || n.contains("Left", true)
        }
        return null
    }

    private fun scan() {
        for (id in InputDevice.getDeviceIds()) {
            if (synchronized(devs) { devs.containsKey(id) }) continue
            val d = InputDevice.getDevice(id) ?: continue
            val left = isJoyCon(d) ?: continue
            val dev = Dev(id, left, d.name ?: "Joy-Con")
            synchronized(devs) { devs[id] = dev }
            if (Build.VERSION.SDK_INT >= 31) attachSensors(d, dev)
        }
    }

    private fun attachSensors(d: InputDevice, dev: Dev) {
        if (Build.VERSION.SDK_INT < 31) return
        val sm = try { d.sensorManager } catch (_: Throwable) { null } ?: return
        val g = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        val a = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { onSample(dev, e) }
            override fun onAccuracyChanged(s: Sensor?, acc: Int) {}
        }
        val h = sensorHandler
        sm.registerListener(l, g, SensorManager.SENSOR_DELAY_FASTEST, h)
        sm.registerListener(l, a, SensorManager.SENSOR_DELAY_FASTEST, h)
        dev.sm = sm; dev.listener = l; dev.hasSensors = true
    }

    private fun removeDev(id: Int) {
        val d = synchronized(devs) { devs.remove(id) } ?: return
        try { d.sm?.unregisterListener(d.listener) } catch (_: Throwable) { }
        ControllerHub.release("joycon:$id")
    }

    // ------------------------------------------------------------------ fusão
    private fun onSample(d: Dev, e: SensorEvent) {
        val s = side(d)
        val m = rot[s]
        val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
        val bx = m[0] * x + m[1] * y + m[2] * z
        val by = m[3] * x + m[4] * y + m[5] * z
        val bz = m[6] * x + m[7] * y + m[8] * z
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            d.rawAcc[0] = x; d.rawAcc[1] = y; d.rawAcc[2] = z
            d.accB[0] = bx; d.accB[1] = by; d.accB[2] = bz; d.haveAcc = true
            return
        }
        // giroscópio (rad/s): integra
        val now = e.timestamp
        if (d.lastGyroNs == 0L || !d.haveAcc) { d.lastGyroNs = now; return }
        val dt = ((now - d.lastGyroNs) / 1e9f).coerceIn(0.0005f, 0.05f)
        d.lastGyroNs = now
        if (d.startNs == 0L) d.startNs = now
        // bias do giroscópio aprendido sozinho quando o Joy-Con está quase parado (reduz o yaw "andando")
        var gx = bx - d.bias[0]; var gy = by - d.bias[1]; var gz = bz - d.bias[2]
        val an = sqrt(d.accB[0] * d.accB[0] + d.accB[1] * d.accB[1] + d.accB[2] * d.accB[2])
        if (abs(gx) < 0.04f && abs(gy) < 0.04f && abs(gz) < 0.04f && abs(an - 9.81f) < 0.6f) {
            d.bias[0] += (bx - d.bias[0]) * 0.01f; d.bias[1] += (by - d.bias[1]) * 0.01f; d.bias[2] += (bz - d.bias[2]) * 0.01f
        }
        if (abs(gx) < 0.003f) gx = 0f; if (abs(gy) < 0.003f) gy = 0f; if (abs(gz) < 0.003f) gz = 0f
        val beta = if (now - d.startNs < 1_000_000_000L) 2.0f else 0.06f       // converge rápido no 1º segundo
        madgwick(d, gx, gy, gz, d.accB[0], d.accB[1], d.accB[2], dt, beta)
        // Euler: roll em X (frente), pitch + = para CIMA, yaw + = para a ESQUERDA (convenção do ControllerHub)
        val w = d.q0; val qx = d.q1; val qy = d.q2; val qz = d.q3
        val r2d = 57.29578f
        d.roll = atan2(2f * (w * qx + qy * qz), 1f - 2f * (qx * qx + qy * qy)) * r2d
        d.pitch = -asin((2f * (w * qy - qz * qx)).coerceIn(-1f, 1f)) * r2d
        d.yaw = atan2(2f * (w * qz + qx * qy), 1f - 2f * (qy * qy + qz * qz)) * r2d
        if (now - d.lastSubmitNs >= SUBMIT_NS) {
            d.lastSubmitNs = now
            if (enabled) {
                val hand = ControllerHub.submit("joycon:${d.id}", d.left, d.buttons, d.jx, d.jy, d.roll, d.pitch, d.yaw, if (d.left) "Joy-Con (L)" else "Joy-Con (R)")
                if (hand != null) BtForward.onBle(hand, d.buttons, d.jx, d.jy, d.roll, d.pitch, d.yaw)
            }
        }
    }

    /** Madgwick 6 eixos (igual ao imu_fusion.h do firmware). */
    private fun madgwick(d: Dev, gx: Float, gy: Float, gz: Float, ax0: Float, ay0: Float, az0: Float, dt: Float, beta: Float) {
        var q0 = d.q0; var q1 = d.q1; var q2 = d.q2; var q3 = d.q3
        var qDot1 = 0.5f * (-q1 * gx - q2 * gy - q3 * gz)
        var qDot2 = 0.5f * (q0 * gx + q2 * gz - q3 * gy)
        var qDot3 = 0.5f * (q0 * gy - q1 * gz + q3 * gx)
        var qDot4 = 0.5f * (q0 * gz + q1 * gy - q2 * gx)
        var ax = ax0; var ay = ay0; var az = az0
        val an = ax * ax + ay * ay + az * az
        if (an > 1e-6f) {
            var r = 1f / sqrt(an)
            ax *= r; ay *= r; az *= r
            val _2q0 = 2 * q0; val _2q1 = 2 * q1; val _2q2 = 2 * q2; val _2q3 = 2 * q3
            val _4q0 = 4 * q0; val _4q1 = 4 * q1; val _4q2 = 4 * q2
            val _8q1 = 8 * q1; val _8q2 = 8 * q2
            val q0q0 = q0 * q0; val q1q1 = q1 * q1; val q2q2 = q2 * q2; val q3q3 = q3 * q3
            val s0 = _4q0 * q2q2 + _2q2 * ax + _4q0 * q1q1 - _2q1 * ay
            val s1 = _4q1 * q3q3 - _2q3 * ax + 4 * q0q0 * q1 - _2q0 * ay - _4q1 + _8q1 * q1q1 + _8q1 * q2q2 + _4q1 * az
            val s2 = 4 * q0q0 * q2 + _2q0 * ax + _4q2 * q3q3 - _2q3 * ay - _4q2 + _8q2 * q1q1 + _8q2 * q2q2 + _4q2 * az
            val s3 = 4 * q1q1 * q3 - _2q1 * ax + 4 * q2q2 * q3 - _2q2 * ay
            val sn = s0 * s0 + s1 * s1 + s2 * s2 + s3 * s3
            if (sn > 1e-12f) {
                r = 1f / sqrt(sn)
                qDot1 -= beta * s0 * r; qDot2 -= beta * s1 * r; qDot3 -= beta * s2 * r; qDot4 -= beta * s3 * r
            }
        }
        q0 += qDot1 * dt; q1 += qDot2 * dt; q2 += qDot3 * dt; q3 += qDot4 * dt
        val n = 1f / sqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3)
        d.q0 = q0 * n; d.q1 = q1 * n; d.q2 = q2 * n; d.q3 = q3 * n
    }

    // ------------------------------------------------------------------ botões e analógico
    private fun devFor(deviceId: Int): Dev? {
        if (!enabled) return null
        val d = synchronized(devs) { devs[deviceId] } ?: return null
        return if (d.hasSensors) d else null                 // sem sensores ele continua sendo um gamepad comum
    }

    private fun bitFor(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_L2 -> ControllerUdp.BTN_TRIGGER
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L1 -> ControllerUdp.BTN_GRIP
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_RIGHT -> ControllerUdp.BTN_A
        KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_DPAD_DOWN -> ControllerUdp.BTN_B
        KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_DPAD_UP -> ControllerUdp.BTN_X
        KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_DPAD_LEFT -> ControllerUdp.BTN_Y
        KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT -> ControllerUdp.BTN_START
        KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR -> ControllerUdp.BTN_L3
        KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_Z, KeyEvent.KEYCODE_BUTTON_C -> ControllerUdp.BTN_Y   // Home/Captura: centrar
        else -> 0
    }

    /** Chamar no dispatchKeyEvent da Activity. true = era de um Joy-Con usado como controle VR (já tratado). */
    fun handleKey(e: KeyEvent): Boolean {
        val d = devFor(e.deviceId) ?: return false
        val bit = bitFor(e.keyCode)
        if (bit == 0) return e.keyCode != KeyEvent.KEYCODE_BACK                 // engole o resto (SL/SR…), menos o Voltar do sistema
        if (e.action == KeyEvent.ACTION_DOWN) d.buttons = d.buttons or bit
        else if (e.action == KeyEvent.ACTION_UP) d.buttons = d.buttons and bit.inv()
        return true
    }

    /** Chamar no dispatchGenericMotionEvent. Lê o analógico (o eixo muda conforme o driver: X/Y, Z/RZ ou RX/RY). */
    fun handleMotion(ev: MotionEvent): Boolean {
        val d = devFor(ev.deviceId) ?: return false
        if (ev.action != MotionEvent.ACTION_MOVE) return true
        val pairs = arrayOf(
            intArrayOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y),
            intArrayOf(MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ),
            intArrayOf(MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        )
        var bx = 0f; var by = 0f
        for (p in pairs) {
            val x = ev.getAxisValue(p[0]); val y = ev.getAxisValue(p[1])
            if (x * x + y * y > bx * bx + by * by) { bx = x; by = y }
        }
        // setas do Joy-Con L às vezes chegam como HAT
        d.jx = if (abs(bx) < 0.12f) 0f else bx
        d.jy = if (abs(by) < 0.12f) 0f else -by                // + = para cima (convenção do ControllerHub)
        return true
    }

    // ------------------------------------------------------------------ diagnóstico
    fun status(): String {
        val sb = StringBuilder()
        sb.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        val list = synchronized(devs) { devs.values.toList() }
        if (list.isEmpty()) {
            sb.append("Nenhum Joy-Con conectado. Pareie-o nas configurações de Bluetooth do celular (segure o botão de sincronizar, na lateral).")
            return sb.toString()
        }
        for (d in list) {
            sb.append(if (d.left) "Joy-Con (L)" else "Joy-Con (R)").append(" — ").append(d.name).append('\n')
            if (!d.hasSensors) {
                sb.append(if (Build.VERSION.SDK_INT < 31) "  sem giroscópio: precisa de Android 12 ou mais novo\n"
                          else "  sem giroscópio: o kernel deste celular não expõe o sensor do Joy-Con (driver hid-nintendo). Ele funciona só como gamepad.\n")
            } else {
                sb.append("  giroscópio OK").append(if (calibrated[side(d)]) " · calibrado" else " · NÃO calibrado (faça os 2 passos abaixo)").append('\n')
                sb.append("  apontando: yaw %.0f°  pitch %.0f°  roll %.0f°  botões %04x\n".format(d.yaw, d.pitch, d.roll, d.buttons))
            }
        }
        if (!enabled) sb.append("(uso como controle VR desligado)")
        return sb.toString().trimEnd()
    }
}
