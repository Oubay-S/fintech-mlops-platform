package com.fintech.audit.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnClass(TopicExchange.class)
public class AuditAmqpConfig {

    @Value("${app.messaging.exchange:fintech.events}")
    private String exchangeName;

    @Value("${app.messaging.queues.audit-events:audit.events}")
    private String auditQueueName;

    @Value("${app.messaging.dlx:fintech.events.dlx}")
    private String deadLetterExchangeName;

    @Value("${app.messaging.queues.audit-events-dlq:audit.events.dlq}")
    private String auditDlqName;

    @Value("${app.messaging.dlq-routing-key:audit.events.dead}")
    private String deadLetterRoutingKey;

    @Bean
    public TopicExchange fintechEventsExchange() {
        return new TopicExchange(exchangeName, true, false);
    }

    @Bean
    public DirectExchange fintechDeadLetterExchange() {
        return new DirectExchange(deadLetterExchangeName, true, false);
    }

    @Bean
    public Queue auditEventsDeadLetterQueue() {
        return QueueBuilder.durable(auditDlqName).build();
    }

    @Bean
    public Binding bindingAuditEventsDlq(Queue auditEventsDeadLetterQueue,
                                         DirectExchange fintechDeadLetterExchange) {
        return BindingBuilder.bind(auditEventsDeadLetterQueue)
                .to(fintechDeadLetterExchange)
                .with(deadLetterRoutingKey);
    }

    @Bean
    public Queue auditEventsQueue() {
        return QueueBuilder.durable(auditQueueName)
                .withArgument("x-dead-letter-exchange", deadLetterExchangeName)
                .withArgument("x-dead-letter-routing-key", deadLetterRoutingKey)
                .build();
    }

    @Bean
    public Binding bindingAllPlatformEvents(Queue auditEventsQueue, TopicExchange fintechEventsExchange) {
        return BindingBuilder.bind(auditEventsQueue)
                .to(fintechEventsExchange)
                .with("#");
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
