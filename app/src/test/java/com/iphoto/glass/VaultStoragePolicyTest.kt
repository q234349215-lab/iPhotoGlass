package com.iphoto.glass

import java.io.File
import java.nio.file.Files
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultStoragePolicyTest {
    @Test
    fun missingOrEmptyDirectoryDoesNotReportEncryptedItems() {
        assertFalse(VaultStoragePolicy.hasEncryptedVaultItems(null))
        assertFalse(VaultStoragePolicy.hasEncryptedVaultItems(emptyArray()))
    }

    @Test
    fun onlyRegularIvaultFilesCountAsExistingEncryptedItems() {
        val directory = Files.createTempDirectory("vault-policy-test").toFile()
        try {
            val ordinary = File(directory, "photo.jpg").apply { writeText("image") }
            val misleadingDirectory = File(directory, "folder.ivault").apply { mkdir() }
            assertFalse(VaultStoragePolicy.isEncryptedVaultFile(ordinary))
            assertFalse(VaultStoragePolicy.isEncryptedVaultFile(misleadingDirectory))
            assertFalse(VaultStoragePolicy.hasEncryptedVaultItems(arrayOf(ordinary, misleadingDirectory)))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun encryptedExtensionIsMatchedWithoutCaseSensitivity() {
        val directory = Files.createTempDirectory("vault-policy-test").toFile()
        try {
            val encrypted = File(directory, "existing.IVault").apply { writeText("ciphertext") }
            assertTrue(VaultStoragePolicy.isEncryptedVaultFile(encrypted))
            assertTrue(VaultStoragePolicy.hasEncryptedVaultItems(arrayOf(encrypted)))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun acceptsOnlyImageAndVideoMimeTokens() {
        assertTrue(VaultStoragePolicy.isSupportedMediaMime("image/jpeg"))
        assertTrue(VaultStoragePolicy.isSupportedMediaMime("video/mp4"))
        assertTrue(VaultStoragePolicy.isSupportedMediaMime("image/svg+xml"))
        assertTrue(VaultStoragePolicy.isSupportedMediaMime("IMAGE/JPEG"))
        assertTrue(VaultStoragePolicy.isSupportedMediaMime("Video/MP4"))
        assertEquals("image/jpeg", VaultStoragePolicy.normalizeSupportedMediaMime("IMAGE/JPEG"))
        assertEquals("video/mp4", VaultStoragePolicy.normalizeSupportedMediaMime("Video/MP4"))
        assertEquals(null, VaultStoragePolicy.normalizeSupportedMediaMime("application/pdf"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("application/pdf"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("/jpeg"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/jpeg\\n"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/jpeg\n"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/jpeg\t"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/jpeg/extra"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/jpe g"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/jpe\u00e9"))
        assertFalse(VaultStoragePolicy.isSupportedMediaMime("image/*"))
    }

    @Test
    fun authenticatedVaultHeaderPreservesExactMimeBytes() {
        val magic = "IPVG2".toByteArray(Charsets.US_ASCII)
        val originalMime = "image/jpeg".toByteArray(Charsets.UTF_8)
        val expected = magic + byteArrayOf(originalMime.size.toByte()) + originalMime
        assertTrue(VaultStoragePolicy.authenticatedVaultHeader(magic, originalMime).contentEquals(expected))

        // Header authentication must distinguish byte-level edits such as case changes.
        val changedMime = "IMAGE/JPEG".toByteArray(Charsets.UTF_8)
        assertFalse(
            VaultStoragePolicy.authenticatedVaultHeader(magic, originalMime)
                .contentEquals(VaultStoragePolicy.authenticatedVaultHeader(magic, changedMime))
        )
    }

    @Test
    fun aesGcmRejectsVaultHeaderMimeTampering() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val iv = ByteArray(12) { (it + 1).toByte() }
        val originalMime = "image/jpeg".toByteArray(Charsets.UTF_8)
        val originalAad = VaultStoragePolicy.authenticatedVaultHeader(
            "IPVG2".toByteArray(Charsets.US_ASCII), originalMime
        )
        val plaintext = "vault-payload".toByteArray(Charsets.UTF_8)

        val encryptor = Cipher.getInstance("AES/GCM/NoPadding")
        encryptor.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        encryptor.updateAAD(originalAad)
        val ciphertext = encryptor.doFinal(plaintext)

        val decryptor = Cipher.getInstance("AES/GCM/NoPadding")
        decryptor.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        decryptor.updateAAD(originalAad)
        assertTrue(decryptor.doFinal(ciphertext).contentEquals(plaintext))

        val tamperedAad = VaultStoragePolicy.authenticatedVaultHeader(
            "IPVG2".toByteArray(Charsets.US_ASCII), "IMAGE/JPEG".toByteArray(Charsets.UTF_8)
        )
        val tamperedDecryptor = Cipher.getInstance("AES/GCM/NoPadding")
        tamperedDecryptor.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        tamperedDecryptor.updateAAD(tamperedAad)
        org.junit.Assert.assertThrows(AEADBadTagException::class.java) {
            tamperedDecryptor.doFinal(ciphertext)
        }
    }

    @Test
    fun authenticatedVaultHeaderRejectsWrongVersionAndInvalidMimeLength() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            VaultStoragePolicy.authenticatedVaultHeader("IPVG1".toByteArray(Charsets.US_ASCII), byteArrayOf(1))
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            VaultStoragePolicy.authenticatedVaultHeader("IPVG2".toByteArray(Charsets.US_ASCII), byteArrayOf())
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            VaultStoragePolicy.authenticatedVaultHeader("IPVG2".toByteArray(Charsets.US_ASCII), ByteArray(256))
        }
    }

    @Test
    fun imageDecodeSamplingFitsLargeImagesWithinScreenBounds() {
        assertEquals(4, VaultStoragePolicy.calculateInSampleSize(4000, 3000, 1080, 1920))
        assertEquals(4, VaultStoragePolicy.calculateInSampleSize(3000, 4000, 1080, 2400))
        assertEquals(1, VaultStoragePolicy.calculateInSampleSize(800, 600, 1080, 1920))
    }

    @Test
    fun invalidImageDecodeDimensionsFallBackToFullResolution() {
        assertEquals(1, VaultStoragePolicy.calculateInSampleSize(0, 3000, 1080, 1920))
        assertEquals(1, VaultStoragePolicy.calculateInSampleSize(4000, 3000, 0, 1920))
    }

    @Test
    fun computesEncryptedContainerSizeIncludingHeaderIvAndGcmTag() {
        // 5-byte magic + 1-byte MIME length + MIME + 12-byte IV + plaintext + 16-byte GCM tag.
        assertEquals(34L + 10L + 1024L, VaultStoragePolicy.expectedEncryptedSize(10, 1024L))
    }

    @Test
    fun rejectsInvalidEncryptedContainerSizeInputsAndOverflow() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            VaultStoragePolicy.expectedEncryptedSize(0, 1L)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            VaultStoragePolicy.expectedEncryptedSize(256, 1L)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            VaultStoragePolicy.expectedEncryptedSize(10, 0L)
        }
        org.junit.Assert.assertThrows(ArithmeticException::class.java) {
            VaultStoragePolicy.expectedEncryptedSize(10, Long.MAX_VALUE)
        }
    }
}
