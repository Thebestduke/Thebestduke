package com.thebestduke.controlremoto

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Ejecuta en este celular las órdenes que llegan del controlador:
 * toques, toques largos, deslizamientos, botones del sistema y texto.
 * Las coordenadas llegan normalizadas (0..1) y se convierten a píxeles reales.
 */
class ControlAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ControlAccessibilityService? = null
            private set

        val isActive: Boolean get() = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun toPixels(nx: Double, ny: Double): Pair<Float, Float> {
        val (w, h) = DisplayUtil.realSize(this)
        val x = (nx.coerceIn(0.0, 1.0) * (w - 1)).toFloat()
        val y = (ny.coerceIn(0.0, 1.0) * (h - 1)).toFloat()
        return x to y
    }

    private fun stroke(path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 10_000)))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun tap(nx: Double, ny: Double): Boolean {
        val (x, y) = toPixels(nx, ny)
        return stroke(Path().apply { moveTo(x, y) }, 50)
    }

    fun longPress(nx: Double, ny: Double): Boolean {
        val (x, y) = toPixels(nx, ny)
        return stroke(Path().apply { moveTo(x, y) }, 800)
    }

    /** Deslizamiento que sigue la trayectoria del dedo (puntos normalizados). */
    fun swipe(points: List<Pair<Double, Double>>, durationMs: Long): Boolean {
        if (points.size < 2) return false
        val path = Path()
        points.forEachIndexed { i, (nx, ny) ->
            val (x, y) = toPixels(nx, ny)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        return stroke(path, durationMs.coerceIn(60, 3000))
    }

    /** Devuelve null si la acción se ejecutó, o un mensaje si no está disponible. */
    fun systemKey(key: String): String? {
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            "lock" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN
            else return "Bloquear requiere Android 9 o superior"
            "screenshot" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_TAKE_SCREENSHOT
            else return "La captura requiere Android 9 o superior"
            else -> return "Botón desconocido: $key"
        }
        return if (performGlobalAction(action)) null else "El sistema rechazó la acción"
    }

    private fun focusedInput(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun currentText(node: AccessibilityNodeInfo): String {
        if (node.isShowingHintText) return ""
        return node.text?.toString() ?: ""
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun typeText(text: String): String? {
        val node = focusedInput() ?: return "Toca primero un campo de texto en la pantalla"
        return if (setText(node, currentText(node) + text)) null else "Ese campo no acepta texto"
    }

    fun backspace(): String? {
        val node = focusedInput() ?: return "No hay un campo de texto seleccionado"
        val current = currentText(node)
        if (current.isEmpty()) return null
        val cut = current.offsetByCodePoints(current.length, -1)
        return if (setText(node, current.substring(0, cut))) null else "Ese campo no permite borrar"
    }

    fun enter(): String? {
        if (Build.VERSION.SDK_INT < 30) return "Enter requiere Android 11 o superior"
        val node = focusedInput() ?: return "No hay un campo de texto seleccionado"
        val ok = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return if (ok) null else "Ese campo no acepta Enter"
    }
}
