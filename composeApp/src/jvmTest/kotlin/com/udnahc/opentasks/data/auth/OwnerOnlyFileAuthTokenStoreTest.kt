package com.udnahc.opentasks.data.auth

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.UserPrincipal
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnerOnlyFileAuthTokenStoreTest {

    @Test
    fun writesReadsPromotesAndClearsOwnerOnlyTokenFile() = runTest {
        val dir = Files.createTempDirectory("opentasks-token-test").resolve(".opentasks")
        try {
            val store = OwnerOnlyFileAuthTokenStore(tokenDirectory = dir)
            assertEquals(TokenStorageWarning.OWNER_ONLY_FILE, store.storageWarning)
            assertNull(store.readActiveToken())
            assertNull(store.readPendingToken())

            store.writePendingToken("pending-secret")
            assertEquals("pending-secret", store.readPendingToken())
            assertNull(store.readActiveToken())

            store.promotePendingToken()
            assertEquals("pending-secret", store.readActiveToken())
            assertNull(store.readPendingToken())

            store.writeActiveToken("active-secret")
            assertEquals("active-secret", store.readActiveToken())

            store.clearAllTokens()
            assertNull(store.readActiveToken())
            assertFalse(Files.exists(dir.resolve("account-tokens.json")))
        } finally {
            dir.parent?.toFile()?.deleteRecursively()
        }
    }

    @Test
    fun rejectsSymlinkTokenDirectoryWithoutLeakingCause() = runTest {
        val root = Files.createTempDirectory("opentasks-token-symlink")
        try {
            val target = Files.createDirectory(root.resolve("real"))
            val symlink = Files.createSymbolicLink(root.resolve(".opentasks"), target)
            val store = OwnerOnlyFileAuthTokenStore(tokenDirectory = symlink)

            val error = assertFailsWith<SecureTokenStoreException> {
                store.writeActiveToken("secret")
            }
            val causeChain = generateSequence<Throwable>(error) { it.cause }.toList()
            assertTrue(causeChain.all { it is SecureTokenStoreException })
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun pocketBaseTokenFreshnessHonorsJwtExpiration() {
        fun jwtWithExp(expSeconds: Long): String {
            val header = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .encode("""{"alg":"HS256","typ":"JWT"}""".encodeToByteArray())
            val payload = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                .encode("""{"exp":$expSeconds}""".encodeToByteArray())
            return "$header.$payload.sig"
        }

        val nowMillis = 1_700_000_000_000L
        val freshToken = PocketBaseToken(jwtWithExp((nowMillis / 1000L) + 300L), sequence = 1L)
        val expiringToken = PocketBaseToken(jwtWithExp((nowMillis / 1000L) + 30L), sequence = 1L)
        val expiredToken = PocketBaseToken(jwtWithExp((nowMillis / 1000L) - 10L), sequence = 1L)
        val opaqueToken = PocketBaseToken("opaque-token", sequence = 1L)

        assertTrue(freshToken.fresh(nowMillis))
        assertFalse(expiringToken.fresh(nowMillis))
        assertFalse(expiredToken.fresh(nowMillis))
        assertTrue(opaqueToken.fresh(nowMillis))
    }

    @Test
    fun nullFileKeyAclBackendWritesReplacesPromotesAndCleansUpOnPostPublicationFailure() = runTest {
        val dir = Files.createTempDirectory("opentasks-win-token-test").resolve(".opentasks")
        val owner = UserPrincipal { "DOMAIN\\alice" }
        var failNextPostPublishVerify = false
        var wroteBytesForArmedFailure = false
        var postPublishVerifyTriggered = false
        val windowsLikeBackend = object : TokenFileSecurityBackend {
            override fun fileKey(attributes: BasicFileAttributes): Any? = null
            override fun ownerForNullKeyFallback(path: Path): UserPrincipal = owner
            override fun createDirectory(path: Path) {
                Files.createDirectory(path)
            }
            override fun applyOwnerOnly(path: Path, isDirectory: Boolean) = Unit
            override fun writeBytes(path: Path, bytes: ByteArray) {
                super.writeBytes(path, bytes)
                if (failNextPostPublishVerify) {
                    wroteBytesForArmedFailure = true
                }
            }
            override fun verifyOwnerOnly(path: Path, isDirectory: Boolean): Boolean {
                if (failNextPostPublishVerify &&
                    wroteBytesForArmedFailure &&
                    path.fileName?.toString() == "account-tokens.json" &&
                    Files.readString(path).contains("third-secret")
                ) {
                    postPublishVerifyTriggered = true
                    return false
                }
                return true
            }
        }
        try {
            val store = OwnerOnlyFileAuthTokenStore(
                tokenDirectory = dir,
                securityBackend = windowsLikeBackend,
            )

            store.writeActiveToken("first-secret")
            assertEquals("first-secret", store.readActiveToken())

            store.writeActiveToken("second-secret")
            assertEquals("second-secret", store.readActiveToken())

            store.writePendingToken("pending-secret")
            store.promotePendingToken()
            assertEquals("pending-secret", store.readActiveToken())
            assertNull(store.readPendingToken())

            // Fail ONLY after the new token has been moved into place as account-tokens.json.
            failNextPostPublishVerify = true
            val error = assertFailsWith<SecureTokenStoreException> {
                store.writeActiveToken("third-secret")
            }
            assertTrue(postPublishVerifyTriggered, "Post-publication ACL verification stage was not reached")
            val causeChain = generateSequence<Throwable>(error) { it.cause }.toList()
            assertTrue(causeChain.all { it is SecureTokenStoreException })
            assertFalse(
                Files.exists(dir.resolve("account-tokens.json")),
                "Published token file with failed ACL verification must be deleted on cleanup",
            )
            val remainingFiles = Files.list(dir).use { stream -> stream.toList() }
            assertEquals(emptyList(), remainingFiles, "No temporary credential files should remain")
        } finally {
            dir.parent?.toFile()?.deleteRecursively()
        }
    }

    @Test
    fun nullFileKeyAclBackendDeletesPartiallyWrittenTempFileOnWriteFailure() = runTest {
        val dir = Files.createTempDirectory("opentasks-win-partial-write-test").resolve(".opentasks")
        val owner = UserPrincipal { "DOMAIN\\alice" }
        var partialWriteTriggered = false
        val partialWriteBackend = object : TokenFileSecurityBackend {
            override fun fileKey(attributes: BasicFileAttributes): Any? = null
            override fun ownerForNullKeyFallback(path: Path): UserPrincipal = owner
            override fun createDirectory(path: Path) {
                Files.createDirectory(path)
            }
            override fun applyOwnerOnly(path: Path, isDirectory: Boolean) = Unit
            override fun verifyOwnerOnly(path: Path, isDirectory: Boolean): Boolean = true
            override fun writeBytes(path: Path, bytes: ByteArray) {
                // Mutate file size/mtime with partial credential bytes before failing.
                Files.write(path, bytes.copyOf(minOf(bytes.size, 12)))
                partialWriteTriggered = true
                throw java.io.IOException("disk full mid-write")
            }
        }
        try {
            val store = OwnerOnlyFileAuthTokenStore(
                tokenDirectory = dir,
                securityBackend = partialWriteBackend,
            )

            assertFailsWith<SecureTokenStoreException> {
                store.writeActiveToken("partial-secret-value")
            }
            assertTrue(partialWriteTriggered, "Partial write failure stage was not reached")
            val remainingFiles = Files.list(dir).use { stream -> stream.toList() }
            assertEquals(emptyList(), remainingFiles, "Partially written temp file must be deleted")
        } finally {
            dir.parent?.toFile()?.deleteRecursively()
        }
    }
}
