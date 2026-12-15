package org.example.takeout.infrastructure.messaging.deadletter;

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springdoc.core.providers.ObjectMapperProvider;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class DeadLetterCollector {


    private final ObjectMapper objectMapper;



    public DeadLetterRecord collect(Message message) {
        return buildRecord(message);
    }

    private DeadLetterRecord buildRecord(Message message) {
        MessageProperties properties = message.getMessageProperties();
        Map<String, @Nullable Object> headers = properties.getHeaders();
        String sourceQueue =
                (String) headers.get("x-first-death-queue");

        String exchange =
                (String) headers.get("x-first-death-exchange");

        List<Map<String, ?>> xDeath =
                properties.getXDeathHeader();

        if (xDeath == null || xDeath.isEmpty()) {
            throw new IllegalStateException(
                    "DLQ 消息缺少 x-death 元数据"
            );
        }

        DeadLetterRecord record = new DeadLetterRecord();

        record.setMessageId(properties.getMessageId());
        if (headers.get(DeadLetterRecordService.REPLAY_ATTEMPT_HEADER) instanceof Integer attempt && attempt > 0) {
            record.setRetryCount(attempt);
        }

        record.setPayload(message.getBody());

        // 提取原始来源及 Broker 元数据
        record.setSourceQueue(sourceQueue);
        record.setExchange(exchange);
        record.setRoutingKey(extractOriginalRoutingKey(properties));

        //保存全部brokerMetadata数据
        record.setBrokerMetadata(
                objectMapper.writeValueAsString(properties.getHeaders())
        );
        return record;
    }

    private String extractOriginalRoutingKey(
            MessageProperties properties) {

        Map<String, Object> headers = properties.getHeaders();

        String firstQueue = (String) headers.get("x-first-death-queue");
        String firstExchange = (String) headers.get("x-first-death-exchange");
        String firstReason = (String) headers.get("x-first-death-reason");

        if (firstQueue == null || firstExchange == null || firstReason == null) {
            throw new IllegalStateException("");
        }

        List<Map<String, ?>> xDeath = properties.getXDeathHeader();

        if (xDeath == null || xDeath.isEmpty()) {
            throw new IllegalStateException("缺少 x-death 元数据");
        }

        for (Map<String, ?> death : xDeath) {

            //这条业务消息最初所属的业务消费队列，也是后续恢复时默认重新投递的目标队列。
            //于是我们需要定位第一次的位置
            if (!Objects.equals(firstQueue, death.get("queue"))
                    || !Objects.equals(firstExchange, death.get("exchange"))
                    || !Objects.equals(firstReason, death.get("reason"))) {
                continue;
            }

            Object routingKeys = death.get("routing-keys");

            if (!(routingKeys instanceof List<?> keys)
                    || keys.size() != 1
                    || !(keys.get(0) instanceof String routingKey)) {
                throw new IllegalStateException(
                        "原始 Routing Key 缺失或不符合当前单路由设计"
                );
            }

            return routingKey;
        }

        throw new IllegalStateException("找不到原始死信事件");
    }

}
