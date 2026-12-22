package org.syalosovetskyi.onemoney.ui.main

import org.junit.Assert.assertEquals
import org.junit.Test

/** Експорт сирої бази з екрана «базу не відкрито» не має обходити захист входу. */
class DatabaseExportGateTest {

    @Test fun protection_on_requires_fresh_authentication() {
        assertEquals(ExportDecision.AUTHENTICATE, decideDatabaseExport(loginProtectionEnabled = true, canAuthenticate = true))
    }

    @Test fun protection_on_without_any_authenticator_is_refused() {
        assertEquals(ExportDecision.REFUSE, decideDatabaseExport(loginProtectionEnabled = true, canAuthenticate = false))
    }

    @Test fun protection_off_exports_directly() {
        assertEquals(ExportDecision.EXPORT_NOW, decideDatabaseExport(loginProtectionEnabled = false, canAuthenticate = false))
        assertEquals(ExportDecision.EXPORT_NOW, decideDatabaseExport(loginProtectionEnabled = false, canAuthenticate = true))
    }
}
