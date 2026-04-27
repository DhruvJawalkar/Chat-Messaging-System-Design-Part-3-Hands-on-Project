package com.chatapp.chatservice.config;

import org.springframework.amqp.core.*;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares the complete, static RabbitMQ topology on Chat Service startup.
 *
 * Topology rules are non-negotiable — see CLAUDE.md for the authoritative spec.
 * Dynamic per-session queues (dm.{userId}, room.{roomId}.{userId}) are declared
 * by SessionQueueManager at connection time, not here.
 */
@Configuration
public class RabbitMqTopologyConfig {

    // -------------------------------------------------------------------------
    // Exchanges
    // -------------------------------------------------------------------------

    /** Routes direct messages: routing key = dm.{userId} */
    @Bean
    public DirectExchange chatDirectExchange() {
        return new DirectExchange("chat.direct", true, false);
    }

    /** Routes room messages (chat.room.#) and presence events (chat.presence.#) */
    @Bean
    public TopicExchange chatTopicExchange() {
        return new TopicExchange("chat.topic", true, false);
    }

    /** Dead Letter Exchange — receives nacked messages from chat.history */
    @Bean
    public DirectExchange dlxChatExchange() {
        return new DirectExchange("dlx.chat", true, false);
    }

    // -------------------------------------------------------------------------
    // Queues
    // -------------------------------------------------------------------------

    /**
     * Quorum queue — at-least-once delivery for message persistence.
     * - x-queue-type: quorum        (set by .quorum())
     * - x-dead-letter-exchange      → dlx.chat
     * - x-dead-letter-routing-key   → chat.history
     * - x-message-ttl               → 7 days
     */
    @Bean
    public Queue chatHistoryQueue() {
        return QueueBuilder.durable("chat.history")
                .quorum()
                .withArgument("x-dead-letter-exchange", "dlx.chat")
                .withArgument("x-dead-letter-routing-key", "chat.history")
                .withArgument("x-message-ttl", 604_800_000)
                .build();
    }

    /**
     * Classic, non-durable — at-most-once for presence/typing signals.
     * Loss is acceptable; stale state resolves on the next event.
     */
    @Bean
    public Queue chatPresenceQueue() {
        return QueueBuilder.nonDurable("chat.presence").build();
    }

    /**
     * Durable dead-letter queue — permanently parks failed messages.
     * DLQ Monitor acks every arrival after logging (never requeues).
     */
    @Bean
    public Queue chatDeadLetterQueue() {
        return QueueBuilder.durable("chat.dead-letter").build();
    }

    // -------------------------------------------------------------------------
    // Bindings
    // -------------------------------------------------------------------------

    /** Every room message (chat.room.*) feeds the history queue */
    @Bean
    public Binding historyBinding() {
        return BindingBuilder.bind(chatHistoryQueue())
                .to(chatTopicExchange())
                .with("chat.room.#");
    }

    /** Typing and presence events (chat.presence.*) feed the presence queue */
    @Bean
    public Binding presenceBinding() {
        return BindingBuilder.bind(chatPresenceQueue())
                .to(chatTopicExchange())
                .with("chat.presence.#");
    }

    /** DLX routes nacked history messages to the dead-letter queue */
    @Bean
    public Binding deadLetterBinding() {
        return BindingBuilder.bind(chatDeadLetterQueue())
                .to(dlxChatExchange())
                .with("chat.history");
    }

    /**
     * Forces an AMQP connection on startup so RabbitAdmin pushes all declared
     * beans (exchanges, queues, bindings) to the broker immediately.
     *
     * Without this, Spring AMQP defers declaration until the first connection
     * is opened by a producer or listener — which would leave the broker empty
     * if no traffic flows right after startup.
     */
    @Bean
    public ApplicationRunner topologyInitializer(AmqpAdmin amqpAdmin) {
        return args -> {
            amqpAdmin.initialize();
        };
    }
}
