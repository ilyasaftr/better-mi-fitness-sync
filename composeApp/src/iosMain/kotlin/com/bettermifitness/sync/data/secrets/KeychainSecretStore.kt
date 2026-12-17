@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.bettermifitness.sync.data.secrets

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryCreate
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

internal class KeychainAccessException(
    operation: String,
    val status: Int,
) : IllegalStateException("Keychain $operation failed with OSStatus $status")

/**
 * Keychain generic-password store. Items use AfterFirstUnlockThisDeviceOnly so background
 * refresh can read them after the first unlock, and they never sync to iCloud or restore to
 * another device.
 *
 * Keychain calls follow the CFDictionary/CFBridgingRetain pattern used by multiplatform-settings
 * KeychainSettings (Apache-2.0).
 */
class KeychainSecretStore(
    private val service: String = SERVICE,
) : SecretStore {

    @Suppress("CAST_NEVER_SUCCEEDS")
    override suspend fun put(key: String, value: String) {
        val data = (value as NSString).dataUsingEncoding(NSUTF8StringEncoding)
            ?: error("Secret is not valid UTF-8")
        // Update in place so a failed replacement cannot delete the old Keychain value.
        val status = withQuery(key) { query ->
            memScoped {
                val retainedData = CFBridgingRetain(data)
                try {
                    val updates = cfDictionaryOf(mapOf(kSecValueData to retainedData))
                    try {
                        SecItemUpdate(query, updates)
                    } finally {
                        CFBridgingRelease(updates)
                    }
                } finally {
                    CFBridgingRelease(retainedData)
                }
            }
        }
        when (status) {
            errSecSuccess -> Unit
            errSecItemNotFound -> addNew(key, data)
            else -> throw accessFailure("update", status)
        }
    }

    /**
     * Returns null only when the item is absent. Device identity resolution must not
     * mistake an unavailable Keychain for a fresh install and replace its trusted ID.
     */
    @Suppress("CAST_NEVER_SUCCEEDS")
    suspend fun getStrict(key: String): String? {
        val data = withQuery(
            key,
            constants = mapOf(kSecReturnData to kCFBooleanTrue, kSecMatchLimit to kSecMatchLimitOne),
        ) { query ->
            memScoped {
                val result = alloc<CFTypeRefVar>()
                when (val status = SecItemCopyMatching(query, result.ptr)) {
                    errSecSuccess -> CFBridgingRelease(result.value) as? NSData
                        ?: run {
                            AppLog.warn(LogCategory.AUTH, "Keychain read returned a non-data value")
                            error("Keychain returned a non-data value")
                        }
                    errSecItemNotFound -> null
                    else -> throw accessFailure("read", status)
                }
            }
        } ?: return null
        return NSString.create(data, NSUTF8StringEncoding)?.let { it as String }
            ?: run {
                AppLog.warn(LogCategory.AUTH, "Keychain read returned invalid UTF-8")
                error("Keychain value is not valid UTF-8")
            }
    }

    @Suppress("CAST_NEVER_SUCCEEDS")
    override suspend fun get(key: String): String? {
        val data = withQuery(
            key,
            constants = mapOf(kSecReturnData to kCFBooleanTrue, kSecMatchLimit to kSecMatchLimitOne),
        ) { query ->
            memScoped {
                val result = alloc<CFTypeRefVar>()
                when (val status = SecItemCopyMatching(query, result.ptr)) {
                    errSecSuccess -> CFBridgingRelease(result.value) as? NSData
                        ?: run {
                            AppLog.warn(LogCategory.AUTH, "Keychain read returned a non-data value")
                            null
                        }
                    errSecItemNotFound -> null
                    else -> {
                        logAccessFailure("read", status)
                        null
                    }
                }
            }
        } ?: return null
        return NSString.create(data, NSUTF8StringEncoding)?.let { it as String }
            ?: run {
                AppLog.warn(LogCategory.AUTH, "Keychain read returned invalid UTF-8")
                null
            }
    }

    override suspend fun remove(key: String) {
        val status = withQuery(key) { SecItemDelete(it) }
        // A silently failed delete would leave the saved password in the
        // Keychain after logout; report it so cleanup can be retried.
        if (status != errSecSuccess && status != errSecItemNotFound) {
            throw accessFailure("delete", status)
        }
    }

    private fun addNew(key: String, data: NSData) {
        val status = withQuery(
            key,
            constants = mapOf(kSecAttrAccessible to kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly),
            kSecValueData to data,
        ) { SecItemAdd(it, null) }
        if (status != errSecSuccess) {
            throw accessFailure("add", status)
        }
    }

    private fun accessFailure(operation: String, status: Int): KeychainAccessException {
        logAccessFailure(operation, status)
        return KeychainAccessException(operation, status)
    }

    private fun logAccessFailure(operation: String, status: Int) {
        AppLog.warn(LogCategory.AUTH, "Keychain $operation failed (OSStatus $status)")
    }

    /**
     * Builds a query dictionary from [constants] (static CF keys/values) and the dynamic
     * [values], which are bridged to CF for the call and released afterwards.
     */
    private inline fun <T> withQuery(
        account: String,
        constants: Map<CFStringRef?, CFTypeRef?> = emptyMap(),
        vararg values: Pair<CFStringRef?, Any?>,
        block: (CFDictionaryRef?) -> T,
    ): T = memScoped {
        val retained = (listOf<Pair<CFStringRef?, Any?>>(kSecAttrService to service, kSecAttrAccount to account) + values)
            .map { (k, v) -> k to CFBridgingRetain(v) }
        try {
            val query = cfDictionaryOf(
                constants + mapOf(kSecClass to kSecClassGenericPassword) + retained.toMap(),
            )
            try {
                block(query)
            } finally {
                CFBridgingRelease(query)
            }
        } finally {
            retained.forEach { (_, v) -> v?.let { CFBridgingRelease(it) } }
        }
    }

    private fun MemScope.cfDictionaryOf(map: Map<CFStringRef?, CFTypeRef?>): CFDictionaryRef? {
        val keys = allocArrayOf(*map.keys.toTypedArray())
        val values = allocArrayOf(*map.values.toTypedArray())
        return CFDictionaryCreate(
            kCFAllocatorDefault,
            keys.reinterpret(),
            values.reinterpret(),
            map.size.convert(),
            null,
            null,
        )
    }

    private companion object {
        const val SERVICE = "com.bettermifitness.sync.secrets"
    }
}
