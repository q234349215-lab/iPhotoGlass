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

    /**
     * Returns a canonical lowercase image/video MIME type, or null when invalid.
     * MIME type and subtype are case-insensitive; parameters and wildcards are
     * intentionally rejected because the vault stores a concrete media format.
     */
    fun normalizeSupportedMediaMime(mime: String): String? {
        val normalized = mime.lowercase(Locale.ROOT)
        val separator = normalized.indexOf('/')
        if (separator <= 0 || separator != normalized.lastIndexOf('/') ||
            separator == normalized.lastIndex) return null

        val type = normalized.substring(0, separator)
        val subtype = normalized.substring(separator + 1)
        if (type != "image" && type != "video") return null

        val validToken = subtype.all { ch ->
            (ch in 'a'..'z') || (ch in '0'..'9') || ch in "!#$&^_.+-"
        }
        if (!validToken) return null
        return normalized
    }

    fun isSupportedMediaMime(mime: String): Boolean =
        normalizeSupportedMediaMime(mime) != null

    /**
     * Builds the exact IPVG2 header bytes authenticated by AES-GCM.
     * The original MIME bytes are preserved; callers must not normalize them
     * between encryption and decryption.
     */
    fun authenticatedVaultHeader(magic: ByteArray, mimeBytes: ByteArray): ByteArray {
        require(magic.contentEquals("IPVG2".toByteArray(Charsets.US_ASCII)))
        require(mimeBytes.size in 1..255)
        return magic + byteArrayOf(mimeBytes.size.toByte()) + mimeBytes
    }

    /** Selects a power-of-two decode scale that fits within the requested bounds. */
    fun calculateInSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        requestedWidth: Int,
        requestedHeight: Int
    ): Int {
        if (sourceWidth <= 0 || sourceHeight <= 0 ||
            requestedWidth <= 0 || requestedHeight <= 0) return 1

        var sampleSize = 1
        while (sampleSize <= Int.MAX_VALUE / 2 &&
            (sourceWidth / (sampleSize * 2) >= requestedWidth ||
                sourceHeight / (sampleSize * 2) >= requestedHeight)
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    fun expectedEncryptedSize(mimeByteCount: Int, plaintextSize: Long): Long {
        require(mimeByteCount in 1..255)
        require(plaintextSize > 0L)
        return Math.addExact(34L + mimeByteCount.toLong(), plaintextSize)
    }
}
