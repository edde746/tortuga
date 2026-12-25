package com.edde746.tortuga.presentation.calendar

import java.time.Instant
import java.time.ZoneId

internal actual fun localUtcOffsetSeconds(epochMillis: Long): Int =
    utcOffsetSeconds(ZoneId.systemDefault(), epochMillis)

internal actual fun utcOffsetSeconds(zone: String, epochMillis: Long): Int = utcOffsetSeconds(ZoneId.of(zone), epochMillis)

private fun utcOffsetSeconds(zone: ZoneId, epochMillis: Long): Int = zone.rules.getOffset(Instant.ofEpochMilli(epochMillis)).totalSeconds
