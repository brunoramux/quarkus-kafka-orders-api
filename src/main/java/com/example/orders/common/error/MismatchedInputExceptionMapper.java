package com.example.orders.common.error;

import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/**
 * O Quarkus REST registra um mapper próprio para {@code MismatchedInputException}
 * que, em dev/test, devolve um JSON com detalhes internos do Jackson (fora do
 * envelope da API). Este mapper tem precedência e normaliza o erro para o
 * mesmo formato dos demais (ex.: UUID inválido em {@code productId}).
 */
@Provider
@Priority(Priorities.USER)
public class MismatchedInputExceptionMapper implements ExceptionMapper<MismatchedInputException> {

    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(MismatchedInputException exception) {
        return ErrorResponses.build(400, "MALFORMED_REQUEST",
                "Requisição inválida: verifique o JSON e os parâmetros enviados.", uriInfo, null);
    }
}
