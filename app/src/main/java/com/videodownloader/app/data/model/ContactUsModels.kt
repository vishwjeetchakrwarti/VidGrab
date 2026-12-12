package com.videodownloader.app.data.model

enum class EmailDomainOption(
    val label: String,
    val domainValue: String?,
) {
    NONE("Select domain", null),
    GMAIL("gmail.com", "gmail.com"),
    OUTLOOK("outlook.com", "outlook.com"),
    YAHOO("yahoo.com", "yahoo.com"),
    OTHER("Other", null),
}

data class ContactAttachment(
    val id: String,
    val uriString: String,
    val fileName: String,
    val extension: String,
    val mimeType: String,
    val sizeBytes: Long,
)

sealed class ContactSubmissionResult {
    object Success : ContactSubmissionResult()
    data class Failure(
        val userMessage: String,
        val debugDetail: String? = null,
    ) : ContactSubmissionResult()
}
