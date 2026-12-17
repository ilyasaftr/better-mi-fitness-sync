package com.mifitness.miclient.auth

/**
 * Device locale in Xiaomi passport format (for example `zh_CN`, `en_US`).
 *
 * Identity verification must follow the account/device locale: a CN account
 * challenged with a hardcoded `en_US` identity session can have its code
 * rejected even when the code itself is correct.
 */
expect fun deviceLocaleTag(): String

/** Normalizes a platform locale identifier to Xiaomi's `language_REGION` shape. */
internal fun normalizeLocaleTag(raw: String): String {
    val parts = raw.replace('-', '_').split('_').filter { it.isNotBlank() }
    if (parts.isEmpty()) return "en_US"
    val language = parts[0].lowercase()
    val region = parts.drop(1).firstOrNull { it.length == 2 }?.uppercase()
    return if (region == null) language else "${language}_$region"
}
