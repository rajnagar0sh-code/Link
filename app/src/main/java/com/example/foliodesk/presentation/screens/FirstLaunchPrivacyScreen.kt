package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.theme.FolioTheme

/**
 * First-launch welcome and privacy summary screen shown before the main workspace
 * on fresh installation and whenever [BrandIdentity.PRIVACY_POLICY_VERSION] changes.
 *
 * Also accessible later from Settings -> Privacy & Legal -> Privacy Introduction.
 */
@Composable
fun FirstLaunchPrivacyScreen(
    isReviewMode: Boolean = false,
    hasQueuedExternalDocument: Boolean = false,
    onReadFullPrivacyPolicy: () -> Unit,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag("first_launch_privacy_screen"),
        color = MaterialTheme.colorScheme.background
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            val horizontalPadding = if (maxWidth >= 720.dp) 32.dp else 20.dp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 640.dp)
                    .padding(horizontal = horizontalPadding, vertical = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Spacer(modifier = Modifier.height(8.dp))

                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(72.dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_foliodesk_foreground),
                            contentDescription = "${BrandIdentity.PRODUCT_NAME} icon",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(20.dp))
                        )
                    }

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.first_launch_welcome_title),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.testTag("first_launch_title")
                        )
                        Text(
                            text = BrandIdentity.PRODUCT_SUBTITLE,
                            style = MaterialTheme.typography.titleSmall,
                            color = FolioTheme.extended.accentCopper,
                            textAlign = TextAlign.Center
                        )
                    }

                    Text(
                        text = stringResource(R.string.first_launch_summary_lead),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    if (hasQueuedExternalDocument && !isReviewMode) {
                        Surface(
                            color = FolioTheme.extended.accentCopperContainer.copy(alpha = 0.6f),
                            border = BorderStroke(1.dp, FolioTheme.extended.accentCopper.copy(alpha = 0.35f)),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("first_launch_queued_document_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Description,
                                    contentDescription = null,
                                    tint = FolioTheme.extended.accentCopper,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "Your selected PDF is ready and will open right after you continue.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            PrivacySummaryBullet(
                                icon = Icons.Outlined.Lock,
                                title = stringResource(R.string.first_launch_point_local_title),
                                body = stringResource(R.string.first_launch_point_local_body)
                            )
                            HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                            PrivacySummaryBullet(
                                icon = Icons.Outlined.CloudDownload,
                                title = stringResource(R.string.first_launch_point_ocr_title),
                                body = stringResource(R.string.first_launch_point_ocr_body)
                            )
                            HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                            PrivacySummaryBullet(
                                icon = Icons.Outlined.Storage,
                                title = stringResource(R.string.first_launch_point_storage_title),
                                body = stringResource(R.string.first_launch_point_storage_body)
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onReadFullPrivacyPolicy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("first_launch_read_policy_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .size(18.dp)
                        )
                        Text(stringResource(R.string.first_launch_read_policy))
                    }

                    Text(
                        text = stringResource(R.string.first_launch_ack_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                }

                HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                Spacer(modifier = Modifier.height(12.dp))

                Button(
                    onClick = onContinue,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("first_launch_continue_button")
                ) {
                    Text(
                        text = if (isReviewMode) "Close" else stringResource(R.string.first_launch_continue)
                    )
                }
            }
        }
    }
}

@Composable
private fun PrivacySummaryBullet(
    icon: ImageVector,
    title: String,
    body: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = FolioTheme.extended.accentCopper,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
