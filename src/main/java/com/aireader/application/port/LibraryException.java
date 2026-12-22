package com.aireader.application.port;

public final class LibraryException extends RuntimeException {
    private final int status;
    private final String code;
    private final Object current;
    public LibraryException(int status, String code) { this(status, code, null); }
    public LibraryException(int status, String code, Object current) {
        super(code); this.status = status; this.code = code; this.current = current;
    }
    public int status() { return status; }
    public String code() { return code; }
    public Object current() { return current; }
}
