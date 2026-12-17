package org.example.takeout.Order.messaging.consumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.Merchant.Service.MerchantSseService;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderMessageService {


    private final MerchantSseService merchantSseService;

    public void notifyMerchantNewOrder(OrderPaidMessage message) {
        if (message.getMerchantId() == null) {
            throw new NonRetryableException("支付成功消息缺少商家ID");
        }
        merchantSseService.notifyNewOrder(message.getMerchantId());
    }
}
