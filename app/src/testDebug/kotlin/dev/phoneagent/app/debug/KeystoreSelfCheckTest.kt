package dev.phoneagent.app.debug

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.credential.SoftwareSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.security.KeyStoreException
import java.security.Provider
import java.security.ProviderException
import java.security.Security
import java.security.UnrecoverableKeyException

/** The Keystore self-check's result, and the deletion of its test key afterwards. */
@RunWith(AndroidJUnit4::class)
class KeystoreSelfCheckTest {
    /**
     * With the Keystore's own provider and its service not registered, the seal fails and so does
     * the deletion after it; the result is the seal's. (API 30 cannot run here: Robolectric cannot
     * load the framework's `Credentials` there.)
     */
    @Test
    @Config(sdk = [32, 33, 36])
    fun aKeystoreServiceThatIsNotRunningIsAFailNotACrash() {
        val provider =
            Class
                .forName("android.security.keystore2.AndroidKeyStoreProvider")
                .getConstructor()
                .newInstance() as Provider
        val installed = Security.addProvider(provider) > 0
        val result =
            try {
                assertEquals(provider.javaClass, Security.getProvider("AndroidKeyStore").javaClass)
                val lookup = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                assertNull(lookup.invoke(null, "android.system.keystore2.IKeystoreService/default"))
                runCatching { KeystoreSelfCheck.run() }
            } finally {
                if (installed) Security.removeProvider(provider.name)
            }

        assertEquals("sdk ${Build.VERSION.SDK_INT}", Result.success("FAIL: java.security.ProviderException"), result)
    }

    @Test
    fun aKeystoreThatRefusesToDeleteTheTestKeyAfterwardsLeavesThePass() {
        var deletes = 0
        val slot = SoftwareSlot()
        // The check's own deletion goes through; the one afterwards is refused.
        slot.beforeDelete = { if (++deletes > 1) throw KeyStoreException("synthetic refusal") }

        val result = runCatching { KeystoreSelfCheck.run(slot) }

        assertEquals(Result.success("PASS"), result)
        assertEquals(2, deletes)
    }

    @Test
    fun theTestKeyIsDeletedAfterAFailedCheckToo() {
        var deletes = 0
        val slot = SoftwareSlot()
        slot.lookupFailure = KeyStoreException("synthetic lookup refusal")
        slot.beforeDelete = { deletes++ }

        val result = runCatching { KeystoreSelfCheck.run(slot) }

        assertEquals(Result.success("FAIL: java.security.KeyStoreException"), result)
        assertEquals(1, deletes)
    }

    @Test
    fun aCheckThatFailedKeepsItsOwnFailureWhenDeletingTheTestKeyFailsDifferently() {
        var deletes = 0
        val slot = SoftwareSlot()
        slot.lookupFailure = UnrecoverableKeyException("synthetic lookup refusal")
        slot.beforeDelete = {
            deletes++
            throw ProviderException("synthetic deletion failure")
        }

        val result = runCatching { KeystoreSelfCheck.run(slot) }

        assertEquals(Result.success("FAIL: java.security.UnrecoverableKeyException"), result)
        assertEquals(1, deletes)
    }
}
