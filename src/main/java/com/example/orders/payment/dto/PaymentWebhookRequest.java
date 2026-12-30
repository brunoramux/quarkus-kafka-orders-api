package com.example.orders.payment.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/**
 * Notificação do PSP (gateway). O status aceito é APPROVED ou DECLINED; a
 * autenticidade é verificada pela assinatura HMAC-SHA256 do corpo bruto.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PaymentWebhookRequest(UUID paymentId, String status, String gatewayTransactionId, String reason) {
}
