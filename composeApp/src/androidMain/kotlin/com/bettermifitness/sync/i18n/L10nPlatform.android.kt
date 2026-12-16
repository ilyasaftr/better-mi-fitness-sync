package com.bettermifitness.sync.i18n

import com.bettermifitness.sync.di.androidAppContext
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.format
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale

actual object L10nPlatform {
    actual fun text(resource: StringResource): String =
        resource.getString(androidAppContext())

    @Suppress("SpreadOperator")
    actual fun format(resource: StringResource, args: Array<out Any>): String =
        resource.format(*args).toString(androidAppContext())

    actual fun groupedCount(value: Long): String =
        NumberFormat.getIntegerInstance(appLocale()).format(value)

    actual fun decimalSeparator(): Char =
        DecimalFormatSymbols.getInstance(appLocale()).decimalSeparator

    /** Per-app language when set, matching the moko-resources locale. */
    private fun appLocale(): Locale =
        androidAppContext().resources.configuration.locales[0] ?: Locale.getDefault()
}
