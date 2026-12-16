package io.github.oleksiifenin.raa.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.oleksiifenin.raa.core.ActionKey;
import io.github.oleksiifenin.raa.core.ActionSignal;
import io.github.oleksiifenin.raa.core.ActionTelemetry;
import io.github.oleksiifenin.raa.core.ReliableActions;
import io.github.oleksiifenin.raa.storage.ActionJournal;
import io.github.oleksiifenin.raa.storage.ActionRecord;
import io.github.oleksiifenin.raa.storage.ActionState;
import io.github.oleksiifenin.raa.testkit.FakeDownstream;
import io.github.oleksiifenin.raa.testkit.FaultInjector;
import io.github.oleksiifenin.raa.testkit.FaultPoint;
import io.github.oleksiifenin.raa.testkit.JvmProcess;
import java.net.http.HttpClient;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Quality scenario Q4 (docs/DESIGN.md §2, ADR-0010): a process dies during the effect of a {@code RECONCILABLE}
 * action, nobody calls again, and a reconciler that runs every sweep interval in another process detects the dead
 * attempt and resolves it through its lookup.
 *
 * <p>The child is killed (SIGKILL) after its effect was applied downstream, right after a lease renewal when the
 * lease is renewed at all, so that the lease runs for as long as it can after the kill. Every time is the database's:
 * the kill (read just before the signal), the lease end, the detection (read when the reconciler reports the expired
 * lease) and the resolution (the row's {@code updated_at}). Asserted, with a margin for scheduling:
 * <ul>
 *   <li>detected after the lease ended and at most one sweep later, so at most lease + sweep after the kill;</li>
 *   <li>resolved after the lookup window opened, at most one sweep after the later of the lease end and the window
 *       opening, and, when the window was open at the detection, in the same run;</li>
 *   <li>resolved within the Q4 measure: lease + sweep + {@code maxEffectDuration} after the kill.</li>
 * </ul>
 * Every build runs it with a 2-second lease and a 1-second sweep; with {@code -PrecoveryTimingDefaults} (nightly) it
 * runs with the defaults, a 30-second lease and a 15-second sweep.
 */
class RecoveryTimingTest {

    private static final PostgresTestDatabase DATABASE = PostgresTestDatabase.get();
    private static final Duration CHILD_TIMEOUT = Duration.ofSeconds(30);

    static Stream<Arguments> scaled() {
        Duration lease = Duration.ofSeconds(2);
        Duration sweep = Duration.ofSeconds(1);
        Duration margin = Duration.ofMillis(500);
        return Stream.of(
                Arguments.of(lease, sweep, Duration.ofMillis(500), margin), // window open at the detection
                Arguments.of(lease, sweep, Duration.ofSeconds(6), margin)); // window opens after the detection
    }

    static Stream<Arguments> defaults() {
        Duration lease = Duration.ofSeconds(30);
        Duration sweep = Duration.ofSeconds(15);
        Duration margin = Duration.ofSeconds(2);
        return Stream.of(
                Arguments.of(lease, sweep, Duration.ofSeconds(3), margin),
                Arguments.of(lease, sweep, Duration.ofSeconds(60), margin));
    }

    @ParameterizedTest(name = "lease {0}, sweep {1}, max effect {2}")
    @MethodSource("scaled")
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void deadAttempt_isDetectedAndResolved_withinTheBounds(Duration lease, Duration sweep, Duration maxEffect,
            Duration margin) {
        killAndRecover(lease, sweep, maxEffect, margin);
    }

    @ParameterizedTest(name = "lease {0}, sweep {1}, max effect {2}")
    @MethodSource("defaults")
    @EnabledIfSystemProperty(named = "raa.recoveryTiming.defaults", matches = "true")
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void deadAttempt_isDetectedAndResolved_withinTheBounds_withTheDefaultLeaseAndSweep(Duration lease, Duration sweep,
            Duration maxEffect, Duration margin) {
        killAndRecover(lease, sweep, maxEffect, margin);
    }

    private static void killAndRecover(Duration lease, Duration sweep, Duration maxEffect, Duration margin) {
        DataSource dataSource = DATABASE.newDatabase(); // the reconciler takes any row that needs it
        ActionJournal journal = PostgresActionJournal.create(dataSource);
        String scope = "recovery-" + UUID.randomUUID();
        AtomicReference<Instant> detected = new AtomicReference<>();
        ActionTelemetry detection = new ActionTelemetry() {
            @Override
            public void signal(ActionSignal signal, String toolName) {
                if (signal == ActionSignal.LEASE_EXPIRED) {
                    detected.compareAndSet(null, databaseNow(dataSource));
                }
            }
        };
        ScheduledExecutorService reconciling = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "reconciler");
            thread.setDaemon(true);
            return thread;
        });
        try (FakeDownstream downstream = FakeDownstream.start(false, true, false);
             JvmProcess child = JvmProcess.start(RecoveryTimingChild.class,
                     childArguments(dataSource, downstream, scope, lease, maxEffect))) {
            ReliableActions reconciler = ReliableActions.builder(journal)
                    .tool(RecoveryTimingChild.TOOL, RecoveryTimingChild.policy(scope, maxEffect,
                            HttpClient.newHttpClient(), downstream.uri()))
                    .lease(lease).storeKeyText(true).telemetry(detection).build();
            reconciling.scheduleAtFixedRate(() -> {
                try {
                    reconciler.reconciler().runOnce();
                } catch (RuntimeException e) {
                    System.err.println("reconciler run failed: " + e);
                }
            }, 0, sweep.toMillis(), TimeUnit.MILLISECONDS);

            child.awaitLine(FaultInjector.MARKER + FaultPoint.AFTER_RESPONSE_BEFORE_RECORD.name(), CHILD_TIMEOUT);
            ActionRecord claimed = row(journal, scope);
            Instant windowOpens = claimed.startedAt().plus(maxEffect);
            if (claimed.startedAt().plus(lease.dividedBy(2)).isBefore(windowOpens)) {
                awaitRenewal(journal, scope, claimed.leaseUntil()); // the lease then lasts its full length after the kill
            }
            Instant killedAt = databaseNow(dataSource);
            assertThat(child.kill()).as("killed by SIGKILL; output:\n" + child.output())
                    .isEqualTo(JvmProcess.KILLED_BY_SIGKILL);
            ActionRecord atKill = row(journal, scope);
            assertThat(atKill.state()).as("state after the kill").isEqualTo(ActionState.EXECUTING);
            Instant leaseEnds = atKill.leaseUntil();

            Instant giveUp = later(leaseEnds, windowOpens).plus(sweep.multipliedBy(3)).plus(margin);
            ActionRecord end = awaitResolution(journal, scope, dataSource, giveUp);
            Instant resolvedAt = end.updatedAt();
            String idempotencyKey = ActionKey.of(scope, RecoveryTimingChild.TOOL, "order-42")
                    .idempotencyKey(end.materialArgsHash());

            System.out.printf("Q4 lease %s, sweep %s, max effect %s: lease ended %d ms, detected %s ms, resolved %d ms"
                    + " after the kill%n", lease, sweep, maxEffect, Duration.between(killedAt, leaseEnds).toMillis(),
                    detected.get() == null ? "-" : Long.toString(Duration.between(killedAt, detected.get()).toMillis()),
                    Duration.between(killedAt, resolvedAt).toMillis());
            assertThat(end.state()).as("resolved by the reconciler; row " + end).isEqualTo(ActionState.SUCCEEDED);
            assertThat(end.attempt()).isEqualTo(1);
            assertThat(end.resultText()).isEqualTo("effect 1 for " + idempotencyKey);
            assertThat(downstream.appliedEffects(idempotencyKey)).as("effects applied").isEqualTo(1);
            assertThat(downstream.totalEffects()).isEqualTo(1);

            assertThat(detected.get()).as("detected").isNotNull();
            assertThat(detected.get()).as("detected after the lease ended").isAfter(leaseEnds);
            assertThat(detected.get()).as("detected at most one sweep after the lease ended")
                    .isBeforeOrEqualTo(leaseEnds.plus(sweep).plus(margin));
            assertThat(detected.get()).as("Q4: detected within lease + sweep of the kill")
                    .isBeforeOrEqualTo(killedAt.plus(lease).plus(sweep).plus(margin));

            assertThat(resolvedAt).as("resolved after the lookup window opened").isAfter(windowOpens);
            assertThat(resolvedAt).as("resolved at most one sweep after the lease end and the window opening")
                    .isBeforeOrEqualTo(later(leaseEnds, windowOpens).plus(sweep).plus(margin));
            if (windowOpens.isBefore(leaseEnds)) {
                assertThat(resolvedAt).as("window open at the detection: resolved in the same run")
                        .isBeforeOrEqualTo(detected.get().plus(margin));
            }
            assertThat(resolvedAt).as("Q4: resolved within lease + sweep + maxEffectDuration of the kill")
                    .isBeforeOrEqualTo(killedAt.plus(lease).plus(sweep).plus(maxEffect).plus(margin));
        } finally {
            reconciling.shutdownNow();
        }
    }

    private static List<String> childArguments(DataSource dataSource, FakeDownstream downstream, String scope,
            Duration lease, Duration maxEffect) {
        List<String> arguments = new ArrayList<>(DATABASE.connectionArguments(dataSource));
        arguments.addAll(List.of(downstream.uri().toString(), scope, Long.toString(lease.toMillis()),
                Long.toString(maxEffect.toMillis())));
        return arguments;
    }

    /** Waits until the lease renewer of the child moved the lease past {@code claimedUntil}. */
    private static void awaitRenewal(ActionJournal journal, String scope, Instant claimedUntil) {
        long deadline = System.nanoTime() + CHILD_TIMEOUT.toNanos();
        while (!row(journal, scope).leaseUntil().isAfter(claimedUntil)) {
            assertThat(System.nanoTime()).as("no lease renewal within " + CHILD_TIMEOUT).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10)); // polling the row, not synchronization
        }
    }

    /** Polls the row until it is no longer unresolved or the database time passes {@code giveUp}. */
    private static ActionRecord awaitResolution(ActionJournal journal, String scope, DataSource dataSource,
            Instant giveUp) {
        while (true) {
            ActionRecord row = row(journal, scope);
            if (row.state() != ActionState.EXECUTING && row.state() != ActionState.UNKNOWN
                    || databaseNow(dataSource).isAfter(giveUp)) {
                return row;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50)); // polling the row, not synchronization
        }
    }

    private static ActionRecord row(ActionJournal journal, String scope) {
        return journal.findByProviderCallId(ActionKey.of(scope, RecoveryTimingChild.TOOL).scopeHash(),
                RecoveryTimingChild.CALL_ID).orElseThrow().action();
    }

    private static Instant later(Instant first, Instant second) {
        return first.isAfter(second) ? first : second;
    }

    private static Instant databaseNow(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("select clock_timestamp()");
             ResultSet resultSet = statement.executeQuery()) {
            resultSet.next();
            return resultSet.getObject(1, OffsetDateTime.class).toInstant();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
