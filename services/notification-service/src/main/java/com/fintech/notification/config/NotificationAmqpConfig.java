package com.fintech.notification.config;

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
public class NotificationAmqpConfig {

    @Value("${app.messaging.exchange:fintech.events}")
    private String exchangeName;

    @Value("${app.messaging.queues.notification-events:notification.events}")
    private String notificationQueueName;

    @Value("${app.messaging.dlx:fintech.events.dlx}")
    private String deadLetterExchangeName;

    @Value("${app.messaging.queues.notification-events-dlq:notification.events.dlq}")
    private String notificationDlqName;

    @Value("${app.messaging.dlq-routing-key:notification.events.dead}")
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
    public Queue notificationEventsDeadLetterQueue() {
        return QueueBuilder.durable(notificationDlqName).build();
    }

    @Bean
    public Binding bindingNotificationEventsDlq(Queue notificationEventsDeadLetterQueue,
                                                DirectExchange fintechDeadLetterExchange) {
        return BindingBuilder.bind(notificationEventsDeadLetterQueue)
                .to(fintechDeadLetterExchange)
                .with(deadLetterRoutingKey);
    }

    @Bean
    public Queue notificationEventsQueue() {
        return QueueBuilder.durable(notificationQueueName)
                .withArgument("x-dead-letter-exchange", deadLetterExchangeName)
                .withArgument("x-dead-letter-routing-key", deadLetterRoutingKey)
                .build();
    }

    @Bean
    public Binding bindingAuthUserRegistered(Queue notificationEventsQueue, TopicExchange fintechEventsExchange) {
        return BindingBuilder.bind(notificationEventsQueue)
                .to(fintechEventsExchange)
                .with("auth.user.registered");
    }

    @Bean
    public Binding bindingCustomerAccountEvents(Queue notificationEventsQueue, TopicExchange fintechEventsExchange) {
        return BindingBuilder.bind(notificationEventsQueue)
                .to(fintechEventsExchange)
                .with("customer.account.#");
    }

    @Bean
    public Binding bindingTransactionEvents(Queue notificationEventsQueue, TopicExchange fintechEventsExchange) {
        return BindingBuilder.bind(notificationEventsQueue)
                .to(fintechEventsExchange)
                .with("transaction.#");
    }

    @Bean
    public Binding bindingRiskCaseEvents(Queue notificationEventsQueue, TopicExchange fintechEventsExchange) {
        return BindingBuilder.bind(notificationEventsQueue)
                .to(fintechEventsExchange)
                .with("risk.case.#");
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
