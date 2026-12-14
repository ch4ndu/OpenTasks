package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.SyncPassContext
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackendConfigTest {
    private val firebase = BackendConfig.Firebase("test-project", "client-key", "test-project.appspot.com")
    private val pocketBase = BackendConfig.PocketBase("https://tasks.example:8443", "server-1")
    private val flat = """{"projectId":"test-project","apiKey":"client-key","storageBucket":"test-project.appspot.com"}"""

    private fun services(second: String = "client-key") = """
        {"project_info":{"project_id":"test-project","storage_bucket":"test-project.firebasestorage.app"},
         "client":[{"api_key":[{"current_key":"client-key"}],"client_info":{"mobilesdk_app_id":"1:2:android:3"}},
                   {"api_key":[{"current_key":"$second"}]}],"configuration_version":"1"}
    """.trimIndent()

    @Test
    fun importsOnlyUnambiguousClientSettingsAndPinsTheBucketAcrossKeyRepair() {
        assertEquals(firebase, parseFirebaseJson(flat))
        val otherBucket = parseFirebaseJson(services().encodeToByteArray())
        assertEquals(firebase.copy(storageBucket = "test-project.firebasestorage.app"), otherBucket)
        assertFalse(firebase.sameDestination(otherBucket))
        assertTrue(firebase.sameDestination(firebase.copy(apiKey = "replacement")))
        assertFalse(firebase.sameDestination(pocketBase))
        assertFalse(firebase.toString().contains(firebase.apiKey))
    }

    @Test
    fun rejectsInvalidAmbiguousOversizedAndPrivilegedDocumentsWithoutLeakingInput() {
        val rejected = listOf(
            flat.dropLast(1), flat.replace("client-key", ""), flat.replace("storageBucket", "bucket"),
            flat.replace("test-project.appspot.com", "other-project.appspot.com"),
            flat.replace("\"apiKey\"", "\"apiKey\":\"other\",\"apiKey\""),
            services("different"), services().replace("current_key", "missing"),
            services().replace("\"client_info\":{", "\"client_info\":{\"private_key\":\"hidden\","),
            """{"type":"service_account","project_id":"test-project","private_key":"hidden"}""",
        )
        for (text in rejected) {
            val failure = assertFailsWith<AccountProblem> { parseFirebaseJson(text) }
            assertEquals(AccountFailure.INVALID_FILE, failure.reason)
            assertNull(failure.cause)
        }
        assertEquals(AccountFailure.INVALID_FILE, assertFailsWith<AccountProblem> {
            parseFirebaseJson(byteArrayOf(0xc3.toByte(), 0x28))
        }.reason)
        assertEquals(AccountFailure.TOO_LARGE, assertFailsWith<AccountProblem> {
            parseFirebaseJson(ByteArray(MAX_FIREBASE_CONFIG_BYTES + 1))
        }.reason)
    }

    @Test
    fun originsHaveOneUnambiguousAuthority() {
        assertEquals("https://tasks.example", canonicalPocketBaseOrigin(" HTTPS://Tasks.Example:443/ "))
        assertEquals("https://192.168.1.2:8090", canonicalPocketBaseOrigin("https://192.168.1.2:8090"))
        assertEquals("https://[0:0:0:0:0:0:0:1]", canonicalPocketBaseOrigin("https://[::1]"))
        for (input in listOf(
            "http://host", "https://", "https://user@host", "https://host/api", "https://host//",
            "https://host?", "https://host/#x", "https://host\\evil", "https://host%2Fother", "https://-bad",
            "https://bad..host", "https://host:0", "https://host:65536", "https://host:bad", "https://[:::]",
            "https://999.1.2.3", "https://127.1", "https://0177.0.0.1", "https://0x7f000001",
        )) assertFailsWith<IllegalArgumentException> { canonicalPocketBaseOrigin(input) }
    }

    @Test
    fun httpRequiresPrivateOrLoopbackAddressesWithoutDns() {
        assertEquals("http://127.0.0.1", canonicalPocketBaseOrigin(" HTTP://LocalHost:80/ "))
        assertEquals("http://192.168.1.2:443", canonicalPocketBaseOrigin("http://192.168.1.2:443/"))
        assertEquals("https://192.168.1.2:80", canonicalPocketBaseOrigin("https://192.168.1.2:80/"))
        for (ip in listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.0.1", "127.0.0.2")) {
            val origin = "http://$ip:8090"
            assertEquals(origin, canonicalPocketBaseOrigin(origin))
        }
        assertEquals("http://[0:0:0:0:0:0:0:1]", canonicalPocketBaseOrigin("http://[::1]"))
        assertEquals("http://[fd12:0:0:0:0:0:0:1]:8090", canonicalPocketBaseOrigin("http://[FD12::1]:8090"))
        for (host in listOf(
            "example.org", "nas.local", "localhost.example", "127.0.0.1.example", "10.0.0.1@other",
            "10.0.0.1/path", "10.0.0.1?x", "10.0.0.1#x", "192.168.1.1:0", "10.1", "010.0.0.1",
            "0x7f000001", "2130706433", "0.0.0.0", "8.8.8.8", "100.64.0.1", "169.254.1.1",
            "172.15.255.255", "172.32.0.1", "192.169.0.1", "[::]", "[::ffff:7f00:1]", "[2001:db8::1]", "[fe80::1]",
        )) assertFailsWith<IllegalArgumentException>(host) { canonicalPocketBaseOrigin("http://$host") }
    }

    @Test
    fun localHttpAndHttpsNeverShareOwnersOrCredentials() {
        val http = pocketBase.copy(origin = "http://192.168.1.2:8090")
        val https = pocketBase.copy(origin = "https://192.168.1.2:8090")
        val local = http.binding("owner", 1)
        val secure = https.binding("owner", 1)
        assertFalse(http.sameDestination(https))
        assertFalse(http.matches(secure))
        assertNotEquals(secure.syncOwner(), local.syncOwner())
        val old = """pocketbase-v1:{"owner":{"projectId":"pb1:192.168.1.2:8090|server-1","uid":"owner","epoch":1},"refreshToken":"9\ntoken"}"""
        assertEquals(old, PocketBaseToken("token", 9).encode(secure))
        assertEquals("token", PocketBaseToken.read(secure, old).token)
        val raw = PocketBaseToken("other", 10).encode(local)
        assertEquals("other", PocketBaseToken.read(local, raw).token)
        assertFailsWith<BackendException> { PocketBaseToken.read(local, old) }
        assertFailsWith<BackendException> { PocketBaseToken.read(secure, raw) }
        assertNull(BackendCredential.decode(raw.replace("192.168.1.2", "example.org")))
        val settings = BackendSettings(active = http)
        assertEquals(settings, Json.decodeFromString<BackendSettings>(Json.encodeToString(settings)))
    }

    @Test
    fun onlyKnownFirebaseTransitionsCanRecoverWithoutAnExplicitMode() {
        val marker = AccountTransition(
            "", "owner", "test-project", "test-project", 1, 2,
            AccountTransitionPhase.NEEDS_ACTIVATION, AccountTransitionPurpose.FIREBASE_CHANGE,
        )
        val old = Json.decodeFromString<AccountTransition>(Json.encodeToString(marker))
        assertNull(old.mode)
        assertEquals(CacheMode.FIREBASE, old.remoteMode)
        assertNull(old.copy(purpose = AccountTransitionPurpose.ACCOUNT_CHANGE).remoteMode)
        assertNull(old.copy(mode = CacheMode.POCKETBASE).remoteMode)
        assertEquals(CacheMode.POCKETBASE_V1, old.copy(mode = CacheMode.POCKETBASE_V1).remoteMode)
    }

    @Test
    fun ownerEncodingAndSecureSlotsKeepFirebaseAndSeparatePocketBaseInstancesDistinct() {
        val binding = pocketBase.binding("owner", 1)
        assertFalse(binding.copy(mode = CacheMode.POCKETBASE).isValidActiveBinding())
        assertFalse(binding.copy(capabilityVersion = 2).isValidActiveBinding())
        assertFalse(binding.copy(canonicalEndpoint = "https://other/").isValidActiveBinding())
        assertFalse(binding.copy(serverInstanceId = "a|b").isValidActiveBinding())
        val owner = binding.syncOwner()
        assertEquals(owner, binding.asAccountBoundary().syncOwner())
        assertFalse('/' in owner.projectId)
        assertNotEquals(owner, binding.copy(boundaryEpoch = 2).syncOwner())
        assertNotEquals(owner, binding.copy(canonicalEndpoint = "https://other").syncOwner())
        assertNotEquals(owner, binding.copy(serverInstanceId = "server-2").syncOwner())
        assertEquals(SyncOwner("test-project", "owner", 1), firebase.binding("owner", 1).syncOwner())
        assertNotEquals(owner, firebase.binding("owner", 1).syncOwner())
        val settings = BackendSettings(active = firebase, pending = pocketBase)
        assertEquals(settings, Json.decodeFromString<BackendSettings>(Json.encodeToString(settings)))
        val raw = BackendCredential(owner, "opaque").encode()
        assertEquals(owner, BackendCredential.decode(raw)?.owner)
        assertNull(BackendCredential.decode(raw.replace("pocketbase-v1:", "firebase-v1:")))
        val old = """firebase-v1:{"owner":{"projectId":"test-project","uid":"owner","epoch":1},"refreshToken":"old"}"""
        assertEquals(old, BackendCredential.decode(old)?.encode())
    }

    @Test
    fun passesRejectForeignOwnersAndEpochsBeforeOpeningStores() {
        firebaseTestClient { error("No request expected") }.use { client ->
            val session = client.testSession()
            val pass = SyncPassContext(session)
            assertEquals(session.binding.asAccountBoundary(), pass.boundary)
            assertFailsWith<IllegalArgumentException> { SyncPassContext(session, pass.owner.copy(epoch = 2)) }
            assertFailsWith<IllegalArgumentException> { SyncPassContext(session, pocketBase.binding("owner", 1).syncOwner()) }
        }
    }
}
