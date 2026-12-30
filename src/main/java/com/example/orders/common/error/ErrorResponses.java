package com.example.orders.common.error;

import com.example.orders.common.http.RequestIdFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.MDC;

import java.time.Instant;
import java.util.List;

/** Monta respostas de erro padronizadas (RFC 7807 simplificado). */
final class ErrorResponses {

    private ErrorResponses() {
    }

    static Response build(int status, String code, String message, UriInfo uriInfo, List<ValidationDetail> details) {
        Object mdcRequestId = MDC.get(RequestIdFilter.MDC_KEY);
        String requestId = mdcRequestId == null ? null : mdcRequestId.toString();
        String path = uriInfo != null ? uriInfo.getRequestUri().getPath() : null;
        ErrorResponse body = new ErrorResponse(
                Instant.now(),
                status,
                code,
                message,
                path,
                requestId,
                details == null || details.isEmpty() ? null : List.copyOf(details));
        return Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(body)
                .build();
    }
}
