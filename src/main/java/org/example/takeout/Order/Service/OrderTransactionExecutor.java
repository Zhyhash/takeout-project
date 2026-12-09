package org.example.takeout.Order.Service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.example.takeout.Cart.Service.CartCommandService;
import org.example.takeout.Common.Exception.BusinessException;
import org.example.takeout.Common.Result.ResultCodeEnum;
import org.example.takeout.Order.DTO.CreateOrderDTO;
import org.example.takeout.Order.Domain.OrderDataContext;
import org.example.takeout.Order.Entity.Order;
import org.example.takeout.Order.Entity.OrderItem;
import org.example.takeout.Order.Enums.OrderStatusEnum;
import org.example.takeout.Order.Mapper.OrderConvertor;
import org.example.takeout.Order.Mapper.OrderMapper;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.Order.messaging.producer.OrderEventProducer;
import org.jspecify.annotations.NonNull;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 订单创建事务服务。
 * 负责在同一事务内幂等创建订单、消费购物车、扣减库存并保存明细和建单事件。
 */
@Service
@RequiredArgsConstructor
public class OrderTransactionExecutor {
    private final OrderItemService orderItemService;
    private final OrderConvertor orderConvertor;
    private final OrderMapper orderMapper;
    private final CartCommandService cartCommandService;
    private final OrderEventProducer orderEventProducer;

    @Transactional(rollbackFor = Exception.class)
    public Order executeOrderCreation(OrderDataContext orderDataContext, CreateOrderDTO createOrderDTO,
                                      Long userId, String requestHash) {
        Order order;
        try {
            order = new Order();

            BigDecimal originalAmount = orderDataContext.getTotalAmount();
            BigDecimal deliveryFee = orderDataContext.getDeliveryFee();
            BigDecimal discountAmount = BigDecimal.ZERO;


            order.setUserId(userId);
            order.setRequestId(createOrderDTO.getRequestId());
            order.setOrderNo(createOrderNo());
            order.setMerchantId(orderDataContext.getMerchantId());
            order.setMerchantName(orderDataContext.getMerchantName());
            order.setTotalAmount(originalAmount.add(deliveryFee).subtract(discountAmount));
            order.setOriginalAmount(originalAmount);
            order.setDeliveryFee(deliveryFee);
            order.setDiscountAmount(discountAmount); // NOTE: 留作后续扩展

            orderConvertor.toOrder(createOrderDTO, order);
            order.setStatus(OrderStatusEnum.WAIT_PAY.getCode());

            order.setRequestHash(requestHash);

            LocalDateTime createTime = LocalDateTime.now();
            order.setCreateTime(createTime);
            order.setTimeoutCancelAvailableAt(createTime.plusMinutes(30));


            orderMapper.insert(order);
        } catch (DuplicateKeyException e) {
            Order commitOrder = orderMapper.selectOne(
                    Wrappers.<Order>lambdaQuery().
                            eq(Order::getUserId, userId).
                            eq(Order::getRequestId, createOrderDTO.getRequestId()));
            if (commitOrder != null) {
                if (!Objects.equals(commitOrder.getRequestHash(), requestHash)) {
                    throw new BusinessException(
                            ResultCodeEnum.PARAM_ERROR,
                            "同一 requestId 不能携带不同下单参数，请使用新的 requestId"
                    );
                }
                return commitOrder;
            }
            throw e;
        }

        cartCommandService.consumeCheckedOutItems(
                userId,
                orderDataContext.getAvailableItems()
        );

        Map<Long, Integer> stockVersions = orderItemService.decreaseStocksOrderedByProductId(
                orderDataContext.getAvailableItems());
        List<OrderItem> orderItems = orderItemService.buildOrderItems(order,
                orderDataContext.getAvailableItems(), orderDataContext.getProductMap(), stockVersions);
        orderItemService.saveBatch(orderItems);

        OrderMessage event = new OrderMessage("order.created:" + order.getId(), order.getId(), order.getCreateTime());
        event.setUserId(order.getUserId());
        orderEventProducer.enqueueOrderCreated(event);
        return order;
    }
    private @NonNull String createOrderNo() {
        return UUID.randomUUID()
                .toString()
                .replace("-", "");
    }
}
