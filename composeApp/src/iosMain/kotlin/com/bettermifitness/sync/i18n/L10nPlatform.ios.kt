package com.bettermifitness.sync.i18n

import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.desc.desc
import dev.icerock.moko.resources.format
import platform.Foundation.NSLocale
import platform.Foundation.NSNumber
import platform.Foundation.NSNumberFormatter
import platform.Foundation.NSNumberFormatterDecimalStyle
import platform.Foundation.currentLocale

actual object L10nPlatform {
    actual fun text(resource: StringResource): String = resource.desc().localized()

    @Suppress("SpreadOperator")
    actual fun format(resource: StringResource, args: Array<out Any>): String =
        resource.format(*args).localized()

    actual fun groupedCount(value: Long): String =
        decimalFormatter().stringFromNumber(NSNumber.numberWithLongLong(value))
            ?: value.toString()

    actual fun decimalSeparator(): Char =
        decimalFormatter().decimalSeparator?.firstOrNull() ?: '.'

    private fun decimalFormatter(): NSNumberFormatter = NSNumberFormatter().apply {
        numberStyle = NSNumberFormatterDecimalStyle
        locale = NSLocale.currentLocale
    }
}
