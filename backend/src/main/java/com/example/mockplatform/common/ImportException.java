package com.example.mockplatform.common;

import com.example.mockplatform.dto.ImportError;
import org.springframework.http.HttpStatus;

import java.util.List;

/**
 * Structured import failure. The handler returns the HTTP status, a machine-readable code and
 * every validation problem so the wizard can show per-file/per-rule/per-field errors.
 */
public class ImportException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final List<ImportError> errors;

    public ImportException(HttpStatus status, String code, String message, List<ImportError> errors) {
        super(message);
        this.status = status;
        this.code = code;
        this.errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public static ImportException validation(String message, List<ImportError> errors) {
        return new ImportException(HttpStatus.BAD_REQUEST, "IMPORT_VALIDATION_FAILED", message, errors);
    }

    public static ImportException unsupportedSchema(String message) {
        return new ImportException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_SCHEMA_VERSION", message,
                List.of(new ImportError("schemaVersion", null, "schemaVersion", message)));
    }

    public static ImportException tooLarge(long size) {
        return new ImportException(HttpStatus.PAYLOAD_TOO_LARGE, "IMPORT_FILE_TOO_LARGE",
                "Import file is " + size + " bytes; the limit is 20MB", List.of());
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public List<ImportError> getErrors() {
        return errors;
    }
}
