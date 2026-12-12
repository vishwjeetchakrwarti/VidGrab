package com.videodownloader.app.data.repository

import com.videodownloader.app.data.model.ContactAttachment
import com.videodownloader.app.data.model.EmailDomainOption
import java.util.Locale

data class ContactFormValidation(
    val isValid: Boolean,
    val emailError: String? = null,
    val customDomainError: String? = null,
    val confirmedEmail: String = "",
    val titleError: String? = null,
    val messageError: String? = null,
    val attachmentError: String? = null,
)

object ContactUsValidator {

    const val MAX_ATTACHMENTS = 5
    const val MAX_TOTAL_ATTACHMENT_BYTES = 15L * 1024L * 1024L // 15 MB
    const val MAX_TITLE_LENGTH = 200
    const val MAX_MESSAGE_LENGTH = 10_000

    const val SUPPORTED_FORMATS_TEXT =
        "JPG, JPEG, PNG, WEBP, GIF, MP4, MOV, WEBM, MP3, WAV, M4A, AAC and OGG"

    const val SUCCESS_MESSAGE =
        "Your message has been sent successfully. Thank you for contacting us!"
    const val FAILURE_MESSAGE =
        "Unable to send your message. Please try again later."

    val ALLOWED_MIME_BY_EXTENSION: Map<String, String> = mapOf(
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "mp4" to "video/mp4",
        "mov" to "video/quicktime",
        "webm" to "video/webm",
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "ogg" to "audio/ogg",
    )

    val PICKER_MIME_TYPES = arrayOf("image/*", "video/*", "audio/*")

    private val LOCAL_PART_REGEX =
        Regex("^[A-Za-z0-9.!#\$%&'*+/=?^_`{|}~-]+$")
    private val DOMAIN_REGEX =
        Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$")
    private val TLD_REGEX =
        Regex("^(?:[A-Za-z]{2,24}|xn--[A-Za-z0-9]{2,59})$")

    fun resolveDomain(domainOption: EmailDomainOption, customDomainInput: String): String =
        when (domainOption) {
            EmailDomainOption.NONE -> ""
            EmailDomainOption.OTHER -> customDomainInput.trim().removePrefix("@").lowercase(Locale.US)
            else -> domainOption.domainValue.orEmpty()
        }

    fun buildConfirmedEmail(
        usernameInput: String,
        domainOption: EmailDomainOption,
        customDomainInput: String,
    ): String {
        val local = usernameInput.trim()
        val domain = resolveDomain(domainOption, customDomainInput)
        if (local.isBlank() || domain.isBlank()) return ""
        return "$local@$domain"
    }

    fun validateUsername(usernameInput: String): String? {
        val local = usernameInput.trim()
        if (local.isEmpty()) return "Enter your email username."
        if (local.contains('@')) return "Enter only the username before @, then pick a domain."
        if (local.length > 64) return "Email username is too long."
        if (local.startsWith('.') || local.endsWith('.') || local.contains("..")) {
            return "Invalid characters in email username."
        }
        if (!LOCAL_PART_REGEX.matches(local)) {
            return "Email username contains unsupported characters."
        }
        return null
    }

    fun validateDomain(domainOption: EmailDomainOption, customDomainInput: String): String? {
        if (domainOption == EmailDomainOption.NONE) return "Select an email domain."
        val domain = resolveDomain(domainOption, customDomainInput)
        if (domain.isEmpty()) return "Enter a custom email domain."
        if (domain.length > 253 || !DOMAIN_REGEX.matches(domain)) {
            return "Enter a valid domain such as example.com."
        }
        val tld = domain.substringAfterLast('.')
        if (!TLD_REGEX.matches(tld)) {
            return "Enter a valid top-level domain."
        }
        return null
    }

    fun validateEmail(fullEmail: String): String? {
        val trimmed = fullEmail.trim()
        if (trimmed.isEmpty()) return "Confirmed email address is required."
        if (trimmed.length > 254) return "Email address exceeds 254 characters."
        val atIndex = trimmed.indexOf('@')
        if (atIndex <= 0 || atIndex != trimmed.lastIndexOf('@') || atIndex == trimmed.lastIndex) {
            return "Enter a valid email address."
        }
        val local = trimmed.substring(0, atIndex)
        val domain = trimmed.substring(atIndex + 1)
        validateUsername(local)?.let { return it }
        if (domain.length > 253 || !DOMAIN_REGEX.matches(domain)) {
            return "Enter a valid email domain."
        }
        val tld = domain.substringAfterLast('.')
        if (!TLD_REGEX.matches(tld)) {
            return "Enter a valid email domain."
        }
        return null
    }

    fun validateForm(
        usernameInput: String,
        domainOption: EmailDomainOption,
        customDomainInput: String,
        title: String,
        message: String,
        attachments: List<ContactAttachment>,
    ): ContactFormValidation {
        val userErr = validateUsername(usernameInput)
        val domErr = validateDomain(domainOption, customDomainInput)
        val customErr = if (domainOption == EmailDomainOption.OTHER) domErr else null
        val emailErr = userErr ?: if (domainOption != EmailDomainOption.OTHER) domErr else null

        val confirmed = buildConfirmedEmail(usernameInput, domainOption, customDomainInput)
        val confirmedErr = if (emailErr == null && customErr == null) validateEmail(confirmed) else null

        val trimmedTitle = title.trim()
        val titleErr = when {
            trimmedTitle.isEmpty() -> "Enter a title."
            trimmedTitle.length > MAX_TITLE_LENGTH -> "Title must be at most $MAX_TITLE_LENGTH characters."
            else -> null
        }

        val trimmedMsg = message.trim()
        val msgErr = when {
            trimmedMsg.isEmpty() -> "Enter a message."
            trimmedMsg.length > MAX_MESSAGE_LENGTH -> "Message must be at most $MAX_MESSAGE_LENGTH characters."
            else -> null
        }

        val totalSize = attachments.sumOf { it.sizeBytes }
        val attachErr = when {
            attachments.size > MAX_ATTACHMENTS -> "Maximum $MAX_ATTACHMENTS attachments allowed."
            totalSize > MAX_TOTAL_ATTACHMENT_BYTES -> "Total attachment size cannot exceed 15 MB."
            else -> null
        }

        val finalEmailErr = emailErr ?: if (domainOption != EmailDomainOption.OTHER) confirmedErr else null
        val finalCustomErr = customErr ?: if (domainOption == EmailDomainOption.OTHER) confirmedErr else null

        val valid = finalEmailErr == null &&
            finalCustomErr == null &&
            titleErr == null &&
            msgErr == null &&
            attachErr == null &&
            confirmed.isNotBlank()

        return ContactFormValidation(
            isValid = valid,
            emailError = finalEmailErr,
            customDomainError = finalCustomErr,
            confirmedEmail = confirmed,
            titleError = titleErr,
            messageError = msgErr,
            attachmentError = attachErr,
        )
    }

    fun validateAttachmentCandidate(
        fileName: String,
        mimeType: String?,
        sizeBytes: Long,
        headerBytes: ByteArray,
        existingCount: Int,
        existingTotalBytes: Long,
    ): String? {
        if (existingCount >= MAX_ATTACHMENTS) {
            return "You can attach up to $MAX_ATTACHMENTS files."
        }
        val ext = extractExtension(fileName)
        val canonicalMime = ALLOWED_MIME_BY_EXTENSION[ext]
            ?: return "Unsupported file format ($fileName). Allowed: $SUPPORTED_FORMATS_TEXT."

        if (sizeBytes <= 0L) {
            return "Selected file \"$fileName\" is empty."
        }
        if (existingTotalBytes + sizeBytes > MAX_TOTAL_ATTACHMENT_BYTES) {
            val remainingMb = ((MAX_TOTAL_ATTACHMENT_BYTES - existingTotalBytes).coerceAtLeast(0L) / (1024.0 * 1024.0))
            return "Adding \"$fileName\" exceeds the 15 MB total limit (%.1f MB remaining).".format(Locale.US, remainingMb)
        }

        val normalizedMime = mimeType?.trim()?.lowercase(Locale.US).orEmpty()
        if (normalizedMime.isNotEmpty() &&
            normalizedMime != "application/octet-stream" &&
            !isDeclaredMimeCompatible(normalizedMime, canonicalMime, ext)
        ) {
            return "File type mismatch for \"$fileName\" ($normalizedMime)."
        }

        if (!verifyMagicBytes(ext, headerBytes)) {
            return "\"$fileName\" content does not match .$ext format."
        }
        return null
    }

    fun extractExtension(fileName: String): String {
        val idx = fileName.lastIndexOf('.')
        if (idx < 0 || idx == fileName.length - 1) return ""
        return fileName.substring(idx + 1).lowercase(Locale.US)
    }

    fun sanitizeFileName(rawName: String, fallbackIndex: Int = 1): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(120)
        return base.ifBlank { "attachment_$fallbackIndex" }
    }

    fun isDeclaredMimeCompatible(declared: String, canonical: String, ext: String): Boolean {
        if (declared == canonical) return true
        return when {
            (ext == "mp4" || ext == "m4a") &&
                declared in setOf("audio/mp4", "audio/x-m4a", "video/mp4") -> true
            ext == "aac" &&
                declared in setOf("audio/aac", "audio/x-aac", "audio/mp4", "audio/aacp") -> true
            ext == "mov" &&
                declared in setOf("video/quicktime", "video/mp4") -> true
            ext == "wav" &&
                declared in setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave") -> true
            ext == "ogg" &&
                declared in setOf("audio/ogg", "application/ogg") -> true
            (ext == "jpg" || ext == "jpeg") &&
                declared in setOf("image/jpeg", "image/jpg") -> true
            ext == "mp3" &&
                declared in setOf("audio/mpeg", "audio/mp3") -> true
            else -> false
        }
    }

    fun verifyMagicBytes(extension: String, header: ByteArray): Boolean {
        val ext = extension.lowercase(Locale.US)
        fun uByte(idx: Int): Int = if (idx < header.size) header[idx].toInt() and 0xFF else -1
        fun asciiAt(start: Int, len: Int): String {
            if (header.size < start + len) return ""
            return buildString(len) {
                for (i in start until (start + len)) append(uByte(i).toChar())
            }
        }

        return when (ext) {
            "jpg", "jpeg" -> header.size >= 3 && uByte(0) == 0xFF && uByte(1) == 0xD8 && uByte(2) == 0xFF
            "png" -> header.size >= 8 &&
                uByte(0) == 0x89 && uByte(1) == 0x50 && uByte(2) == 0x4E && uByte(3) == 0x47 &&
                uByte(4) == 0x0D && uByte(5) == 0x0A && uByte(6) == 0x1A && uByte(7) == 0x0A
            "gif" -> asciiAt(0, 6).let { it == "GIF87a" || it == "GIF89a" }
            "webp" -> asciiAt(0, 4) == "RIFF" && asciiAt(8, 4) == "WEBP"
            "wav" -> asciiAt(0, 4) == "RIFF" && asciiAt(8, 4) == "WAVE"
            "webm" -> header.size >= 4 && uByte(0) == 0x1A && uByte(1) == 0x45 && uByte(2) == 0xDF && uByte(3) == 0xA3
            "ogg" -> asciiAt(0, 4) == "OggS"
            "mp4", "m4a" -> asciiAt(4, 4) == "ftyp"
            "mov" -> asciiAt(4, 4) in setOf("ftyp", "moov", "mdat", "wide", "free", "skip")
            "mp3" -> asciiAt(0, 3) == "ID3" || (header.size >= 2 && uByte(0) == 0xFF && (uByte(1) and 0xE0) == 0xE0)
            "aac" -> (header.size >= 2 && uByte(0) == 0xFF && (uByte(1) and 0xF6) == 0xF0) ||
                asciiAt(0, 4) == "ADIF" ||
                asciiAt(4, 4) == "ftyp"
            else -> false
        }
    }

    fun formatFileSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "%.2f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.1f KB".format(Locale.US, bytes / 1024.0)
        else -> "$bytes B"
    }
}
