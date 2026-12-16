package io.github.oleksiifenin.raa.core;

import io.github.oleksiifenin.raa.storage.ActionJournal;
import io.github.oleksiifenin.raa.storage.ActionRecord;
import io.github.oleksiifenin.raa.storage.ActionState;
import io.github.oleksiifenin.raa.storage.JournalException;
import io.github.oleksiifenin.raa.storage.KeyAttempt;
import io.github.oleksiifenin.raa.storage.Resolution;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Resolves actions nobody is waiting for (docs/DESIGN.md §6, Reconciler): moves attempts whose lease expired to
 * {@code UNKNOWN} and goes on with them in the same run, resolves {@code UNKNOWN} rows through the tool's
 * {@link OutcomeLookup} once their lookup window opened (a row taken before is released to the window's end, ADR-0010),
 * and escalates or abandons rows at their deadline. Never executes an effect (ADR-0001). Safe to run on many processes
 * at once: each batch is taken with {@code SKIP LOCKED} and reserved for {@link #DEFAULT_HOLD}, and every change is a
 * compare-and-set on the attempt.
 *
 * <p>Time comes from the database only: rows taken by {@link ActionJournal#takeReconcileBatch} carry
 * {@code resolve_after = clock_timestamp() + hold}, so {@code resolve_after - hold} is the database time of the take.
 *
 * <p>Each run also applies retention: it deletes one batch of {@code SUCCEEDED}/{@code ABANDONED} rows older than
 * {@link ReliableActions.Builder#retention(Duration)} ({@link ActionJournal#deleteTerminalOlderThan}), and, when a
 * telemetry is configured, counts the {@code UNKNOWN} and {@code ESCALATED} rows for
 * {@link ActionTelemetry#unresolvedActions}.
 *
 * <p>A lookup needs the action key, which the journal has only as text when {@link
 * ReliableActions.Builder#storeKeyText(boolean)} is on (ADR-0004). Rows without usable key text are left to the next
 * call, which looks up inline, and are escalated at their deadline.
 */
public final class Reconciler {

    /** How long a taken batch is reserved; covers a full batch of lookups at the default timeout. */
    static final Duration DEFAULT_HOLD = Duration.ofMinutes(2);
    /** Rows per {@link #runOnce()}. */
    static final int DEFAULT_BATCH_SIZE = 20;
    /** Finished rows deleted per {@link #runOnce()} at most (docs/DESIGN.md §7). */
    static final int RETENTION_BATCH_SIZE = 1000;

    private static final System.Logger LOG = System.getLogger(Reconciler.class.getName());

    private final ActionJournal journal;
    private final Map<String, ActionPolicy> policies;
    private final Duration hold;
    private final int batchSize;
    private final Duration retention;
    private final TimedLookup timedLookup = new TimedLookup();

    private final ActionTelemetry telemetry;

    Reconciler(ActionJournal journal, Map<String, ActionPolicy> policies, Duration hold, int batchSize,
            Duration retention, ActionTelemetry telemetry) {
        this.retention = Objects.requireNonNull(retention, "retention");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.policies = Objects.requireNonNull(policies, "policies");
        this.hold = Objects.requireNonNull(hold, "hold");
        this.batchSize = batchSize;
    }

    /**
     * Takes one batch and handles every row in it, then deletes one batch of finished rows past the retention and
     * reports the unresolved rows to the telemetry. A journal failure on one row is logged and the next row is
     * handled; the failed row is taken again after the hold. A failure of the retention delete or of the count is
     * logged; the next run tries again.
     *
     * @return the number of rows taken
     * @throws JournalException if the batch itself cannot be taken
     */
    public int runOnce() {
        List<ActionRecord> batch = journal.takeReconcileBatch(hold, batchSize);
        for (ActionRecord row : batch) {
            if (Thread.currentThread().isInterrupted()) {
                break; // the remaining rows are taken again after the hold
            }
            try {
                reconcile(row);
            } catch (JournalException e) {
                LOG.log(System.Logger.Level.WARNING, "could not reconcile an action of tool " + row.toolName(), e);
            }
        }
        if (!Thread.currentThread().isInterrupted()) {
            try {
                journal.deleteTerminalOlderThan(retention, RETENTION_BATCH_SIZE);
            } catch (JournalException e) {
                LOG.log(System.Logger.Level.WARNING, "could not delete finished actions past the retention", e);
            }
        }
        if (!Thread.currentThread().isInterrupted()) {
            reportUnresolved();
        }
        return batch.size();
    }

    /** Counts unresolved rows for the gauge (docs/DESIGN.md §10); without telemetry nothing is counted. */
    private void reportUnresolved() {
        if (telemetry == ActionTelemetry.none()) {
            return;
        }
        try {
            long unknown = journal.count(ActionState.UNKNOWN);
            long escalated = journal.count(ActionState.ESCALATED);
            telemetry.unresolvedActions(unknown, escalated);
        } catch (JournalException e) {
            LOG.log(System.Logger.Level.WARNING, "could not count unresolved actions", e);
        }
    }

    private void reconcile(ActionRecord row) {
        ActionPolicy policy = policies.get(row.toolName());
        if (!(policy instanceof JournaledPolicy<?>)) {
            LOG.log(System.Logger.Level.WARNING, "no journaled policy is configured for tool {0}; its {1} action is"
                    + " left for an operator", row.toolName(), row.state());
            return;
        }
        JournaledPolicy<?> journaled = (JournaledPolicy<?>) policy;
        Instant now = Objects.requireNonNull(row.resolveAfter(), "a taken row has resolve_after").minus(hold);
        boolean deadlinePassed = !now.isBefore(row.deadlineAt());
        switch (row.state()) {
            case EXECUTING:
                expired(row, journaled, now, deadlinePassed);
                return;
            case UNKNOWN:
                apply(row, unknownStep(row, journaled, now, deadlinePassed));
                return;
            case FAILED:
                if (deadlinePassed) {
                    resolve(row, new Resolution.Abandon("the deadline passed"));
                }
                return;
            default:
                return; // taken concurrently after a change; nothing to do
        }
    }

    /**
     * An attempt whose lease expired, handled in this run (ADR-0010). The step, lookup included, is decided first,
     * while the row is still {@code EXECUTING} and reserved by this run's take, so no other reconciler looks it up at
     * the same time; then the row is marked {@code UNKNOWN} and the step applied. A lookup runs only once the lookup
     * window opened, and from then on the lease renewer no longer renews the lease, so the mark cannot be overtaken
     * by a renewal. The claim reset {@code lookup_failures} for the attempt, so the taken row has the values of the
     * {@code UNKNOWN} row.
     */
    private void expired(ActionRecord row, JournaledPolicy<?> policy, Instant now, boolean deadlinePassed) {
        Step step = unknownStep(row, policy, now, deadlinePassed);
        if (step == Step.INTERRUPTED) {
            return; // runOnce stops; the row is taken again after the hold and marked then
        }
        if (journal.markUnknownIfLeaseExpired(KeyAttempt.of(row),
                "the lease expired; the process running the attempt is presumed dead")) {
            telemetry.signal(ActionSignal.LEASE_EXPIRED, row.toolName());
            telemetry.reconcilerResolution(ReconcilerResult.MARKED_UNKNOWN, row.toolName());
            apply(row, step);
        }
    }

    /** What to do with an {@code UNKNOWN} row (or one about to be marked so); runs the lookup, writes nothing. */
    private Step unknownStep(ActionRecord row, JournaledPolicy<?> policy, Instant now, boolean deadlinePassed) {
        ActionKey key = policy.lookup().isPresent() ? keyOf(row) : null;
        if (key == null) {
            // Rows 10/11 without a usable lookup: at-most-once is never retried, others wait for a call or the deadline.
            if (policy instanceof AtMostOnce && policy.lookup().isEmpty() || deadlinePassed) {
                return Step.resolve(new Resolution.Escalate(policy.lookup().isPresent()
                        ? "the outcome could not be looked up (no key text stored) before the deadline"
                        : "the outcome is unknown and the tool has no outcome lookup"));
            }
            return Step.NONE;
        }
        boolean windowOpen = now.isAfter(row.startedAt().plus(row.maxEffectDuration()));
        if (!windowOpen) {
            return Step.DEFER; // the attempt may still land
        }
        LookupResult result = timedLookup.lookUp(policy.lookup().orElseThrow(), key,
                key.idempotencyKey(row.materialArgsHash()), policy.lookupTimeout());
        if (result == null) {
            return Step.INTERRUPTED;
        }
        return Step.resolve(resolution(row, policy, result, deadlinePassed));
    }

    private void apply(ActionRecord row, Step step) {
        if (step.resolution() != null) {
            resolve(row, step.resolution());
        } else if (step == Step.DEFER) {
            // Taken again when the window opens, not after the hold (ADR-0010); a journal without deferToLookupWindow
            // keeps the row for the hold.
            journal.deferToLookupWindow(KeyAttempt.of(row));
        }
        // NONE: wait for a call or the deadline; INTERRUPTED: runOnce stops, the row is taken again after the hold
    }

    /** The outcome of {@link #unknownStep}: a resolution to write, or one of the constants. */
    private record Step(Resolution resolution, String name) {
        static final Step NONE = new Step(null, "none");
        static final Step DEFER = new Step(null, "defer");
        static final Step INTERRUPTED = new Step(null, "interrupted");

        static Step resolve(Resolution resolution) {
            return new Step(Objects.requireNonNull(resolution, "resolution"), "resolve");
        }
    }

    /** Writes a resolution and reports it if it landed. */
    private void resolve(ActionRecord row, Resolution resolution) {
        if (journal.resolve(KeyAttempt.of(row), resolution)) {
            telemetry.reconcilerResolution(resultOf(resolution), row.toolName());
        }
    }

    private static ReconcilerResult resultOf(Resolution resolution) {
        if (resolution instanceof Resolution.Applied) {
            return ReconcilerResult.APPLIED;
        }
        if (resolution instanceof Resolution.NotApplied) {
            return ReconcilerResult.NOT_APPLIED;
        }
        if (resolution instanceof Resolution.LookupUnreachable) {
            return ReconcilerResult.LOOKUP_UNREACHABLE;
        }
        return resolution instanceof Resolution.Escalate ? ReconcilerResult.ESCALATED : ReconcilerResult.ABANDONED;
    }

    private static Resolution resolution(ActionRecord row, JournaledPolicy<?> policy, LookupResult result,
            boolean deadlinePassed) {
        if (result instanceof LookupResult.Found) {
            return new Resolution.Applied(ActionRunner.storable(((LookupResult.Found) result).resultText()));
        }
        if (result instanceof LookupResult.NotFound) {
            // Past the deadline the next batch abandons the FAILED(LOOKUP) row.
            return policy instanceof AtMostOnce
                    ? new Resolution.Escalate("the outcome lookup did not find the action; an at-most-once action is"
                            + " never retried")
                    : new Resolution.NotApplied();
        }
        String reason = ActionRunner.storable(((LookupResult.Unreachable) result).reason()); // stored on escalation
        int failures = row.lookupFailures() + 1;
        if (deadlinePassed) {
            return new Resolution.Escalate("the outcome lookup was unreachable at the deadline: " + reason);
        }
        if (failures >= ActionRunner.MAX_UNREACHABLE_LOOKUPS) {
            return new Resolution.Escalate("the outcome lookup was unreachable " + failures + " times: " + reason);
        }
        return new Resolution.LookupUnreachable(ActionRunner.lookupBackoff(row.lookupFailures()));
    }

    /** The key from the row's key text, or {@code null} if there is none or it does not match the row. */
    private static ActionKey keyOf(ActionRecord row) {
        if (row.keyText() == null) {
            return null;
        }
        try {
            ActionKey key = ActionKey.parse(row.keyText());
            if (!Arrays.equals(key.hash(), row.keyHash())) {
                LOG.log(System.Logger.Level.WARNING, "the key text of an action of tool {0} does not match its key"
                        + " hash; it is not looked up", row.toolName());
                return null;
            }
            return key;
        } catch (IllegalArgumentException e) {
            LOG.log(System.Logger.Level.WARNING, "unreadable key text of an action of tool " + row.toolName()
                    + "; it is not looked up", e);
            return null;
        }
    }
}
