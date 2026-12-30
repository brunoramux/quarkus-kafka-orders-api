package com.example.orders.reporting;

import com.example.orders.common.error.InvalidRequestException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RevenueGranularityTest {

    @Test
    void aceitaDayEMonthIgnorandoCaixaEEspacos() {
        assertEquals(RevenueGranularity.DAY, RevenueGranularity.parse(null));
        assertEquals(RevenueGranularity.DAY, RevenueGranularity.parse("  "));
        assertEquals(RevenueGranularity.DAY, RevenueGranularity.parse("DAY"));
        assertEquals(RevenueGranularity.MONTH, RevenueGranularity.parse(" month "));
        assertEquals("day", RevenueGranularity.DAY.sqlValue());
        assertEquals("month", RevenueGranularity.MONTH.sqlValue());
    }

    @Test
    void rejeitaGranularidadeInvalida() {
        InvalidRequestException error = assertThrows(InvalidRequestException.class,
                () -> RevenueGranularity.parse("week"));
        assertEquals("INVALID_PARAMETER", error.getCode());
    }
}
