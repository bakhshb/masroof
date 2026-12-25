package com.baraa.masroof.sms.model

import java.time.Instant

/**
 * Provider-agnostic SMS row used by historical scanning.
 *
 * [providerMessageId] is the Android SMS `_ID` when known; null for live paths
 * that have not been assigned a provider row yet. [receivedAt] is the time a stored row keeps;
 * [arrivedAt] is the phone's own arrival time, which imports before 31 October 2026 stored instead.
 */
data class ProviderSmsRecord(
    val providerMessageId: String?,
    val sender: String,
    val body: String,
    val receivedAt: Instant,
    val arrivedAt: Instant = receivedAt,
)
