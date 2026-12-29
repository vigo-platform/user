# Subscription basic information API

Basic information is separate from the existing assessment form and is stored per subscription, not globally in the athlete profile. Every new subscription requires it, regardless of coach-selected services.

## Fields

All three are mandatory when entering basicInfo.

| Field | Type | Validation |
| --- | --- | --- |
| `ageYears` | integer | 1–120 |
| `heightCm` | number | 30–300 cm, up to 2 decimal places |
| `weightKg` | number | 1–700 kg, up to 2 decimal places |

These are broad input validation bounds, not recommended health values.

## 1. Online purchase — ATHLETE

`POST /api/v1/users/me/plans/{planId}/purchase`

```json
{
  "idempotencyKey": "7ebda44d-e116-4cfd-a29a-c31e9333c7c4",
  "basicInfo": {"ageYears": 28, "heightCm": 178.5, "weightKg": 75.2}
}
```

Alternatively send the key in the `Idempotency-Key` header and include `basicInfo` in the body. The response remains HTTP 200, `data: {"orderId":9001}`. Basic info is validated and persisted before calling Order and copied into the subscription on verified settlement. Retry with the same key and the same original values. Existing bound orders created before this change remain replayable. Site assessment remains required as before.

## 2. Coach assignment — COACH

`POST /api/v1/coaches/me/athletes/{athleteId}/subscriptions`

Without assessment, the coach must supply the information in the create body:

```json
{
  "planId": 42,
  "assessmentRequired": false,
  "idempotencyKey": "f606bf27-4807-4064-8fde-645e3b17d252",
  "basicInfo": {"ageYears": 28, "heightCm": 178.5, "weightKg": 75.2}
}
```

With assessment, omit basicInfo (the coach cannot submit on the athlete's behalf):

```json
{
  "planId": 42,
  "assessmentRequired": true,
  "idempotencyKey": "f606bf27-4807-4064-8fde-645e3b17d253"
}
```

Both return HTTP 201 with the existing subscription summary, plus `basic_info_status` and `basic_info_responder`. In the second flow, the athlete uses the separate endpoint below after the account is linked. They may submit basic info and assessment in either order. Both must be completed before personal program delivery. The subscription date/expiration calculation is unchanged.

## 3. Read / update information

| Method | Path | Authorization |
| --- | --- | --- |
| GET | `/api/v1/users/me/subscriptions/{subscriptionId}/basic-info` | Linked owning ATHLETE |
| PUT | `/api/v1/users/me/subscriptions/{subscriptionId}/basic-info` | Owning ATHLETE, only when responder = ATHLETE |
| GET | `/api/v1/coaches/me/subscriptions/{subscriptionId}/basic-info` | Approved owning COACH |
| PUT | `/api/v1/coaches/me/subscriptions/{subscriptionId}/basic-info` | Approved owning COACH, only when responder = COACH |

PUT replaces all three fields (also supports corrections while the subscription is active and not expired, including scheduled starts). The coach and linked athlete can read their own non-deleted subscription data, including history. No other coach or athlete can access it. Measurements are not included in list/dashboard payloads.

PUT body:

```json
{"ageYears": 28, "heightCm": 178.5, "weightKg": 75.2}
```

GET/PUT success: HTTP 200, standard envelope, Cache-Control: no-store. Example data:

```json
{
  "subscriptionId": 301,
  "status": "COMPLETED",
  "responder": "ATHLETE",
  "basicInfo": {"ageYears": 28, "heightCm": 178.5, "weightKg": 75.2}
}
```

Status:
- `REQUIRED`: missing on a new subscription; basicInfo is null.
- `COMPLETED`: all fields present.
- `NOT_REQUIRED`: grandfathered pre-migration subscription with no data; basicInfo is null. The assigned responder may still provide it.

## 4. Coach athlete measurement history (chart)

`GET /api/v1/coaches/me/athletes/{athleteId}/basic-info/history`

COACH only; `athleteId` is the coach's roster entry ID (`roster_athlete_id`), not the user account ID. The coach must be approved and active. No body, filters or pagination. HTTP 200, standard envelope, `Cache-Control: no-store`. Example `data`:

```json
{
  "rosterAthleteId": 10,
  "points": [
    {"subscriptionId": 301, "planId": 42, "planTitle": "Workout", "startsAt": "2026-10-01T08:00:00Z", "ageYears": 28, "heightCm": 178.5, "weightKg": 78.2},
    {"subscriptionId": 315, "planId": 42, "planTitle": "Workout", "startsAt": "2026-12-01T08:00:00Z", "ageYears": 28, "heightCm": 178.5, "weightKg": 75.2}
  ]
}
```

- One point per subscription with complete basic information and a known start date, regardless of program publication or plan services. Includes both online purchases and coach assignments (even when the roster entry has no linked account), including expired, cancelled and scheduled terms.
- Only subscriptions belonging to the authenticated coach and the specified roster entry are included. Online purchases are matched via the roster's linked user account; direct assignments via their roster ID. Other coaches' subscriptions, soft-deleted subscriptions, pending payments and subscriptions without complete measurements are excluded.
- Sorted by `startsAt` ascending, then `subscriptionId` ascending. Repeated start dates are not deduplicated. `startsAt` is the subscription start timestamp (UTC), not the date the data was entered or corrected. The endpoint returns the current saved basic info for each subscription, not a revision log. Future scheduled starts may be filtered out by the UI when rendering historical trends.
- Plot `startsAt` on the X-axis and `weightKg`, `heightCm` or `ageYears` on separate Y-axes/charts. Values are JSON numbers. Use `subscriptionId` as the point key, and `planTitle` in the tooltip.
- An owned roster entry with no points gets HTTP 200 with `points: []`. Unknown or foreign roster entries return 404 `NOT_FOUND`. Wrong or unapproved role returns 403 `FORBIDDEN`. There is no athlete-side history endpoint.

## 5. UI integration

- Coach subscription summary and dynamic program overview: `basic_info_status`, `basic_info_responder`.
- Athlete subscription list: `basicInfoStatus`, `basicInfoResponder`.
- Workflow: `WAITING_FOR_BASIC_INFO` takes precedence over `WAITING_FOR_ASSESSMENT` on started, undelivered subscriptions.
- Coach `can_send_program` and `can_publish` remain false until both applicable prerequisites are met.
- Both private file upload/publication and dynamic publication enforce the prerequisites server-side. Private dynamic drafts may be saved while waiting.
- Athlete dashboard: `actionRequired.pendingBasicInfo`. Coach dashboard: `statistics.waitingForBasicInfo`. Existing program-pending counts exclude terms waiting for basic info.

## Errors

| HTTP | Code | Meaning |
| --- | --- | --- |
| 400 | BASIC_INFO_REQUIRED | Missing required object on new purchase or assignment without assessment |
| 400 | BASIC_INFO_ATHLETE_ONLY | Coach attempted to provide info on an assignment with assessment |
| 400 | VALIDATION_FAILED | Missing/invalid individual fields or invalid JSON |
| 403 | FORBIDDEN | Wrong responder or wrong role |
| 404 | NOT_FOUND | Foreign, unknown or soft-deleted subscription |
| 409 | BASIC_INFO_REQUIRED | Personal program delivery attempted before completion |
| 409 | SUBSCRIPTION_CLOSED | Attempted update of expired/cancelled subscription |
| 409 | PURCHASE_KEY_REUSED / ASSIGNMENT_KEY_REUSED | Retry key reused with changed original input |

Flyway V38 adds the basic info fields without fabricating data for old subscriptions. Soft-deletion continues to remove access while preserving stored data. No Order service or assessment schema change is required.
