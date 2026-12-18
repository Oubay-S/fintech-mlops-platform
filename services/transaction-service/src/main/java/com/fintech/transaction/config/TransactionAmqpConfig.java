package com.fintech.transaction.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnClass(TopicExchange.class)
public class TransactionAmqpConfig {

    @Value("${app.messaging.exchange:fintech.events}")
    private String exchangeName;

    @Value("${app.messaging.queues.transaction-events:transaction.events}")
    private String transactionQueueName;

    @Bean
    public TopicExchange fintechEventsExchange() {
        return new TopicExchange(exchangeName, true, false);
    }

    @Bean
    public Queue transactionEventsQueue() {
        return new Queue(transactionQueueName, true);
    }

    @Bean
    public Binding bindingAuthEvents(Queue transactionEventsQueue, TopicExchange fintechEventsExchange) {
        return BindingBuilder.bind(transactionEventsQueue)
                .to(fintechEventsExchange)
                .with("auth.#");
    }

    @Bean
    public Binding bindingCustomerEvents(Queue transactionEventsQueue, TopicExchange fintechEventsExchange) {
        return BindingBuilder.bind(transactionEventsQueue)
                .to(fintechEventsExchange)
                .with("customer.#");
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
