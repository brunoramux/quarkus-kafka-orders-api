package com.example.orders.auth;

import com.example.orders.common.error.ApiException;

/** 403: conta desativada. */
public class AccountDisabledException extends ApiException {

    public AccountDisabledException() {
        super(403, "ACCOUNT_DISABLED", "Esta conta está desativada.");
    }
}
