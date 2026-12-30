package com.example.orders.common.http;

import com.example.orders.common.error.InvalidRequestException;

/**
 * Paginação consistente em toda a API: páginas começam em 0 e o tamanho máximo é 100.
 */
public record PageRequest(int page, int size) {

    public static final int MAX_SIZE = 100;
    public static final int DEFAULT_SIZE = 20;

    public PageRequest {
        if (page < 0) {
            throw new InvalidRequestException("INVALID_PAGE", "O parâmetro 'page' deve ser maior ou igual a 0.");
        }
        if (size < 1 || size > MAX_SIZE) {
            throw new InvalidRequestException("INVALID_PAGE_SIZE",
                    "O parâmetro 'size' deve estar entre 1 e " + MAX_SIZE + ".");
        }
        if ((long) page * size > Integer.MAX_VALUE) {
            throw new InvalidRequestException("INVALID_PAGE",
                    "A combinação de 'page' e 'size' é grande demais.");
        }
    }

    public static PageRequest of(int page, int size) {
        return new PageRequest(page, size);
    }

    public long offset() {
        return (long) page * size;
    }
}
