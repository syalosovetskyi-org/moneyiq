package org.syalosovetskyi.onemoney.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.syalosovetskyi.onemoney.R
import org.syalosovetskyi.onemoney.data.db.BlockReason
import org.syalosovetskyi.onemoney.data.db.DbOpenState

/**
 * Показується замість застосунку, коли базу не можна відкрити без втрати даних
 * (відкат APK або розрив у ланцюжку міграцій, serg/tasks#3949). Дані не чіпаємо.
 */
@Composable
fun DatabaseBlockedScreen(state: DbOpenState.Blocked, onExport: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(stringResource(R.string.db_blocked_title), style = MaterialTheme.typography.headlineSmall)
            val explanation = when (state.reason) {
                BlockReason.NEWER_THAN_APP -> R.string.db_blocked_newer
                BlockReason.NO_MIGRATION_PATH -> R.string.db_blocked_gap
            }
            Text(stringResource(explanation, state.onDisk, state.supported), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.db_blocked_safe), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onExport) { Text(stringResource(R.string.db_blocked_export)) }
        }
    }
}

/** Що робити з натиском «Зберегти копію бази» (ревʼю безпеки #3949/#3950). */
enum class ExportDecision { EXPORT_NOW, AUTHENTICATE, REFUSE }

/**
 * Експорт сирої бази — це всі фінанси одним файлом, тож при увімкненому захисті входу
 * він можливий лише після свіжої біометрії/PIN. Пристрій не вміє автентифікувати —
 * відмова (на відміну від входу в застосунок, де ми пускаємо).
 */
fun decideDatabaseExport(loginProtectionEnabled: Boolean, canAuthenticate: Boolean): ExportDecision = when {
    !loginProtectionEnabled -> ExportDecision.EXPORT_NOW
    canAuthenticate -> ExportDecision.AUTHENTICATE
    else -> ExportDecision.REFUSE
}
