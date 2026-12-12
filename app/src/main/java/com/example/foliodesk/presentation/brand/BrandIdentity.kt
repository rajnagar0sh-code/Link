package com.example.foliodesk.presentation.brand

import com.example.BuildConfig

/**
 * Single centralized product identity and legal/developer release configuration.
 *
 * Update this object (alongside `res/values/strings.xml`, `metadata.json`, and `settings.gradle.kts`)
 * to rebrand the application without altering `applicationId` (`com.aistudio.foliodesk.vkmqrx`)
 * or `namespace` (`com.example`).
 *
 * Note: "PageOrbit" is the final app name chosen by the developer; trademark clearance must be
 * confirmed externally before public Play Store distribution.
 */
object BrandIdentity {
    const val PRODUCT_NAME = "PageOrbit"
    const val PRODUCT_SUBTITLE = "PDF & Document Studio"
    const val RELEASE_PHASE = "Phase 4"
    const val RELEASE_CHANNEL = "Early Access Preview"
    const val ARCHITECTURE_TARGET = "Android Native · KMP-Ready Shared Core"
    const val VERSION_LABEL = "0.4.0-dev"
    const val VERSION_CODE = 15

    /**
     * Bump this identifier whenever a material change to privacy disclosures requires users
     * to re-acknowledge the privacy introduction on next launch.
     */
    const val PRIVACY_POLICY_VERSION = "2026-12-11-v1"
    const val PRIVACY_POLICY_EFFECTIVE_DATE = "December 11, 2026"

    /**
     * Explicit external developer/publisher configuration values injected via Gradle properties
     * (`-PpageorbitDeveloperDisplayName`, `-PpageorbitPrivacyContactEmail`, `-PpageorbitSupportEmail`,
     * `-PpageorbitPublicPrivacyPolicyUrl`), environment variables, or `.env`.
     *
     * Never fabricated in source. Blank values are surfaced honestly as release blockers before
     * any Google Play early-access listing is published.
     */
    val DEVELOPER_DISPLAY_NAME: String = BuildConfig.DEVELOPER_DISPLAY_NAME.trim()
    val PRIVACY_CONTACT_EMAIL: String = BuildConfig.PRIVACY_CONTACT_EMAIL.trim()
    val SUPPORT_EMAIL: String = BuildConfig.SUPPORT_EMAIL.trim()
    val PUBLIC_PRIVACY_POLICY_URL: String = BuildConfig.PUBLIC_PRIVACY_POLICY_URL.trim()

    fun isValidPublicHttpsUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val afterScheme = trimmed.substringAfter("://")
        val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').lowercase()
        if (host.isBlank() || !host.contains('.') || host.contains(' ')) return false
        if (host == "example.com" || host.endsWith(".example.com") || host.endsWith(".invalid") || host == "localhost") {
            return false
        }
        val lower = trimmed.lowercase()
        if (lower.contains("todo") || lower.contains("placeholder") || lower.contains('[') || lower.contains(']')) {
            return false
        }
        return true
    }

    fun isValidEmailAddress(email: String): Boolean {
        val trimmed = email.trim()
        if (trimmed.isBlank() || trimmed.contains(' ')) return false
        val at = trimmed.indexOf('@')
        if (at <= 0 || at != trimmed.lastIndexOf('@')) return false
        val domain = trimmed.substring(at + 1).lowercase()
        if (!domain.contains('.') || domain.startsWith('.') || domain.endsWith('.')) return false
        if (domain == "example.com" || domain.endsWith(".invalid")) return false
        return true
    }

    fun hasValidPublicPrivacyPolicyUrl(): Boolean = isValidPublicHttpsUrl(PUBLIC_PRIVACY_POLICY_URL)

    fun hasValidPrivacyContactEmail(): Boolean = isValidEmailAddress(PRIVACY_CONTACT_EMAIL)

    fun hasValidSupportEmail(): Boolean = isValidEmailAddress(SUPPORT_EMAIL)

    fun hasDeveloperDisplayName(): Boolean = DEVELOPER_DISPLAY_NAME.isNotBlank()

    /**
     * Returns the exact list of external legal/developer configuration fields that are still
     * unconfigured and therefore block public Play Store release readiness.
     */
    fun missingReleaseConfigurationFields(): List<String> = buildList {
        if (!hasDeveloperDisplayName()) add("DEVELOPER_DISPLAY_NAME")
        if (!hasValidPrivacyContactEmail()) add("PRIVACY_CONTACT_EMAIL")
        if (!hasValidSupportEmail()) add("SUPPORT_EMAIL")
        if (!hasValidPublicPrivacyPolicyUrl()) add("PUBLIC_PRIVACY_POLICY_URL")
    }
}
