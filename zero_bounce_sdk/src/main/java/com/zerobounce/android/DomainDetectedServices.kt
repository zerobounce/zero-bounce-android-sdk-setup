package com.zerobounce.android

/**
 * The integrations and services detected on the domain, returned by validate
 * with domain_info. Either list is null when the API sends null for it.
 */
data class DomainDetectedServices(
    val integrations: List<DetectedService>? = null,
    val services: List<DetectedService>? = null,
)

/** One detected integration or service. */
data class DetectedService(
    val name: String? = null,
    val key: String? = null,
    val category: String? = null,
)
