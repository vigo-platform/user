package ir.vigoapp.user.outbox;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.support.ProducerListener;

@Configuration(proxyBeanMethods = false)
class OutboxKafkaConfiguration {

    @Bean
    ProducerListener<Object, Object> kafkaProducerListener() {
        // The default LoggingProducerListener logs failed message contents.
        // OutboxRelay already records sanitized failure metadata and schedules retries.
        return new ProducerListener<>() {};
    }
}
