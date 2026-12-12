package com.example.foliodesk.presentation.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.foliodesk.core.shared.legal.LegalDocumentContent
import com.example.foliodesk.core.shared.legal.LegalDocumentPage
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.components.formatExactDate
import com.example.foliodesk.presentation.theme.FolioTheme

/**
 * Unified offline-readable Privacy & Legal Centre screen rendering:
 * - Privacy Policy
 * - Data Handling Summary
 * - Terms of Use
 * - Open-Source Licences & Attributions
 * - Contact & Support
 * - About Application
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivacyLegalDetailScreen(
    page: LegalDocumentPage,
    privacyAcknowledgedEpochMs: Long? = null,
    onNavigateBack: () -> Unit,
    onNavigateToPage: (LegalDocumentPage) -> Unit = {},
    publicPrivacyPolicyUrl: String = BrandIdentity.PUBLIC_PRIVACY_POLICY_URL,
    developerDisplayName: String = BrandIdentity.DEVELOPER_DISPLAY_NAME,
    privacyContactEmail: String = BrandIdentity.PRIVACY_CONTACT_EMAIL,
    supportEmail: String = BrandIdentity.SUPPORT_EMAIL,
    onOpenExternalUrl: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val validExternalUrl = publicPrivacyPolicyUrl.takeIf { BrandIdentity.isValidPublicHttpsUrl(it) }
    val validPrivacyEmail = privacyContactEmail.takeIf { BrandIdentity.isValidEmailAddress(it) }
    val validSupportEmail = supportEmail.takeIf { BrandIdentity.isValidEmailAddress(it) }

    fun openSafeUrl(url: String) {
        if (!BrandIdentity.isValidPublicHttpsUrl(url)) return
        if (onOpenExternalUrl != null) {
            onOpenExternalUrl(url)
            return
        }
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun openSafeMailto(email: String, subject: String) {
        if (!BrandIdentity.isValidEmailAddress(email)) return
        runCatching {
            val intent = Intent(Intent.ACTION_SENDTO).apply {
                data = Uri.parse("mailto:$email?subject=${Uri.encode(subject)}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("legal_screen_${page.routeKey}"),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = page.title,
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("legal_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.viewer_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            val horizontalPadding = if (maxWidth >= 720.dp) 28.dp else 16.dp

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 840.dp)
                    .testTag("legal_content_list"),
                contentPadding = PaddingValues(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = 16.dp,
                    bottom = 32.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (page) {
                    LegalDocumentPage.PRIVACY_POLICY -> {
                        item(key = "policy_meta") {
                            LegalMetaBanner(
                                title = "${BrandIdentity.PRODUCT_NAME} Privacy Policy",
                                subtitle = "Version ${BrandIdentity.PRIVACY_POLICY_VERSION} · Effective ${BrandIdentity.PRIVACY_POLICY_EFFECTIVE_DATE}" +
                                    (privacyAcknowledgedEpochMs?.let { "\nAcknowledged: ${formatExactDate(it)}" }.orEmpty())
                            )
                        }
                        if (validExternalUrl != null) {
                            item(key = "policy_external_link") {
                                OutlinedButton(
                                    onClick = { openSafeUrl(validExternalUrl) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("legal_open_external_policy_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .padding(end = 8.dp)
                                            .size(18.dp)
                                    )
                                    Text(stringResource(R.string.settings_open_external_policy))
                                }
                            }
                        } else {
                            item(key = "policy_external_pending") {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("legal_external_policy_unconfigured"),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                                    shape = MaterialTheme.shapes.medium
                                ) {
                                    Text(
                                        text = "This full policy is bundled offline inside ${BrandIdentity.PRODUCT_NAME}. A public HTTPS privacy policy URL is not yet configured in this development build.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(14.dp)
                                    )
                                }
                            }
                        }
                        val sections = LegalDocumentContent.privacyPolicySections(
                            developerName = developerDisplayName,
                            privacyEmail = privacyContactEmail,
                            supportEmail = supportEmail,
                            publicPolicyUrl = publicPrivacyPolicyUrl
                        )
                        items(sections, key = { it.heading }) { section ->
                            LegalTextSectionCard(heading = section.heading, body = section.body)
                        }
                    }

                    LegalDocumentPage.DATA_HANDLING_SUMMARY -> {
                        item(key = "summary_intro") {
                            LegalMetaBanner(
                                title = "Data Handling Summary",
                                subtitle = "Every file category and network behavior verified against ${BrandIdentity.PRODUCT_NAME} ${BrandIdentity.VERSION_LABEL}."
                            )
                        }
                        items(LegalDocumentContent.dataHandlingSummaryRows(), key = { it.category }) { row ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = row.category,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    SummaryDetailLine("Storage", row.storageLocation)
                                    SummaryDetailLine("Network / Backup", row.leavesDevice)
                                    SummaryDetailLine("Deletion", row.howToDelete)
                                }
                            }
                        }
                    }

                    LegalDocumentPage.TERMS_OF_USE -> {
                        item(key = "terms_meta") {
                            LegalMetaBanner(
                                title = "${BrandIdentity.PRODUCT_NAME} Terms of Use",
                                subtitle = "Effective ${BrandIdentity.PRIVACY_POLICY_EFFECTIVE_DATE}"
                            )
                        }
                        items(LegalDocumentContent.termsOfUseSections(), key = { it.heading }) { section ->
                            LegalTextSectionCard(heading = section.heading, body = section.body)
                        }
                    }

                    LegalDocumentPage.OPEN_SOURCE_LICENCES -> {
                        item(key = "licences_meta") {
                            LegalMetaBanner(
                                title = "Open-Source Licences & Attributions",
                                subtitle = "Libraries, OCR components, and bundled SIL OFL 1.1 fonts used in ${BrandIdentity.PRODUCT_NAME}."
                            )
                        }
                        items(LegalDocumentContent.openSourceAttributions(), key = { it.name }) { item ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "${item.licence} · ${item.versionOrScope}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = FolioTheme.extended.accentCopper
                                    )
                                    Text(
                                        text = item.details,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    LegalDocumentPage.CONTACT_SUPPORT -> {
                        item(key = "contact_meta") {
                            LegalMetaBanner(
                                title = "Contact & Support",
                                subtitle = "Publisher, privacy, and support channels for ${BrandIdentity.PRODUCT_NAME}."
                            )
                        }
                        item(key = "contact_details") {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    LegalKeyValueRow(
                                        label = "Developer / Publisher",
                                        value = developerDisplayName.ifBlank { "Not configured yet" }
                                    )
                                    HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                                    LegalKeyValueRow(
                                        label = "Support Email",
                                        value = validSupportEmail ?: "Not configured yet"
                                    )
                                    if (validSupportEmail != null) {
                                        OutlinedButton(
                                            onClick = { openSafeMailto(validSupportEmail, "${BrandIdentity.PRODUCT_NAME} Support") },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("contact_email_support_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Email,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .padding(end = 8.dp)
                                                    .size(18.dp)
                                            )
                                            Text("Email Support")
                                        }
                                    }
                                    HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                                    LegalKeyValueRow(
                                        label = "Privacy Contact",
                                        value = validPrivacyEmail ?: "Not configured yet"
                                    )
                                    if (validPrivacyEmail != null) {
                                        OutlinedButton(
                                            onClick = { openSafeMailto(validPrivacyEmail, "${BrandIdentity.PRODUCT_NAME} Privacy Inquiry") },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("contact_email_privacy_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Policy,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .padding(end = 8.dp)
                                                    .size(18.dp)
                                            )
                                            Text("Contact Privacy")
                                        }
                                    }
                                    HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                                    LegalKeyValueRow(
                                        label = "Public Privacy Policy",
                                        value = validExternalUrl ?: "Not published yet"
                                    )
                                    if (validExternalUrl != null) {
                                        OutlinedButton(
                                            onClick = { openSafeUrl(validExternalUrl) },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("contact_open_policy_url_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .padding(end = 8.dp)
                                                    .size(18.dp)
                                            )
                                            Text(stringResource(R.string.settings_open_external_policy))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    LegalDocumentPage.ABOUT -> {
                        item(key = "about_card") {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Info,
                                            contentDescription = null,
                                            tint = FolioTheme.extended.accentCopper,
                                            modifier = Modifier.size(22.dp)
                                        )
                                        Column {
                                            Text(
                                                text = BrandIdentity.PRODUCT_NAME,
                                                style = MaterialTheme.typography.titleLarge,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = BrandIdentity.PRODUCT_SUBTITLE,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                                    LegalKeyValueRow("Version", BuildConfig.VERSION_NAME)
                                    LegalKeyValueRow("Version Code", BuildConfig.VERSION_CODE.toString())
                                    LegalKeyValueRow("Release Channel", BrandIdentity.RELEASE_CHANNEL)
                                    LegalKeyValueRow(
                                        "Developer",
                                        developerDisplayName.ifBlank { "Not configured yet" }
                                    )
                                    LegalKeyValueRow(
                                        "Support",
                                        validSupportEmail ?: "Not configured yet"
                                    )
                                }
                            }
                        }
                        item(key = "about_links") {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    onClick = { onNavigateToPage(LegalDocumentPage.PRIVACY_POLICY) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("about_privacy_policy_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.VerifiedUser,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .padding(end = 8.dp)
                                            .size(18.dp)
                                    )
                                    Text(stringResource(R.string.settings_legal_privacy_policy))
                                }
                                OutlinedButton(
                                    onClick = { onNavigateToPage(LegalDocumentPage.OPEN_SOURCE_LICENCES) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("about_licences_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Gavel,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .padding(end = 8.dp)
                                            .size(18.dp)
                                    )
                                    Text(stringResource(R.string.settings_legal_licences))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LegalMetaBanner(title: String, subtitle: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LegalTextSectionCard(heading: String, body: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = heading,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SummaryDetailLine(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = FolioTheme.extended.accentCopper
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LegalKeyValueRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
