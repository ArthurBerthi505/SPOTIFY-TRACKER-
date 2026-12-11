package app.tracker.llm

import android.content.Context
import android.os.PowerManager

/**
 * Segura um "wake lock" parcial (processador ligado, tela pode apagar) enquanto o modelo do celular gera.
 * Tem um limite de tempo próprio: se algo travar, o sistema solta o bloqueio sozinho em vez de gastar a bateria.
 */
class WakeLockGuard(context: Context) : AwakeGuard {
    private val power = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    override suspend fun <T> hold(block: suspend () -> T): T {
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "spotifytracker:lira").apply { setReferenceCounted(false) }
        lock.acquire(MAX_HOLD_MS)
        try {
            return block()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private companion object {
        const val MAX_HOLD_MS = 20 * 60 * 1000L
    }
}
