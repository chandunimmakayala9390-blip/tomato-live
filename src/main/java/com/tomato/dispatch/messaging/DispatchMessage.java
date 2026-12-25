package com.tomato.dispatch.messaging;

public record DispatchMessage(Long orderId, int attempt) {
}
