package com.example.orders.auth;

import com.example.orders.common.error.ApiException;

/** 423 Locked: conta temporariamente bloqueada após tentativas de login inválidas. */
public class AccountLockedException extends ApiException {

    public AccountLockedException(String message) {
        super(423, "ACCOUNT_LOCKED", message);
    }
}
