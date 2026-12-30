package com.example.orders.auth;

import com.example.orders.common.error.ApiException;

/** 403: credenciais corretas, mas o e-mail ainda não foi verificado. */
public class EmailNotVerifiedException extends ApiException {

    public EmailNotVerifiedException() {
        super(403, "EMAIL_NOT_VERIFIED", "Verifique seu e-mail antes de fazer login.");
    }
}
