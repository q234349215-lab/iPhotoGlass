package com.iphoto.glass

import java.io.File

/**
 * Small, side-effect-free checks for encrypted vault storage.
 * Kept separate from Activity code so the safety policy can be unit tested.
 */
internal object VaultStoragePolicy {
    fun hasEncryptedVaultItems(files: Array<File>?): Boolean =
        files?.any { it.isFile && it.extension.equals("ivault", ignoreCase = true) } == true
}
