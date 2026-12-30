package com.example.orders.common.error;

import com.example.orders.common.http.RequestIdFilter;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;
import org.jboss.logging.MDC;

/**
 * Último recurso: registra o erro com o requestId e devolve 500 sem vazar
 * detalhes internos (stack trace, SQL, nomes de tabelas etc.).
 */
@Provider
@Priority(Priorities.USER + 1000)
public class GenericExceptionMapper implements ExceptionMapper<Throwable> {

    private static final Logger LOG = Logger.getLogger(GenericExceptionMapper.class);

    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(Throwable exception) {
        LOG.errorf(exception, "Erro inesperado [requestId=%s]", MDC.get(RequestIdFilter.MDC_KEY));
        return ErrorResponses.build(500, "INTERNAL_ERROR", "Erro interno inesperado.", uriInfo, null);
    }
}
