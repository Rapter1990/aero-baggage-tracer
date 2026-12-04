package com.aerotrace.capacity.config;

import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.support.LoggingProducerListener;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CapacityProperties.class)
class CapacityConfiguration {

  /** The single source of time, so expiry and the outbox can be tested with a fake. */
  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  /**
   * A failed Kafka send is logged without the message key and payload; logs go to Loki. Replaces
   * Spring Boot's default listener.
   */
  @Bean
  ProducerListener<Object, Object> kafkaProducerListener() {
    LoggingProducerListener<Object, Object> listener = new LoggingProducerListener<>();
    listener.setIncludeContents(false);
    return listener;
  }
}
