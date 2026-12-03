package com.aerotrace.journey.config;

import java.time.Clock;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.support.LoggingProducerListener;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JourneyProperties.class)
class JourneyConfiguration {

  /** The single source of time, so lateness and the outbox can be tested with a fake. */
  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  /**
   * A failed Kafka send is logged without the message key (the bag tag) and payload; logs now go to
   * Loki. Replaces Spring Boot's default listener.
   */
  @Bean
  ProducerListener<Object, Object> kafkaProducerListener() {
    LoggingProducerListener<Object, Object> listener = new LoggingProducerListener<>();
    listener.setIncludeContents(false);
    return listener;
  }

  /** Keeps an empty Liquibase contexts setting from running the dev sample data. */
  @Bean
  static BeanPostProcessor liquibaseContextsGuard() {
    return new LiquibaseContextsGuard();
  }
}
