package com.example.orders.common.error;

/** 429 Too Many Requests para limites de taxa (login, recuperação de senha etc.). */
public class TooManyRequestsException extends ApiException {

    public TooManyRequestsException(String code, String message) {
        super(429, code, message);
    }
}
