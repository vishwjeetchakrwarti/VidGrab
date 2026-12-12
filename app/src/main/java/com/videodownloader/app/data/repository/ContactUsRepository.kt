package com.videodownloader.app.data.repository

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.videodownloader.app.BuildConfig
import com.videodownloader.app.data.model.ContactAttachment
import com.videodownloader.app.data.model.ContactSubmissionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

data class EncodedContactAttachment(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Int,
    val dataBase64: String,
)

class ContactUsRepository(
    private val context: Context,
    private val endpointUrl: String = BuildConfig.CONTACT_US_ENDPOINT_URL,
    private val appToken: String = BuildConfig.CONTACT_US_APP_TOKEN,
    private val client: OkHttpClient = defaultClient(),
) {

    private val attachmentCacheDir: File
        get() = File(context.cacheDir, "contact_attachments").apply { mkdirs() }

    init {
        pruneStaleCache()
    }

    fun pruneStaleCache() {
        val cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L
        attachmentCacheDir.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    suspend fun inspectAndStagePickedFiles(
        uris: List<Uri>,
        existingAttachments: List<ContactAttachment>,
    ): Pair<List<ContactAttachment>, String?> = withContext(Dispatchers.IO) {
        val added = mutableListOf<ContactAttachment>()
        var currentCount = existingAttachments.size
        var currentTotal = existingAttachments.sumOf { it.sizeBytes }
        var firstError: String? = null

        for (uri in uris) {
            if (currentCount >= ContactUsValidator.MAX_ATTACHMENTS) {
                if (firstError == null) {
                    firstError = "You can attach up to ${ContactUsValidator.MAX_ATTACHMENTS} files."
                }
                break
            }

            val (attachment, err) = stageSingleUri(uri, currentCount, currentTotal)
            if (attachment != null) {
                added += attachment
                currentCount++
                currentTotal += attachment.sizeBytes
            } else if (firstError == null && err != null) {
                firstError = err
            }
        }
        added to firstError
    }

    private fun stageSingleUri(
        uri: Uri,
        existingCount: Int,
        existingTotalBytes: Long,
    ): Pair<ContactAttachment?, String?> {
        val resolver = context.contentResolver
        val rawMime = resolver.getType(uri)?.trim()?.lowercase()

        var displayName: String? = null
        var reportedSize = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            reportedSize = cursor.getLong(sizeIdx)
                        }
                    }
                }
        }

        var safeName = ContactUsValidator.sanitizeFileName(displayName.orEmpty(), existingCount + 1)
        var ext = ContactUsValidator.extractExtension(safeName)
        if (ext.isBlank() || ext !in ContactUsValidator.ALLOWED_MIME_BY_EXTENSION) {
            val mappedExt = rawMime?.let { mime ->
                MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase()
                    ?: ContactUsValidator.ALLOWED_MIME_BY_EXTENSION.entries
                        .firstOrNull { (_, v) -> v == mime }
                        ?.key
            }
            val resolvedExt = if (mappedExt in ContactUsValidator.ALLOWED_MIME_BY_EXTENSION) mappedExt else when (rawMime) {
                "audio/mpeg", "audio/mp3" -> "mp3"
                "audio/ogg", "application/ogg" -> "ogg"
                "audio/aac", "audio/x-aac", "audio/aacp" -> "aac"
                "audio/mp4", "audio/x-m4a" -> "m4a"
                "audio/wav", "audio/x-wav" -> "wav"
                "video/quicktime" -> "mov"
                else -> null
            }
            if (!resolvedExt.isNullOrBlank()) {
                safeName = if (ext.isBlank()) "$safeName.$resolvedExt" else "${safeName.substringBeforeLast('.')}.$resolvedExt"
                ext = resolvedExt
            }
        }

        val canonicalMime = ContactUsValidator.ALLOWED_MIME_BY_EXTENSION[ext]
            ?: return null to "Unsupported file format ($safeName). Allowed: ${ContactUsValidator.SUPPORTED_FORMATS_TEXT}."

        if (reportedSize > 0L && existingTotalBytes + reportedSize > ContactUsValidator.MAX_TOTAL_ATTACHMENT_BYTES) {
            val err = ContactUsValidator.validateAttachmentCandidate(
                fileName = safeName,
                mimeType = rawMime,
                sizeBytes = reportedSize,
                headerBytes = ByteArray(0),
                existingCount = existingCount,
                existingTotalBytes = existingTotalBytes,
            )
            return null to (err ?: "Attachment exceeds 15 MB total limit.")
        }

        val id = UUID.randomUUID().toString()
        val tempFile = File(attachmentCacheDir, "${id}_$safeName")
        val header = ByteArrayOutputStream(32)
        var copied = 0L

        val readResult = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output ->
                    val buf = ByteArray(32768)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        copied += n
                        if (existingTotalBytes + copied > ContactUsValidator.MAX_TOTAL_ATTACHMENT_BYTES) {
                            throw IllegalArgumentException("LIMIT_EXCEEDED")
                        }
                        if (header.size() < 32) {
                            val take = minOf(n, 32 - header.size())
                            header.write(buf, 0, take)
                        }
                        output.write(buf, 0, n)
                    }
                }
            } ?: return null to "Unable to open selected file \"$safeName\"."
        }

        if (readResult.isFailure) {
            runCatching { tempFile.delete() }
            val ex = readResult.exceptionOrNull()
            return if (ex?.message == "LIMIT_EXCEEDED") {
                val remainingMb = ((ContactUsValidator.MAX_TOTAL_ATTACHMENT_BYTES - existingTotalBytes).coerceAtLeast(0L) / (1024.0 * 1024.0))
                null to "Adding \"$safeName\" exceeds the 15 MB total limit (%.1f MB remaining).".format(java.util.Locale.US, remainingMb)
            } else {
                null to "Could not read selected file \"$safeName\"."
            }
        }

        val validationError = ContactUsValidator.validateAttachmentCandidate(
            fileName = safeName,
            mimeType = rawMime ?: canonicalMime,
            sizeBytes = copied,
            headerBytes = header.toByteArray(),
            existingCount = existingCount,
            existingTotalBytes = existingTotalBytes,
        )
        if (validationError != null) {
            runCatching { tempFile.delete() }
            return null to validationError
        }

        return ContactAttachment(
            id = id,
            uriString = tempFile.absolutePath,
            fileName = safeName,
            extension = ext,
            mimeType = canonicalMime,
            sizeBytes = copied,
        ) to null
    }

    fun deleteStagedAttachment(attachment: ContactAttachment) {
        val file = File(attachment.uriString)
        if (file.parentFile?.absolutePath == attachmentCacheDir.absolutePath) {
            runCatching { file.delete() }
        }
    }

    suspend fun submitQuery(
        email: String,
        confirmedEmail: String,
        title: String,
        message: String,
        attachments: List<ContactAttachment>,
        submissionId: String,
        appVersion: String,
        appArchitecture: String,
    ): ContactSubmissionResult = withContext(Dispatchers.IO) {
        val resolvedEndpoint = resolveEndpointUrl()
        if (resolvedEndpoint.isBlank()) {
            return@withContext ContactSubmissionResult.Failure(
                userMessage = ContactUsValidator.FAILURE_MESSAGE,
                debugDetail = "Contact Us backend URL is not configured",
            )
        }

        val totalSize = attachments.sumOf { it.sizeBytes }
        if (attachments.size > ContactUsValidator.MAX_ATTACHMENTS ||
            totalSize > ContactUsValidator.MAX_TOTAL_ATTACHMENT_BYTES
        ) {
            return@withContext ContactSubmissionResult.Failure(ContactUsValidator.FAILURE_MESSAGE)
        }

        val encodedAttachments = mutableListOf<EncodedContactAttachment>()
        var actualBytes = 0L
        for (item in attachments) {
            val file = File(item.uriString)
            if (!file.exists() || !file.isFile) {
                return@withContext ContactSubmissionResult.Failure(
                    userMessage = ContactUsValidator.FAILURE_MESSAGE,
                    debugDetail = "Attachment missing: ${item.fileName}",
                )
            }
            val bytes = runCatching { file.readBytes() }.getOrElse {
                return@withContext ContactSubmissionResult.Failure(
                    userMessage = ContactUsValidator.FAILURE_MESSAGE,
                    debugDetail = "Failed reading ${item.fileName}",
                )
            }
            actualBytes += bytes.size
            if (actualBytes > ContactUsValidator.MAX_TOTAL_ATTACHMENT_BYTES) {
                return@withContext ContactSubmissionResult.Failure(ContactUsValidator.FAILURE_MESSAGE)
            }
            encodedAttachments += EncodedContactAttachment(
                fileName = item.fileName,
                mimeType = item.mimeType,
                sizeBytes = bytes.size,
                dataBase64 = Base64.getEncoder().encodeToString(bytes),
            )
        }

        val deviceInfo = buildString {
            appendLine("App version: $appVersion")
            if (appArchitecture.isNotBlank()) appendLine("Architecture: $appArchitecture")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        }

        val payload = buildSubmissionJson(
            email = email.trim(),
            confirmedEmail = confirmedEmail.trim(),
            title = title.trim(),
            message = message.trim(),
            submissionId = submissionId,
            appToken = appToken,
            deviceInfo = deviceInfo,
            attachments = encodedAttachments,
        )

        postSubmissionJson(resolvedEndpoint, payload, client)
    }

    private fun resolveEndpointUrl(): String = endpointUrl.trim()

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        fun buildSubmissionJson(
            email: String,
            confirmedEmail: String,
            title: String,
            message: String,
            submissionId: String,
            appToken: String,
            deviceInfo: String,
            attachments: List<EncodedContactAttachment> = emptyList(),
        ): String {
            val jsonObj = buildJsonObject {
                put("email", email)
                put("confirmedEmail", confirmedEmail)
                put("title", title)
                put("message", message)
                put("submissionId", submissionId)
                put("appToken", appToken)
                put("honeypot", "")
                put("deviceInfo", deviceInfo)
                put("sentAtMs", System.currentTimeMillis())
                put(
                    "attachments",
                    buildJsonArray {
                        attachments.forEach { item ->
                            addJsonObject {
                                put("fileName", item.fileName)
                                put("mimeType", item.mimeType)
                                put("sizeBytes", item.sizeBytes)
                                put("dataBase64", item.dataBase64)
                            }
                        }
                    }
                )
            }
            return jsonObj.toString()
        }

        fun postSubmissionJson(
            endpointUrl: String,
            jsonPayload: String,
            httpClient: OkHttpClient = defaultClient(),
        ): ContactSubmissionResult {
            val req = Request.Builder()
                .url(endpointUrl)
                .header("Accept", "application/json")
                .header("User-Agent", "VidGrab-Android/1.0")
                .post(jsonPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            return try {
                httpClient.newCall(req).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return ContactSubmissionResult.Failure(
                            userMessage = ContactUsValidator.FAILURE_MESSAGE,
                            debugDetail = "HTTP ${resp.code}",
                        )
                    }
                    val rootObj: JsonObject? = runCatching {
                        Json.parseToJsonElement(rawBody).jsonObject
                    }.getOrNull()
                    val parsedOk = rootObj?.get("ok")?.jsonPrimitive?.booleanOrNull ?: false
                    if (parsedOk) {
                        ContactSubmissionResult.Success
                    } else {
                        val serverMsg = rootObj?.get("message")?.jsonPrimitive?.contentOrNull
                        ContactSubmissionResult.Failure(
                            userMessage = ContactUsValidator.FAILURE_MESSAGE,
                            debugDetail = serverMsg,
                        )
                    }
                }
            } catch (e: Exception) {
                ContactSubmissionResult.Failure(
                    userMessage = ContactUsValidator.FAILURE_MESSAGE,
                    debugDetail = e.message,
                )
            }
        }
    }
}
