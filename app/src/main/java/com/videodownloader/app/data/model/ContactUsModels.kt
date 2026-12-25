package com.videodownloader.app.data.model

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
