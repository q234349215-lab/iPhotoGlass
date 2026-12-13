package com.iphoto.glass

import java.io.File
import java.util.Locale

/**
 * Small, side-effect-free checks for encrypted vault storage.
 * Kept separate from Activity code so the safety policy can be unit tested.
 */
internal object VaultStoragePolicy {
    fun isEncryptedVaultFile(file: File): Boolean =
        file.isFile && file.extension.equals("ivault", ignoreCase = true)

    fun hasEncryptedVaultItems(files: Array<File>?): Boolean =
        files?.any(::isEncryptedVaultFile) == true

    fun isSupportedMediaMime(mime: String): Boolean {
        val separator = mime.indexOf('/')
        if (separator <= 0 || separator == mime.lastIndex) return false
        val type = mime.substring(0, separator).lowercase(Locale.ROOT)
        val subtype = mime.substring(separator + 1)
        if (type != "image" && type != "video") return false
        // MIME subtypes are tokens; reject whitespace, controls and separators.
        return subtype.all { it.isLetterOrDigit() && it.code < 128 || it in "!#$&^_.+-" }
    }

    fun expectedEncryptedSize(mimeByteCount: Int, plaintextSize: Long): Long {
        require(mimeByteCount in 1..255)
        require(plaintextSize > 0L)
        return Math.addExact(34L + mimeByteCount.toLong(), plaintextSize)
    }
}
