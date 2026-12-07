package com.aerotrace.riskstreams;

import static com.aerotrace.riskstreams.support.Fixtures.at;
import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.common.model.Checkpoint;
import com.aerotrace.riskstreams.support.ScanBuilder;
import com.aerotrace.riskstreams.support.TopologyHarness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Redelivered scans. Applying a scan twice rarely shows in the risk level, so these tests watch the
 * effects that do add up (rejected transitions, late records): both fail without deduplication.
 */
class ScanDeduplicationTest {

  @Test
  @DisplayName("AT-03 a redelivered scan counts once, even under a new envelope eventId")
  @Tag("unverified-spec")
  void aRedeliveredRejectionIsNotCountedAgain() {
    // UNVERIFIED against case study (relies on BR-03 for what counts as a rejection)
    try (TopologyHarness h = new TopologyHarness()) {
      h.pipe(h.scan(Checkpoint.LOADED, at("10:00:00")));
      ScanBuilder rejected = h.scan(Checkpoint.CHECK_IN, at("10:01:00"));
      h.pipe(rejected);

      // redelivery() keeps the scanEventId and changes the envelope eventId. Counted again, these
      // two would make three rejections and raise an anomaly.
      h.pipe(rejected.redelivery());
      h.pipe(rejected.redelivery());

      assertThat(h.anomalies()).isEmpty();
      assertThat(h.deadLetters()).isEmpty();
    }
  }

  @Test
  @DisplayName("a redelivered late scan is counted as late once")
  @Tag("unverified-spec")
  void aRedeliveredLateScanIsCountedOnce() {
    // UNVERIFIED against case study
    try (TopologyHarness h = new TopologyHarness()) {
      // Stream time is capped at the wall clock, so the clock has to reach 10:20 first.
      h.advanceTo(at("10:20:00"));
      h.pipe(h.scan(Checkpoint.LOADED, at("10:20:00")));
      ScanBuilder late = h.scan(Checkpoint.CHECK_IN, at("10:00:00"));
      h.pipe(late);
      assertThat(h.counter(RiskStreamsMetrics.LATE_RECORDS)).isEqualTo(1);

      h.pipe(late.redelivery());

      assertThat(h.counter(RiskStreamsMetrics.LATE_RECORDS)).isEqualTo(1);
    }
  }
}
