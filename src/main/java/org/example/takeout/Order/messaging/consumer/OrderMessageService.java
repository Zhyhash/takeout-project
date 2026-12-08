package org.example.takeout.Order.messaging.consumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderMessageService {

    public void processOrder(OrderMessage message) {
        log.info("处理订单: {}", message.getOrderId());
    }
}
