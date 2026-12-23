package com.example.data.contacts

import android.content.Context
import android.provider.ContactsContract
import com.example.data.crypto.CryptoManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DeviceEmailContact(
    val displayName: String,
    val normalizedEmail: String,
    val emailHash: String
)

/**
 * Reads email contacts synced to the Android device (e.g., from the user's Google account)
 * and hashes each email locally with SHA-256 before querying the Cipher directory.
 * Plaintext address books are never uploaded.
 */
class ContactSyncService(private val context: Context) {

    private val appContext = context.applicationContext

    suspend fun readDeviceEmailContacts(): List<DeviceEmailContact> = withContext(Dispatchers.IO) {
        val seenHashes = mutableSetOf<String>()
        val results = mutableListOf<DeviceEmailContact>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Email.ADDRESS
        )
        try {
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY} ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY)
                val emailIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
                while (cursor.moveToNext()) {
                    val rawEmail = if (emailIdx >= 0) cursor.getString(emailIdx) else null
                    val normalized = rawEmail?.trim()?.lowercase().orEmpty()
                    if (normalized.length < 3 || !normalized.contains("@")) continue
                    val hash = CryptoManager.sha256Hex(normalized)
                    if (!seenHashes.add(hash)) continue
                    val rawName = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val displayName = rawName?.trim()?.takeIf { it.isNotEmpty() }
                        ?: normalized.substringBefore("@").replaceFirstChar { it.uppercase() }
                    results.add(
                        DeviceEmailContact(
                            displayName = displayName.take(80),
                            normalizedEmail = normalized.take(254),
                            emailHash = hash
                        )
                    )
                    if (results.size >= 200) break
                }
            }
        } catch (_: SecurityException) {
            return@withContext emptyList()
        } catch (_: Exception) {
            return@withContext emptyList()
        }
        results
    }
}
