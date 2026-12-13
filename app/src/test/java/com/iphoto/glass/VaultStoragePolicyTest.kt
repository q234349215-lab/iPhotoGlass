package com.iphoto.glass

import java.io.File
import java.nio.file.Files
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
            assertTrue(VaultStoragePolicy.hasEncryptedVaultItems(arrayOf(encrypted)))
        } finally {
            directory.deleteRecursively()
        }
    }
}
