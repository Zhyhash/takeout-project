package org.example.takeout.infrastructure.messaging.queue;

import lombok.Data;

@Data
public class MqQueue {
    Long id;
    String queueName;
}
