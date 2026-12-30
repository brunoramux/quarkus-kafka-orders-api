package com.example.orders.auth;

import com.example.orders.common.error.ApiException;

/** 401 com mensagem genérica: não revela se o e-mail existe ou se só a senha está errada. */
public class InvalidCredentialsException extends ApiException {

    public InvalidCredentialsException() {
        super(401, "INVALID_CREDENTIALS", "E-mail ou senha inválidos.");
    }
}
