package com.example.orders.order.dto;

import java.util.List;

/** Página por cursor (keyset) da listagem de pedidos. */
public record OrderFeedResponse(List<OrderSummaryResponse> content, String nextCursor, boolean hasNext) {
}
