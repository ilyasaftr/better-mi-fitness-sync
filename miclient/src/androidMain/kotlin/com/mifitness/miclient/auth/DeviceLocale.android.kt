package com.mifitness.miclient.auth

import java.util.Locale

actual fun deviceLocaleTag(): String = normalizeLocaleTag(Locale.getDefault().toLanguageTag())
