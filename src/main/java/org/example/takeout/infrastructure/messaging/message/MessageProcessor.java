package org.example.takeout.infrastructure.messaging.message;

@FunctionalInterface
public interface MessageProcessor<T> {
    void process(T message) throws Exception;
}