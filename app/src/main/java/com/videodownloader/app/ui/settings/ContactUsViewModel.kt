package com.videodownloader.app.ui.settings

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.model.ContactAttachment
import com.videodownloader.app.data.model.ContactSubmissionResult
import com.videodownloader.app.data.model.EmailDomainOption
import com.videodownloader.app.data.repository.ContactUsRepository
import com.videodownloader.app.data.repository.ContactUsValidator
import com.videodownloader.app.data.update.AppArchitectureHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class ContactUsUiState(
    val username: String = "",
    val selectedDomain: EmailDomainOption = EmailDomainOption.NONE,
    val customDomain: String = "",
    val confirmedEmail: String = "",
    val title: String = "",
    val message: String = "",
    val attachments: List<ContactAttachment> = emptyList(),
    val emailError: String? = null,
    val customDomainError: String? = null,
    val titleError: String? = null,
    val messageError: String? = null,
    val attachmentError: String? = null,
    val isSubmitting: Boolean = false,
    val statusBannerMessage: String? = null,
    val statusBannerIsSuccess: Boolean = false,
) {
    val totalAttachmentBytes: Long
        get() = attachments.sumOf { it.sizeBytes }
}

class ContactUsViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as VideoDownloaderApp
    private val repository = app.contactUsRepository
    private val archInfo by lazy { AppArchitectureHelper.inspectInstalledArchitecture(app) }
    private val appVersion by lazy {
        runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
    }

    private var currentSubmissionId: String = UUID.randomUUID().toString()

    private val _state = MutableStateFlow(ContactUsUiState())
    val state: StateFlow<ContactUsUiState> = _state.asStateFlow()

    fun onUsernameChanged(value: String) {
        val clean = value.replace("\n", "").replace("\r", "")
        _state.update { cur ->
            cur.copy(
                username = clean,
                confirmedEmail = ContactUsValidator.buildConfirmedEmail(clean, cur.selectedDomain, cur.customDomain),
                emailError = null,
                statusBannerMessage = null,
            )
        }
        rotateSubmissionId()
    }

    fun onDomainSelected(option: EmailDomainOption) {
        _state.update { cur ->
            val nextCustom = if (option == EmailDomainOption.OTHER) cur.customDomain else ""
            cur.copy(
                selectedDomain = option,
                customDomain = nextCustom,
                confirmedEmail = ContactUsValidator.buildConfirmedEmail(cur.username, option, nextCustom),
                emailError = null,
                customDomainError = null,
                statusBannerMessage = null,
            )
        }
        rotateSubmissionId()
    }

    fun onCustomDomainChanged(value: String) {
        val clean = value.replace("\n", "").replace("\r", "").replace(" ", "")
        _state.update { cur ->
            cur.copy(
                customDomain = clean,
                confirmedEmail = ContactUsValidator.buildConfirmedEmail(cur.username, cur.selectedDomain, clean),
                customDomainError = null,
                emailError = null,
                statusBannerMessage = null,
            )
        }
        rotateSubmissionId()
    }

    fun onTitleChanged(value: String) {
        val trimmedLen = value.take(ContactUsValidator.MAX_TITLE_LENGTH)
        _state.update {
            it.copy(
                title = trimmedLen,
                titleError = null,
                statusBannerMessage = null,
            )
        }
        rotateSubmissionId()
    }

    fun onMessageChanged(value: String) {
        val trimmedLen = value.take(ContactUsValidator.MAX_MESSAGE_LENGTH)
        _state.update {
            it.copy(
                message = trimmedLen,
                messageError = null,
                statusBannerMessage = null,
            )
        }
        rotateSubmissionId()
    }

    fun onFilesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val currentList = _state.value.attachments
            val (added, err) = repository.inspectAndStagePickedFiles(uris, currentList)
            _state.update { cur ->
                val merged = (cur.attachments + added).take(ContactUsValidator.MAX_ATTACHMENTS)
                cur.copy(
                    attachments = merged,
                    attachmentError = err,
                    statusBannerMessage = null,
                )
            }
            if (added.isNotEmpty()) rotateSubmissionId()
        }
    }

    fun removeAttachment(id: String) {
        val target = _state.value.attachments.firstOrNull { it.id == id } ?: return
        repository.deleteStagedAttachment(target)
        _state.update { cur ->
            cur.copy(
                attachments = cur.attachments.filterNot { it.id == id },
                attachmentError = null,
                statusBannerMessage = null,
            )
        }
        rotateSubmissionId()
    }

    fun submit() {
        val snapshot = _state.value
        if (snapshot.isSubmitting) return

        val validation = ContactUsValidator.validateForm(
            usernameInput = snapshot.username,
            domainOption = snapshot.selectedDomain,
            customDomainInput = snapshot.customDomain,
            title = snapshot.title,
            message = snapshot.message,
            attachments = snapshot.attachments,
        )

        if (!validation.isValid) {
            _state.update {
                it.copy(
                    confirmedEmail = validation.confirmedEmail,
                    emailError = validation.emailError,
                    customDomainError = validation.customDomainError,
                    titleError = validation.titleError,
                    messageError = validation.messageError,
                    attachmentError = validation.attachmentError,
                )
            }
            return
        }

        _state.update {
            it.copy(
                isSubmitting = true,
                confirmedEmail = validation.confirmedEmail,
                emailError = null,
                customDomainError = null,
                titleError = null,
                messageError = null,
                attachmentError = null,
                statusBannerMessage = null,
            )
        }

        viewModelScope.launch {
            val res = repository.submitQuery(
                email = validation.confirmedEmail,
                confirmedEmail = validation.confirmedEmail,
                title = snapshot.title,
                message = snapshot.message,
                attachments = snapshot.attachments,
                submissionId = currentSubmissionId,
                appVersion = appVersion,
                appArchitecture = archInfo.variantDescription,
            )

            when (res) {
                is ContactSubmissionResult.Success -> {
                    snapshot.attachments.forEach { repository.deleteStagedAttachment(it) }
                    currentSubmissionId = UUID.randomUUID().toString()
                    _state.value = ContactUsUiState(
                        statusBannerMessage = ContactUsValidator.SUCCESS_MESSAGE,
                        statusBannerIsSuccess = true,
                    )
                }
                is ContactSubmissionResult.Failure -> {
                    // Preserve all user-entered fields and attachments on failure so the user can retry.
                    _state.update {
                        it.copy(
                            isSubmitting = false,
                            statusBannerMessage = res.userMessage,
                            statusBannerIsSuccess = false,
                        )
                    }
                }
            }
        }
    }

    private fun rotateSubmissionId() {
        if (!_state.value.isSubmitting) {
            currentSubmissionId = UUID.randomUUID().toString()
        }
    }
}
