package org.syalosovetskyi.onemoney.util

/**
 * Коли показувати біометрію (serg/tasks#3950).
 *
 * Раніше `isUnlocked` стартував з `true`, а блокування вмикалось лише при
 * `lastPausedAt > 0`: після смерті процесу (свайп із «Недавніх», система вбила)
 * холодний старт відкривав усі баланси без біометрії.
 *
 * Тепер стан «розблоковано» живе лише в пам'яті процесу ([AppLock.session]) і нікуди
 * не зберігається — новий процес завжди починає заблокованим. Між Activity (поворот
 * екрана) стан переживає, бо об'єкт процесний.
 */
class AppLockPolicy(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var unlocked = false
    private var backgroundedAt: Long? = null

    /**
     * Застосунок на передньому плані (onStart). true — треба показати екран блокування:
     * захист увімкнено і або процес ще не розблоковано (холодний старт), або у фоні
     * провели довше за [timeoutMs].
     */
    fun onForeground(protectionEnabled: Boolean): Boolean {
        if (!protectionEnabled) return false
        if (!unlocked) return true
        val since = backgroundedAt
        backgroundedAt = null
        if (since != null && clock() - since > timeoutMs) {
            unlocked = false
            return true
        }
        return false
    }

    fun isUnlocked(): Boolean = unlocked

    fun onAuthenticated() {
        unlocked = true
        backgroundedAt = null
    }

    /**
     * Пристрій не вміє ні біометрію, ні PIN: замкнути нема чим, тож пускаємо.
     * Окремий метод, щоб ця деградація була явною в коді й логах.
     */
    fun onAuthenticationUnavailable() = onAuthenticated()

    /** Застосунок пішов у фон (onStop). Відлік таймауту починається звідси. */
    fun onBackground() {
        if (unlocked) backgroundedAt = clock()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
    }
}

/** Один стан на процес: смерть процесу = нове [AppLockPolicy] = заблоковано. */
object AppLock {
    val session = AppLockPolicy()
}
