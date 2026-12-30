package com.example.orders.order;

import com.example.orders.order.dto.OrderHistoryResponse;
import com.example.orders.order.dto.OrderItemResponse;
import com.example.orders.order.dto.OrderResponse;
import com.example.orders.order.dto.OrderSummaryResponse;
import com.example.orders.order.event.OrderCreatedEvent;
import com.example.orders.order.event.OrderCreatedItem;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderMapper {

    private OrderMapper() {
    }

    public static OrderResponse toResponse(Order order) {
        List<OrderItemResponse> items = order.getItems().stream()
                .map(item -> new OrderItemResponse(item.getProductId(), item.getUnitPrice(), item.getQuantity(), item.getLineTotal()))
                .toList();
        return new OrderResponse(
                order.getId(),
                order.getCustomerId(),
                order.getStatus(),
                order.getRegion(),
                order.getTotalAmount(),
                order.getRejectionReason(),
                order.getCreatedAt(),
                order.getUpdatedAt(),
                order.getConfirmedAt(),
                items);
    }

    public static OrderSummaryResponse toSummary(Order order) {
        return new OrderSummaryResponse(
                order.getId(),
                order.getCustomerId(),
                order.getStatus(),
                order.getRegion(),
                order.getTotalAmount(),
                order.getRejectionReason(),
                order.getCreatedAt(),
                order.getUpdatedAt(),
                order.getConfirmedAt());
    }

    public static OrderHistoryResponse toHistory(OrderStatusHistory history) {
        return new OrderHistoryResponse(history.getFromStatus(), history.getToStatus(),
                history.getReason(), history.getChangedBy(), history.getChangedAt());
    }

    public static OrderCreatedEvent toCreatedEvent(UUID eventId, Order order, Instant occurredAt) {
        List<OrderCreatedItem> items = order.getItems().stream()
                .map(item -> new OrderCreatedItem(item.getProductId(), item.getQuantity(), item.getUnitPrice()))
                .toList();
        return new OrderCreatedEvent(
                eventId,
                order.getId(),
                order.getRegion(),
                order.getTotalAmount(),
                items,
                occurredAt);
    }
}
