package com.example.orders.common.error;

/**
 * Exceção base para erros de negócio/HTTP conhecidos. O status e o código
 * são traduzidos para a resposta padronizada pelo {@link ApiExceptionMapper}.
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
