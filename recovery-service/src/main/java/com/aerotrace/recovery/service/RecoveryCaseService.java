package com.aerotrace.recovery.service;

import com.aerotrace.common.correlation.CorrelationId;
import com.aerotrace.common.error.ApiException;
import com.aerotrace.common.error.ErrorCode;
import com.aerotrace.common.event.CaseChangedPayload;
import com.aerotrace.common.event.EventEnvelope;
import com.aerotrace.common.event.EventJson;
import com.aerotrace.common.event.Topics;
import com.aerotrace.common.model.CaseTrigger;
import com.aerotrace.common.model.RecoveryState;
import com.aerotrace.common.security.SecurityContextHelper;
import com.aerotrace.recovery.capacity.CapacityGateway;
import com.aerotrace.recovery.constant.MetricNames;
import com.aerotrace.recovery.constant.RecoveryRules;
import com.aerotrace.recovery.domain.RecoveryStateMachine;
import com.aerotrace.recovery.model.dto.request.AssignRequest;
import com.aerotrace.recovery.model.dto.request.CreateCaseRequest;
import com.aerotrace.recovery.model.dto.request.TransitionRequest;
import com.aerotrace.recovery.model.dto.response.CaseResponse;
import com.aerotrace.recovery.model.dto.response.PageResponse;
import com.aerotrace.recovery.model.entity.OutboxEventEntity;
import com.aerotrace.recovery.model.entity.RecoveryCaseEntity;
import com.aerotrace.recovery.model.entity.StateTransitionEntity;
import com.aerotrace.recovery.outbox.TraceContextCarrier;
import com.aerotrace.recovery.repository.OutboxEventRepository;
import com.aerotrace.recovery.repository.RecoveryCaseRepository;
import com.aerotrace.recovery.repository.StateTransitionRepository;
import com.aerotrace.recovery.strategy.RecoveryAction;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Opens recovery cases and moves them along the state machine. Every change is written together
 * with its state_transition row (who/when/why) and its outbox event in one transaction.
 *
 * <p>BR-01: one active case per bag and leg is decided by a unique partial index in the database,
 * not by a check in the code, so two parallel requests can never both win. BR-05 and BR-07 are the
 * state machine's guards. Concurrent moves are decided by the version column.
 */
@Service
public class RecoveryCaseService {

  /** The states a case never leaves: it is not "active" once it reached one of them. */
  private static final List<RecoveryState> FINAL_STATES =
      List.of(
          RecoveryState.RESOLVED, RecoveryState.CLOSED_AS_UNRECOVERABLE, RecoveryState.CANCELLED);

  private static final Logger LOG = LoggerFactory.getLogger(RecoveryCaseService.class);

  /** Names of the unique rules in the migrations (see 001-recovery-case.sql). */
  private static final String UNIQUE_ACTIVE_CASE = "uq_recovery_case_active";

  private static final String UNIQUE_IDEMPOTENCY_KEY = "uq_recovery_case_idempotency_key";

  private final RecoveryCaseRepository cases;
  private final StateTransitionRepository transitions;
  private final OutboxEventRepository outbox;
  private final Clock clock;
  private final MeterRegistry meters;
  private final CapacityGateway capacity;
  private final TransactionTemplate transaction;
  private final TraceContextCarrier trace;

  public RecoveryCaseService(
      RecoveryCaseRepository cases,
      StateTransitionRepository transitions,
      OutboxEventRepository outbox,
      Clock clock,
      MeterRegistry meters,
      CapacityGateway capacity,
      PlatformTransactionManager transactionManager,
      TraceContextCarrier trace) {
    this.trace = trace;
    this.capacity = capacity;
    this.cases = cases;
    this.transitions = transitions;
    this.outbox = outbox;
    this.clock = clock;
    this.meters = meters;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /**
   * Opens a case. Not transactional itself: the insert runs in its own transaction so that a
   * unique-index violation can be caught and answered after it has been rolled back.
   */
  public CaseResponse create(CreateCaseRequest request, String idempotencyKey) {
    if (idempotencyKey != null) {
      var replay = cases.findByIdempotencyKey(idempotencyKey);
      if (replay.isPresent()) {
        return replay(replay.get(), request);
      }
    }
    try {
      RecoveryCaseEntity created =
          transaction.execute(status -> open(request, idempotencyKey, null));
      return CaseResponse.of(created);
    } catch (DataIntegrityViolationException conflict) {
      if (!isUniqueViolationOfCase(conflict)) {
        // Some other constraint (a length or CHECK rule): not a duplicate, so not a 409.
        throw conflict;
      }
      if (idempotencyKey != null) {
        // The same key arrived twice at once: the other request won, this one gets its answer.
        var winner = cases.findByIdempotencyKey(idempotencyKey);
        if (winner.isPresent()) {
          return replay(winner.get(), request);
        }
      }
      throw new ApiException(ErrorCode.DUPLICATE_RECOVERY_CASE, RecoveryRules.ACTIVE_CASE_EXISTS);
    }
  }

  /**
   * True when the violation is one of the two unique rules of a case: one active case per bag and
   * leg, or a reused idempotency key. The constraint is told by its name, not by the exception type
   * alone, so an unrelated violation is never reported as a duplicate.
   */
  private static boolean isUniqueViolationOfCase(Throwable failure) {
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof org.hibernate.exception.ConstraintViolationException violation) {
        String name = violation.getConstraintName();
        if (name != null) {
          return name.endsWith(UNIQUE_ACTIVE_CASE) || name.endsWith(UNIQUE_IDEMPOTENCY_KEY);
        }
      }
      String message = t.getMessage();
      if (message != null
          && (message.contains(UNIQUE_ACTIVE_CASE) || message.contains(UNIQUE_IDEMPOTENCY_KEY))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Opens a case for a bag at risk, from a risk event. Must run inside the caller's transaction
   * (the consumer's, together with its dedupe row). Returns false when the bag and leg already have
   * an active case: the event changes nothing then (BR-01).
   */
  public boolean openFromRisk(String bagTag, String legId, RecoveryAction plannedAction) {
    if (activeCase(bagTag, legId).isPresent()) {
      return false;
    }
    open(
        new CreateCaseRequest(bagTag, legId, RecoveryRules.HIGH_CONNECTION_RISK),
        null,
        plannedAction);
    return true;
  }

  /**
   * Cancels the active case of a bag and leg when the risk has cleared, but only while nobody has
   * started on it (state OPEN): a case being assessed or reserved is a person's work and stays.
   * Must run inside the caller's transaction.
   */
  public boolean cancelOpenCase(String bagTag, String legId, String reason) {
    return activeCase(bagTag, legId)
        .filter(c -> c.getState() == RecoveryState.OPEN)
        .map(
            c -> {
              apply(
                  c.getId(),
                  RecoveryState.CANCELLED,
                  c.getVersion(),
                  reason,
                  RecoveryRules.SYSTEM_ACTOR,
                  null,
                  null);
              return true;
            })
        .orElse(false);
  }

  /**
   * Records a scanner anomaly (BR-03) on every active case of the bag that does not have one yet:
   * the scan data is unreliable, so each case is planned for the service desk, where an agent
   * checks the bag. The state does not change; the version rises and a history row and an event
   * record the flag. Returns how many cases were flagged. Must run inside the caller's transaction.
   */
  public int flagScannerAnomaly(String bagTag) {
    int flagged = 0;
    for (RecoveryCaseEntity c : cases.findByBagTagAndStateNotIn(bagTag, FINAL_STATES)) {
      if (c.getScannerAnomalyAt() != null) {
        continue;
      }
      Instant now = Instant.now(clock);
      // A case that already has a vehicle (RESERVED, IN_TRANSIT) keeps its plan: only the flag and
      // the history say the scans cannot be trusted; the person on the case decides what to do.
      boolean replan =
          c.getState() == RecoveryState.OPEN || c.getState() == RecoveryState.ASSESSING;
      int updated =
          replan
              ? cases.flagAnomaly(
                  c.getId(), c.getVersion(), now, RecoveryAction.HOLD_AT_SERVICE_DESK)
              : cases.flagAnomalyKeepingPlan(c.getId(), c.getVersion(), now);
      if (updated == 0) {
        throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.VERSION_MISMATCH);
      }
      RecoveryCaseEntity fresh = cases.findById(c.getId()).orElseThrow();
      transitions.save(
          new StateTransitionEntity(
              c.getId(),
              c.getState(),
              c.getState(),
              RecoveryRules.SYSTEM_ACTOR,
              now,
              RecoveryRules.SCANNER_ANOMALY,
              fresh.getVersion()));
      queueEvent(fresh, now);
      flagged++;
    }
    return flagged;
  }

  private Optional<RecoveryCaseEntity> activeCase(String bagTag, String legId) {
    return cases.findFirstByBagTagAndLegIdAndStateNotIn(bagTag, legId, FINAL_STATES);
  }

  private RecoveryCaseEntity open(
      CreateCaseRequest request, String idempotencyKey, RecoveryAction plannedAction) {
    // Microseconds, as the column holds them: the event and the export carry the stored instant.
    Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    String actor = actor();
    RecoveryCaseEntity created =
        cases.saveAndFlush(
            new RecoveryCaseEntity(
                request.bagTag(),
                request.legId(),
                request.reason(),
                idempotencyKey,
                actor,
                now,
                plannedAction,
                // Only a case opened from a risk event has a plan chosen by the strategy.
                plannedAction != null ? CaseTrigger.RISK : CaseTrigger.MANUAL));
    transitions.save(
        new StateTransitionEntity(
            created.getId(), null, RecoveryState.OPEN, actor, now, request.reason(), 1));
    queueEvent(created, now);
    return created;
  }

  /** A retry gets the original case, but only when it is the same request. */
  private static CaseResponse replay(RecoveryCaseEntity existing, CreateCaseRequest request) {
    boolean same =
        existing.getBagTag().equals(request.bagTag())
            && existing.getLegId().equals(request.legId());
    if (!same) {
      throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.IDEMPOTENCY_KEY_REUSED);
    }
    return CaseResponse.of(existing);
  }

  /** A move without an Idempotency-Key: a retry of it is a version conflict. */
  public CaseResponse transition(UUID caseId, TransitionRequest request) {
    return transition(caseId, request, null);
  }

  public CaseResponse transition(UUID caseId, TransitionRequest request, String idempotencyKey) {
    if (idempotencyKey != null) {
      var done = transitions.findByCaseIdAndIdempotencyKey(caseId, idempotencyKey);
      if (done.isPresent()) {
        // A retry: the move was made, so its answer is given again and nothing happens twice.
        return replayMove(done.get(), request);
      }
    }
    try {
      return move(
          caseId,
          request.targetState(),
          request.expectedVersion(),
          request.reason(),
          actor(),
          idempotencyKey);
    } catch (ApiException conflict) {
      if (idempotencyKey != null && conflict.errorCode() == ErrorCode.VERSION_CONFLICT) {
        // The same key arrived twice at once: the other request won, this one gets its answer.
        var winner = transitions.findByCaseIdAndIdempotencyKey(caseId, idempotencyKey);
        if (winner.isPresent()) {
          return replayMove(winner.get(), request);
        }
      }
      throw conflict;
    } catch (DataIntegrityViolationException keyTaken) {
      if (idempotencyKey == null) {
        // No key was sent, so this is not a reused key: some other rule failed. Not a 409.
        throw keyTaken;
      }
      // Two different moves with the same key reached the history table at once: the unique
      // (case, key) index let only one in. The key belongs to the other move.
      throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.IDEMPOTENCY_KEY_REUSED);
    }
  }

  /** The answer of a retried move, but only when it is the same request. */
  private CaseResponse replayMove(StateTransitionEntity done, TransitionRequest request) {
    boolean same =
        done.getToState() == request.targetState()
            && done.getVersionAfter() == request.expectedVersion() + 1;
    if (!same) {
      throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.IDEMPOTENCY_KEY_REUSED);
    }
    RecoveryCaseEntity current = cases.findById(done.getCaseId()).orElseThrow();
    return CaseResponse.asOf(current, done);
  }

  /**
   * Hands a case to a handler (an agent or dispatcher). The state does not change; the version
   * rises, so whoever is working on the case is told to reload, and a history row and an event
   * record who was assigned and by whom. Assigning the person who already has the case changes
   * nothing, and answers with the case as it is, whatever version the request carries: a retry
   * after a lost answer is therefore safe. A final case cannot be assigned.
   */
  public CaseResponse assign(UUID caseId, AssignRequest request) {
    CaseResponse assigned =
        transaction.execute(
            status -> {
              RecoveryCaseEntity current =
                  cases
                      .findById(caseId)
                      .orElseThrow(
                          () ->
                              new ApiException(ErrorCode.NOT_FOUND, RecoveryRules.CASE_NOT_FOUND));
              // The handler the caller asked for already has the case: the request is already
              // satisfied, whatever version it carries. This is what makes a retry whose first
              // answer was lost (it still carries the old version) safe.
              if (request.assignee().equals(current.getAssignedTo())) {
                return CaseResponse.of(current);
              }
              // A caller who is behind sees a version conflict before a state error, as on a move.
              if (current.getVersion() != request.expectedVersion()) {
                throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.VERSION_MISMATCH);
              }
              if (current.getState().isTerminal()) {
                throw new ApiException(ErrorCode.ILLEGAL_TRANSITION, RecoveryRules.CASE_IS_FINAL);
              }
              Instant now = Instant.now(clock);
              int updated =
                  cases.assign(caseId, request.expectedVersion(), request.assignee(), now);
              if (updated == 0) {
                throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.VERSION_MISMATCH);
              }
              RecoveryCaseEntity fresh = cases.findById(caseId).orElseThrow();
              transitions.save(
                  new StateTransitionEntity(
                      caseId,
                      current.getState(),
                      current.getState(),
                      actor(),
                      now,
                      RecoveryRules.HANDLER_ASSIGNED + request.assignee(),
                      fresh.getVersion()));
              queueEvent(fresh, now);
              meters.counter("recovery.case.assigned").increment();
              return CaseResponse.of(fresh);
            });
    return assigned;
  }

  /**
   * Moves a case. Moving to RESERVED is a saga over two systems that cannot share a transaction:
   *
   * <ol>
   *   <li>check the move is legal and the version current (nothing is held for a move that would be
   *       refused);
   *   <li>hold a slot in the capacity-service (its failure leaves the case untouched: 409 when
   *       full, 503 when it does not answer, after releasing a hold that may have been made);
   *   <li>in one local transaction: move the case, record the reservation id, write the history row
   *       and the outbox event;
   *   <li>if step 3 fails (a concurrent move won, the database failed), release the hold
   *       (compensation) and report the failure.
   * </ol>
   *
   * <p>A crash between steps 2 and 3 leaves a hold the case does not know. That window is closed by
   * the capacity-service expiring provisional holds: a hold is provisional until this service
   * confirms it, which it does right after step 3 commits (a confirmation that fails is repeated by
   * the sweeper, see {@link #retryConfirms()}). A confirmed hold stays for as long as the case is
   * active (RESERVED and IN_TRANSIT), so a bag that is on its way never loses its slot. A case that
   * ends (RESOLVED, CANCELLED or CLOSED_AS_UNRECOVERABLE) releases its hold after the commit; a
   * release that fails keeps the reservation id on the case for the sweeper.
   */
  private CaseResponse move(
      UUID caseId,
      RecoveryState target,
      long expectedVersion,
      String reason,
      String actor,
      String idempotencyKey) {
    RecoveryCaseEntity current =
        cases
            .findById(caseId)
            .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, RecoveryRules.CASE_NOT_FOUND));
    if (current.getVersion() != expectedVersion) {
      throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.VERSION_MISMATCH);
    }
    RecoveryStateMachine.requireAllowed(current.getState(), target, reason);

    UUID reservationId =
        target == RecoveryState.RESERVED
            ? capacity.reserve(caseId, current.getBagTag(), current.getLegId())
            : null;
    CaseResponse moved;
    try {
      moved =
          transaction.execute(
              status ->
                  apply(
                      caseId,
                      target,
                      expectedVersion,
                      reason,
                      actor,
                      reservationId,
                      idempotencyKey));
    } catch (RuntimeException failure) {
      if (reservationId != null) {
        // Compensation: the case did not move, so the hold must not stay.
        if (!capacity.release(reservationId)) {
          // The id is the only handle on the hold: it is not stored anywhere else, so log it (it is
          // an opaque id, no personal data) for an operator; the capacity-service expires the hold
          // because it was never confirmed.
          LOG.warn(
              "Compensation failed: capacity hold {} of case {} could not be released",
              reservationId,
              caseId);
        }
      }
      throw failure;
    }
    if (target == RecoveryState.RESERVED) {
      try {
        // The move is committed and must not fail because of this: a hold that could not be
        // confirmed now is confirmed by the sweeper.
        confirmHold(caseId);
      } catch (RuntimeException failure) {
        LOG.warn("Could not confirm a capacity hold: {}", failure.getClass().getSimpleName());
      }
    }
    if (target == RecoveryState.CANCELLED
        || target == RecoveryState.CLOSED_AS_UNRECOVERABLE
        || target == RecoveryState.RESOLVED) {
      releaseHold(caseId);
    }
    return moved;
  }

  /**
   * Tells the capacity-service that the case kept its hold, and remembers it. True when done or
   * when there is nothing to confirm; false to try again ({@link #retryConfirms()}).
   */
  public boolean confirmHold(UUID caseId) {
    return cases
        .findById(caseId)
        .filter(c -> c.getReservationId() != null && c.getHoldConfirmedAt() == null)
        .map(
            c -> {
              if (!capacity.confirm(c.getReservationId())) {
                return false;
              }
              transaction.executeWithoutResult(
                  status ->
                      cases.markHoldConfirmed(caseId, c.getReservationId(), Instant.now(clock)));
              return true;
            })
        .orElse(true);
  }

  /** The local transaction of a move: state, history and event together. */
  private CaseResponse apply(
      UUID caseId,
      RecoveryState target,
      long expectedVersion,
      String reason,
      String actor,
      UUID reservationId,
      String idempotencyKey) {
    RecoveryCaseEntity current =
        cases
            .findById(caseId)
            .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, RecoveryRules.CASE_NOT_FOUND));
    // A caller who is behind sees a version conflict, not a state error: the state they reason
    // about is not the one the case is in any more.
    if (current.getVersion() != expectedVersion) {
      throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.VERSION_MISMATCH);
    }
    RecoveryState from = current.getState();
    RecoveryStateMachine.requireAllowed(from, target, reason);

    Instant now = Instant.now(clock);
    int moved =
        reservationId == null
            ? cases.advance(caseId, expectedVersion, target, reason, now)
            : cases.advanceAndHold(caseId, expectedVersion, target, reason, now, reservationId);
    if (moved == 0) {
      // Somebody moved the case between the read and the update.
      throw new ApiException(ErrorCode.VERSION_CONFLICT, RecoveryRules.VERSION_MISMATCH);
    }
    if (target == RecoveryState.RESOLVED) {
      cases.markResolved(caseId, now);
    }
    RecoveryCaseEntity updated = cases.findById(caseId).orElseThrow();
    transitions.save(
        new StateTransitionEntity(
            caseId, from, target, actor, now, reason, updated.getVersion(), idempotencyKey));
    queueEvent(updated, now);
    if (target == RecoveryState.RESOLVED) {
      Timer.builder(MetricNames.RECOVERY_RESOLUTION)
          .description("Time from opening a case to resolving it")
          .publishPercentileHistogram()
          .register(meters)
          .record(Duration.between(updated.getCreatedAt(), now));
    }
    return CaseResponse.of(updated);
  }

  @Transactional(readOnly = true)
  public PageResponse<CaseResponse> list(RecoveryState state, int page, int size) {
    int boundedSize = Math.min(Math.max(size, 1), RecoveryRules.MAX_PAGE_SIZE);
    // Oldest first, ties broken by id, so a page never shifts between two requests.
    var pageable =
        PageRequest.of(
            Math.max(page, 0), boundedSize, Sort.by("createdAt").ascending().and(Sort.by("id")));
    return PageResponse.of(cases.search(state, pageable), CaseResponse::of);
  }

  /**
   * Releases the hold of a case in the capacity-service and forgets it on success. A failed release
   * keeps the reservation id on the case, so {@link #retryReleases()} tries again.
   */
  public boolean releaseHold(UUID caseId) {
    return cases
        .findById(caseId)
        .map(RecoveryCaseEntity::getReservationId)
        .map(
            reservationId -> {
              if (!capacity.release(reservationId)) {
                return false;
              }
              transaction.executeWithoutResult(status -> cases.clearHold(caseId, reservationId));
              return true;
            })
        // No hold recorded: nothing to release.
        .orElse(true);
  }

  /**
   * Compensation for a hold that ran out (AT-12): every case still RESERVED after {@code
   * expiredBefore} is cancelled with a clear reason and its hold released. A case that someone
   * moved in the meantime is left alone.
   */
  public int expireHolds(Instant expiredBefore) {
    int expired = 0;
    for (RecoveryCaseEntity c :
        cases.findByStateAndReservedAtBefore(RecoveryState.RESERVED, expiredBefore)) {
      try {
        move(
            c.getId(),
            RecoveryState.CANCELLED,
            c.getVersion(),
            RecoveryRules.RESERVATION_TIMEOUT,
            RecoveryRules.SYSTEM_ACTOR,
            null);
        expired++;
      } catch (ApiException movedByOthers) {
        // Moved or changed since it was listed: nothing to expire any more.
      } catch (RuntimeException failure) {
        // One bad case must not starve the others; the next sweep tries it again.
        LOG.warn("Could not expire a hold: {}", failure.getClass().getSimpleName());
      }
    }
    return expired;
  }

  /**
   * Confirms the holds of active cases that the capacity-service has not been told about (the first
   * confirmation failed, or this service stopped right after the move); returns how many were
   * confirmed. Without it the capacity-service would expire the hold of a bag that is on its way.
   */
  public int retryConfirms() {
    int confirmed = 0;
    for (RecoveryCaseEntity c :
        cases.findByStateInAndReservationIdIsNotNullAndHoldConfirmedAtIsNull(
            List.of(RecoveryState.RESERVED, RecoveryState.IN_TRANSIT))) {
      try {
        if (confirmHold(c.getId())) {
          confirmed++;
        }
      } catch (RuntimeException failure) {
        LOG.warn("Could not retry a confirmation: {}", failure.getClass().getSimpleName());
      }
    }
    return confirmed;
  }

  /** Tries again to release holds of cases that are already final; returns how many were freed. */
  public int retryReleases() {
    int released = 0;
    for (RecoveryCaseEntity c :
        cases.findByStateInAndReservationIdIsNotNull(
            List.of(
                RecoveryState.CANCELLED,
                RecoveryState.CLOSED_AS_UNRECOVERABLE,
                RecoveryState.RESOLVED))) {
      try {
        if (releaseHold(c.getId())) {
          released++;
        }
      } catch (RuntimeException failure) {
        LOG.warn("Could not retry a release: {}", failure.getClass().getSimpleName());
      }
    }
    return released;
  }

  /**
   * The case as {@code recovery.case.changed.v1} revision 2 and the internal export carry it: one
   * shape for both, so the rebuild source and the events cannot drift apart.
   */
  public static CaseChangedPayload payloadOf(RecoveryCaseEntity c) {
    return new CaseChangedPayload(
        c.getId().toString(),
        c.getBagTag(),
        c.getLegId(),
        c.getState(),
        c.getVersion(),
        c.getReason(),
        c.getCreatedAt(),
        c.getResolvedAt(),
        c.getTrigger(),
        c.getAssignedTo());
  }

  private void queueEvent(RecoveryCaseEntity c, Instant now) {
    CaseChangedPayload payload = payloadOf(c);
    EventEnvelope<CaseChangedPayload> envelope =
        EventEnvelope.create(
            RecoveryRules.EVENT_TYPE_CASE_CHANGED,
            RecoveryRules.CASE_EVENT_SCHEMA_VERSION,
            c.getId().toString(),
            MDC.get(CorrelationId.MDC_KEY),
            now,
            payload,
            clock);
    outbox.save(
        new OutboxEventEntity(
            Topics.CASE_CHANGED,
            c.getId().toString(),
            EventJson.write(envelope),
            now,
            trace.capture()));
  }

  /** Who is acting: the token's subject, cut to the 100 characters of the audit columns. */
  private static String actor() {
    String subject = SecurityContextHelper.currentSubject().orElse(RecoveryRules.SYSTEM_ACTOR);
    return subject.length() > RecoveryRules.MAX_ACTOR_LENGTH
        ? subject.substring(0, RecoveryRules.MAX_ACTOR_LENGTH)
        : subject;
  }
}
