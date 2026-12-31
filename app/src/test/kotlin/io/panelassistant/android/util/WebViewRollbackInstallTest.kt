package io.panelassistant.android.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewRollbackInstallTest {
    @Test fun selectedRendererMustStillBeAdmittedAtInstallCommit() {
        assertTrue(AppInstaller.mayCommitPinnedInstall(null))
        assertTrue(AppInstaller.mayCommitPinnedInstall { true })
        assertFalse(AppInstaller.mayCommitPinnedInstall { false })
        assertFalse(AppInstaller.mayCommitPinnedInstall { error("renderer selection unavailable") })
    }
}
