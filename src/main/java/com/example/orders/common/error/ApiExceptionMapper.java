package com.example.orders.common.error;

import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** Traduz exceções de negócio ({@link ApiException}) para o envelope padrão de erro. */
@Provider
@Priority(Priorities.USER)
public class ApiExceptionMapper implements ExceptionMapper<ApiException> {

    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(ApiException exception) {
        return ErrorResponses.build(exception.getStatus(), exception.getCode(), exception.getMessage(), uriInfo, null);
    }
}
