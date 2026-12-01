# ADR 0011: Fleets and monthly card spend limits

- Status: Accepted
- Date: 2026-12-01

## Context

Operators want to give RFID cards to drivers and to fleets (a company's cards) with a monthly budget: a
card, or all cards of a fleet together, may spend up to a limit per calendar month. The gateway already
answers Authorize/StartTransaction from the Redis set `chargeflow:cards`, which session-service fills
from its table `auth_card`. Prices are known only after billing-service has priced a finished session
and published the `ChargeDetailRecord` on `billing.cdr-created`; that record carries the session id but
no card.

## Decision

1. **Enforcement lives in session-service.** It already owns `auth_card` and the Redis card set, and it
   owns `charging_session`, which maps the CDR's `sessionId` to the card (`id_tag`). A new listener in
   the consumer group `session-service-spend` consumes `billing.cdr-created`. Billing stays a pure
   pricing service that knows nothing about cards, and the gateway is unchanged: a card over its limit
   is simply not in the Redis set, so it is rejected like a blocked card.
2. **Tables** (migration V4): `fleet (id, name UNIQUE, monthly_limit NUMERIC(12,2) NULL, currency)`;
   `auth_card` gains `owner_name`, `fleet_id`, `monthly_limit`, `currency` and the status
   `LIMIT_REACHED`; `card_spend (id_tag, period_start, currency, amount)` holds the spend per card,
   month and currency; `cdr_applied (cdr_id)` records every counted CDR. A limit without a currency is
   rejected by a check constraint.
3. **Soft limits.** The limit is checked when a CDR arrives, i.e. after the session that crossed it has
   finished. A session that is running when the limit is reached is not stopped (there is no
   RemoteStopTransaction; the backend sends no commands to stations), and a card may start a session
   with 0.01 left that then costs much more. The overshoot is bounded by one session per card, plus, for
   a fleet, one session per card that is charging at the moment the limit is crossed. Hard limits would
   need a pre-authorized amount per session and remote stop, which the product does not have.
4. **Blocked at spend >= limit.** Equality blocks, so a limit of 0.00 blocks the card at once.
5. **Calendar month in UTC.** A CDR counts toward the month of its `createdAt` in UTC; the status is
   evaluated against the current UTC month. The month boundary is midnight UTC on the first, which is
   01:00 or 02:00 in Central Europe; one fixed boundary is simpler to explain and test than a
   per-card time zone.
6. **Currency rule.** There is no currency conversion. Spend is recorded per currency and a CDR counts
   only toward a limit in its own currency; a CDR in another currency is logged at WARN and not
   counted toward that limit. (This is why `card_spend` has a `currency` column in its primary key,
   beyond the `(id_tag, period_start)` of the plan: without it, amounts in different currencies would be
   added up, or a limit set or re-denominated mid-month would see a wrong month-to-date figure.)
7. **Statuses.** `BLOCKED` is an operator decision and the evaluator never changes it.
   `LIMIT_REACHED` is set and cleared only by the evaluator: it is cleared when the spend of the current
   month is below the limits again, i.e. in a new month (`CardReconciler`, cron `0 0 * * * *` in UTC,
   so within seconds of midnight UTC on the first, and once at startup), or
   right after an operator raises or removes a limit (`PUT /admin/cards/{idTag}` re-evaluates the card,
   its fleet and, after a fleet move, the old fleet). Only `ACCEPTED` cards are in the Redis set; the
   startup sync and the reconciler share that one query.
8. **One transaction per evaluation, under an advisory lock.** The listener reads the card, takes
   `pg_advisory_xact_lock` on its group (the fleet id, or the card's id tag when it has no fleet), then
   inserts the CDR id into `cdr_applied` (a redelivery or replay stops here), adds the amount to
   `card_spend`, sums the card's and the fleet's spend and updates the status of every card of the group
   whose status changed, all in one transaction. The lock matters for fleets: the CDRs of two cards of
   one fleet have different keys (session ids), so they can be applied at the same time on two listener
   threads; under READ COMMITTED each transaction would miss the other's uncommitted spend and both
   cards would stay accepted although the sum is over the limit (the integration test reproduces this
   when the lock is removed). The admin PUT takes the same locks (old and new group, in a fixed order).
9. **Redis after the commit.** The changed cards are added to or removed from the Redis set after the
   transaction has committed, from their committed status. A Redis failure is logged and never rolls
   back the database; the hourly reconciler rebuilds the set from the table.
10. **A CDR whose session is unknown** cannot happen in the normal flow (the session commits before
   `session.completed` is published, and billing prices only after that). It is treated as an ordinary,
   bounded failure: retried for `chargeflow.session.retry.max-elapsed` and then sent to
   `billing.cdr-created.dlt` (ADR 0008), from where it can be replayed. It is deliberately not
   classified as transient, which would pause the whole consumer indefinitely. A session without a card,
   or a card missing from `auth_card`, is logged at WARN and skipped without being marked applied, so a
   replay after fixing the data still counts it.

## Consequences

- Limits lag by the billing pipeline (seconds) and are exceeded by the overshoot described above; the
  ADR and the admin API documentation say "soft limit".
- Fleet spend is the spend of the fleet's current members: a card that moves to another fleet takes its
  month-to-date spend with it.
- Between a commit and its Redis write, or if two updates of one card reach Redis out of order, the set
  can be briefly stale; the reconciler bounds that to an hour.
- `cdr_applied` and `card_spend` grow without a retention job, like `processed_event`.
- Operators manage cards through `POST /admin/fleets`, `PUT /admin/cards/{idTag}` and
  `GET /admin/cards` (role `admin` for writes, ADR 0010).
