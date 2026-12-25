package com.tomato.support.dto;

import java.util.List;
import java.util.Map;

public record SupportAskResponse(
        String answer,
        Long orderId,
        String delayReason,
        List<String> toolsCalled,
        Map<String, Object> facts) {
}
