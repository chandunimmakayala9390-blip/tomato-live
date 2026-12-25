package com.tomato.dispatch.messaging;

import com.tomato.config.RabbitConfig;
import com.tomato.dispatch.service.DispatchService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class DispatchConsumer {

    private static final Logger log = LoggerFactory.getLogger(DispatchConsumer.class);

    private final DispatchService dispatchService;

    public DispatchConsumer(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @RabbitListener(queues = RabbitConfig.DISPATCH_QUEUE)
    public void handleDispatch(DispatchMessage message) {
        if (message == null || message.orderId() == null) {
            log.warn("Received invalid dispatch message: {}", message);
            return;
        }
        log.debug("Processing dispatch job: orderId={}, attempt={}", message.orderId(), message.attempt());
        dispatchService.dispatchOrder(message.orderId(), message.attempt());
    }
}
