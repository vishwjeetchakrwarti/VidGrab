package com.videodownloader.app.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.videodownloader.app.data.model.EmailDomainOption
import com.videodownloader.app.data.repository.ContactUsValidator
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.tabular

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactUsScreen(
    onBack: () -> Unit,
    viewModel: ContactUsViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsState()
    val chips = LocalChipPalette.current
    var domainDropdownExpanded by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.onFilesPicked(uris)
        }
    }

    val dropdownOptions = remember {
        listOf(
            EmailDomainOption.GMAIL,
            EmailDomainOption.OUTLOOK,
            EmailDomainOption.YAHOO,
            EmailDomainOption.OTHER,
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "Contact Us",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Send us your questions, feedback or report a problem.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 1. Split Email Address (Username + @ + Domain Dropdown + Custom Domain)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "1. Email address",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = state.username,
                        onValueChange = viewModel::onUsernameChanged,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("contact_email_username"),
                        placeholder = { Text("username") },
                        singleLine = true,
                        isError = state.emailError != null,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Email,
                            imeAction = ImeAction.Next,
                        ),
                        shape = RoundedCornerShape(14.dp),
                    )
                    Text(
                        text = "@",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ExposedDropdownMenuBox(
                        expanded = domainDropdownExpanded,
                        onExpandedChange = { domainDropdownExpanded = !domainDropdownExpanded },
                        modifier = Modifier.weight(1.05f),
                    ) {
                        OutlinedTextField(
                            value = state.selectedDomain.label,
                            onValueChange = {},
                            readOnly = true,
                            singleLine = true,
                            isError = state.emailError != null && state.selectedDomain == EmailDomainOption.NONE,
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = domainDropdownExpanded)
                            },
                            modifier = Modifier
                                .menuAnchor()
                                .fillMaxWidth()
                                .testTag("contact_email_domain"),
                            shape = RoundedCornerShape(14.dp),
                        )
                        ExposedDropdownMenu(
                            expanded = domainDropdownExpanded,
                            onDismissRequest = { domainDropdownExpanded = false },
                        ) {
                            dropdownOptions.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    onClick = {
                                        domainDropdownExpanded = false
                                        viewModel.onDomainSelected(option)
                                    },
                                )
                            }
                        }
                    }
                }

                if (state.selectedDomain == EmailDomainOption.OTHER) {
                    Spacer(Modifier.height(2.dp))
                    OutlinedTextField(
                        value = state.customDomain,
                        onValueChange = viewModel::onCustomDomainChanged,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("contact_custom_domain"),
                        placeholder = { Text("Enter domain (e.g. company.com)") },
                        singleLine = true,
                        isError = state.customDomainError != null,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        shape = RoundedCornerShape(14.dp),
                    )
                    state.customDomainError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                state.emailError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // 2. Confirmed Email Address (auto-combined, read-only)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "2. Confirmed email address",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedTextField(
                    value = state.confirmedEmail,
                    onValueChange = {},
                    readOnly = true,
                    singleLine = true,
                    placeholder = { Text("Automatically combined from email address") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("contact_confirmed_email"),
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    ),
                    shape = RoundedCornerShape(14.dp),
                )
            }

            // 3. Title
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "3. Title",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedTextField(
                    value = state.title,
                    onValueChange = viewModel::onTitleChanged,
                    placeholder = { Text("Subject of your message") },
                    singleLine = true,
                    isError = state.titleError != null,
                    supportingText = state.titleError?.let { err ->
                        { Text(err, color = MaterialTheme.colorScheme.error) }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("contact_title"),
                    shape = RoundedCornerShape(14.dp),
                )
            }

            // 4. Message
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "4. Message",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedTextField(
                    value = state.message,
                    onValueChange = viewModel::onMessageChanged,
                    placeholder = { Text("Write your question, feedback, or bug details...") },
                    minLines = 5,
                    maxLines = 10,
                    isError = state.messageError != null,
                    supportingText = state.messageError?.let { err ->
                        { Text(err, color = MaterialTheme.colorScheme.error) }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("contact_message"),
                    shape = RoundedCornerShape(14.dp),
                )
            }

            // 5. Attachments — rendered directly without an enclosing bordered form box
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "5. Attachments",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    PillChip(
                        text = "Optional",
                        backgroundColor = chips.neutralFill,
                        contentColor = chips.neutralText,
                    )
                }

                Text(
                    text = "Attach images, videos or audio files.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Files: ${state.attachments.size} / ${ContactUsValidator.MAX_ATTACHMENTS}  ·  " +
                        "Total size: ${ContactUsValidator.formatFileSize(state.totalAttachmentBytes)} / 15 MB",
                    style = MaterialTheme.typography.bodySmall.tabular(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Supported formats: ${ContactUsValidator.SUPPORTED_FORMATS_TEXT}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedButton(
                    onClick = { filePicker.launch(ContactUsValidator.PICKER_MIME_TYPES) },
                    enabled = !state.isSubmitting && state.attachments.size < ContactUsValidator.MAX_ATTACHMENTS,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AttachFile,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Choose files")
                }

                state.attachmentError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                state.attachments.forEach { file ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = when {
                                file.mimeType.startsWith("image/") -> Icons.Rounded.Image
                                file.mimeType.startsWith("video/") -> Icons.Rounded.VideoFile
                                else -> Icons.Rounded.AudioFile
                            },
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = file.fileName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = ContactUsValidator.formatFileSize(file.sizeBytes),
                                style = MaterialTheme.typography.bodySmall.tabular(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { viewModel.removeAttachment(file.id) },
                            enabled = !state.isSubmitting,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Remove ${file.fileName}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Submission result banner
            state.statusBannerMessage?.let { bannerMsg ->
                val bg = if (state.statusBannerIsSuccess) chips.successFill else MaterialTheme.colorScheme.errorContainer
                val fg = if (state.statusBannerIsSuccess) chips.successText else MaterialTheme.colorScheme.onErrorContainer
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = bg,
                    border = BorderStroke(1.dp, fg.copy(alpha = 0.28f)),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (state.statusBannerIsSuccess) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = fg,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = bannerMsg,
                            style = MaterialTheme.typography.bodyMedium,
                            color = fg,
                        )
                    }
                }
            }

            GradientButton(
                text = if (state.isSubmitting) "Sending..." else "Submit Message",
                enabled = !state.isSubmitting,
                onClick = { viewModel.submit() },
                height = 52.dp,
            )

            Spacer(Modifier.height(24.dp))
        }
    }
}
