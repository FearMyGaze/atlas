use axum::body::Body;
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::Response;

/// Returns the localized message for a language and error code,
/// falling back to English and finally to the code itself.
pub fn msg(lang: &str, code: &str) -> String {
    if let Some(m) = lookup(lang, code) {
        return m.to_string();
    }
    if let Some(m) = lookup("en", code) {
        return m.to_string();
    }
    code.to_string()
}

fn lookup(lang: &str, code: &str) -> Option<&'static str> {
    match lang {
        "en" => en(code),
        "gr" => gr(code),
        _ => None,
    }
}

/// Formats a localized message, replacing `%d` placeholders with the given arguments.
pub fn fmt_msg(lang: &str, code: &str, args: &[String]) -> String {
    let template = msg(lang, code);
    if args.is_empty() {
        return template;
    }
    let mut out = String::with_capacity(template.len());
    let mut rest = template.as_str();
    let mut idx = 0usize;
    while let Some(pos) = rest.find("%d") {
        out.push_str(&rest[..pos]);
        if idx < args.len() {
            out.push_str(&args[idx]);
            idx += 1;
        } else {
            out.push_str("%d");
        }
        rest = &rest[pos + 2..];
    }
    out.push_str(rest);
    out
}

/// Detects the preferred language from the Accept-Language header.
pub fn detect_lang(headers: &HeaderMap) -> String {
    let accept = match headers
        .get(header::ACCEPT_LANGUAGE)
        .and_then(|v| v.to_str().ok())
    {
        Some(v) if !v.is_empty() => v,
        _ => return "en".to_string(),
    };
    let first = accept.split(',').next().unwrap_or("");
    let tag = first.split(';').next().unwrap_or("").trim();
    match tag {
        "el" | "gr" => "gr".to_string(),
        _ => "en".to_string(),
    }
}

fn json_error(status: StatusCode, err_code: &str, message: &str) -> Response {
    let body = serde_json::json!({
        "error_code": err_code,
        "message": message,
    });
    let mut bytes = serde_json::to_vec(&body).unwrap_or_else(|_| b"{}".to_vec());
    bytes.push(b'\n');
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from(bytes))
        .unwrap()
}

/// Sends a localized JSON error response.
pub fn write_error(headers: &HeaderMap, status: StatusCode, err_code: &str) -> Response {
    let lang = detect_lang(headers);
    let message = msg(&lang, err_code);
    json_error(status, err_code, &message)
}

/// Sends a localized, formatted JSON error response.
pub fn write_errorf(
    headers: &HeaderMap,
    status: StatusCode,
    err_code: &str,
    args: &[String],
) -> Response {
    let lang = detect_lang(headers);
    let message = fmt_msg(&lang, err_code, args);
    json_error(status, err_code, &message)
}

/// Sends a JSON error response with a pre-built message (no translation).
pub fn write_raw_error(status: StatusCode, err_code: &str, message: &str) -> Response {
    json_error(status, err_code, message)
}

fn en(code: &str) -> Option<&'static str> {
    Some(match code {
        "INVALID_REQUEST" => "invalid request",
        "UNAUTHORIZED" => "authentication required",
        "TOKEN_EXPIRED" => "token is invalid or expired",
        "SESSION_REVOKED" => "session has been revoked",
        "FORBIDDEN" => "insufficient permissions",
        "INTERNAL_ERROR" => "an unexpected error occurred",
        "FILE_NOT_FOUND" => "file not found",
        "FOLDER_NOT_FOUND" => "folder not found",
        "SHARE_NOT_FOUND" => "share link not found",
        "SHARE_EXPIRED" => "share link has expired",
        "QUOTA_NOT_FOUND" => "quota not found for user",
        "QUOTA_EXCEEDED_UPLOAD" => "upload would exceed storage quota",
        "QUOTA_EXCEEDED_CHUNK" => "upload would exceed storage quota",
        "QUOTA_EXCEEDED_DOWNLOAD" => "download blocked by quota",
        "UPLOAD_SESSION_NOT_FOUND" => "upload session expired or missing",
        "INVALID_CHUNK_INDEX" => "invalid chunk index",
        "CHUNK_TOO_LARGE" => "chunk exceeds maximum allowed size of %d bytes",
        "INCOMPLETE_UPLOAD" => "upload is incomplete – missing chunks",
        "INTEGRITY_CHECK_FAILED" => "integrity check failed",
        "FILE_PROCESSING" => "file is still being processed",
        "SEGMENT_NOT_FOUND" => "segment %d not found",
        "THUMBNAIL_NOT_FOUND" => "thumbnail not available",
        "LOGIN_FAILED" => "invalid email or password",
        "INVALID_PASSWORD" => "current password is incorrect",
        "REGISTRATION_FAILED" => "registration failed",
        "SESSION_ID_REQUIRED" => "session id is required",
        "SESSION_NOT_OWNED" => "session does not belong to user",
        "FOLDER_NAME_REQUIRED" => "folder name is required",
        "INVALID_RESOURCE_TYPE" => "resource_type must be 'file' or 'folder'",
        "INVALID_PERMISSION" => "permission must be 'view' or 'write'",
        "INVALID_SEGMENT_INDEX" => "segment must be a non-negative integer",
        "FILE_DELETED" => "file has been deleted",
        "FILE_NOT_ON_DISK" => "file data not found on disk",
        "FILE_NOT_STREAMABLE" => "file is not available for streaming",
        "SEGMENTS_VIDEO_ONLY" => "segments are only available for video files",
        "RESTORE_FILE_NOT_FOUND" => "deleted file not found",
        "SIZE_MISMATCH" => "size mismatch: expected %d, got %d",
        "TOTAL_SIZE_REQUIRED" => "total_size and chunk_count are required",
        "TOO_MANY_REQUESTS" => "too many requests, please slow down",
        "NO_FILES" => "no files found",
        "NO_FOLDERS" => "no folders found",
        "NO_SHARED_FOLDERS" => "no shared folders found",
        "NO_SESSIONS" => "no sessions found",
        "NO_DOWNLOAD_REQUESTS" => "no URL download requests found",
        "NO_NOTIFICATIONS" => "no notifications found",
        "NOTIFICATION_NOT_FOUND" => "notification not found",
        "VAULT_NOT_FOUND" => "key vault not found",
        "VAULT_EXISTS" => "key vault already exists",
        "NO_FILE_KEYS" => "no vault file keys found",
        "FILE_KEY_NOT_FOUND" => "vault file key not found",
        "BROWSER_ACCESS_DENIED" => "browser access is not allowed",
        "SESSION_NOT_APPROVED" => "this session is pending approval",
        "SESSION_NOT_FOUND" => "session not found",
        "REGISTRATION_DISABLED" => "public registration is disabled",
        "TOO_MANY_PENDING_SESSIONS" => "too many sessions are pending approval",
        "TOO_MANY_UPLOADS" => "too many in-progress uploads",
        "URL_NOT_ALLOWED" => "this URL is not allowed",
        "URL_ALREADY_DOWNLOADED" => "this URL has already been downloaded",
        "URL_DOWNLOAD_IN_PROGRESS" => "a download for this URL is already in progress",
        "DOWNLOAD_REQUEST_NOT_FOUND" => "download request not found",
        "DOWNLOAD_NOT_ACTIVE" => "download request is no longer active",
        "DOWNLOAD_CANCELLED" => "download cancelled by user",
        "WEAK_PASSPHRASE" => "passphrase is too weak or too long",
        "INVALID_FILE_TYPE" => "invalid or mismatched file type",
        "DOWNLOAD_FAILED" => "failed to download from the provided URL",
        _ => return None,
    })
}

fn gr(code: &str) -> Option<&'static str> {
    Some(match code {
        "INVALID_REQUEST" => "μη έγκυρη αίτηση",
        "UNAUTHORIZED" => "απαιτείται αυθεντικοποίηση",
        "TOKEN_EXPIRED" => "το token έχει λήξει ή είναι άκυρο",
        "SESSION_REVOKED" => "η συνεδρία έχει ανακληθεί",
        "FORBIDDEN" => "ανεπαρκή δικαιώματα",
        "INTERNAL_ERROR" => "παρουσιάστηκε μη αναμενόμενο σφάλμα",
        "FILE_NOT_FOUND" => "το αρχείο δεν βρέθηκε",
        "FOLDER_NOT_FOUND" => "ο φάκελος δεν βρέθηκε",
        "SHARE_NOT_FOUND" => "ο σύνδεσμος διαμοιρασμού δεν βρέθηκε",
        "SHARE_EXPIRED" => "ο σύνδεσμος διαμοιρασμού έχει λήξει",
        "QUOTA_NOT_FOUND" => "δεν βρέθηκε όριο χώρου για τον χρήστη",
        "QUOTA_EXCEEDED_UPLOAD" => "το ανέβασμα υπερβαίνει το όριο αποθήκευσης",
        "QUOTA_EXCEEDED_CHUNK" => "το ανέβασμα υπερβαίνει το όριο αποθήκευσης",
        "QUOTA_EXCEEDED_DOWNLOAD" => "η λήψη αποκλείεται λόγω ορίου",
        "UPLOAD_SESSION_NOT_FOUND" => "η συνεδρία ανεβάσματος έληξε ή λείπει",
        "INVALID_CHUNK_INDEX" => "μη έγκυρο ευρετήριο τμήματος",
        "CHUNK_TOO_LARGE" => "το τμήμα υπερβαίνει το μέγιστο επιτρεπόμενο μέγεθος %d bytes",
        "INCOMPLETE_UPLOAD" => "το ανέβασμα είναι ημιτελές – λείπουν τμήματα",
        "INTEGRITY_CHECK_FAILED" => "αποτυχία ελέγχου ακεραιότητας",
        "FILE_PROCESSING" => "το αρχείο υποβάλλεται σε επεξεργασία",
        "SEGMENT_NOT_FOUND" => "το τμήμα %d δεν βρέθηκε",
        "THUMBNAIL_NOT_FOUND" => "η μικρογραφία δεν είναι διαθέσιμη",
        "LOGIN_FAILED" => "λάθος email ή κωδικός",
        "INVALID_PASSWORD" => "ο τρέχων κωδικός είναι λάθος",
        "REGISTRATION_FAILED" => "η εγγραφή απέτυχε",
        "SESSION_ID_REQUIRED" => "απαιτείται το αναγνωριστικό συνεδρίας",
        "SESSION_NOT_OWNED" => "η συνεδρία δεν ανήκει σε εσάς",
        "FOLDER_NAME_REQUIRED" => "απαιτείται όνομα φακέλου",
        "INVALID_RESOURCE_TYPE" => "ο τύπος πόρου πρέπει να είναι 'file' ή 'folder'",
        "INVALID_PERMISSION" => "η άδεια πρέπει να είναι 'view' ή 'write'",
        "INVALID_SEGMENT_INDEX" => "το ευρετήριο τμήματος πρέπει να είναι μη αρνητικός ακέραιος",
        "FILE_DELETED" => "το αρχείο έχει διαγραφεί",
        "FILE_NOT_ON_DISK" => "τα δεδομένα του αρχείου δεν βρέθηκαν στο δίσκο",
        "FILE_NOT_STREAMABLE" => "το αρχείο δεν είναι διαθέσιμο για streaming",
        "SEGMENTS_VIDEO_ONLY" => "τα τμήματα είναι διαθέσιμα μόνο για video",
        "RESTORE_FILE_NOT_FOUND" => "το διαγραμμένο αρχείο δεν βρέθηκε",
        "SIZE_MISMATCH" => "αναντιστοιχία μεγέθους: αναμενόμενο %d, λήφθη %d",
        "TOTAL_SIZE_REQUIRED" => "απαιτούνται total_size και chunk_count",
        "TOO_MANY_REQUESTS" => "πολλές αιτήσεις, παρακαλώ περιμένετε",
        "NO_FILES" => "δεν βρέθηκαν αρχεία",
        "NO_FOLDERS" => "δεν βρέθηκαν φάκελοι",
        "NO_SHARED_FOLDERS" => "δεν βρέθηκαν κοινόχρηστοι φάκελοι",
        "NO_SESSIONS" => "δεν βρέθηκαν συνεδρίες",
        "NO_DOWNLOAD_REQUESTS" => "δεν βρέθηκαν αιτήματα λήψης από URL",
        "NO_NOTIFICATIONS" => "δεν βρέθηκαν ειδοποιήσεις",
        "NOTIFICATION_NOT_FOUND" => "η ειδοποίηση δεν βρέθηκε",
        "VAULT_NOT_FOUND" => "το θησαυροφυλάκιο κλειδιών δεν βρέθηκε",
        "VAULT_EXISTS" => "το θησαυροφυλάκιο κλειδιών υπάρχει ήδη",
        "NO_FILE_KEYS" => "δεν βρέθηκαν κλειδιά αρχείων στο θησαυροφυλάκιο",
        "FILE_KEY_NOT_FOUND" => "το κλειδί αρχείου στο θησαυροφυλάκιο δεν βρέθηκε",
        "BROWSER_ACCESS_DENIED" => "η πρόσβαση από browser δεν επιτρέπεται",
        "SESSION_NOT_APPROVED" => "αυτή η συνεδρία εκκρεμεί έγκριση",
        "SESSION_NOT_FOUND" => "η συνεδρία δεν βρέθηκε",
        "REGISTRATION_DISABLED" => "η δημόσια εγγραφή είναι απενεργοποιημένη",
        "TOO_MANY_PENDING_SESSIONS" => "πάρα πολλές συνεδρίες εκκρεμούν έγκριση",
        "TOO_MANY_UPLOADS" => "πάρα πολλά ανεβάσματα σε εξέλιξη",
        "URL_NOT_ALLOWED" => "αυτό το URL δεν επιτρέπεται",
        "URL_ALREADY_DOWNLOADED" => "αυτό το URL έχει ήδη κατέβει",
        "URL_DOWNLOAD_IN_PROGRESS" => "μια λήψη για αυτό το URL είναι ήδη σε εξέλιξη",
        "DOWNLOAD_REQUEST_NOT_FOUND" => "το αίτημα λήψης δεν βρέθηκε",
        "DOWNLOAD_NOT_ACTIVE" => "το αίτημα λήψης δεν είναι πλέον ενεργό",
        "DOWNLOAD_CANCELLED" => "η λήψη ακυρώθηκε από τον χρήστη",
        "WEAK_PASSPHRASE" => "η φράση πρόσβασης είναι πολύ αδύναμη ή πολύ μεγάλη",
        "INVALID_FILE_TYPE" => "μη έγκυρος ή ασυνεπής τύπος αρχείου",
        "DOWNLOAD_FAILED" => "αποτυχία λήψης από το παρεχόμενο URL",
        _ => return None,
    })
}
