package com.example.orders.common;

import com.example.orders.common.error.InvalidRequestException;
import com.example.orders.common.http.PageRequest;
import com.example.orders.common.http.PageResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaginationTest {

    @Test
    void calculaMetadadosDaPagina() {
        PageResponse<String> first = PageResponse.of(List.of("a", "b"), 0, 2, 5);
        assertEquals(3, first.totalPages());
        assertTrue(first.first());
        assertFalse(first.last());
        assertEquals(0, first.page());
        assertEquals(2, first.size());
        assertEquals(5, first.totalElements());

        PageResponse<String> last = PageResponse.of(List.of("e"), 2, 2, 5);
        assertFalse(last.first());
        assertTrue(last.last());

        PageResponse<String> empty = PageResponse.empty(0, 20);
        assertEquals(0, empty.totalPages());
        assertEquals(0, empty.totalElements());
        assertTrue(empty.first());
        assertTrue(empty.last());
        assertTrue(empty.content().isEmpty());
    }

    @Test
    void validaLimitesDePaginacao() {
        assertEquals(0, PageRequest.of(0, 100).offset());
        assertEquals(40, PageRequest.of(2, 20).offset());

        assertEquals("INVALID_PAGE", assertThrows(InvalidRequestException.class, () -> PageRequest.of(-1, 10)).getCode());
        assertEquals("INVALID_PAGE_SIZE", assertThrows(InvalidRequestException.class, () -> PageRequest.of(0, 0)).getCode());
        assertEquals("INVALID_PAGE_SIZE", assertThrows(InvalidRequestException.class, () -> PageRequest.of(0, 101)).getCode());
        assertEquals("INVALID_PAGE", assertThrows(InvalidRequestException.class, () -> PageRequest.of(Integer.MAX_VALUE, 100)).getCode());
    }
}
