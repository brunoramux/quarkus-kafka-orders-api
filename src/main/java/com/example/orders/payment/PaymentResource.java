package com.example.orders.payment;

import com.example.orders.common.error.ApiException;
import com.example.orders.common.error.InvalidRequestException;
import com.example.orders.payment.dto.PaymentResponse;
import com.example.orders.payment.dto.PaymentWebhookRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.Locale;
import java.util.UUID;

@Path("/api/payments")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Pagamentos", description = "Webhook assinado do gateway e consulta de cobrança")
public class PaymentResource {

    private final PaymentService paymentService;
    private final ObjectMapper objectMapper;
    private final String webhookSecret;

    @Inject
    public PaymentResource(PaymentService paymentService, ObjectMapper objectMapper,
                           @ConfigProperty(name = "app.payment.webhook-secret") String webhookSecret) {
        this.paymentService = paymentService;
        this.objectMapper = objectMapper;
        this.webhookSecret = webhookSecret;
    }

    @POST
    @Path("/webhook")
    @Operation(summary = "Webhook do gateway (autenticado por HMAC-SHA256 no header X-Signature)")
    public PaymentResponse webhook(String rawBody, @HeaderParam("X-Signature") String signature) {
        if (!WebhookSignatures.isValid(webhookSecret, rawBody, signature)) {
            throw new ApiException(401, "INVALID_SIGNATURE", "Assinatura do webhook inválida.");
        }
        PaymentWebhookRequest request;
        try {
            request = objectMapper.readValue(rawBody, PaymentWebhookRequest.class);
        } catch (JsonProcessingException e) {
            throw new InvalidRequestException("MALFORMED_REQUEST", "Corpo do webhook inválido.");
        }
        if (request.paymentId() == null || request.status() == null) {
            throw new InvalidRequestException("VALIDATION_ERROR", "paymentId e status são obrigatórios.");
        }
        String status = request.status().trim().toUpperCase(Locale.ROOT);
        if (!status.equals("APPROVED") && !status.equals("DECLINED")) {
            throw new InvalidRequestException("INVALID_PARAMETER", "status deve ser APPROVED ou DECLINED.");
        }
        return paymentService.applyWebhookResult(request.paymentId(), status.equals("APPROVED"),
                request.gatewayTransactionId(), request.reason());
    }
}
