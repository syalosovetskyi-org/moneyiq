package org.syalosovetskyi.onemoney

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.*
import androidx.biometric.BiometricPrompt
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.syalosovetskyi.onemoney.util.AppLock
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.syalosovetskyi.onemoney.data.repository.SettingsRepository
import org.syalosovetskyi.onemoney.data.repository.ThemeMode
import org.syalosovetskyi.onemoney.ui.navigation.onemoneyNavGraph
import org.syalosovetskyi.onemoney.ui.settings.SettingsViewModel
import org.syalosovetskyi.onemoney.ui.theme.OneMoneyThemeProvider
import org.syalosovetskyi.onemoney.ui.theme.onemoneyTheme
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var settingsRepository: SettingsRepository

    private val screenRequestId = mutableLongStateOf(0L)
    private val requestedScreen = mutableStateOf<String?>(null)
    // Холодний старт починається з CHECKING (порожній екран), а не з «розблоковано»:
    // баланси не показуються, доки не прочитано налаштування захисту (#3950).
    private val lockUi = mutableStateOf(if (AppLock.session.isUnlocked()) LockUi.UNLOCKED else LockUi.CHECKING)
    private var authInProgress = false

    private enum class LockUi { CHECKING, LOCKED, UNLOCKED }

    // Експорт сирих файлів бази з екрана «базу не відкрито» (#3949).
    private val exportDatabase = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@registerForActivityResult  // користувач закрив вибір файлу
        lifecycleScope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val out = contentResolver.openOutputStream(uri)
                        ?: throw java.io.IOException("No output stream for $uri")
                    out.use { org.syalosovetskyi.onemoney.data.db.DatabaseOpenGuard.exportRawDatabase(this@MainActivity, it) }
                    true
                } catch (failure: Exception) {
                    CrashReporter.warning("MainActivity", "Raw database export failed", failure)
                    false
                }
            }
            Toast.makeText(
                this@MainActivity,
                if (ok) R.string.db_export_done else R.string.db_export_failed,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * Екран «базу не відкрито» показується без LockScreen, тому сам експорт закрито
     * свіжою автентифікацією, коли увімкнено захист входу. Експорт стартує лише з
     * onAuthenticationSucceeded; будь-яка помилка автентифікації — відмова.
     */
    private fun exportDatabaseAfterAuth(fileName: String) {
        lifecycleScope.launch {
            val protection = try {
                settingsRepository.settings.first().loginProtectionEnabled
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                // Не знаємо, чи увімкнено захист, — вимагаємо автентифікацію.
                CrashReporter.warning("MainActivity", "Could not read login protection; requiring auth for export", failure)
                true
            }
            val canAuth = BiometricManager.from(this@MainActivity)
                .canAuthenticate(BIOMETRIC_STRONG or DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS
            when (org.syalosovetskyi.onemoney.ui.main.decideDatabaseExport(protection, canAuth)) {
                org.syalosovetskyi.onemoney.ui.main.ExportDecision.EXPORT_NOW -> exportDatabase.launch(fileName)
                org.syalosovetskyi.onemoney.ui.main.ExportDecision.REFUSE -> {
                    android.util.Log.w("MainActivity", "Database export refused: protection on, device cannot authenticate")
                    Toast.makeText(this@MainActivity, R.string.db_export_auth_required, Toast.LENGTH_LONG).show()
                }
                org.syalosovetskyi.onemoney.ui.main.ExportDecision.AUTHENTICATE -> BiometricPrompt(
                    this@MainActivity,
                    ContextCompat.getMainExecutor(this@MainActivity),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            exportDatabase.launch(fileName)
                        }
                        override fun onAuthenticationError(code: Int, msg: CharSequence) {
                            android.util.Log.w("MainActivity", "Database export refused: auth error $code")
                            Toast.makeText(this@MainActivity, R.string.db_export_auth_required, Toast.LENGTH_LONG).show()
                        }
                    }
                ).authenticate(
                    BiometricPrompt.PromptInfo.Builder()
                        .setTitle("Zerno")
                        .setSubtitle(getString(R.string.db_blocked_export))
                        .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
                        .build()
                )
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // Apply the user-selected app language before the activity resources are resolved.
        super.attachBaseContext(org.syalosovetskyi.onemoney.util.LocaleWrapper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedScreen.value = intent.getStringExtra("zerno.screen")
        enableEdgeToEdge()
        val dbState = org.syalosovetskyi.onemoney.data.db.DatabaseOpenGuard.state(this)
        if (dbState is org.syalosovetskyi.onemoney.data.db.DbOpenState.Blocked) {
            // Без шляху міграції Room упав би на першому запиті; стирати дані не можна.
            setContent {
                onemoneyTheme {
                    org.syalosovetskyi.onemoney.ui.main.DatabaseBlockedScreen(dbState) {
                        exportDatabaseAfterAuth("zerno-db-v${dbState.onDisk}.zip")
                    }
                }
            }
            return
        }
        setContent {
            val settings by settingsRepository.settings.collectAsStateWithLifecycle(
                initialValue = org.syalosovetskyi.onemoney.data.repository.AppSettings()
            )
            val systemDark  = isSystemInDarkTheme()
            val darkTheme   = when (settings.themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT  -> false
                ThemeMode.DARK   -> true
            }
            val accentColor = Color(settings.accentColorArgb)

            onemoneyTheme(darkTheme = darkTheme, accentColor = accentColor) {
                OneMoneyThemeProvider(darkTheme = darkTheme) {
                    when (lockUi.value) {
                        LockUi.UNLOCKED ->
                            onemoneyNavGraph(requestedScreen = requestedScreen.value, screenRequestId = screenRequestId.longValue)
                        LockUi.LOCKED -> LockScreen(onUnlock = { triggerBiometric() })
                        LockUi.CHECKING -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        screenRequestId.longValue++
        requestedScreen.value = intent.getStringExtra("zerno.screen")
    }

    override fun onStop() {
        super.onStop()
        AppLock.session.onBackground()
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            val protection = try {
                settingsRepository.settings.first().loginProtectionEnabled
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                // Не прочитали налаштування — безпечніше замкнути, ніж показати баланси.
                CrashReporter.warning(TAG, "Could not read login protection setting; locking", failure)
                true
            }
            // Без превʼю балансів у «Недавніх», коли захист увімкнено.
            if (protection) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            lockUi.value = if (AppLock.session.onForeground(protection)) LockUi.LOCKED else LockUi.UNLOCKED
        }
    }

    private fun triggerBiometric() {
        if (authInProgress) return
        val bm = BiometricManager.from(this)
        val canAuth = bm.canAuthenticate(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            // Ні біометрії, ні PIN на пристрої — замкнути нема чим; пускаємо, але видно в лозі.
            android.util.Log.w(TAG, "Login protection on, but device cannot authenticate (code $canAuth)")
            AppLock.session.onAuthenticationUnavailable()
            lockUi.value = LockUi.UNLOCKED
            return
        }
        authInProgress = true

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                authInProgress = false
                AppLock.session.onAuthenticated()
                lockUi.value = LockUi.UNLOCKED
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                // Лишаємось на екрані блокування; кнопка «Розблокувати» дає повторити (lockout тощо).
                authInProgress = false
                android.util.Log.w(TAG, "Biometric error $code: $msg")
                if (code == BiometricPrompt.ERROR_USER_CANCELED ||
                    code == BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                    finish()
                }
            }
            override fun onAuthenticationFailed() {
                Toast.makeText(this@MainActivity, "Автентифікацію не пройдено", Toast.LENGTH_SHORT).show()
            }
        })

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Zerno")
            .setSubtitle("Підтвердіть особу для входу")
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()

        prompt.authenticate(info)
    }
}

private const val TAG = "MainActivity"

@Composable
private fun LockScreen(onUnlock: () -> Unit) {
    LaunchedEffect(Unit) { onUnlock() }
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center
    ) {
        Button(onClick = onUnlock) { Text(stringResource(R.string.lock_unlock)) }
    }
}
