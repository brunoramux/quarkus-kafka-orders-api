package com.example.orders.common.error;

/** 409 Conflict para conflitos com o estado atual do recurso. */
public class ConflictException extends ApiException {

    public ConflictException(String code, String message) {
        super(409, code, message);
    }
}
