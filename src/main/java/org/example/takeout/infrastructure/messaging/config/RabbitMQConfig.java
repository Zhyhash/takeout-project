package org.example.takeout.infrastructure.messaging.config;

import org.springframework.amqp.support.converter.JacksonJavaTypeMapper;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class RabbitMQConfig {

    @Bean
    public JacksonJsonMessageConverter rabbitMessageConverter(JsonMapper jsonMapper,
                                                              ObjectProvider<JacksonJavaTypeMapper> typeMapper) {
        JacksonJsonMessageConverter converter = new JacksonJsonMessageConverter(jsonMapper, new String[0]);
        typeMapper.ifAvailable(converter::setJavaTypeMapper);
        return converter;
    }

    @Bean
    public ThreadPoolTaskScheduler mqTaskScheduler() {
        ThreadPoolTaskScheduler scheduler =
                new ThreadPoolTaskScheduler();

        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("mq-scheduler-");

        return scheduler;
    }
}
