package io.github.oleksiifenin.raa.postgres;

import io.github.oleksiifenin.raa.core.ActionKey;
import io.github.oleksiifenin.raa.core.ActionPolicy;
import io.github.oleksiifenin.raa.core.JournaledPolicy;
import io.github.oleksiifenin.raa.core.LookupResult;
import io.github.oleksiifenin.raa.core.ReliableActions;
import io.github.oleksiifenin.raa.core.ToolCall;
import io.github.oleksiifenin.raa.testkit.FakeDownstream;
import io.github.oleksiifenin.raa.testkit.FaultInjector;
import io.github.oleksiifenin.raa.testkit.FaultPoint;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The process {@link RecoveryTimingTest} kills (Q4): one {@code RECONCILABLE} refund with its lease renewer running,
 * which applies its effect downstream and then stops at {@link FaultPoint#AFTER_RESPONSE_BEFORE_RECORD} until it is
 * killed.
 *
 * <p>Arguments: {@code <jdbc url> <user> <password> <downstream uri> <scope> <lease millis> <max effect millis>}.
 */
public final class RecoveryTimingChild {

    static final String TOOL = "refund";
    static final String CALL_ID = "call-1";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);

    private RecoveryTimingChild() {
    }

    public static void main(String[] args) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(args[0]);
        dataSource.setUser(args[1]);
        dataSource.setPassword(args[2]);
        URI downstream = URI.create(args[3]);
        String scope = args[4];
        Duration lease = Duration.ofMillis(Long.parseLong(args[5]));
        Duration maxEffect = Duration.ofMillis(Long.parseLong(args[6]));
        HttpClient http = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();
        FaultInjector injector = new FaultInjector(FaultPoint.AFTER_RESPONSE_BEFORE_RECORD, System.out);

        ReliableActions actions = ReliableActions.builder(PostgresActionJournal.create(dataSource))
                .tool(TOOL, policy(scope, maxEffect, http, downstream)).lease(lease).storeKeyText(true).build();
        actions.leaseRenewer().start();
        Map<String, Object> arguments = Map.of("orderId", "order-42", "amount", new BigDecimal("30"));
        actions.runner().run(new ToolCall(TOOL, "{\"orderId\":\"order-42\",\"amount\":30}", arguments, CALL_ID, scope),
                context -> {
                    String response = send(http, HttpRequest.newBuilder(URI.create(downstream + "/effects"))
                            .timeout(HTTP_TIMEOUT).header(FakeDownstream.IDEMPOTENCY_KEY_HEADER,
                                    context.idempotencyKey())
                            .POST(HttpRequest.BodyPublishers.ofString("{\"orderId\":\"order-42\"}")).build())
                            .body();
                    injector.reach(FaultPoint.AFTER_RESPONSE_BEFORE_RECORD); // parks until the parent kills
                    return response;
                });
        throw new IllegalStateException("the call returned; the fault point should have stopped it");
    }

    /** The policy of the child and of the test's reconciler: the same key, lookup and maximum effect duration. */
    static JournaledPolicy<?> policy(String scope, Duration maxEffect, HttpClient http, URI downstream) {
        return ActionPolicy.reconcilable((key, idempotencyKey) -> {
            HttpResponse<String> response;
            try {
                response = send(http, HttpRequest.newBuilder(URI.create(downstream + "/effects/" + idempotencyKey))
                        .timeout(HTTP_TIMEOUT).GET().build());
            } catch (IllegalStateException e) {
                return new LookupResult.Unreachable(e.getMessage());
            }
            if (response.statusCode() == 200) {
                return new LookupResult.Found(response.body());
            }
            return response.statusCode() == 404
                    ? new LookupResult.NotFound()
                    : new LookupResult.Unreachable("HTTP " + response.statusCode());
        }).key((call, args) -> ActionKey.of(scope, call.toolName(), args.string("orderId")))
                .maxEffectDuration(maxEffect).deadline(Duration.ofMinutes(15));
    }

    private static HttpResponse<String> send(HttpClient http, HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("request failed: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
