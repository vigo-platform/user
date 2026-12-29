# Coach finance — unified API contract (User service)

**Status:** Implemented in User; requires deployment of migration V40 and the updated User service. Replaces the old separate manual/online report URLs. All public endpoints below belong to User, under the existing `/api/v1/coaches/**` Gateway route. Order remains the authority for Vigo checkout settlements and classifications.

## 1. Endpoints

| Method | Path | Successful response |
| --- | --- | --- |
| GET | `/api/v1/coaches/me/finance/payments` | `200` with the unified report below |
| POST | `/api/v1/coaches/me/finance/payments/manual` | `201` with the manual receipt DTO (`200` for identical idempotent retry) |
| POST | `/api/v1/coaches/me/finance/payments/manual/{receiptId}/reverse` | `200` with the same manual receipt DTO, status `REVERSED` |

All responses use the existing Vigo JSON envelope (`success`, `data`); failures use the usual `code`, `message`, `messageFa`, `data` fields. All requests require a valid Bearer access token with authoritative `COACH` role. Derive coach ID from the token; never accept an arbitrary coach ID. Return `Cache-Control: no-store`.

## 2. Single report request

```http
GET /api/v1/coaches/me/finance/payments?source=ALL&from=2026-12-28T20%3A30%3A00.000Z&to=2026-12-29T20%3A30%3A00.000Z&granularity=DAY&page=0&size=20&athletePage=0&athleteSize=20
```

| Query field | Type / default | Semantics |
| --- | --- | --- |
| `source` | `ALL` (default), `VIGO`, `MANUAL` | Both sources, Vigo only, or manually recorded only |
| `from`, `to` | ISO-8601 instants, required | `paidAt >= from && paidAt < to`; valid range, max 366 calendar days in Tehran |
| `coachAthleteId` | positive roster ID, optional | Same athlete filter for both sources; server resolves linked account and historical records. An unlinked roster athlete has no Vigo rows. Archived roster athletes are readable. |
| `method` | `CASH`, `CARD_TRANSFER`, `BANK_TRANSFER`, `OTHER`, `CHECKOUT`, optional | Checkout applies to Vigo rows; remaining methods apply to manual rows |
| `status` | `RECORDED`, `REVERSED`, `SETTLED`, optional | Status filter applies to all report sections. Omit for all. |
| `settlementKind` | `REAL`, `TEST`, `UNKNOWN`, optional | Matches only Vigo rows; frontend exposes this filter in the Vigo tab |
| `granularity` | `DAY` (default), `WEEK`, `MONTH` | Timeline bucket granularity |
| `page`, `size` | zero-based page (0), size (20; 1–100) | Payment history pagination |
| `athletePage`, `athleteSize` | zero-based page (0), size (20; 1–100) | Independent grouping pagination |

All filters are intersected and applied to the four sections before aggregation or pagination. Incompatible source/filter combinations may produce an empty report; never silently ignore a filter. Sort payment history by `paidAt DESC`, then `source`, `id DESC` for stable ties. Sort groups by `totalReceivedAmount DESC`, then stable athlete identity. Paginate **after** combining sources; never merge already-paginated source lists. If a requested page no longer exists, return the last valid page (0 when empty), with its actual `page`, requested `size`, exact `totalElements` and `totalPages = ceil(totalElements/size)`.

## 3. Complete example response — `200 OK`

Example: one day, four records (one real Vigo checkout, one test checkout, one active manual receipt, one reversed receipt), all for one athlete. The received total is 7,500,000 IRR, not 9,000,000 IRR.

```json
{
  "success": true,
  "data": {
    "currency": "IRR",
    "summary": {
      "totalReceivedAmount": "7500000",
      "manualGrossAmount": "3000000",
      "manualReversedAmount": "500000",
      "manualNetAmount": "2500000",
      "vigoRealAmount": "5000000",
      "vigoTestAmount": "1000000",
      "vigoUnknownAmount": "0",
      "count": 4
    },
    "series": {
      "timezone": "Asia/Tehran",
      "granularity": "DAY",
      "buckets": [
        {
          "start": "2026-12-28T20:30:00.000Z",
          "end": "2026-12-29T20:30:00.000Z",
          "totalReceivedAmount": "7500000",
          "manualGrossAmount": "3000000",
          "manualReversedAmount": "500000",
          "manualNetAmount": "2500000",
          "vigoRealAmount": "5000000",
          "vigoTestAmount": "1000000",
          "vigoUnknownAmount": "0",
          "count": 4
        }
      ]
    },
    "payments": {
      "items": [
        {
          "id": 901,
          "source": "VIGO",
          "coachAthleteId": 81,
          "athleteId": 501,
          "athleteName": "Sample athlete",
          "amount": "5000000",
          "currency": "IRR",
          "method": "CHECKOUT",
          "paidAt": "2026-12-29T14:00:00Z",
          "status": "SETTLED",
          "settlementKind": "REAL",
          "plan": { "planId": 42, "title": "Fitness plan" },
          "subscriptionActivationStatus": "ACTIVATED"
        },
        {
          "id": 901,
          "source": "MANUAL",
          "coachAthleteId": 81,
          "athleteId": 501,
          "athleteName": "Sample athlete",
          "amount": "2500000",
          "currency": "IRR",
          "method": "CARD_TRANSFER",
          "paidAt": "2026-12-29T13:00:00Z",
          "createdAt": "2026-12-29T13:05:00Z",
          "status": "RECORDED",
          "note": "Payment outside Vigo",
          "reversedAt": null,
          "reversalReason": null
        },
        {
          "id": 902,
          "source": "VIGO",
          "coachAthleteId": 81,
          "athleteId": 501,
          "athleteName": "Sample athlete",
          "amount": "1000000",
          "currency": "IRR",
          "method": "CHECKOUT",
          "paidAt": "2026-12-29T12:00:00Z",
          "status": "SETTLED",
          "settlementKind": "TEST",
          "plan": { "planId": 43, "title": "Test plan" },
          "subscriptionActivationStatus": "ACTIVATED"
        },
        {
          "id": 903,
          "source": "MANUAL",
          "coachAthleteId": 81,
          "athleteId": 501,
          "athleteName": "Sample athlete",
          "amount": "500000",
          "currency": "IRR",
          "method": "CASH",
          "paidAt": "2026-12-29T11:00:00Z",
          "createdAt": "2026-12-29T11:05:00Z",
          "status": "REVERSED",
          "note": null,
          "reversedAt": "2026-12-29T11:10:00Z",
          "reversalReason": "Duplicate entry"
        }
      ],
      "page": 0,
      "size": 20,
      "totalElements": 4,
      "totalPages": 1
    },
    "byAthlete": {
      "items": [
        {
          "coachAthleteId": 81,
          "athleteId": 501,
          "athleteName": "Sample athlete",
          "totalReceivedAmount": "7500000",
          "manualGrossAmount": "3000000",
          "manualReversedAmount": "500000",
          "manualNetAmount": "2500000",
          "vigoRealAmount": "5000000",
          "vigoTestAmount": "1000000",
          "vigoUnknownAmount": "0",
          "count": 4
        }
      ],
      "page": 0,
      "size": 20,
      "totalElements": 1,
      "totalPages": 1
    }
  }
}
```

### Response rules and business logic

- Always return the same response shape for all three sources, including all seven amount keys in `summary`, every `series.buckets` item and every `byAthlete.items` item. Keys for excluded sources must be `"0"`; empty reports return zero totals and empty pages. The frontend does not substitute zeros for missing/malformed backend data.
- Return exact decimal **integer strings in IRR** for every amount and aggregate; the frontend formats them as toman without floating-point loss. IDs and counts are nonnegative safe JSON integers (IDs positive). Manual amount must be positive; a zero-amount settled Vigo order is permitted.
- `manualGrossAmount`: sum of original matching manual receipts, including reversed receipts. `manualReversedAmount`: sum of matching reversed receipts. `manualNetAmount = manualGrossAmount - manualReversedAmount`. Reversal changes the original receipt's reporting bucket, not the current day; this is a current-state report, not a cash-flow/refund ledger.
- Only settled Order records from this coach's purchase ledger qualify for the Vigo stream. `paidAt` is the authoritative `settledAt`, not order creation or subscription activation. `vigoRealAmount`, `vigoTestAmount`, `vigoUnknownAmount` are separate mutually exclusive sums; all fake-payment settlements are `TEST`. Do not classify unknown legacy payments as real. Do not mix unpaid/cancelled orders into the settled history.
- `totalReceivedAmount = manualNetAmount + vigoRealAmount`. Excludes reversed, test and unknown payments. This is gross real Vigo settlement + net manually recorded receipts, not payout, profit, fee-adjusted revenue, tax reporting or a bank-confirmed manual balance. No double-counting the same Vigo transaction as a manual payment; manual entries are for payments outside Vigo.
- `count` is the number of matching payment records, including reversed/test/unknown when selected. Must equal `payments.totalElements`. Aggregates cover all matching records (not just visible pages). Series bucket amounts/counts must add up to the summary. Zero-fill time buckets with half-open bounds clipped to the selected period, in ascending order, Tehran calendar days / Saturday-start weeks / Gregorian months. No bucket overlap.
- `id` is the source-local numeric receipt ID (`MANUAL`) or Order ID (`VIGO`); `source + id` is the unique row key. `coachAthleteId` is the coach's roster ID, `athleteId` is the linked user/account ID. A manual athlete may have `athleteId: null`; a legacy Vigo purchase not associated with a roster may have `coachAthleteId: null`. At least one ID must be present. Include `athleteName` (nullable when unknown); group the same linked/roster athlete together across sources, using the coach's canonical roster ID where available, otherwise user ID. Never group unrelated null IDs together. `byAthlete.totalElements` counts distinct groups, not payments.
- Always include the source-specific fields shown in the example. For a manual receipt, `reversedAt` is null until reversed; `note`, `reversalReason`, `athleteName` may be null. For Vigo, `plan` is the original order quote (not the currently edited title/price), `subscriptionActivationStatus` can be `PENDING`, `ACTIVATED` or null. Archived/deleted subscriptions and plans must not erase the financial history.

## 4. Record manual payment

```http
POST /api/v1/coaches/me/finance/payments/manual
Content-Type: application/json
```

```json
{
  "coachAthleteId": 81,
  "amount": 2500000,
  "currency": "IRR",
  "method": "CARD_TRANSFER",
  "paidAt": "2026-12-29T13:00:00Z",
  "note": "Payment outside Vigo",
  "idempotencyKey": "07c4cf5d-49ff-45d2-8e02-bb4d04e3df9e"
}
```

`note` optional, max 500 characters. Amount must be positive integer IRR (`<= 9007199254740991`), date valid/non-future, method one of manual methods. Require active, owned roster athlete; unlinked is allowed. Return `201` with `success: true` and `data` equal to a single `MANUAL` row as above, including the generated ID and server timestamps. Preserve identical-request idempotency per coach; reject reused key with a different payload as `409 IDEMPOTENCY_CONFLICT`. Do not create an order, purchase, or subscription.

## 5. Reverse manual receipt (audit-preserving)

```http
POST /api/v1/coaches/me/finance/payments/manual/901/reverse
Content-Type: application/json
```

```json
{
  "reason": "Duplicate entry",
  "idempotencyKey": "01fcbc0c-398a-412d-8fe7-7adbaed965ac"
}
```

Reason required, 1–500 trimmed characters. Return `200` with the complete original manual receipt DTO, updated `status: "REVERSED"`, `reversedAt` and `reversalReason`. Do not modify the amount or original paid date, delete the record, refund money, or modify subscription/payment status in Order. Reversing an owned receipt is allowed even if the athlete/subscription has since been archived/ended/deleted. Identical replay returns success; otherwise a second reversal is a `409 PAYMENT_ALREADY_REVERSED`. Never apply this operation to Vigo payments. Preserve audit actor and timestamp on the server.

## 6. Backend integration and errors

- User owns manual receipts and public coach finance authorization; Order owns checkout settlements. Recommended: build a coach-scoped User read projection of settled orders from an internal authenticated Order event/API, keyed by immutable Order ID, with idempotent upsert, backfill, and reconciliation. Use this projection plus manual receipts in a single consistent DB read/transaction for all sections. An alternative is internal authenticated service aggregation, but it must correctly merge and aggregate the entire filtered result before pagination. Do not call Order public athlete endpoints using a coach token.
- Implement the 3 explicit Spring Security route/method rules for `ROLE_COACH`, keep deny-by-default, and enforce coach ownership again in service/repository queries. Unknown/foreign athlete or receipt: `404 NOT_FOUND`. Unauthenticated: `401 UNAUTHORIZED`. Wrong role: `403 FORBIDDEN`. Invalid queries/payload: `400 INVALID_REQUEST` (or `422`), idempotency/receipt conflicts: `409` as above. If reliable merged data is unavailable, return `503 FINANCE_REPORT_UNAVAILABLE`, not a partial report with misleading zero totals. A manual-only report need not depend on Order.
- The backend contract must be deployed before the frontend can read or mutate financial records. No new Gateway prefix or frontend environment variable is needed; finance remains enabled by default. Existing `VITE_COACH_FINANCE_ENABLED=false` can explicitly hide the UI if deployment is incomplete.
- The frontend calls only the single report endpoint for each filter/pagination change, plus receipt mutation endpoints as needed. The default source is `ALL`. It passes roster IDs (not user IDs) and refreshes the report after successful manual mutations. It aborts obsolete requests and does not fall back to the old separate reporting URLs.
- Verify exact report totals, source/status/method/date filters, linked/unlinked/archived athletes, pagination and deterministic ties, concurrency/idempotency and unauthorized access with real backend integration tests. Frontend contract tests alone do not prove actual backend deployment.


## 7. User implementation and rollout

- `V40__coach_finance.sql` creates the manual receipts ledger, indexes, and unified view. The existing immutable purchase quote and independently persisted settlement evidence feed the Vigo slice. The migration backfills only matching previously activated checkout purchases as `UNKNOWN`, never `REAL`.
- User's current Order gRPC activation callback comes exclusively from fake-payment. The settlement evidence is stored as `TEST` in a separate committed transaction before activation, so failed activation remains visible as `PENDING` and retries cannot change the first settlement. Archived/deleted subscriptions remain in the ledger.
- The current Order contract does not convey settlement classification or expose a reconciliation API. A settlement whose callback has never reached User cannot be detected from User's data; retry the Order payment flow to deliver the callback. Before enabling real payments, Order must provide authenticated settlement classification and durable delivery/reconciliation; until then no new checkout is classified REAL. No Order/Gateway code was changed.
- All report queries operate against one PostgreSQL REPEATABLE READ transaction. Filtering and aggregation execute in the database, and only the requested pages and bounded timeline are returned. The calendar uses Asia/Tehran with Saturday-start weeks; all date filters are half-open.
- Manual creation requires a currently active (not archived), owned roster entry. Identical idempotent retries remain valid after archival or reversal and return the current stored receipt. Notes and reversal reasons are trimmed; blank notes become null. Timestamps are persisted at PostgreSQL microsecond precision. Idempotency keys are scoped to coach and operation. Writes serialize on that coach's profile row; uniqueness is also enforced by the database. Manual entries and reversals never touch Order or subscription records.
- API validation follows existing User conventions: malformed fields may return `VALIDATION_FAILED`, whereas domain filter and manual method violations return `INVALID_REQUEST`. Both use HTTP 400. SQL report failures are returned as `503 FINANCE_REPORT_UNAVAILABLE`.
- Deploy User with Flyway enabled. No new environment variable or Gateway prefix is required. Bruno requests are in `api-collection/service/Coach Finance/`. The report does not call Order at read time.
