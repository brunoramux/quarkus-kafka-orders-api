package com.example.orders.common.error;

/** 422 Unprocessable Entity para regras de negócio que impedem o processamento. */
public class UnprocessableEntityException extends ApiException {

    public UnprocessableEntityException(String code, String message) {
        super(422, code, message);
    }
}
