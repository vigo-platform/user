# Vigo · User Service API Reference

**Frontend integration guide** · API v1 · Flyway V31
**Scope:** coach and athlete dashboards, roster and invitations, plan management, checkout, assessments, shared documents, program delivery, and latest published program.

## 1. Integration contract

- Base URL: `{{base_url}}/api/v1` (Gateway or local User Service). Send `Authorization: Bearer <access_token>` except public requests. The server derives ownership from the authenticated identity.
- All successful JSON responses use the envelope below. Errors use the same structure with `success=false`, an error code, and localized messages. HTTP 204 has no body.
- Times use ISO 8601 (UTC); IRR amounts are **rials**, not tomans. Pagination is zero-based (`page=0&size=20`, size 1–100). Page data contains `page, size, totalElements, totalPages, content`.
- Read casing as documented: dashboards, roster, assessment and athlete subscription responses use camelCase; owned plan and coach delivery responses use snake_case. Managed plan write responses use camelCase.
- Use `Cache-Control` as returned, never persist signed download links or private notes in shared caches, and never send a Storage URL to obtain access.

```json
{
  "success": true,
  "code": "SUCCESS",
  "message": "Operation successful",
  "messageFa": "عملیات موفق بود",
  "data": {"orderId": 9001},
  "timestamp": "2026-12-22T08:00:00Z"
}
```

| Identifier | Meaning |
| --- | --- |
| `athleteId` in coach roster routes | Coach-specific roster row. Valid before signup. |
| `userId` / `athlete_id` | Actual athlete account ID; nullable before linking. |
| `planId` | Reusable plan template, including shared guide. |
| `subscriptionId` | One athlete's term with one coach; owns assessment, drafts, and published files. |
| `file_id` | Storage UUID; not an authorization credential. |

### Recommended frontend flows

| Goal | Request sequence |
| --- | --- |
| Add athlete / invite | R01 → R02 → R03 → optional R08 |
| Create a plan | P17 → P18 (if needed) → P22 → P21 |
| Manual enrollment | R02 or R03 → S55 → S57 |
| Purchase on website | U19 → A01 → settle in Order service → A02 → A04/A05 |
| Coach publishes | S57 → S53 or S44 → S47 for every required service → S50 → S48 |
| Athlete reads program | D02 or A02 → S49 for each published service; S45 for shared guide |
| Coach checks previous delivery | S60 (one GET; no new enrollment or assessment) |

**Bruno IDs:** D = Dashboards; R = Coach Dashboard; P = Coach Plan Setup; U = Public Coaches and Plans; A = Athlete Checkout and Subscriptions; S = Storage Integration. All tables below use full paths relative to the base host (including `/api/v1`). Success status is 200 unless shown otherwise.

## 2. Dashboards

**Business:** role-specific summaries and small actionable lists. No Storage calls, no signed URLs, no private notes on cards. Live means ACTIVE with `startsAt <= now < endsAt`. Expiring means within the next seven days. Count once per subscription, not per file.

| Bruno | Method and path | Access | Response data |
| --- | --- | --- | --- |
| D01 | `GET /api/v1/coaches/me/dashboard` | Approved COACH | Statistics, `actionRequired.lastFivePendingPrograms`, `recentActivity.lastFiveAthletes` |
| D02 | `GET /api/v1/users/me/dashboard` | ATHLETE | Statistics, pending assessments/programs, `recentActivity.lastFivePrograms` across coaches |
| D03 | `GET /api/v1/admin/dashboard` | ADMIN | Statistics and pending applications/profiles |

| Role | Statistics / actions |
| --- | --- |
| Coach | `totalAthletes, connectedAthletes, activeSubscriptions, pendingPrograms, deliveredPrograms, expiringSubscriptions` |
| Athlete | `activeSubscriptions, expiringSubscriptions`; actions: `pendingAssessments, pendingBasicInfo, pendingPrograms` |
| Admin | `totalUsers, totalAthletes, totalCoaches, suspendedUsers, activeSubscriptions, activePlans, newUsersLast7Days`; actions: `pendingCoachApplications, pendingCoachProfiles` |

Coach pending cards include `subscriptionId, rosterAthleteId, athleteId, athleteDisplayName, accountLinked, planId, planTitle, source, workflowStatus, assessmentStatus, endsAt, requiredServices, missingServices, sharedFileAvailable, canPublish, programRevision`. The queue excludes terms waiting on an athlete's assessment. Athlete published cards include `subscriptionId, coachId, coachDisplayName, planId, planTitle, source, programRevision, programAssignedAt, endsAt, publishedServices, sharedFileAvailable`. Open the relevant detail route before writing changes. The three/two/one SELECT budgets were tested with mock identity (authentication excluded).

## 3. Athlete roster and invitations

**Business:** add an athlete before they have an account. A roster entry belongs to a single coach, while the actual account can have multiple coaches. A verified signup can link one unambiguous active roster with an assigned term; ambiguous entries require the selected invitation or a coach connecting the existing account. Do not copy subscriptions on account linking.

| Bruno | Method and path | Input / response |
| --- | --- | --- |
| R01 | `POST /api/v1/coaches/me/athletes/lookup` | `{email}` → lookup status, `canBeAdded, user, athleteId` |
| R02 | `POST /api/v1/coaches/me/athletes` | Names, email/phone, optional description, `sendInvitation` → 201 `{athlete, invitation}` |
| R03 | `GET /api/v1/coaches/me/athletes` | Pagination, `q, source, status, archived, sort` → roster page |
| R04 | `GET /api/v1/coaches/me/athletes/{athleteId}` | Athlete detail |
| R05 | `PATCH /api/v1/coaches/me/athletes/{athleteId}` | Changed identity fields / description; linked identity is protected |
| R06 | `DELETE /api/v1/coaches/me/athletes/{athleteId}` | 204; archive, not delete history |
| R07 | `POST /api/v1/coaches/me/athletes/{athleteId}/restore` | Restore archived row |
| R08 | `POST /api/v1/coaches/me/athletes/{athleteId}/invitations` | 201; issue invitation |
| R09 | `GET /api/v1/coaches/me/athletes/{athleteId}/invitations` | Page, sort, status; athlete-specific history |
| R10 | `GET /api/v1/coaches/me/athlete-invitations` | Page, sort, status, optional q/athleteId |
| R11 | `GET /api/v1/coaches/me/athlete-invitations/{invitationId}` | Invitation detail |
| R12 | `POST /api/v1/coaches/me/athlete-invitations/{invitationId}/resend` | Reissue pending invitation |
| R13 | `POST /api/v1/coaches/me/athlete-invitations/{invitationId}/revoke` | 204; revoke pending invitation |
| R14 | `PUT /api/v1/users/me` | ATHLETE profile update; legacy optional `grantCoachId`. Not required to add an existing athlete. |

R01–R13 require an approved COACH. R14 is a profile route with a legacy permission sample, not a mandatory linking step. Auth owns invitation acceptance and OTP; those Auth-service endpoints are outside this User Service reference.

```json
{
  "firstName": "Ali",
  "lastName": "Amini",
  "email": "athlete@example.test",
  "phoneNumber": "+989121234567",
  "description": "First period",
  "sendInvitation": false
}
```

- Lookup: `FOUND, NOT_FOUND, NOT_ELIGIBLE, ALREADY_ADDED, ARCHIVED`.
- Athlete fields: `id, userId, firstName, lastName, email, phoneNumber, description, source, status, archived, createdAt`. Source: `COACH_ADDED, PURCHASE`; status: `MANUAL, INVITED, INVITATION_EXPIRED, INVITATION_REVOKED, CONNECTED`.
- Invitation fields: `id, athleteId, firstName, lastName, email, phoneNumber, status, expiresAt, createdAt`; `code` is only returned when issued, not in history.
- Roster and invitation sorting supports `createdAt,desc`, `createdAt,asc`, `id,desc`, `id,asc`.
- Conflicts (409): `ALREADY_ADDED` (use `data.athleteId`), `NOT_ELIGIBLE`, `ARCHIVED`, `NOT_ARCHIVED`, `CONNECTED_IDENTITY`, `ALREADY_CONNECTED`, `ACCOUNT_ALREADY_EXISTS`, `EMAIL_CHANGED`, `INVITATION_PENDING`, `INVITATION_NOT_PENDING`. Rate limit: 429 `RATE_LIMITED`. Use 404 for foreign or unknown resources.

## 4. Plan templates and public discovery

**Business:** a template describes the coach's services and terms, not an individual program. A `privateOnly=true` template is for manual enrollment and is hidden from the marketplace. After its first subscription, its services, feature definitions, field values and duration are structurally locked even if that term ends. Title, summary, description, price, compare-at price and first delivery days remain editable.

| Bruno | Method and path | Access / response |
| --- | --- | --- |
| P17 | `GET /api/v1/coaches/me/plan/form-options` | COACH; includeOptions, generalFields, features and validation metadata |
| P18 | `GET /api/v1/coaches/me/plan/form-options/features/{id}` | COACH; feature detail and dependent fields |
| P20 | `GET /api/v1/coaches/me/plan` | COACH; owned plan summaries, including archived/private plans |
| P21 | `GET /api/v1/coaches/me/plan/{planId}` | COACH; owned plan detail, `shared_file_id, structure_locked` |
| P22 | `POST /api/v1/coaches/me/plans` | COACH; 201 managed template |
| P23 | `PATCH /api/v1/coaches/me/plans/{planId}` | COACH; changed keys only, managed template |
| P31 | `GET /api/v1/coaches/me/plans` | COACH; full managed templates |
| P32 | `PUT /api/v1/coaches/me/plans/{planId}/recommendation` | COACH; replace recommendation |
| P33 | `DELETE /api/v1/coaches/me/plans/{planId}` | COACH; archive (200) |
| P34 | `POST /api/v1/coaches/me/plans/{planId}/unarchive` | COACH; restore (200) |
| U16 | `GET /api/v1/coaches` | Public; page of approved/active coaches |
| U09 | `GET /api/v1/coaches/{coachId}` | Public; coach and publicly available plans |
| U19 | `GET /api/v1/coaches/{coachId}/plan/{planId}` | Public; complete public template and selected features/fields |

Create body example (field IDs are illustrative; resolve actual IDs from P17/P18):

```json
{
  "title": "Strength plan",
  "summary": "Training and nutrition",
  "description": "60-day coaching period",
  "price": 20000000,
  "durationDays": 60,
  "firstDeliveryDays": 4,
  "privateOnly": true,
  "includes": ["WORKOUT", "NUTRITION", "SUPPLEMENT"],
  "featureIds": [],
  "fieldValues": [
    {"fieldId": 1, "value": ["STRENGTH"]},
    {"fieldId": 2, "value": ["GYM"]},
    {"fieldId": 3, "value": 4},
    {"fieldId": 4, "value": ["BEGINNER"]}
  ]
}
```

For unlocked plan structural edits, use PATCH's `includes: [{code}]`, `fields: [{fieldId,value}]`, `features: [{featureId,fields}]` according to validation metadata (do not reuse create body). On a locked plan send only editable scalar keys, for example `{"price":19000000,"firstDeliveryDays":4}`. Any structural key, even unchanged, yields 409 `PLAN_STRUCTURE_LOCKED`. Other plan conflicts: `PLAN_ARCHIVED, PLAN_INACTIVE, PRIVATE_PLAN, INVALID_STATE`. Invalid fields return 400 with detailed validation issues. Private/archived/non-active public plans return 404.

## 5. Manual enrollment, website checkout, and program history

**Business:** manual and purchased terms use the same subscriptions and delivery model. Manual enrollment creates no Order. A coach chooses whether assessment is needed. A new term can exist before account signup or file upload; the term starts at `startsAt`, not at publication. On website checkout an assessment is mandatory; the Order service activates the term after settlement. Multiple coaches must never share private files or answers.

| Bruno | Method and path | Access / input / response |
| --- | --- | --- |
| S55 | `POST /api/v1/coaches/me/athletes/{athleteId}/subscriptions` | COACH; create body below → 201 subscription summary |
| S56 | `GET /api/v1/coaches/me/athletes/{athleteId}/subscriptions` | COACH; page, optional `delivered` → all terms for roster row |
| S57 | `GET /api/v1/coaches/me/subscriptions/{subscriptionId}` | COACH; subscription progress summary |
| S58 | `PATCH /api/v1/coaches/me/subscriptions/{subscriptionId}` | COACH; manual term only; `{amount,description}`; empty description clears note |
| S59 | `PATCH /api/v1/coaches/me/subscriptions/{subscriptionId}/cancel` | COACH; manual term only; repeat safe |
| S90 | `PATCH /api/v1/coaches/me/subscriptions/{subscriptionId}/end` | COACH; finish an owned live purchased/manual term; no body; 200 summary; repeat safe |
| S87 | `DELETE /api/v1/coaches/me/subscriptions/{subscriptionId}` | COACH; soft-delete purchased or manual term; 204; repeat safe |
| **S60** | `GET /api/v1/coaches/me/athletes/{athleteId}/programs/latest` | **COACH; latest published program and current file IDs** |
| S91 | `GET /api/v1/coaches/me/athletes/{athleteId}/basic-info/history` | COACH; complete age/height/weight measurements by subscription start, only own roster and terms → `{rosterAthleteId,points}`; see [basic info API](subscription-basic-info-api.md) |
| A01 | `POST /api/v1/users/me/plans/{planId}/purchase` | ATHLETE; `{idempotencyKey,basicInfo}` (key may be in Idempotency-Key header) → `{orderId}` |
| A02/A03 | `GET /api/v1/users/me/subscriptions` | ATHLETE; page, `active=true` by default, false for expired/cancelled → subscription page |
| S46 | `GET /api/v1/coaches/me/subscriptions` | COACH; page, optional `rosterAthleteId,delivered` → progress summary page |

```json
{
  "planId": 43,
  "assessmentRequired": false,
  "basicInfo": {"ageYears": 28, "heightCm": 178.5, "weightKg": 75.2},
  "idempotencyKey": "f606bf27-4807-4064-8fde-645e3b17d252",
  "startsAt": "2026-12-22T08:00:00Z",
  "durationDays": 60,
  "amount": 20000000,
  "description": "First period"
}
```

S55 requires planId, assessmentRequired, idempotencyKey; basicInfo is required when assessmentRequired is false and must be omitted when true. Athlete purchase requires basicInfo before checkout. See [basic info API](subscription-basic-info-api.md). startsAt defaults to now; durationDays (1–365) and nonnegative amount default to the plan quote. Description is optional (max 2000 characters). Generate a fresh UUID per new enrollment or purchase; reuse the original body and UUID when retrying, including after a timeout. Site checkout blocks new payable orders if assessment is disabled or a valid scope cannot be captured; existing bound order IDs can be replayed.

S55 rejects a new assignment with `409 SUBSCRIPTION_OVERLAP` when this roster entry or its linked account already has an active subscription to the same plan, or the requested dates overlap an active/scheduled term. Both purchased and manually assigned terms count. Other plans remain independent.

S87 accepts no body and returns HTTP 204 with no response body. Only the owning coach can delete; foreign or unknown IDs return 404. Legacy pending-payment terms return 409 `SUBSCRIPTION_PAYMENT_PENDING`. A removed subscription disappears from both coaches' and athletes' active/past lists, dashboard counts and latest-program lookup; all subscription-specific access returns 404. Its purchase, assessment, file and dynamic revision records are preserved. No refund or Storage deletion is performed. Already issued signed links remain valid until their existing expiry. New checkout/assignment must use a fresh idempotency key; old assignment key returns 409 `SUBSCRIPTION_DELETED`. Settlement replays for the original purchase do not restore access.

S90 ends the whole subscription immediately (all services), just like natural expiry. The actual deadline becomes the server time, the original scheduled deadline is preserved, and status/workflow become `EXPIRED` with `end_reason=COACH_ENDED`. Expired terms remain in both accounts' history; no refund, deletion or new publication. See [early end API](subscription-early-end-api.md) for the front-end contract.

### Coach progress response (S46, S55–S59, S90)

- Identity: `subscription_id, athlete_id, athlete_display_name, roster_athlete_id, account_linked, plan_id, plan_title, source`.
- Term: `subscription_status, starts_at, ends_at, scheduled_ends_at, ended_at, end_reason, can_end, amount, currency, duration_days, description`.
- Delivery: `basic_info_status, basic_info_responder, assessment_status, delivery_status, workflow_status, program_revision, program_assigned_at, can_send_program, can_publish, shared_file_available, required_services, draft_services, missing_services, published_services`.

Athlete subscription lists use camelCase and include `orderId, coachId, planArchived, status, createdAt` in addition to subscription, plan, quote, time, assessment, delivery and published-service information. They exclude coach notes, draft files and draft activity. Source is `SITE_PURCHASE, COACH_ASSIGNED, LEGACY`. Athlete lists also return `scheduledEndsAt, endedAt, endReason`.

### Latest published program — S60

```http
GET /api/v1/coaches/me/athletes/56/programs/latest
Authorization: Bearer <coach_access_token>
```

- `athleteId` is the coach's **roster ID**, not a user account ID. An accountless athlete is supported.
- Returns the latest successful publication by the authenticated coach (publication time descending; subscription ID descending on ties). Published expired/cancelled terms remain eligible for history unless soft-deleted; unpublished terms are ignored. Both manual and purchased subscriptions are considered.
- Returns the normal coach progress summary and **all current published service/file pairs (possibly created at different revisions, including partial delivery)**. No Storage call, signed link, cloned program, or assessment answers. Read the file catalog (S50) for names/metadata, and S51 for permitted previews.
- An owned roster with no published history returns 200 with `data: null`. Unknown/foreign roster → 404 `NOT_FOUND`; invalid role → 403. The response is non-cacheable.

Example success `data` (program fields abbreviated; the actual response uses the full summary contract above):

```json
{
  "program": {
    "subscription_id": 301,
    "athlete_id": 17,
    "roster_athlete_id": 56,
    "plan_id": 43,
    "plan_title": "Strength plan",
    "source": "COACH_ASSIGNED",
    "subscription_status": "ACTIVE",
    "assessment_status": "NOT_REQUIRED",
    "workflow_status": "DELIVERED",
    "delivery_status": "DELIVERED",
    "program_revision": 2,
    "program_assigned_at": "2026-12-22T08:10:00Z",
    "published_services": ["NUTRITION", "WORKOUT"]
  },
  "files": [
    {"service": "NUTRITION", "file_id": "0705d5f1-b707-4272-98ea-2a5210800002"},
    {"service": "WORKOUT", "file_id": "0705d5f1-b707-4272-98ea-2a5210800001"}
  ]
}
```

**Enrollment and checkout errors:** 400 `INVALID_SUBSCRIPTION_PERIOD`; 409 `ASSIGNMENT_KEY_REUSED, SUBSCRIPTION_OVERLAP, SUBSCRIPTION_DELETED, SUBSCRIPTION_PAYMENT_PENDING, PLAN_SERVICES_MISSING, PLAN_ARCHIVED, PLAN_INACTIVE, NOT_COACH_ASSIGNED, SUBSCRIPTION_CLOSED, PURCHASE_KEY_REUSED, PLAN_PURCHASE_ALREADY_OPEN, ASSESSMENT_DISABLED, ASSESSMENT_SCOPE_UNAVAILABLE, ORDER_PRECONDITION, ORDER_QUOTE_CONFLICT`; 502 `ORDER_INVALID_RESPONSE`; 503 `ORDER_UNAVAILABLE`. Retry Order creation with the same key; do not recreate a term blindly.

## 6. Assessment

**Business:** existing assessment questions depend on the subscription's stored scope. Website checkout and manual enrollment with assessmentRequired=true require final submission and separate basic info completion before personal files may be uploaded or published or a dynamic program may be published. Private dynamic program drafts may be prepared before assessment, but neither a saved program draft nor an assessment draft satisfies this condition.

| Bruno | Method and path | Access / data |
| --- | --- | --- |
| A04 | `GET /api/v1/users/me/subscriptions/{subscriptionId}/assessment` | ATHLETE; formVersion, revision, status, questions, answers |
| A05 | `PUT /api/v1/users/me/subscriptions/{subscriptionId}/assessment` | ATHLETE; replace all answers; draft or submit |
| A06 | `GET /api/v1/coaches/me/subscriptions/{subscriptionId}/assessment` | COACH; final submitted assessment only, for the live owned term |

```json
{
  "formVersion": 1,
  "expectedRevision": 0,
  "action": "SAVE_DRAFT",
  "shareWithCoach": false,
  "answers": {}
}
```

Render questions and allowed values from A04; use returned formVersion and revision. For final submission use `action: "SUBMIT"`, `shareWithCoach: true`, and all required answers. Each PUT replaces responses. The body limit is 8192 bytes. Draft states: `NOT_STARTED, DRAFT, SUBMITTED`. Scope unavailable on old purchases is not backfilled automatically.

Errors: 400 `VALIDATION_FAILED`; 404 `NOT_FOUND` (including coach attempting to read a private draft); 409 `SUBSCRIPTION_NOT_ACTIVE, ASSESSMENT_SCOPE_UNAVAILABLE, FORM_VERSION_CONFLICT, ASSESSMENT_REVISION_CONFLICT, ALREADY_SUBMITTED`. Refresh A04 on conflicts.

## 7. File management and program delivery

**Business:** a shared document belongs to a template and is available to active members of that template; each personal program belongs to exactly one subscription. Publish a distinct private file per required service. Never use a shared document for personal information.

| Bruno | Method and path | Access / request / response |
| --- | --- | --- |
| S40 | `POST /api/v1/coaches/me/profile-image` | COACH; multipart file → public profile image (200) |
| S41 | `PUT /api/v1/coaches/me/profile-image` | COACH; `{file_id}` → attach owned public profile image |
| S42 | `GET /api/v1/coaches/{coachId}/card` | Public; coach card including `profile_image_url` |
| S43 | `GET /api/v1/coaches/me/certificates/{fileId}/download-url` | COACH owning certificate or ADMIN; temporary URL |
| S44 | `PUT /api/v1/coaches/plans/{planId}/file` | COACH; `{file_id}` → attach owned PRIVATE INTERNAL_DOCUMENT |
| S45 | `GET /api/v1/coaches/plans/{planId}/file/download-url` | Owner COACH, ADMIN or live subscriber; `plan_id,url,expires_at` |
| S47 | `POST /api/v1/coaches/me/subscriptions/{subscriptionId}/program-files` | COACH; multipart file + X-Program-Service → 201 `file_id,service` |
| S48 | `PUT /api/v1/coaches/me/subscriptions/{subscriptionId}/program` | COACH; nonempty subset of service files + expected_revision → new revision |
| S49 | `GET /api/v1/users/me/subscriptions/{subscriptionId}/program/download-url` | ATHLETE; query `service` → latest published `subscription_id,program_revision,service,url,expires_at` |
| S50 | `GET /api/v1/coaches/me/subscriptions/{subscriptionId}/program-files` | COACH; paginated file catalog |
| S51 | `GET /api/v1/coaches/me/subscriptions/{subscriptionId}/program-files/{fileId}/download-url` | COACH; preview a visible file of live owned subscription |
| S52 | `DELETE /api/v1/coaches/me/subscriptions/{subscriptionId}/program-files/{fileId}` | COACH; discard draft only; repeat safe |
| S53 | `POST /api/v1/coaches/plans/{planId}/file` | COACH; multipart file → 201 attach/replace shared document |
| S54 | `DELETE /api/v1/coaches/plans/{planId}/file?file_id={fileId}` | COACH; detach exact current shared file; does not delete Storage object |

### Publish a program

1. Read S57; render uploads from `required_services`. Use `PROGRAM` only for the legacy generic plan. Upload new files via S47 with the appropriate `X-Program-Service` and multipart `file`. Upload creates a private draft, not delivery.
2. Publish one or more selected drafts via S48. This is allowed from revision 0 onward, even if other required services have no files. The shared plan document is optional for personal delivery.
3. Send only the service/file pairs being added or replaced and the observed `program_revision` as `expected_revision`. Unlisted services keep their existing current files. Each changed batch is atomic and increments the subscription revision once. An unchanged current file may be included without rewriting it; an all-current request at the observed revision is a no-op. Retrying the immediately preceding successful change with its original expected revision is safe; stale requests that do not match that change return 409 `PROGRAM_REVISION_CONFLICT`.
4. Refetch S57 and S50 after each publication. Athlete subscriptions expose `publishedServices`; each published service is downloadable even during partial delivery. S49 requires a live owned term and the service code (may omit it when exactly one current file exists). A required but unpublished service returns 404 `PROGRAM_NOT_ASSIGNED`. Use a fresh URL for every click.

First publication (only workout):

```json
{
  "expected_revision": 0,
  "files": [{"service": "WORKOUT", "file_id": "0705d5f1-b707-4272-98ea-2a5210800001"}]
}
```

Add nutrition and supplement together at revision 1, or individually in subsequent requests. After all services are published, replace only nutrition (assuming current revision is 2):

```json
{
  "expected_revision": 2,
  "files": [{"service": "NUTRITION", "file_id": "0705d5f1-b707-4272-98ea-2a5210800004"}]
}
```

S48 response includes `subscription_id, file_id` (single current file, otherwise null), `delivery_status, program_revision, program_assigned_at, files`. **`files` is the entire current published set, not just the changed files.** S49 returns the current subscription revision. S50 supplies `file_id, file_status, original_filename, content_type, size_bytes, uploaded_at, program_revision, program_assigned_at, service`; these revision/time fields describe when that particular file was published. `CURRENT` means newest for its service, even when its revision is older than the subscription revision. Only replaced files become `SUPERSEDED`; other statuses are `DRAFT, DELETING`. The ledger retains history. Legacy metadata may be null. Older generic `PROGRAM` files are readable until superseded by a typed publication and do not count as typed services.

The legacy top-level `file_id` input is supported only if there is exactly one required service. Multi-service plans must specify `files` with explicit `service` values. New files must be valid eligible drafts for the same subscription/service (legacy generic behavior is unchanged).

Shared document replacement affects all currently active subscribers; S54 cannot detach a document protected by the existing live-delivery rule. A shared document is not a personal file and is not required for publication or delivery.

### Selective dynamic program publication (61–70)

For structured programs (requires the dynamic-program feature flag), request 63 uses
`PUT /api/v1/coaches/me/subscriptions/{subscription_id}/program/draft` to replace the
whole private draft. Keep all sections that should remain in the draft; omitted sections
are removed. Saving does not deliver anything or change existing publications.

Request 67 uses `POST /api/v1/coaches/me/subscriptions/{subscription_id}/program/publish`.
Publication (all kinds or a selected subset) requires a submitted assessment when
assessment is required. An unsubmitted assessment returns 409 `ASSESSMENT_REQUIRED`;
a missing or unsupported scope returns 409 `ASSESSMENT_SCOPE_UNAVAILABLE`.
Manual enrollment without assessment can publish immediately on a live term.
An unsuccessful publication leaves the private draft, current deliveries, revision
and notification outbox unchanged; previously published programs remain accessible.
To publish only the workout section from the stored draft, send:

```json
{
  "expected_revision": 3,
  "draft_version": 2,
  "kinds": ["WORKOUT"]
}
```

`kinds` is an optional nonempty array of unique codes: `WORKOUT`, `NUTRITION`,
`SUPPLEMENT`. Select one or multiple; omitted preserves the previous behavior
(publish all publishable sections). Explicit null, an empty array, duplicates or
unknown codes return 400 `VALIDATION_FAILED`. Any selected kind outside the plan
returns 409 `PROGRAM_KIND_NOT_IN_PLAN`; any selected kind without publishable content
returns 409 `PROGRAM_EMPTY` with `data.kind`. The selection is atomic, and only selected
sections are revalidated and snapshotted for an explicit selection.

Publish returns 201, the next global program revision, and the published `kinds`.
Unselected drafts and their current deliveries (including files) are untouched. For
another publication from the same saved draft, reuse its `draft_version` and the new
`program_revision` as `expected_revision`. Refresh 61/62 on optimistic-lock conflicts.

Request 61 exposes `draft.unpublished_kinds` (allowed, nonempty sections not yet
published since their last saved change); `has_unpublished_changes` is true exactly
when that list is nonempty. Updating one section does not mark untouched sections as
unpublished. Clearing a draft section does not revoke a previous delivery.
Request 70 returns the latest revision at the top level and all current service
deliveries in `deliveries` (possibly from different revisions or sources). Render
the current programs from `deliveries`, not only the latest revision's content.

### Upload limits

Use multipart with a single part named `file`. Let the HTTP client configure boundary. Personal/shared document upload: max 20 MiB per file, 21 MiB request, two simultaneous uploads per service instance, 15-second body deadline. Supported document formats include PDF, PNG, JPG/JPEG, XLSX, DOCX and TXT; content must match the type. Profile image max 20 MiB, supported actual image content required. Never supply another owner's UUID.

## 8. Workflow states and UI

Use `workflow_status` (coach) / `workflowStatus` (athlete). `delivery_status` is independent and records whether every required service currently has a published file. Always use server flags rather than guessing activity from the file count.

| Workflow | UI action |
| --- | --- |
| PENDING_PAYMENT | Wait for Order settlement, if a pending legacy record exists. |
| SCHEDULED | Term starts in the future; wait before personal upload. |
| WAITING_FOR_BASIC_INFO | Athlete completes the separate mandatory basic information. |
| WAITING_FOR_ASSESSMENT | Athlete submits the required form. |
| ASSESSMENT_SCOPE_UNAVAILABLE | Escalate missing scope; do not bypass assessment. |
| WAITING_FOR_PROGRAM | Coach prepares personal files. |
| READY_TO_PUBLISH | Coach can publish one or more ready drafts (coach-only). |
| DELIVERED | All required services have current files; replacement drafts do not revoke delivery. |
| EXPIRED / CANCELLED | Keep history, deny fresh download links and new publication. |

`assessment_status`: `NOT_REQUIRED, REQUIRED, SUBMITTED, SCOPE_UNAVAILABLE`. `can_send_program` permits upload based on term/assessment; `can_publish` is true when the subscription is eligible and at least one valid service has a ready draft, even if other service files are missing. `draft_services` lists ready drafts; `published_services` lists current published services; `missing_services` is `required_services - (draft_services ∪ published_services)` (services with neither a draft nor published file). For services still awaiting delivery, compare `required_services` against `published_services`, not `missing_services`. `program_revision=0` means no publication; a positive revision can still be `WAITING_FOR_PROGRAM`. `program_assigned_at` is the time of the latest successful publication. `delivery_status=DELIVERED` only when every required service is published; uploading drafts alone never changes it. Filters `delivered` and dashboard pending/delivered counts follow that rule. The athlete sees no draft details.

## 9. Error handling quick reference

Use stable `code` values instead of parsing messages. Generic errors apply across all routes. The tables above identify route-specific business errors.

| HTTP | Codes / interpretation |
| --- | --- |
| 400 | `VALIDATION_FAILED`; correct request fields, identifiers, query or pagination. |
| 400 | `INVALID_MULTIPART, INVALID_PROGRAM_FILE, FILE_NOT_PRIVATE, FILE_NOT_PUBLIC, DUPLICATE_PROGRAM_FILE, PROGRAM_SERVICE_REQUIRED, PROGRAM_SERVICE_INVALID, STORAGE_INVALID_REQUEST, STORAGE_UPLOAD_FAILED`; correct file, service or upload input. |
| 401 / 403 | `UNAUTHORIZED, FORBIDDEN, SUBSCRIPTION_NOT_ACTIVE`; refresh authentication or check role, ownership, active dates, feature flag. |
| 404 | `NOT_FOUND, PLAN_FILE_MISSING, PROGRAM_NOT_ASSIGNED, STORAGE_NOT_FOUND`; read current state; hide unavailable actions. |
| 405 | `METHOD_NOT_ALLOWED`; correct method. |
| 408 / 413 / 415 | `PROGRAM_UPLOAD_BODY_TIMEOUT, FILE_TOO_LARGE, PROGRAM_FILE_TOO_LARGE, UNSUPPORTED_MEDIA_TYPE`; correct file size/type or connection. |
| 409 | `PROGRAM_DRAFT_REQUIRED, PROGRAM_SERVICE_MISMATCH, PROGRAM_FILE_ALREADY_ASSIGNED, PROGRAM_FILE_BEFORE_CUTOVER`; reselect eligible draft files from the correct subscription. |
| 409 | `PROGRAM_REVISION_CONFLICT, PLAN_FILE_CHANGED`; refetch S57/S50 or P21. |
| 409 | `PLAN_FILE_IN_USE`; replace the protected shared guide. |
| 409 | `ASSESSMENT_REQUIRED, ASSESSMENT_SCOPE_UNAVAILABLE`; submit form or escalate missing scope. |
| 409 | `INVALID_STATE, STORAGE_PRECONDITION`; operation conflicts with stored state. |
| 429 | `PROGRAM_UPLOAD_BUSY, RATE_LIMITED`; wait and retry appropriately. |
| 500 | `INTERNAL_SERVER_ERROR`; report trace/time, never private content. |
| 502 / 503 | `ORDER_INVALID_RESPONSE, ORDER_UNAVAILABLE, PROGRAM_UPLOAD_UNAVAILABLE, STORAGE_INVALID_FILE_METADATA, STORAGE_INVALID_LINK, STORAGE_UNAVAILABLE, STORAGE_UNSUPPORTED`; verify current state before retrying; retain idempotency key. |

Example error envelope uses `success:false`, `code:"PROGRAM_DRAFT_REQUIRED"`, `message`, `messageFa`, `data:null`, and timestamp. Plan validation can return field-specific issues in `data`. On an uncertain upload, read S50 or P21 before retrying. On revision conflict, keep the user's changes, read the latest state, then reconcile.

## 10. Run and verify

- Apply Flyway V31 on startup to upgrade the delivery and file catalog views and index. No endpoint or payload-shape change. Earlier migrations V28–V30 are unchanged.
- Enable `APP_ASSESSMENT_ENABLED=true` for new site purchases / manual assessment terms. Enable `PROGRAM_UPLOAD_ENABLED=true` for personal/shared upload. Configure trusted Storage and Order access; use disposable plans and users for destructive tests.
- Open `api-collection/service` in Bruno. Use its `.env.example`. Set `USER_BEARER_TOKEN` to the required role; `USER_PURCHASE_PLAN_ID, USER_PURCHASE_KEY` for checkout; `USER_ROSTER_ATHLETE_ID, USER_ASSIGNMENT_KEY` for enrollment and S60; `USER_SHARED_PLAN_ID, USER_SHARED_FILE_ID, USER_PROGRAM_SUBSCRIPTION_ID` for delivery. Select each service/file in folder variables. Set explicit discard/detach/cancel/delete IDs before destructive operations (`USER_DELETE_SUBSCRIPTION_ID` for S87 and `USER_END_SUBSCRIPTION_ID` for S90).
- S60 was tested for no history, unlinked athlete, multi-coach isolation, latest revision, expired history and invalid access, with no Storage calls. Incremental-delivery MVC/H2 tests cover first partial publication, completion, single-service replacement, retries, history, latest files, download access and dashboard filters. Real PostgreSQL/Docker end-to-end testing remains required in a suitable environment.

