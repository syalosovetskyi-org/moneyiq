package org.syalosovetskyi.onemoney.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * serg/tasks#3950: після смерті процесу холодний старт відкривав баланси без біометрії,
 * бо `isUnlocked` стартував з true, а замок вмикався лише при `lastPausedAt > 0`.
 */
class AppLockPolicyTest {

    private var now = 1_000_000L
    private fun policy() = AppLockPolicy(timeoutMs = 30_000L, clock = { now })

    @Test fun cold_start_with_protection_is_locked() {
        assertTrue(policy().onForeground(protectionEnabled = true))
    }

    @Test fun unlocked_state_does_not_survive_process_death() {
        val first = policy()
        first.onAuthenticated()
        assertFalse(first.onForeground(true))
        // Новий процес = новий об'єкт політики; нічого не збережено на диск.
        val afterProcessDeath = policy()
        assertFalse(afterProcessDeath.isUnlocked())
        assertTrue(afterProcessDeath.onForeground(true))
    }

    @Test fun cold_start_without_protection_is_open() {
        assertFalse(policy().onForeground(protectionEnabled = false))
    }

    @Test fun short_background_keeps_unlocked() {
        val p = policy()
        p.onAuthenticated()
        p.onBackground()
        now += 29_000
        assertFalse(p.onForeground(true))
    }

    @Test fun background_longer_than_timeout_locks_again() {
        val p = policy()
        p.onAuthenticated()
        p.onBackground()
        now += 31_000
        assertTrue(p.onForeground(true))
        assertFalse(p.isUnlocked())
        // і лишається замкненим, доки не пройде автентифікацію
        assertTrue(p.onForeground(true))
        p.onAuthenticated()
        assertFalse(p.onForeground(true))
    }

    @Test fun time_spent_in_auth_screen_while_locked_does_not_count() {
        val p = policy()
        assertTrue(p.onForeground(true))
        p.onBackground()          // екран PIN системи перекрив Activity
        now += 120_000
        p.onAuthenticated()
        assertFalse(p.onForeground(true))
    }

    @Test fun enabling_protection_mid_session_locks_on_next_foreground() {
        val p = policy()
        assertFalse(p.onForeground(false))
        assertTrue(p.onForeground(true))
    }

    @Test fun device_without_authenticator_is_let_in_explicitly() {
        val p = policy()
        p.onAuthenticationUnavailable()
        assertFalse(p.onForeground(true))
    }
}
