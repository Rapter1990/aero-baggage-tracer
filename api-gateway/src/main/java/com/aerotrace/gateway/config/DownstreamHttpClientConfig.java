package com.aerotrace.gateway.config;

import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.springframework.boot.http.client.HttpComponentsClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.autoconfigure.ClientHttpRequestFactoryBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The HTTP client that proxies to the downstream services. */
@Configuration(proxyBeanMethods = false)
public class DownstreamHttpClientConfig {

  /** Connections to one service instance, and to all of them together. */
  static final int MAX_CONNECTIONS_PER_SERVICE = 50;

  static final int MAX_CONNECTIONS = 300;

  /**
   * Sends every request once. Left to its defaults, Apache HttpClient sends a request again when it
   * is answered 429 or 503, whatever its method, so one call could change data twice. It also sends
   * a GET, PUT or DELETE again after a connection drops without an answer; if that second attempt
   * cannot connect, the gateway would answer 503, "not delivered", although the first one was.
   * Retrying is the client's decision.
   */
  @Bean
  ClientHttpRequestFactoryBuilderCustomizer<HttpComponentsClientHttpRequestFactoryBuilder>
      sendEveryRequestOnce() {
    return builder -> builder.withHttpClientCustomizer(HttpClientBuilder::disableAutomaticRetries);
  }

  /**
   * Apache HttpClient keeps at most 5 connections to a service (25 in all) and makes further calls
   * wait for one, which capped the gateway near 100 scans/s (docs/performance.md).
   */
  @Bean
  ClientHttpRequestFactoryBuilderCustomizer<HttpComponentsClientHttpRequestFactoryBuilder>
      downstreamConnectionPool() {
    return builder ->
        builder.withConnectionManagerCustomizer(
            pool ->
                pool.setMaxConnPerRoute(MAX_CONNECTIONS_PER_SERVICE)
                    .setMaxConnTotal(MAX_CONNECTIONS));
  }
}
