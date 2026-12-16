package com.bettermifitness.sync.util

import kotlin.test.Test
import kotlin.test.assertEquals

class LocalDataSizeFormatterTest {
    @Test
    fun kilobytesBelowOneMegabyte() {
        assertEquals("0 KB", LocalDataSizeFormatter.format(0L))
        assertEquals("4 KB", LocalDataSizeFormatter.format(4_096L))
        assertEquals("512 KB", LocalDataSizeFormatter.format(512_000L))
        assertEquals("999 KB", LocalDataSizeFormatter.format(999_499L))
    }

    @Test
    fun megabytesWithOneDecimal() {
        // 999.5 KB rounds up to a whole megabyte instead of "1000 KB".
        assertEquals("1.0 MB", LocalDataSizeFormatter.format(999_500L))
        assertEquals("1.0 MB", LocalDataSizeFormatter.format(1_000_000L))
        assertEquals("4.2 MB", LocalDataSizeFormatter.format(4_200_000L))
        assertEquals("999.9 MB", LocalDataSizeFormatter.format(999_949_999L))
    }

    @Test
    fun gigabytesWithOneDecimal() {
        assertEquals("1.0 GB", LocalDataSizeFormatter.format(999_950_000L))
        assertEquals("1.5 GB", LocalDataSizeFormatter.format(1_500_000_000L))
    }

    @Test
    fun localeDecimalSeparator() {
        assertEquals("4,2 MB", LocalDataSizeFormatter.format(4_200_000L, ','))
        assertEquals("1,5 GB", LocalDataSizeFormatter.format(1_500_000_000L, ','))
    }
}
