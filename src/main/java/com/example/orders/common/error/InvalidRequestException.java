package com.example.orders.common.error;

/** 400 Bad Request para entradas semanticamente inválidas. */
public class InvalidRequestException extends ApiException {

    public InvalidRequestException(String code, String message) {
        super(400, code, message);
    }
}
