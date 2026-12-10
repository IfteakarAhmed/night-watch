package com.nightwatch.validate;

/** A rejected event: HTTP status + error code. No stack trace (it is control flow). */
public final class ValidationException extends RuntimeException {
    private final int status;
    private final String code;

    public ValidationException(int status, String code) {
        super(code, null, false, false);
        this.status = status;
        this.code = code;
    }

    public static ValidationException bad(String code) {
        return new ValidationException(400, code);
    }

    public int status() { return status; }

    public String code() { return code; }
}
