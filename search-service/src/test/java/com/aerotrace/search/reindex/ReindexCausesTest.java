package com.aerotrace.search.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InterruptedIOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReindexCausesTest {

  @Test
  @DisplayName("the clean-up warnings name the exception and its causes, outermost first")
  void namesTheChainOfCauses() {
    Exception failure =
        new IllegalStateException("outer", new IOException("middle", new InterruptedIOException()));

    assertThat(ReindexService.causes(failure))
        .isEqualTo("IllegalStateException <- IOException <- InterruptedIOException");
  }

  @Test
  @DisplayName("a message is never logged: it may carry a document or a host name")
  void neverLogsAMessage() {
    Exception failure = new IllegalStateException("secret-host.internal:9200 refused");

    assertThat(ReindexService.causes(failure)).isEqualTo("IllegalStateException");
  }

  @Test
  @DisplayName("a long chain is cut after four names")
  void cutsALongChain() {
    Throwable chain = new RuntimeException("1");
    for (int i = 2; i <= 8; i++) {
      chain = new RuntimeException("" + i, chain);
    }

    assertThat(ReindexService.causes(chain).split(" <- ")).hasSize(4);
  }
}
