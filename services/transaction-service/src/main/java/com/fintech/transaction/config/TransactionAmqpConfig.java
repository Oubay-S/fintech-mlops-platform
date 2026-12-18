package com.fintech.transaction.config;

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
public class TransactionAmqpConfig {

    @Value("${app.messaging.exchange:fintech.events}")
    private String exchangeName;

    @Value("${app.messaging.queues.transaction-events:transaction.events}")
    private String transactionQueueName;

    @Value("${app.messaging.dlx:fintech.events.dlx}")
    private String deadLetterExchangeName;

    @Value("${app.messaging.queues.transaction-events-dlq:transaction.events.dlq}")
    private String transactionDlqName;

    @Value("${app.messaging.dlq-routing-key:transaction.events.dead}")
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
    public Queue transactionEventsDeadLetterQueue() {
        return QueueBuilder.durable(transactionDlqName).build();
    }

    @Bean
    public Binding bindingTransactionEventsDlq(Queue transactionEventsDeadLetterQueue,
                                               DirectExchange fintechDeadLetterExchange) {
        return BindingBuilder.bind(transactionEventsDeadLetterQueue)
                .to(fintechDeadLetterExchange)
                .with(deadLetterRoutingKey);
    }

    @Bean
    public Queue transactionEventsQueue() {
        return QueueBuilder.durable(transactionQueueName)
                .withArgument("x-dead-letter-exchange", deadLetterExchangeName)
                .withArgument("x-dead-letter-routing-key", deadLetterRoutingKey)
                .build();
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
