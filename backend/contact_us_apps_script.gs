/**
 * VidGrab Contact Us — Google Apps Script Web App Backend
 *
 * Deployment steps (free Gmail account):
 * 1. Open https://script.google.com and create a new project named "VidGrab Contact Us".
 * 2. Paste this entire file into Code.gs and save.
 * 3. In Project Settings -> Script properties, add:
 *      - Key: RECIPIENT_EMAIL        Value: <your-receiving-gmail-address>
 *      - Key: CONTACT_US_APP_TOKEN   Value: <random-long-secret-string> (optional abuse protection)
 *    and put the matching token & deployed Web App URL into local.properties:
 *      CONTACT_US_ENDPOINT_URL=https://script.google.com/macros/s/<DEPLOY_ID>/exec
 *      CONTACT_US_APP_TOKEN=<same-secret-string>
 * 4. Click Deploy -> New deployment -> Web app:
 *      - Execute as: Me
 *      - Who has access: Anyone
 * 5. Authorize Gmail send permissions on first deployment and copy the Web app URL.
 */

const MAX_ATTACHMENTS = 5;
const MAX_TOTAL_ATTACHMENT_BYTES = 15 * 1024 * 1024; // 15 MB
const SUBMISSION_CACHE_TTL_SEC = 6 * 60 * 60; // 6 hours deduplication window
const RATE_LIMIT_WINDOW_SEC = 10 * 60; // 10 minutes
const MAX_SUBMISSIONS_PER_EMAIL_WINDOW = 5;
const MAX_GLOBAL_SUBMISSIONS_WINDOW = 100;

const ALLOWED_MIME_BY_EXT = {
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  png: "image/png",
  webp: "image/webp",
  gif: "image/gif",
  mp4: "video/mp4",
  mov: "video/quicktime",
  webm: "video/webm",
  mp3: "audio/mpeg",
  wav: "audio/wav",
  m4a: "audio/mp4",
  aac: "audio/aac",
  ogg: "audio/ogg",
};

function doPost(e) {
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) {
    return jsonResponse(false, "Server busy. Please retry.");
  }

  try {
    if (!e || !e.postData || !e.postData.contents) {
      return jsonResponse(false, "Empty request body.");
    }

    let payload;
    try {
      payload = JSON.parse(e.postData.contents);
    } catch (_err) {
      return jsonResponse(false, "Malformed JSON payload.");
    }

    // 1. Load private Script Properties (receiving email & optional shared client token)
    const scriptProps = PropertiesService.getScriptProperties();
    const recipientEmail = String(scriptProps.getProperty("RECIPIENT_EMAIL") || "").trim();
    if (!isValidEmail(recipientEmail)) {
      return jsonResponse(false, "Recipient email not configured in Script properties.");
    }
    const configuredToken = scriptProps.getProperty("CONTACT_US_APP_TOKEN");
    if (configuredToken && String(payload.appToken || "") !== configuredToken) {
      return jsonResponse(false, "Unauthorized client token.");
    }

    // Honeypot anti-spam field must always stay empty
    if (String(payload.honeypot || "").trim() !== "") {
      return jsonResponse(false, "Spam check failed.");
    }

    // 2. Validate required text fields & email consistency
    const email = String(payload.email || "").trim();
    const confirmedEmail = String(payload.confirmedEmail || "").trim();
    const title = String(payload.title || "").trim();
    const message = String(payload.message || "").trim();
    const submissionId = String(payload.submissionId || "").trim();
    const deviceInfo = String(payload.deviceInfo || "").trim();

    if (!isValidEmail(email) || email.toLowerCase() !== confirmedEmail.toLowerCase()) {
      return jsonResponse(false, "Invalid or mismatched email address.");
    }
    if (title.length < 1 || title.length > 200) {
      return jsonResponse(false, "Invalid subject title.");
    }
    if (message.length < 1 || message.length > 10000) {
      return jsonResponse(false, "Invalid message body.");
    }
    if (!submissionId || submissionId.length < 8 || submissionId.length > 128) {
      return jsonResponse(false, "Missing submission identifier.");
    }

    // 3. Idempotency check so network retries never send duplicate emails
    const cache = CacheService.getScriptCache();
    const idempotencyKey = "vidgrab_sub_" + sha256Hex(submissionId);
    if (cache.get(idempotencyKey)) {
      return jsonResponse(true, "Duplicate submission ignored.", { duplicate: true });
    }

    // 4. Rate-limiting guard per sender & global quota protection
    const emailRateKey = "vidgrab_rl_" + sha256Hex(email.toLowerCase());
    const senderCount = Number(cache.get(emailRateKey) || "0");
    if (senderCount >= MAX_SUBMISSIONS_PER_EMAIL_WINDOW) {
      return jsonResponse(false, "Rate limit exceeded for this email.");
    }
    const globalRateKey = "vidgrab_global_rl";
    const globalCount = Number(cache.get(globalRateKey) || "0");
    if (globalCount >= MAX_GLOBAL_SUBMISSIONS_WINDOW) {
      return jsonResponse(false, "Service quota temporarily busy.");
    }

    // 5. Validate attachments (count, extension, MIME, size <= 15 MB, binary signatures)
    const rawAttachments = Array.isArray(payload.attachments) ? payload.attachments : [];
    if (rawAttachments.length > MAX_ATTACHMENTS) {
      return jsonResponse(false, "Too many attachments (max 5).");
    }

    const emailBlobs = [];
    let totalBytes = 0;

    for (let i = 0; i < rawAttachments.length; i++) {
      const item = rawAttachments[i] || {};
      const safeName = sanitizeFilename(String(item.fileName || "attachment_" + (i + 1)));
      const ext = extractExtension(safeName);
      const canonicalMime = ALLOWED_MIME_BY_EXT[ext];
      if (!canonicalMime) {
        return jsonResponse(false, "Unsupported attachment extension: " + ext);
      }

      const declaredMime = String(item.mimeType || "").trim().toLowerCase();
      if (declaredMime && !isDeclaredMimeCompatible(declaredMime, canonicalMime, ext)) {
        return jsonResponse(false, "Mismatched MIME type for " + safeName);
      }

      const b64 = String(item.dataBase64 || "").replace(/\s+/g, "");
      if (!b64) {
        return jsonResponse(false, "Empty attachment payload: " + safeName);
      }

      let bytes;
      try {
        bytes = Utilities.base64Decode(b64);
      } catch (_decodeErr) {
        return jsonResponse(false, "Invalid Base64 data for " + safeName);
      }

      if (!bytes || bytes.length === 0) {
        return jsonResponse(false, "Decoded attachment is empty: " + safeName);
      }

      totalBytes += bytes.length;
      if (totalBytes > MAX_TOTAL_ATTACHMENT_BYTES) {
        return jsonResponse(false, "Combined attachments exceed 15 MB.");
      }

      if (!verifyMagicBytes(bytes, ext)) {
        return jsonResponse(false, "Attachment content signature mismatch: " + safeName);
      }

      emailBlobs.push(Utilities.newBlob(bytes, canonicalMime, safeName));
    }

    // 6. Deliver email via MailApp
    const subjectLine = "[VidGrab Support] " + title;
    const bodyText =
      "From: " + email + "\n" +
      "Subject: " + title + "\n" +
      "Submission ID: " + submissionId + "\n" +
      "Attachments: " + emailBlobs.length + " (" + formatBytes(totalBytes) + ")\n" +
      (deviceInfo ? "\nDevice Info:\n" + deviceInfo + "\n" : "") +
      "\n----------------------------------------\n\n" +
      message + "\n";

    MailApp.sendEmail({
      to: recipientEmail,
      replyTo: email,
      subject: subjectLine,
      body: bodyText,
      attachments: emailBlobs,
    });

    cache.put(idempotencyKey, "1", SUBMISSION_CACHE_TTL_SEC);
    cache.put(emailRateKey, String(senderCount + 1), RATE_LIMIT_WINDOW_SEC);
    cache.put(globalRateKey, String(globalCount + 1), RATE_LIMIT_WINDOW_SEC);

    return jsonResponse(true, "Message delivered.");
  } catch (err) {
    console.error("Contact Us failure:", err);
    return jsonResponse(false, "Server processing failure.");
  } finally {
    lock.releaseLock();
  }
}

function doGet() {
  return jsonResponse(true, "VidGrab Contact Us service is online.");
}

function isValidEmail(value) {
  if (!value || value.length > 254) return false;
  return /^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$/.test(value);
}

function sanitizeFilename(name) {
  const base = name.split("/").pop().split("\\").pop().replace(/[^A-Za-z0-9._-]/g, "_");
  return base.substring(0, 120) || "attachment.bin";
}

function extractExtension(filename) {
  const idx = filename.lastIndexOf(".");
  if (idx < 0 || idx === filename.length - 1) return "";
  return filename.substring(idx + 1).toLowerCase();
}

function isDeclaredMimeCompatible(declared, canonical, ext) {
  if (declared === canonical) return true;
  if ((ext === "mp4" || ext === "m4a") && (declared === "audio/mp4" || declared === "audio/x-m4a" || declared === "video/mp4")) return true;
  if (ext === "aac" && (declared === "audio/aac" || declared === "audio/x-aac" || declared === "audio/mp4" || declared === "audio/aacp")) return true;
  if (ext === "mov" && (declared === "video/quicktime" || declared === "video/mp4")) return true;
  if (ext === "wav" && (declared === "audio/wav" || declared === "audio/x-wav" || declared === "audio/wave" || declared === "audio/vnd.wave")) return true;
  if (ext === "ogg" && (declared === "audio/ogg" || declared === "application/ogg")) return true;
  if ((ext === "jpg" || ext === "jpeg") && (declared === "image/jpeg" || declared === "image/jpg")) return true;
  if (ext === "mp3" && (declared === "audio/mpeg" || declared === "audio/mp3")) return true;
  return false;
}

function verifyMagicBytes(signedBytes, ext) {
  const b = signedBytes.slice(0, 32).map((x) => (x < 0 ? x + 256 : x));
  const asciiAt = (start, len) => {
    if (b.length < start + len) return "";
    return String.fromCharCode.apply(null, b.slice(start, start + len));
  };

  switch (ext) {
    case "jpg":
    case "jpeg":
      return b.length >= 3 && b[0] === 0xff && b[1] === 0xd8 && b[2] === 0xff;
    case "png":
      return (
        b.length >= 8 &&
        b[0] === 0x89 && b[1] === 0x50 && b[2] === 0x4e && b[3] === 0x47 &&
        b[4] === 0x0d && b[5] === 0x0a && b[6] === 0x1a && b[7] === 0x0a
      );
    case "gif": {
      const hdr = asciiAt(0, 6);
      return hdr === "GIF87a" || hdr === "GIF89a";
    }
    case "webp":
      return asciiAt(0, 4) === "RIFF" && asciiAt(8, 4) === "WEBP";
    case "wav":
      return asciiAt(0, 4) === "RIFF" && asciiAt(8, 4) === "WAVE";
    case "webm":
      return b.length >= 4 && b[0] === 0x1a && b[1] === 0x45 && b[2] === 0xdf && b[3] === 0xa3;
    case "ogg":
      return asciiAt(0, 4) === "OggS";
    case "mp4":
    case "m4a":
      return asciiAt(4, 4) === "ftyp";
    case "mov": {
      const box = asciiAt(4, 4);
      return box === "ftyp" || box === "moov" || box === "mdat" || box === "wide" || box === "free" || box === "skip";
    }
    case "mp3":
      return asciiAt(0, 3) === "ID3" || (b.length >= 2 && b[0] === 0xff && (b[1] & 0xe0) === 0xe0);
    case "aac":
      return (
        (b.length >= 2 && b[0] === 0xff && (b[1] & 0xf6) === 0xf0) ||
        asciiAt(0, 4) === "ADIF" ||
        asciiAt(4, 4) === "ftyp"
      );
    default:
      return false;
  }
}

function sha256Hex(text) {
  const digest = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, text, Utilities.Charset.UTF_8);
  return digest.map((byte) => ((byte < 0 ? byte + 256 : byte).toString(16)).padStart(2, "0")).join("");
}

function formatBytes(bytes) {
  if (bytes >= 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(2) + " MB";
  if (bytes >= 1024) return Math.round(bytes / 1024) + " KB";
  return bytes + " B";
}

function jsonResponse(ok, message, extra) {
  const body = Object.assign({ ok: Boolean(ok), message: message }, extra || {});
  return ContentService.createTextOutput(JSON.stringify(body)).setMimeType(ContentService.MimeType.JSON);
}
