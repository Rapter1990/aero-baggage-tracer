package com.aerotrace.recovery.service;

import com.aerotrace.common.model.RecoveryState;
import com.aerotrace.recovery.constant.MetricNames;
import com.aerotrace.recovery.repository.RecoveryCaseRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Recovery cases per state, exported as {@code recovery_cases{state=...}}. The label is the state
 * only; it never carries a case, bag or passenger.
 */
@Component
class CaseStateMetrics {

  CaseStateMetrics(RecoveryCaseRepository cases, MeterRegistry meters) {
    for (RecoveryState state : RecoveryState.values()) {
      Gauge.builder(MetricNames.CASES, cases, repository -> repository.countByState(state))
          .tag("state", state.name())
          .description("Recovery cases per state")
          .register(meters);
    }
  }
}
