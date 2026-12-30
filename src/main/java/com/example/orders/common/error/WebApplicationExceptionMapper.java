package com.example.orders.common.error;

import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

/**
 * Normaliza erros HTTP gerados pela camada REST (JSON malformado, rota
 * inexistente, método não permitido, tipo de mídia não suportado etc.).
 */
@Provider
@Priority(Priorities.USER + 200)
public class WebApplicationExceptionMapper implements ExceptionMapper<WebApplicationException> {

    private static final Logger LOG = Logger.getLogger(WebApplicationExceptionMapper.class);

    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(WebApplicationException exception) {
        int status = exception.getResponse() != null ? exception.getResponse().getStatus() : 500;
        String code;
        String message;
        switch (status) {
            case 400 -> {
                code = "MALFORMED_REQUEST";
                message = "Requisição inválida: verifique o JSON e os parâmetros enviados.";
            }
            case 404 -> {
                code = "NOT_FOUND";
                message = "Recurso não encontrado.";
            }
            case 405 -> {
                code = "METHOD_NOT_ALLOWED";
                message = "Método HTTP não permitido para este recurso.";
            }
            case 415 -> {
                code = "UNSUPPORTED_MEDIA_TYPE";
                message = "Tipo de conteúdo não suportado. Envie application/json.";
            }
            default -> {
                code = "HTTP_ERROR";
                message = "Não foi possível processar a requisição.";
                if (status >= 500) {
                    LOG.errorf(exception, "Erro HTTP %d ao processar requisição", status);
                }
            }
        }
        return ErrorResponses.build(status, code, message, uriInfo, null);
    }
}
