package com.example.orders.common.error;

import jakarta.annotation.Priority;
import jakarta.validation.ElementKind;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.util.Comparator;
import java.util.List;

/** Converte falhas de Bean Validation em 400 com a lista de campos inválidos. */
@Provider
@Priority(Priorities.USER + 100)
public class ConstraintViolationExceptionMapper implements ExceptionMapper<ConstraintViolationException> {

    @Context
    UriInfo uriInfo;

    @Override
    public Response toResponse(ConstraintViolationException exception) {
        List<ValidationDetail> details = exception.getConstraintViolations().stream()
                .map(violation -> new ValidationDetail(fieldOf(violation), violation.getMessage()))
                .sorted(Comparator.comparing(ValidationDetail::field).thenComparing(ValidationDetail::message))
                .toList();
        return ErrorResponses.build(400, "VALIDATION_ERROR", "Um ou mais campos são inválidos.", uriInfo, details);
    }

    /**
     * Monta um caminho legível como {@code items[0].quantity}, incluindo
     * índices de listas/mapas e ignorando os nós de método/construção.
     */
    private static String fieldOf(ConstraintViolation<?> violation) {
        StringBuilder path = new StringBuilder();
        for (Path.Node node : violation.getPropertyPath()) {
            if (node.getKind() == ElementKind.METHOD
                    || node.getKind() == ElementKind.CONSTRUCTOR
                    || node.getKind() == ElementKind.PARAMETER) {
                continue;
            }
            // Na API do Bean Validation, o índice/key pertencem ao elemento
            // container anterior: items -> quantity[0] vira items[0].quantity.
            if (node.getIndex() != null) {
                path.append('[').append(node.getIndex()).append(']');
            }
            if (node.getKey() != null) {
                path.append('[').append(node.getKey()).append(']');
            }
            if (node.getName() != null && !node.getName().isBlank()) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(node.getName());
            }
        }
        return path.isEmpty() ? violation.getPropertyPath().toString() : path.toString();
    }
}
