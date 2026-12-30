package com.example.orders.common.error;

/** 404 Not Found para recursos inexistentes. */
public class NotFoundException extends ApiException {

    public NotFoundException(String code, String message) {
        super(404, code, message);
    }
}
