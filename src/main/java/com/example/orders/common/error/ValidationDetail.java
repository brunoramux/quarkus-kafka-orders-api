package com.example.orders.common.error;

/** Detalhe de um erro de validação de entrada. */
public record ValidationDetail(String field, String message) {
}
