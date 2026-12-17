package com.mifitness.miclient.auth

import platform.Foundation.NSLocale
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier

actual fun deviceLocaleTag(): String =
    normalizeLocaleTag(NSLocale.currentLocale.localeIdentifier)
