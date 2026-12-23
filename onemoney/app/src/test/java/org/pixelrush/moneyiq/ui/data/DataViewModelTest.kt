package org.syalosovetskyi.onemoney.ui.data

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.syalosovetskyi.onemoney.data.db.dao.AccountDao
import org.syalosovetskyi.onemoney.data.db.dao.CategoryDao
import org.syalosovetskyi.onemoney.data.db.dao.TransactionDao
import org.syalosovetskyi.onemoney.data.db.entities.AccountEntity
import org.syalosovetskyi.onemoney.data.db.entities.CategoryEntity
import org.syalosovetskyi.onemoney.data.db.entities.TransactionEntity
import org.syalosovetskyi.onemoney.data.db.entities.TransactionType
import org.syalosovetskyi.onemoney.data.repository.SettingsRepository
import org.syalosovetskyi.onemoney.data.repository.TxOverrideRepository
import org.syalosovetskyi.onemoney.util.BackupSerializer
import org.syalosovetskyi.onemoney.util.MainDispatcherRule

@OptIn(ExperimentalCoroutinesApi::class)
class DataViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val txDao: TransactionDao = mockk(relaxed = true)
    private val accountDao: AccountDao = mockk(relaxed = true)
    private val categoryDao: CategoryDao = mockk(relaxed = true)
    private val settingsRepo: SettingsRepository = mockk(relaxed = true)
    private val overrideRepo: TxOverrideRepository = mockk(relaxed = true)

    // Експорт бере знімок через BackupStore (одна транзакція); тут знімок збирається з тих самих DAO-моків.
    private val backupStore: org.syalosovetskyi.onemoney.data.repository.BackupStore = mockk(relaxed = true) {
        coEvery { snapshot() } coAnswers {
            org.syalosovetskyi.onemoney.util.BackupData(BackupSerializer.BACKUP_VERSION, 0L,
                accountDao.getAllAccountsOnce(), categoryDao.getAllCategoriesOnce(), txDao.getAllTransactions())
        }
    }

    private fun buildVm() = DataViewModel(txDao, accountDao, categoryDao, settingsRepo, overrideRepo, backupStore)

    @Test
    fun `buildExportJson serializes all dao data`() = runTest {
        coEvery { accountDao.getAllAccountsOnce() } returns listOf(
            AccountEntity(id = 1L, name = "Картка", balance = 100.0, creditLimit = 500.0)
        )
        coEvery { categoryDao.getAllCategoriesOnce() } returns listOf(
            CategoryEntity(id = 2L, name = "Продукти", type = TransactionType.EXPENSE, currencyCode = "EUR")
        )
        coEvery { txDao.getAllTransactions() } returns listOf(
            TransactionEntity(
                id = 3L,
                type = TransactionType.EXPENSE,
                amount = 25.0,
                accountId = 1L,
                categoryId = 2L,
                repeatMode = "MONTHLY",
                reminderMode = "1_DAY"
            )
        )

        val restored = BackupSerializer.deserialize(buildVm().buildExportJson())

        assertEquals(1, restored.accounts.size)
        assertEquals(500.0, restored.accounts[0].creditLimit, 0.001)
        assertEquals("EUR", restored.categories[0].currencyCode)
        assertEquals("MONTHLY", restored.transactions[0].repeatMode)
        assertEquals("1_DAY", restored.transactions[0].reminderMode)
    }

    @Test
    fun `deleteAllData clears transactions accounts and categories`() = runTest {
        val vm = buildVm()

        val filesDir = kotlin.io.path.createTempDirectory("zerno-files").toFile()
        val snapshot = java.io.File(filesDir, "db-snapshots/onemoney-v33-1.db").apply { parentFile!!.mkdirs(); writeText("money") }
        val context: android.content.Context = mockk(relaxed = true)
        io.mockk.every { context.filesDir } returns filesDir

        vm.deleteAllData(context)

        coVerify(timeout = 1_000) {
            txDao.deleteAllTransactions()
            accountDao.deleteAllAccounts()
            categoryDao.deleteAllCategories()
        }
        awaitDeleted(snapshot)
        filesDir.deleteRecursively()
    }

    private fun awaitDeleted(file: java.io.File) {
        val deadline = System.currentTimeMillis() + 2_000
        while (file.exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("snapshot must be deleted: $file", !file.exists())
    }

    @Test
    fun `clearMessage removes visible message`() {
        val vm = buildVm()

        vm.clearMessage()

        assertTrue(vm.state.value.message == null)
    }
}
