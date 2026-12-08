package com.aerotrace.gateway.config;

import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.boot.http.client.HttpComponentsClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.autoconfigure.ClientHttpRequestFactoryBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The HTTP client that proxies to the downstream services. */
@Configuration(proxyBeanMethods = false)
public class DownstreamHttpClientConfig {

  /**
   * Connections to one service instance (host and port), and to all of them together. The total
   * covers the six services at one instance each; with more instances it is shared.
   */
  static final int MAX_CONNECTIONS_PER_SERVICE = 50;

  static final int MAX_CONNECTIONS = 300;

  /** How long a call waits for a free connection; the client's own default is 3 minutes. */
  static final Timeout CONNECTION_WAIT = Timeout.ofSeconds(2);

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
   * A call that finds every connection to a service busy is answered 503 after {@link
   * #CONNECTION_WAIT}, instead of queueing behind a service that may be hung.
   */
  @Bean
  ClientHttpRequestFactoryBuilderCustomizer<HttpComponentsClientHttpRequestFactoryBuilder>
      boundedConnectionWait() {
    return builder ->
        builder.withDefaultRequestConfigCustomizer(
            request -> request.setConnectionRequestTimeout(CONNECTION_WAIT));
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
