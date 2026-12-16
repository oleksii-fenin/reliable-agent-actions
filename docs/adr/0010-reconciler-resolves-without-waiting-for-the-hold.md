# ADR-0010: The reconciler resolves a dead attempt without waiting for a sweep or the hold

* Status: **accepted** (2026-11-28)
* Deciders: project author ("Исправить (ADR)", 2026-11-28), after the Q4 analysis of 2026-11-27
* Related: `docs/DESIGN.md` §2 (Q4), §6 (Reconciler), §13; ADR-0001 (reconciler, database time)

## Context

Q4 promises: after a process dies during the effect, the dead attempt is detected within 45 s (lease 30 s + sweep
15 s) and a `RECONCILABLE` action is resolved within 45 s + `maxEffectDuration` + the lookup. A probe on the in-memory
journal (lease 30 s, a run every 15 s at every phase, a lookup that finds the effect; 2026-11-27) showed that detection
holds and resolution does not:

| `maxEffectDuration` | resolved at the latest | Q4 bound |
|---|---|---|
| 3 s | 60 s | 48 s + lookup |
| 10–45 s | 60 s | 55–90 s + lookup |
| 60 s | 180 s | 105 s + lookup |
| 120 s | 180 s | 165 s + lookup |

Two causes, both in `Reconciler.runOnce`:

1. A run that finds an expired lease only marks the attempt `UNKNOWN`; the lookup waits for the next run, one sweep
   later.
2. A run that takes an `UNKNOWN` row before its lookup window (`started_at + maxEffectDuration`) leaves it alone, and
   the row stays reserved for the whole hold of `takeReconcileBatch` (2 minutes), long after the window opened. The
   same happens to a row the runner moved to `UNKNOWN` (an indeterminate error) before its window.

The journal cannot release a taken row early: the storage contract has no operation for it.

## Decision

1. A run that takes an attempt with an expired lease handles it as `UNKNOWN` in the same run: it decides the step
   (lookup, deferral, escalation) first, while the row is still `EXECUTING` and reserved by the take, then marks it
   `UNKNOWN` (`markUnknownIfLeaseExpired`) and applies the step. Marking first would set `resolve_after = now` and
   free the row during the lookup, so a second reconciler could look it up at the same time and an unreachable lookup
   would count twice (found by the review). A lookup runs only after the lookup window opened, and from then on the
   lease renewer no longer renews, so a renewal cannot overtake the mark; if the mark does not land (a late record
   of the attempt), the step is dropped. The claim resets `lookup_failures` for every attempt, so the taken row's
   values are those of the `UNKNOWN` row.
2. The storage contract gets `ActionJournal.deferToLookupWindow(KeyAttempt)`: on the attempt's row, if it is
   `UNKNOWN`, `resolve_after = greatest(clock_timestamp(), started_at + max_effect_duration)`; nothing else changes
   (`updated_at` neither). The reconciler calls it for an `UNKNOWN` row whose lookup window has not opened, so the row
   is taken again by the first run after the window opens.
3. The method is a default method that returns `false` and changes nothing: a journal written for 0.1.0 still compiles
   and works, and its rows wait for the hold as before. `raa-journal-tck` requires it from 0.1.1 on, so a journal
   that passes the TCK implements it. `PostgresActionJournal` and `InMemoryActionJournal` implement it, and core's
   `ObservedJournal` passes it on.

The bound becomes: detected ≤ lease + sweep; resolved ≤ max(lease, time left of the window at the kill) + sweep +
lookup. That is within the Q4 measure for every `maxEffectDuration`. "Lookup" includes the rows ahead in the same
batch: a run handles up to 20 rows, each lookup bounded by its `lookupTimeout`.

## Alternatives

| Option | Why not |
|---|---|
| Correct the Q4 measure in DESIGN instead | Keeps a recovery delay of up to `maxEffectDuration` + 2 minutes that no setting removes |
| A new `Resolution` variant ("defer") | A journal written for 0.1.0 would get a variant it does not know; with a default method it keeps its old behaviour |
| `takeReconcileBatch` skips `UNKNOWN` rows before their window | The journal does not know whether the tool has a lookup, and rows without one (at-most-once escalation, deadline) must not wait for the window |
| `markUnknownIfLeaseExpired` sets `resolve_after` to the window end | Fixes only the rows the reconciler marked, not the ones the runner moved to `UNKNOWN`, and delays the escalation of rows without a lookup |
| A shorter hold | The hold covers a batch of lookups at their timeout (20 × 5 s); shorter, two reconcilers could look up the same row |

## Consequences

* The SPI grows by one method. A third-party journal that does not override it stays correct but slower to recover.
* Two short windows remain in which another reconciler can take the row while this run still writes it: between the
  mark and the resolution (two short transactions, no lookup in between), and after a run that took longer than the
  hold (a late resolution or deferral then lands on a row another run took). Both existed for resolutions before;
  the effect is a duplicate lookup (a read) and, for two unreachable lookups, one extra count towards the escalation.
* Q4 gets a test with killed processes and database time (`RecoveryTimingTest`). In every build it runs with short
  leases and sweeps; nightly it runs with the defaults (lease 30 s, sweep 15 s).
* The time an `UNKNOWN` row waits for its window is no longer capped by the hold. With a `maxEffectDuration` above
  2 minutes, the row is not taken every 2 minutes in vain any more.
