package com.tomato.dispatch.messaging;

import com.tomato.config.RabbitConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class DispatchProducer {

    private static final Logger log = LoggerFactory.getLogger(DispatchProducer.class);

    private final RabbitTemplate rabbitTemplate;

    public DispatchProducer(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    public void enqueueDispatch(Long orderId, int attempt) {
        DispatchMessage message = new DispatchMessage(orderId, attempt);
        rabbitTemplate.convertAndSend(
                RabbitConfig.DISPATCH_EXCHANGE,
                RabbitConfig.DISPATCH_ROUTING_KEY,
                message);
        log.debug("Enqueued dispatch job for orderId={}, attempt={}", orderId, attempt);
    }

    public void scheduleRetry(Long orderId, int nextAttempt) {
        DispatchMessage message = new DispatchMessage(orderId, nextAttempt);
        rabbitTemplate.convertAndSend(
                RabbitConfig.DISPATCH_EXCHANGE,
                RabbitConfig.DISPATCH_RETRY_ROUTING_KEY,
                message);
        log.debug("Scheduled dispatch retry for orderId={}, nextAttempt={}", orderId, nextAttempt);
    }
}
