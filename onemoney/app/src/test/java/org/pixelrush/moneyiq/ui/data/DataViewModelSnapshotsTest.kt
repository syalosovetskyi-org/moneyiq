package org.syalosovetskyi.onemoney.ui.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.coVerify
import io.mockk.mockk
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.syalosovetskyi.onemoney.data.db.dao.AccountDao
import org.syalosovetskyi.onemoney.data.db.dao.TransactionDao
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import java.io.File

/**
 * serg/tasks#3949: знімки бази перед міграцією містять ті самі фінансові дані —
 * «видалити всі операції» мусить прибрати й їх. Robolectric — бо дія показує Toast.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class DataViewModelSnapshotsTest {

    // Без MainDispatcherRule: Unconfined-Main показав би Toast на IO-потоці, а виняток
    // «Can't toast…» вилетів би в наступний runTest. Тут Main — головний looper Robolectric.

    private val txDao: TransactionDao = mockk(relaxed = true)
    private val accountDao: AccountDao = mockk(relaxed = true)

    @Test
    fun deleteAllTransactions_also_removes_pre_migration_database_snapshots() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val snapshot = File(context.filesDir, "db-snapshots/onemoney-v33-1.db")
            .apply { parentFile!!.mkdirs(); writeText("money") }
        val vm = DataViewModel(txDao, accountDao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

        vm.deleteAllTransactions(context)

        coVerify(timeout = 2_000) { txDao.deleteAllTransactions() }
        val deadline = System.currentTimeMillis() + 2_000
        while (snapshot.exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("snapshot must be deleted", !snapshot.exists())
        // Дочекатися Toast на головному потоці, щоб корутина завершилась у цьому тесті.
        val toastDeadline = System.currentTimeMillis() + 2_000
        while (ShadowToast.getLatestToast() == null && System.currentTimeMillis() < toastDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue("toast «all deleted» shown", ShadowToast.getLatestToast() != null)
    }
}
