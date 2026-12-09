package com.aireader.application.port;

public final class AccountException extends RuntimeException {
    private final int status;
    private final String code;

    public AccountException(int status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }
}
