package com.smartmanager.whatsappshoot.license

import org.junit.Assert.*
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPair
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Interop + behaviour tests for License Hub certificates. The certificates in hub-fixtures are produced by the REAL Hub implementation
 * (LicenseHub apps/api) for a fixed installation key, requested with this app's own WSR1 code, signed with a throw-away Hub key.
 */
class HubCertificateTest {
    private val raw = javaClass.getResourceAsStream("/wss-hub-fixtures.json")!!.readBytes().decodeToString()
    private fun field(name: String) = Regex("\"$name\":\\s*\"([^\"]+)\"").find(raw)!!.groupValues[1]
    private val kid = field("kid")
    private val hubKey = Base64.getDecoder().decode(field("hubPublicKeySpki"))
    private val installSpki = Base64.getDecoder().decode(field("spki"))
    private val installPriv: PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(field("pkcs8"))))
    private fun cert(n: String) = field(n)
    private val appId = "com.smartmanager.whatsappshoot"

    /** The fixed installation key the certificates were issued for. */
    private class FixedKeys(val spki: ByteArray, val priv: PrivateKey?) : InstallKeyProvider {
        override fun publicKeyX509(): ByteArray? = spki.takeIf { priv != null }
        override fun ensureKey(): ByteArray = spki
        override fun sign(data: ByteArray): ByteArray? = priv?.let { Signature.getInstance(LicenseFormat.SIGNATURE_ALGORITHM).run { initSign(it); update(data); sign() } }
        override fun deleteKey() {}
    }

    private val hubVerifier = HubCertificateVerifier(mapOf(kid to hubKey))
    private val vendor = TestVendor() // an unrelated LEGACY vendor key

    private class Clock(var now: Long) { fun read() = now }
    private fun engine(store: FakeStore = FakeStore(), keys: InstallKeyProvider = FixedKeys(installSpki, installPriv), clock: Clock = Clock(System.currentTimeMillis() / 1000), hub: HubCertificateVerifier? = hubVerifier) =
        ActivationEngine(vendor.verifier, keys, store, appId, nowEpochSeconds = clock::read, pause = {}, hub = hub)

    @Test fun appsOwnRequestCodeIsExactlyWhatTheHubIssuedFor() {
        assertEquals(field("wsr1"), engine().requestCode())
        assertEquals(HubCertificateVerifier.deviceIdOf(installSpki).length, 32)
    }

    @Test fun realHubLifetimeCertificateVerifiesAndActivates() {
        val v = hubVerifier.verify(cert("lifetime"), installSpki)
        assertTrue(v is HubCertificateVerifier.Result.Valid)
        assertTrue((v as HubCertificateVerifier.Result.Valid).cert.isLifetime)
        val e = engine()
        assertTrue(e.activate(cert("lifetime")) is ActivationResult.Success)
        val s = e.status()
        assertTrue("was $s", s is ActivationStatus.Active)
        assertEquals(LicenseFormat.PRODUCT_ID, (s as ActivationStatus.Active).license.productId)
    }

    @Test fun lifetimeNeverLapses_evenFiftyYearsLater_andSurvivesRestart() {
        val store = FakeStore(); val clock = Clock(System.currentTimeMillis() / 1000)
        engine(store, clock = clock).activate(cert("lifetime"))
        clock.now += 50L * 365 * 86400
        assertTrue(engine(store, clock = clock).status() is ActivationStatus.Active)
    }

    @Test fun annualCertificateRunsToItsEnd_thenExpires() {
        val store = FakeStore(); val clock = Clock(System.currentTimeMillis() / 1000)
        val e = engine(store, clock = clock)
        assertTrue(e.activate(cert("annual")) is ActivationResult.Success)
        clock.now += 300L * 86400
        assertTrue(e.status() is ActivationStatus.Active)
        clock.now += 70L * 86400
        assertTrue("was ${e.status()}", e.status() is ActivationStatus.Expired)
    }

    @Test fun wrongDeviceWrongProductTamperedAndGarbageAreRefused() {
        val e = engine(); 
        assertEquals(ActivationResult.Failure(LicenseError.WRONG_INSTALLATION), e.activate(cert("otherDevice")))
        assertEquals(ActivationResult.Failure(LicenseError.WRONG_PRODUCT), e.activate(cert("otherProduct")))
        assertEquals(ActivationResult.Failure(LicenseError.BAD_SIGNATURE), e.activate(cert("tampered")))
        assertEquals(ActivationResult.Failure(LicenseError.MALFORMED), e.activate("aaa.bbb.ccc"))
        assertEquals(ActivationStatus.NotActivated, e.status())
    }

    @Test fun certificateFromAnUnknownHubKeyIsRefused() {
        val other = engine(hub = HubCertificateVerifier(mapOf("zzzz" to hubKey)))
        assertEquals(ActivationResult.Failure(LicenseError.BAD_SIGNATURE), other.activate(cert("lifetime")))
        val wrongKey = engine(hub = HubCertificateVerifier(mapOf(kid to installSpki)))
        assertEquals(ActivationResult.Failure(LicenseError.BAD_SIGNATURE), wrongKey.activate(cert("lifetime")))
    }

    @Test fun renewalsMoveForwardOnly() {
        val e = engine()
        assertTrue(e.activate(cert("older")) is ActivationResult.Success)
        assertTrue(e.activate(cert("newer")) is ActivationResult.Success)
        assertEquals(ActivationResult.Failure(LicenseError.SUPERSEDED), e.activate(cert("older")))
        assertTrue(e.status() is ActivationStatus.Active)
    }

    @Test fun withNoHubKeyConfigured_behaviourIsUnchanged_certificatesAreSimplyNotAccepted() {
        for (h in listOf<HubCertificateVerifier?>(null, HubCertificateVerifier(emptyMap()))) {
            val store = FakeStore(); val e = engine(store, hub = h)
            assertTrue(e.activate(cert("lifetime")) is ActivationResult.Failure)
            assertNull(store.hubCert)
            assertEquals(ActivationStatus.NotActivated, e.status())
        }
    }

    @Test fun legacyLicenseStillWins_andIsUnaffectedByAHubCertificate() {
        val store = FakeStore(); val e = engine(store)
        assertTrue(e.activate(vendor.token()) is ActivationResult.Success)  // legacy first-use WSS1
        assertTrue(e.activate(cert("lifetime")) is ActivationResult.Success)
        val s = e.status() as ActivationStatus.Active
        assertTrue("legacy must be reported, was ${s.license.licenseId}", s.license.licenseId.startsWith("WSS-"))
    }

    @Test fun legacyTokensAndControlCodesNeverTakeTheHubPath() {
        assertFalse(HubCertificateVerifier.looksLikeCertificate(vendor.token()))
        assertFalse(HubCertificateVerifier.looksLikeCertificate(vendor.control("WSS-X", 1)))
        assertTrue(HubCertificateVerifier.looksLikeCertificate(cert("lifetime")))
        // and a stop code still works exactly as before with Hub support switched on
        val e = engine(); val tok = vendor.token(vendor.payload(id = "WSS-AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-0000-1111"))
        e.activate(tok)
        assertTrue(e.activate(vendor.control("WSS-AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-0000-1111", 0)) is ActivationResult.ControlApplied)
        assertTrue(e.status() is ActivationStatus.Revoked)
    }

    @Test fun expiredLegacyLicenseCanBeRenewedFromTheHub() {
        val clock = Clock(1_700_000_000L + 100); val store = FakeStore(); val e = engine(store, clock = clock)
        e.activate(vendor.token(vendor.payload(entitlement = LicenseFormat.ENTITLEMENT_TERM, expires = clock.now + 86400, revision = 1)))
        assertTrue(e.status() is ActivationStatus.Active)
        clock.now += 2 * 86400
        assertTrue(e.status() is ActivationStatus.Expired)
        // a Hub certificate issued in real time is not yet issued at this fake clock, so use a realistic clock again
        val real = Clock(System.currentTimeMillis() / 1000); val e2 = engine(store, clock = real)
        assertTrue(e2.activate(cert("lifetime")) is ActivationResult.Success)
        assertTrue(e2.status() is ActivationStatus.Active)
    }

    @Test fun lostKeystoreKey_makesTheDeviceBoundHubCertificateInvalid_notSilentlyActive() {
        val store = FakeStore(); engine(store).activate(cert("lifetime"))
        val phoneWithoutKey = engine(store, keys = FixedKeys(installSpki, null))
        assertEquals(ActivationStatus.LicenseInvalid(LicenseError.INSTALL_KEY_UNAVAILABLE), phoneWithoutKey.status())
        val otherPhone = engine(store, keys = FixedKeys(KeyFactoryHelper.otherSpki(), null))
        assertTrue(otherPhone.status() !is ActivationStatus.Active)
    }

    @Test fun keyListParsing_ignoresCommentsBlanksAndMalformedEntries() {
        val b64 = Base64.getEncoder().encodeToString(hubKey)
        val m = HubCertificateVerifier.parseKeyList("# note\n\n$kid=$b64\nbad=notbase64!!\nnoequals\nk2=$b64,\n")
        assertEquals(setOf(kid, "k2"), m.keys)
        assertTrue(HubCertificateVerifier.parseKeyList("# only a comment").isEmpty())
    }

    @Test fun flatJsonParserIsStrict() {
        assertEquals(mapOf("a" to "b", "n" to 5L, "t" to true, "z" to null), FlatJson.parse("""{"a":"b","n":5,"t":true,"z":null}"""))
        for (bad in listOf("""{"a":{"b":1}}""", """{"a":1,"a":2}""", """{"a":1} x""", "[]", """{"a":[1]}""")) assertThrows(bad) { FlatJson.parse(bad) }
    }

    private fun assertThrows(msg: String, f: () -> Unit) { try { f(); fail("should reject: $msg") } catch (e: AssertionError) { throw e } catch (e: Exception) { /* expected */ } }

    private object KeyFactoryHelper { fun otherSpki(): ByteArray = newEcKeyPair().public.encoded }
}
