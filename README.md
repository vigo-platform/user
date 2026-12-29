# Vigo User service

Java 21, Spring Boot **4.1.2**, Maven wrapper 3.9.16 copied from API Gateway. Group `ir.vigoapp`, package `ir.vigoapp.user`; HTTP **8081**, gRPC **50051**, private management **8082**. No commits, remote or infrastructure provisioning is performed by this implementation.

## Approved scope / backlog mapping

| Ticket | Implementation | Verification |
|---|---|---|
| SCRUM-40 — Project skeleton, DB migrations, Docker Compose, health metrics | `pom.xml`, wrapper, `domain/`, `V1__users_coaches_outbox.sql`, Dockerfile, compose.yml, actuator/Prometheus | compile/package; PostgreSQL migration IT; static Compose validation |
| SCRUM-41 — Account registration for athletes and coaches | Eight Auth RPCs in `UserGrpcEndpoint` and `CredentialService`. `CreateUser` creates an active athlete account, and an authenticated coach application starts in `PENDING`. | CredentialServiceTest, GrpcEndpointTest, uniqueness/CAS IT |
| SCRUM-42 — RBAC/security filter chain | `SecurityConfig`: RS256 signature, issuer, audience, numeric subject and role validation against the database | JwtSecurityTest uses real signed RSA tokens |
| SCRUM-43 — Admin user list, vetting, suspension | UserController/ProfileService, locked state transitions, self/admin protections | ProfileServiceTest; secured HTTP tests |
| SCRUM-44 — Self profile and public coach profile | readonly email/phone, validation, self views, approved-active public view | ProfileServiceTest, validation and route-order HTTP tests |
| SCRUM-45 — Transactional outbox/Kafka user.events | OutboxWriter/OutboxRelay; aggregate sequences, stable IDs, head-of-line leasing/fencing, broker ACK before mark | rollback, retry/reclaim, concurrent worker, real Kafka IT |
| SCRUM-46 — Unit/integration/security review | `src/test/`, explicit integration profile; security decisions below | exact commands/results below; live infra limitations remain |

**No public registration or auth endpoint.** Auth handles login, password credentials, OTP and token issuance. Password change/reset authorization belongs to Auth; User stores the complete encoded hash unchanged. Credential values are never part of REST DTOs, event payloads or application logging. Unknown request fields are rejected, including role/status/email/phone in profile updates.

### Supported HTTP operations

- `GET`, `PUT /api/v1/users/me` — authenticated ACTIVE account.
- `GET /api/v1/users`, `GET /api/v1/users/{user_id}`, `PATCH /api/v1/users/{user_id}/status` — ADMIN.
- `POST /api/v1/coaches/me/profile` — ATHLETE only, creates PENDING.
- `GET`, `PUT /api/v1/coaches/me` — applicant ATHLETE or COACH.
- `GET /api/v1/coaches?page=0&size=20` — public list of approved coaches with active `COACH` accounts, newest first. `page` starts at 0 and `size` accepts 1–100. The response contains `data.content`, `data.page`, `data.size`, `data.totalElements` and `data.totalPages`.
- `GET /api/v1/coaches/{coach_id}` — anonymous, APPROVED + ACTIVE + authoritative COACH only. Never returns review status/rejection reason.
- `GET /api/v1/admin/coaches`, `GET /api/v1/admin/coaches/{coach_id}`, `POST /api/v1/admin/coaches/{coach_id}/approve`, `POST .../reject` — ADMIN.
- Actuator runs on a separate management server. `MANAGEMENT_PORT` defaults to **8082** and `MANAGEMENT_ADDRESS` defaults to `127.0.0.1`. Compose binds the management server to `0.0.0.0` inside the container so Prometheus on the shared network can scrape `user:8082/actuator/prometheus`. Health shows the aggregate status. Readiness checks the readiness state, database, and gRPC server. Liveness checks the liveness state. Docker checks `/actuator/health` on the configured management port. The `logging: "true"` label enables the shared Vector collector.

### Anonymous coach applications

A visitor can apply without registering, logging in or holding a token. A submission
creates an application record only: **no user account exists and no role is granted**,
either at submission or at approval.

| Method | Path | Access |
|---|---|---|
| `POST` | `/api/v1/coaches/applications` | anonymous |
| `GET` | `/api/v1/coaches/applications/{lookup_token}` | anonymous, opaque token |
| `GET` | `/api/v1/admin/coaches/applications` | ADMIN |
| `GET` | `/api/v1/admin/coaches/applications/{application_id}` | ADMIN |
| `POST` | `/api/v1/admin/coaches/applications/{application_id}/approve` | ADMIN |
| `POST` | `/api/v1/admin/coaches/applications/{application_id}/reject` | ADMIN |

Lifecycle:

```text
submit   -> PENDING          no account, no invitation, CoachApplicationSubmitted
approve  -> APPROVED         invitation issued (single use, 30 days, bound to email)
                            CoachApplicationApproved
register -> Auth verifies the email OTP, then calls gRPC CreateUser
         -> User finds the active invitation for that email, creates the account
            with role COACH plus an APPROVED coach profile, and consumes it once
reject   -> REJECTED         no invitation is ever issued; CoachApplicationRejected
```

Rules enforced in `CoachApplicationService` and `CredentialService`:

- An invitation is the only path to COACH, and only a registration that proves the
  invited address can consume it. Auth supplies the identifier from its verified
  grant, never from a request body, so a different email cannot redeem it.
- Approving an address that already has an account returns `409 EMAIL_ALREADY_REGISTERED`
  instead of silently promoting an existing user; the admin can reject instead.
- Repeated approval or rejection returns `409 INVALID_STATE`.
- A rejected application never receives an invitation.
- Expired invitations grant nothing; registration proceeds as a normal ATHLETE.
- `POST /api/v1/coaches/me/profile` still exists for an authenticated athlete and is
  a different operation (profile creation), not a competing implementation.

`V3__coach_applications.sql` adds `coach_applications`,
`coach_application_tokens` (SHA-256 digests only) and `coach_invitations`. A partial
unique index permits one pending application per email; an advisory transaction lock
serialises concurrent submissions so the duplicate response stays consistent.
Tokens and invitation secrets are 256-bit random values and are never stored in clear.

**Enumeration trade-off.** A duplicate submission returns the same `201` shape and a
new lookup token for the existing pending application, so a legitimate applicant who
lost their token can still check status. The only information a third party gains by
submitting a known address is that a pending application exists — never name, phone or
review notes — and the endpoint is rate limited per client address (default 5 per 15
minutes, in-process, so it applies per replica). Once email delivery exists, the token
should move to the email and this response should become a bare `202`.

Events go to the existing `user.events` topic through the existing outbox:
`CoachApplicationSubmitted`, `CoachApplicationApproved`, `CoachApplicationRejected`.
The approved payload carries `invitation_token` and `invitation_expires_at` so a future
notification bridge can send the invitation link without a User→Notification call.
The Notification Service and its contract were **not modified**; it currently accepts
only `producer=auth-service` OTP commands, so coach emails need a future bridge.

Static `/me` matchers precede numeric account-ID routes. The coach list and individual public coach profiles are accessible without authentication via **GET**. Unimplemented routes/methods are denied by default. REST JSON uses bilingual English/Persian envelopes and generally uses camelCase. Actuator endpoints use their standard formats. User/coach pagination is deterministic, size 1–100, page >=0. Approval/rejection only from PENDING. Editing REJECTED re-submits to PENDING, and approved edits apply immediately. `minPlanPrice` and `activeAthletesCount` are placeholders.

Both public coach endpoints return `has_active_plan`, `price`, `compare_at_price`, and `currency`. Only active, unarchived public plans qualify. The eligible plan with the lowest ID sets the currency for the quote. Within that currency, the lowest price wins, with ties broken by plan ID. `compare_at_price` is nullable. When no plan qualifies, `has_active_plan` is `false` and both amounts and `currency` are `null`.

### Role dashboards

The **Dashboards** folder in the [Bruno collection](api-collection/service/bruno.json)
contains one authenticated GET per role. No request accepts an end-user or coach ID.
All return the standard envelope with `Cache-Control: no-store`.

| Path | Role | Data |
| --- | --- | --- |
| `/api/v1/coaches/me/dashboard` | Approved COACH | `statistics`, `actionRequired.lastFivePendingPrograms`, `recentActivity.lastFiveAthletes` |
| `/api/v1/users/me/dashboard` | ATHLETE | `statistics`, `actionRequired.pendingAssessments`, `actionRequired.pendingBasicInfo`, `actionRequired.pendingPrograms`, `recentActivity.lastFivePrograms` across coaches |
| `/api/v1/admin/dashboard` | ADMIN | `statistics`, `actionRequired.pendingCoachApplications` and `actionRequired.pendingCoachProfiles` |

A live term is ACTIVE with `startsAt <= now < endsAt`. Expiring means live and
ending within seven days, inclusive. Roster counts exclude archived entries.
Each subscription counts once, independent of file count and revision history.
The pending queue includes only first deliveries with a submitted or waived
assessment. The coach sees latest enrollments first, including unlinked athletes.
Athletes see only the latest publication per live term, newest delivery first.
Ties use descending IDs. Counts cover the full set, lists return up to five rows.

Flyway V30 adds indexes for live terms under a coach or athlete. The read-only
transaction shares a repeatable snapshot across the counts and cards. The test
suite checks the dashboard SELECT budgets of 3, 2 and 1 respectively excluding
authentication. Dashboards never request Storage links. Issue links on demand.

### Coach finance

See [unified finance API](docs/coach-accounting-integration.md) for the full request/response contract and rollout limitations. The three COACH-only endpoints are:

- `GET /api/v1/coaches/me/finance/payments` — report all, Vigo or manual receipts with consistent filters, totals, time series and independent payment/athlete pagination.
- `POST /api/v1/coaches/me/finance/payments/manual` — record an external payment in IRR; 201 (200 on an identical replay).
- `POST /api/v1/coaches/me/finance/payments/manual/{receiptId}/reverse` — audit-preserving reversal, without a refund or subscription change.

Migration V40 preserves legacy checkout history as UNKNOWN and separates new TEST settlement evidence from activation. Only confirmed REAL Vigo receipts and net manual receipts contribute to the received total. Bruno requests are in `api-collection/service/Coach Finance`. No new Gateway route or User environment variable is needed.

### Coach-assigned plans

See the [compact frontend API reference](docs/vigo-dashboard-and-programs-api.md) for all dashboard, roster, plan, checkout, assessment and file routes, including Bruno request IDs.

Flyway V29 adds manual terms to the same `plan_subscriptions` table used by checkout.
No payment or order is created. The athlete can have independent terms with multiple
coaches. Scope every file, submission and revision to the **subscription ID**.
Use the coach-facing roster ID for enrollment, even when the account does not exist.

| Method under `/api/v1/coaches/me` | Action |
| --- | --- |
| `POST /athletes/{athleteId}/subscriptions` | Enroll an active roster row in an owned active plan. Returns 201. |
| `GET /athletes/{athleteId}/subscriptions` | List this athlete's terms with page, size and optional delivered filter. |
| `GET /subscriptions/{subscriptionId}` | Read progress, services, latest revision and coach-only draft state. |
| `GET /athletes/{athleteId}/programs/latest` | Read the latest published term and its current service/file IDs for this coach’s roster. Returns null when no publication exists. |
| `PATCH /subscriptions/{subscriptionId}` | Edit manual amount or description. An empty string clears the note. |
| `PATCH /subscriptions/{subscriptionId}/cancel` | Cancel a manual term, preserving history. Repeat is safe. |
| `PATCH /subscriptions/{subscriptionId}/end` | End an owned active purchased or assigned term like expiry, with the original deadline and ending reason preserved. [API contract](docs/subscription-early-end-api.md). |

```json
{
  "planId": 42,
  "assessmentRequired": false,
  "idempotencyKey": "f606bf27-4807-4064-8fde-645e3b17d252",
  "basicInfo": {"ageYears": 28, "heightCm": 178.5, "weightKg": 75.2}
}
```

Optional `startsAt` defaults to now. Access runs from that instant, including any
time spent waiting for signup, assessment or files. `durationDays` (1–365) and
`amount` (nonnegative, IRR) default to the plan quote. `description` is the
coach's note (max 2000 characters). Retry the original request with the same UUID.
Reusing it with different input returns 409 `ASSIGNMENT_KEY_REUSED`. Overlapping
manual enrollment in the same plan returns 409 `SUBSCRIPTION_OVERLAP`.

A verified email signup can claim one unambiguous active roster entry with an
assigned term. With multiple unlinked entries, use a selected invitation or let
each coach connect the verified existing account. A name or phone alone never
claims a program. Linking a roster entry fills its terms' account in place.
A private template uses `privateOnly: true` on plan creation. It stays out of
public listings, quotes and checkout. After first enrollment, `structure_locked`
(`structureLocked` on write responses) stays true even after cancellation. Omit
includes, features, fields, featureIds, fieldValues and durationDays on PATCH
or receive 409 `PLAN_STRUCTURE_LOCKED`. Title, summary, description, price,
compareAtPrice and firstDeliveryDays can still change.

### Subscription program delivery

| Method and path | Access and response data |
| --- | --- |
| `GET /api/v1/coaches/me/subscriptions?page=0&size=20` | COACH. Filter by optional `rosterAthleteId` (dashboard record) and `delivered`. Rows include the account `athlete_id`, optional `roster_athlete_id`, `assessment_status`, `can_send_program`, delivery status and revision. |
| `POST /api/v1/coaches/me/subscriptions/{subscription_id}/program-files` | Owning COACH on a live, eligible subscription. Upload one multipart `file` per required service with header `X-Program-Service`. Returns 201 with `file_id` and `service`. |
| `GET /api/v1/coaches/me/subscriptions/{subscription_id}/program-files` | Owning COACH. Page through DRAFT, CURRENT, SUPERSEDED and DELETING files. Legacy metadata can be null. |
| `GET /api/v1/coaches/me/subscriptions/{subscription_id}/program-files/{file_id}/download-url` | Owning COACH. Preview a visible file of this active subscription, including older revisions. |
| `DELETE /api/v1/coaches/me/subscriptions/{subscription_id}/program-files/{file_id}` | Owning COACH. Discard a draft. Retry the same request if deletion remains in DELETING. A repeat after success returns 200. |
| `PUT /api/v1/coaches/me/subscriptions/{subscription_id}/program` | Owning COACH. Publish the complete `files` array with `expected_revision` from the coach list (zero initially). A single service also accepts `file_id`. |
| `GET /api/v1/users/me/subscriptions` | ATHLETE. See [purchase and delivery fields](docs/plan-purchase.md#list-my-subscriptions). |
| `GET /api/v1/users/me/subscriptions/{subscription_id}/program/download-url?service=WORKOUT` | Subscribing ATHLETE. Returns only the latest published revision with `url`, `expires_at` and `Cache-Control: no-store`. |

Read `workflow_status` on the coach dashboard and `workflowStatus` on the athlete
dashboard. After an optional `SCHEDULED` period, a manual term with
`assessmentRequired: true` waits in `WAITING_FOR_BASIC_INFO` until basic info is completed, then `WAITING_FOR_ASSESSMENT` until final submission. Both are separate prerequisites. Omit basicInfo from this assignment request; for `false`, the coach must provide it at creation. See [subscription basic info API](docs/subscription-basic-info-api.md).
This option requires the assessment flag, else 409 `ASSESSMENT_DISABLED`.
Without a form it starts at `WAITING_FOR_PROGRAM`. A coach can stop here or add
private drafts when `can_send_program` is true. Show one upload input per
`required_services`, based on the service catalog. The coach can see
`PROGRAM_DRAFT`, `WAITING_FOR_PLAN_FILE` or `READY_TO_PUBLISH`.
The athlete sees no draft details. A published subscription stays `DELIVERED`
while the coach prepares a replacement. Check `can_publish` for bundle readiness.

Attach one shared document to the plan before publication. For a three-service
plan send the following body after uploading three distinct drafts for this term.

```json
{
  "expected_revision": 0,
  "files": [
    {"service": "WORKOUT", "file_id": "0705d5f1-b707-4272-98ea-2a5210800001"},
    {"service": "NUTRITION", "file_id": "0705d5f1-b707-4272-98ea-2a5210800002"},
    {"service": "SUPPLEMENT", "file_id": "0705d5f1-b707-4272-98ea-2a5210800003"}
  ]
}
```

An incomplete set gives 409 `PROGRAM_FILES_INCOMPLETE`, a mismatched draft
409 `PROGRAM_DRAFT_REQUIRED`, a repeated service or ID 400 `DUPLICATE_PROGRAM_FILE`,
and a missing shared document 409 `PLAN_FILE_REQUIRED`. Each replacement is a
complete fresh set. Publishing is atomic. Existing single-file history uses
`PROGRAM` and remains readable. Omit the service only for a single-file response.

For website checkout, enable `APP_ASSESSMENT_ENABLED=true` before purchase so
the existing assessment flow captures the plan selection. New checkout fails with
`409 ASSESSMENT_DISABLED` if the flag is off, or `409 ASSESSMENT_SCOPE_UNAVAILABLE`
if there are no services to capture. Existing bound Order ID replays are preserved; unbound references must still have a supported scope. After settlement,
the athlete must submit the assessment for this exact subscription. User checks
the existing submitted timestamp before accepting program bytes and again before
publishing, including dynamic program publication of any selected services. A missing
submission or saved assessment draft gives `409 ASSESSMENT_REQUIRED`. Private dynamic
program drafts may still be prepared before the athlete submits the assessment.
A purchase without a matching supported scope gives `409 ASSESSMENT_SCOPE_UNAVAILABLE`,
including purchases predating scope capture. Enabling the flag later does not
backfill missing snapshots. Previously published programs remain accessible
during the subscription. A manual term without an assessment and a legacy term without a purchase or order
are `NOT_REQUIRED`. Adding an athlete to a roster alone grants no file access.

V28 extends the upload ledger and projects the latest assignment and assessment
state through `subscription_program_status`. The `subscription_program_files`
view combines historical deliveries and managed uploads without copying rows.
Grant the runtime role SELECT on both views and access to the new upload columns
when running migrations under a different owner. Draft deletion commits DELETING
under the same subscription lock as publishing, then requests Storage deletion.
DELETED retains the UUID reservation. Delivery history is immutable.

The coach list includes all recorded subscription states, including `PENDING_PAYMENT`,
and shows an elapsed `ACTIVE` subscription as `EXPIRED`. Assignment and link issuance
require persisted `ACTIVE` status, a start time at or before the current time, and a
future end time. Pending, expired, cancelled, future-start and undated subscriptions
receive `403 SUBSCRIPTION_NOT_ACTIVE`. Missing or out-of-scope subscriptions receive
`404 NOT_FOUND`. An eligible subscription without an assignment receives
`404 PROGRAM_NOT_ASSIGNED` on download.

`WAITING_FOR_PROGRAM` has revision `0` and a null assignment timestamp. `DELIVERED`
means a coach has published a file for that subscription. It records neither a
download nor a payment. Expiration, cancellation, or later loss of a Storage file
does not erase the delivery record. The Order integration creates and activates
subscriptions separately.

Use an active `PRIVATE` file uploaded through internal Storage gRPC with
purpose `ATHLETE_PROGRAM` and `owner_user_id` set to the authenticated coach. User
accepts only Storage creation timestamps strictly after the cutoff saved by V17.
Older UUIDs receive `409 PROGRAM_FILE_BEFORE_CUTOVER` because User lacks a history
of shared files detached before V17. Malformed creation timestamps receive
`503 STORAGE_INVALID_FILE_METADATA`. Keep the User PostgreSQL and Storage clocks
synchronized for this cutoff. Upload a fresh file UUID for each subscription and
each replacement. The first assignment
publishes revision `1`. Repeating the current file set returns the current revision and
timestamp. A different file with a stale expected revision receives
`409 PROGRAM_REVISION_CONFLICT`, and a UUID already used for a different delivery,
an earlier revision, or a shared plan receives `409 PROGRAM_FILE_ALREADY_ASSIGNED`.
Storage `NOT_FOUND` is returned as `404 STORAGE_NOT_FOUND`. A foreign-owned file
receives `403` and a file with the wrong visibility or purpose receives
`400 INVALID_PROGRAM_FILE`.

User requests a link for at most ten minutes, bounded by the whole seconds left
on the subscription. With less than one second remaining, User returns
`403 SUBSCRIPTION_NOT_ACTIVE` before signing. After Storage responds, User
rechecks the subscription and assignment. A replacement during signing returns
`409 PROGRAM_REVISION_CONFLICT`. A malformed, elapsed, or out-of-window Storage
expiration returns `503 STORAGE_INVALID_LINK`. Already-issued bearer URLs can
remain usable until their signed expiry after replacement or cancellation. Signing
requires a Storage backend that supports presigned URLs. The filesystem backend
returns `503 STORAGE_UNSUPPORTED` through this endpoint.

Flyway V17 installs a trigger on shared-plan file writes before backfilling the
current `CoachPlan.fileId` references in the same transaction. Plan writes wait
for that transaction to commit, then both baseline and upgraded User replicas
reserve shared UUIDs in `plan_file_assignments`. The table's UUID key serializes
shared writes against individual assignments. Reservations roll back with their
writes and survive later replacement or detachment. The migration also stores
the upload cutoff and adds a coach-list index. Authorized legacy reads still use
the shared file. A legacy attach of a subscription program receives `409`.
If migrations and User writers use separate database roles, provision `SELECT`
and `INSERT` on `plan_file_assignments` and `UPDATE` on its `file_id` column
for the legacy trigger's upsert. Upgraded writers also need `SELECT` on
`subscription_program_rollout`.

#### Shared plan document

A shared document is visible to every active subscriber of the plan, independently
of individual programs and assessments. The owning coach sees `shared_file_id`
in `GET /api/v1/coaches/me/plan/{plan_id}`.

| Route | Behavior |
| --- | --- |
| `POST /api/v1/coaches/plans/{plan_id}/file` | Owner uploads a multipart `file`. A 201 response means the private INTERNAL_DOCUMENT is attached immediately, replacing the previous reference. |
| `PUT /api/v1/coaches/plans/{plan_id}/file` | Owner attaches an existing private INTERNAL_DOCUMENT via JSON `file_id`. |
| `GET /api/v1/coaches/plans/{plan_id}/file/download-url` | Owner, admin or current subscriber. The signature is capped at ten minutes and, for subscribers, the end of access. |
| `DELETE /api/v1/coaches/plans/{plan_id}/file?file_id={uuid}` | Owner detaches the expected reference. Other plans can keep using the same Storage object. |

Detaching a required guide for a live published term returns 409 `PLAN_FILE_IN_USE`.
Replace the guide directly with POST or PUT to preserve access.
A concurrent replacement during signing or a stale detach returns
`409 PLAN_FILE_CHANGED`. Refresh the current document before retrying.
Storage upload and plan attachment are separate commits. Check the plan after an
uncertain result. An unattached upload may require reconciliation in Storage.

In [Bruno](api-collection/service/bruno.json), copy the collection's `.env.example`
to a local `.env`. Use 55 for manual enrollment, 56 to list, 58 to edit and 59
to cancel an explicit test term. Select a subscription in 57 or 46, repeat 47 for
each service, then use 50, 51 and 48 in **Storage Integration**. Use the athlete token for 49.
For a shared document use 53 or 44, then 45. Requests 52 and 54 require explicit
cleanup identifiers. Verify local request overrides before executing a mutation.

#### Subscription program upload

`PROGRAM_UPLOAD_ENABLED` defaults to `false` and controls both multipart uploads.
For a personal program, User authorizes the active coach and
owned subscription before reading the body and rechecks both before and after
the Storage RPC. The upload accepts a 20 MiB file in a 21 MiB request, with at
most two in-flight uploads per replica and a 15-second elapsed body budget.
An uploaded UUID is reserved for its originating subscription. Publishing it
still requires a separate revision-checked assignment.

V20 adds the upload attempt and binding. V21 hardens the existing program and
shared-file write guards. It uses the `public` schema, requires
`READ COMMITTED` for guarded writers, and revokes PUBLIC access to the trusted
Storage evidence table. Before rollout, have the database owner confirm the
schema, effective privileges, and separation of trusted evidence writers from
guarded writers with read-only evidence access. Enable the route only after
contract and deployment approval. Configure streaming ingress to enforce the
21 MiB cap, a 15-second absolute body deadline, an idle timeout of at most five
seconds and the two-upload limit per replica. Set `PROGRAM_UPLOAD_STAGING_DIRECTORY`
to a dedicated, quota-limited mount with space for both staged files.

User commits an `OPEN` attempt with a correlation UUID, byte count and SHA-256
before dispatch. An uncertain result leaves the attempt open and User returns
a safe error without retrying the Storage RPC. If a binding fails, User tries
to record the validated UUID for reconciliation. A validated upload whose
authorization changed is quarantined. An unidentified attempt blocks new uses
of matching UUIDs unless authenticated Storage metadata proves a different byte
count or checksum. V21 reopens uncertain V20 rejections.

Reconcile after in-flight work has settled. Storage currently offers no lookup
by correlation UUID. Use trusted Storage evidence to confirm the exact private
`ATHLETE_PROGRAM` file by owner, byte count, checksum and timing. Check current and
historical assignments and shared reservations before quarantining a confirmed
unassigned UUID in a coach-locked transaction. Keep uncertain attempts open.

#### User-to-Storage mTLS

Configure `STORAGE_GRPC_HOST` to match the Storage server certificate SAN.
Provide the server CA, User client certificate chain and private key via
`STORAGE_GRPC_TLS_TRUST_CERTIFICATE`, `STORAGE_GRPC_TLS_CERTIFICATE` and
`STORAGE_GRPC_TLS_PRIVATE_KEY`. The client certificate URI SAN must match the
caller identity configured in Storage. In Compose, use paths inside the User
container, such as the read-only `/app/.keys` mount. Restart User after
certificate rotation. The same channel serves profile images, program uploads,
and existing Storage calls. Missing or invalid TLS material fails startup even
with program upload disabled. For a plaintext Storage server on the internal
Compose network, set these values in User's environment:

```dotenv
SPRING_PROFILES_ACTIVE=dev
STORAGE_GRPC_HOST=storage
STORAGE_GRPC_PORT=9090
STORAGE_GRPC_PLAINTEXT=true
```

User and Storage need a shared, trusted Docker network where `storage` resolves
to the Storage container. Keep the Storage gRPC port internal and set
`STORAGE_GRPC_PORT` to the port Storage listens on inside the container.
For a local process, plaintext also accepts `127.0.0.1` or `::1`.

## Contract decisions / intentional overrides

Read alongside sibling `api-contracts/rest/user.yaml`, `grpc/users.proto`, `events.md`, `docs/user-storage-scope.md` and `auth/docs/user-grpc.md`.

1. Each account uses its positive BIGINT `users.id` across REST, gRPC and account events. REST `userId`, `coachId`, and account reviewer IDs are JSON numbers.
2. User validates signed Auth access tokens (`typ=at+jwt`, `token_use=access`). The `sub` claim is the decimal string of `users.id` and `roles` is an array. Privileges require a signed role that matches the current database role. Every protected request checks that the account exists and is ACTIVE.
3. Account/profile creation is synchronous and atomic through Auth→User CreateUser. User emits UserRegistered on user.events after creating the account/profile. Auth handles login and session revocation.
4. Canonical email is stripped and lowercased with Locale.ROOT. Phones are stripped **E.164**, consistently for registration/check/login; local `09...` input is rejected. REST's previous `09...` representation is superseded by E.164 nullable phone. Optional missing email is null (phone-only account allowed). REST phone is null until verified; registration sets email_verified=true only when email is supplied, and phone_verified=false. Approved D5 requires restricted Auth CreateUser to attest that the supplied email already passed OTP verification before signup; User does not verify OTP itself. There is no verification API in this scope. PostgreSQL lower-email unique index and phone unique index enforce race-safe uniqueness without CITEXT. Existence checks remain advisory.
5. Credential version starts at 1. A single conditional UPDATE swaps hash/version/timestamp only for the expected version; a lost race is gRPC ABORTED, missing account NOT_FOUND. `CREDENTIALS_MAX_AGE` is ISO-8601 duration (`P90D`, for example), defaults **PT0S = disabled**; expired is explicitly computed in every UserAuthInfo response, independently of account status. No password content transformation is performed.
6. REST exposes only ACTIVE/SUSPENDED account states; proto's pending/deactivated states are not created. Birth date/gender/avatar are profile fields; avatar/result-image references are validated opaque relative Storage URLs, not fetched or uploaded here.

## Coach identifier round trips

`coachId` is the persisted numeric account ID, which is also the primary key
of the coach profile.
The same ID returned by either coach list is accepted by coach detail/admin
routes. Only PENDING applications can be approved/rejected: an already-approved
public coach correctly returns `409 INVALID_STATE`, not a fabricated `404`.

## Persistent two-factor enrollment

Flyway `V2__persist_two_factor_authentication.sql` adds
`users.two_factor_authentication BOOLEAN NOT NULL DEFAULT FALSE`. It upgrades the
existing database without rewriting V1 or recreating accounts. Existing and new
accounts remain non-enrolled (`false`) until an authorized enrollment process
changes the persisted value; email/phone verification does not enable 2FA.

Every account-bearing gRPC response maps this stored value to the published
`UserAuthInfo.two_factor_enabled` field of `users-grpc-contract:3.1.0`, including
login by email/phone/ID, GetUserById and CreateUser.

Active ATHLETE and COACH accounts can manage their own enrollment:
- `PUT /api/v1/users/me/2fa/enable`
- `PUT /api/v1/users/me/2fa/disable`

Both require an access token, have no request body, and return HTTP 200 with
`data: {"twoFactorEnabled": true}` (enable) or `false` (disable) in the standard
envelope. Repeated requests are idempotent. Enabling requires a verified email
(409 `VERIFIED_EMAIL_REQUIRED`), matching Auth's default email OTP channel.
`GET /api/v1/users/me` exposes the current `data.twoFactorEnabled` value.
Ordinary profile updates cannot change the setting. Auth remains responsible for
password/OTP verification; disabling the personal flag does not override Auth's
global OTP policy. These endpoints use existing access-token authorization and
do not perform fresh password or OTP confirmation or revoke existing sessions;
step-up authorization requires coordination with Auth.

The `CoachLookupRegressionTest` and `TwoFactorPersistenceTest` suites run temporary
real PostgreSQL using the test-only embedded-postgres dependency, so JPA identifier
mapping and the V1→V2 upgrade can be exercised without Docker. They create and stop
their own isolated database and do not contact the development/production database.
The first run downloads platform-specific PostgreSQL test binaries. Existing Kafka
Testcontainers tests still require an already-running Docker engine.

### Frontend integration (documented only — no frontend change in this task)

The public form needs no session, cookie or token. It must **not** be placed behind the
authenticated app shell, because the whole point is that a visitor can apply before
registering.

```http
POST /api/v1/coaches/applications
Content-Type: application/json

{
  "firstName": "Sara",
  "lastName": "Ahmadi",
  "email": "sara@example.com",
  "phone": "+989121234567",
  "headline": "Strength coach",
  "bio": "Fifteen years coaching strength athletes.",
  "specialties": ["Strength"],
  "experienceYears": 12,
  "certificates": [{ "category": "FEDERATION", "title": "NSCA-CSCS", "issuer": "NSCA", "fileId": "22222222-2222-4222-8222-222222222222" }],
  "instagramHandle": "sara.coach",
  "locale": "fa"
}
```

Success is `201` with the standard envelope:

```json
{
  "success": true,
  "code": "SUCCESS",
  "message": "Operation successful",
  "messageFa": "عملیات موفق بود",
  "data": {
    "applicationId": "…",
    "status": "PENDING",
    "lookupToken": "…43 characters…",
    "submittedAt": "2026-11-18T08:00:00Z"
  },
  "timestamp": "2026-11-18T08:00:00Z"
}
```

- `400 VALIDATION_FAILED` carries `data[]` of `{field, code, message, messageFa}`.
- `429 RATE_LIMITED` means the client should back off; show a retry message.
- Show a neutral confirmation ("we received your application") for both new and
  duplicate submissions; do not imply that submitting created an account.
- The status page calls `GET /api/v1/coaches/applications/{lookup_token}`, which returns
  only `applicationId`, `status`, `submittedAt` and `reviewedAt`.
- Store `lookupToken` locally (for example `sessionStorage`) if the applicant should be
  able to check status later in the same browser; there is no recovery by email yet.

The admin screen is a normal ADMIN-authenticated page calling the four
`/api/v1/admin/coaches/applications` routes; the list accepts `page`, `size` and
`status`, and approve/reject require `{ "reason": "…" }` for rejection.

## Build and tests

Prerequisites are JDK 21 (or newer targeting release 21) and Maven Central access. To resolve `users-grpc-contract:3.1.1` from GitHub Packages, configure credentials under server ID `github-vigo-contracts` in `~/.m2/settings.xml`. A locally installed contract also works.

```sh
bash ./mvnw -B -ntp test
bash ./mvnw -B -ntp package
# Explicit integration suite; needs an already running Docker-compatible engine:
bash ./mvnw -B -ntp -Pintegration verify
```

On Windows, use `mvnw.cmd` from this directory. Unit and security tests use synthetic local RSA keys and in-process gRPC. Testcontainers integration tests use PostgreSQL and Kafka through the integration Maven profile and are skipped when Docker is unavailable. Never start a Docker daemon as part of tests.

Release 1.0.3 verification: `bash ./mvnw -B -ntp -Pintegration verify` built the
JAR and passed 47 tests with zero failures, errors or skips (local JDK 23 targeting
Java 21). This includes real temporary PostgreSQL coach lookup/proxy regressions
and the V1→V2 migration/2FA persistence test. The seven Docker-based PostgreSQL/Kafka
integration tests were skipped because Docker was unavailable; they are not passing
integration results. No deployed server was contacted or changed.

## Docker build and publishing

The Docker build downloads the published gRPC contract from GitHub Packages. Configure the `github-vigo-contracts` server in your Maven settings and pass the file as a BuildKit secret.

```sh
docker build --secret id=maven_settings,src="$HOME/.m2/settings.xml" -t logtaha/vigo-user-service .
```

`docker compose build` uses `$HOME/.m2/settings.xml` by default. Set `MAVEN_SETTINGS_FILE` to use another settings file.

The `Docker Build & Push` workflow publishes to `logtaha/vigo-user-service` on Docker Hub. The Git tag `build-and-push` or a manual run with an empty tag publishes `sha-<short-sha>`. The Git tag `build-and-push-<version>` or a manual run with a tag publishes both that tag and `latest`.

Configure `DOCKERHUB_USERNAME`, `DOCKERHUB_TOKEN` and `MAVEN_TOKEN` as GitHub Actions secrets. Set `MAVEN_USERNAME` as a secret or variable. Use a classic GitHub personal access token with `read:packages` for `MAVEN_TOKEN` and give its owner access to the contracts package.

## Configuration and local run

Spring does **not** automatically import `.env`. Copy `.env.example` to untracked `.env` and export values into the process/IDE, or let Compose pass them. Do not commit credentials, tokens or keys. Required: SPRING_DATASOURCE_URL/USERNAME/PASSWORD, KAFKA_BOOTSTRAP_SERVERS, AUTH_JWKS_URI, JWT_ISSUER, JWT_AUDIENCE. No defaults or validation bypass for issuer/audience/JWKS. Explicit local sample issuer/audience are in .env.example; configure the actual Auth issuer to match. Host process JWKS commonly uses `http://localhost:8080/.well-known/jwks.json`; Compose uses `http://auth:8080/...` and must match actual Auth listen configuration.

- Provision database **vigo_user_service** before startup; Flyway creates tables, Hibernate validates, open-in-view off, timestamps timestamptz. Dev may share the shared PostgreSQL credentials. Production should have a dedicated service login/schema owner and a separate migration identity, least-privilege SQL grants, encrypted connections/backups; do not share superuser credentials.
- Shared Kafka already provisioned by the parent project: host `localhost:19092`, containers `kafka:9092`, topic `user.events`. Compose joins external configurable `${APP_NETWORK_NAME:-vigo-app}`; it does not create the network or shared DB/Kafka.
- The image runs as the nonroot `vigo` user and checks health on the management port. Compose uses a read-only filesystem with a `/tmp` tmpfs, drops all capabilities, and publishes the HTTP and gRPC ports on loopback.
- Host process: export variables, set explicitly selected gRPC mode below, then `./mvnw spring-boot:run`. No app/services were started for this implementation beyond synthetic tests.
- Host logging uses the Auth terminal format and sends JSON to Vector at `localhost:5044`. Set `LOGGING_VECTOR_DESTINATION` to override the address or set it to an empty value for console-only output. The Docker image writes JSON to stdout for Vector's `logging=true` collection. Vector forwards both sources to Elasticsearch.

### HTTP client IP behind Nginx

Like Auth, User uses Spring's `framework` forwarded-header strategy. Keep port `8081` on loopback and route external HTTP requests through the trusted Nginx proxy. In the existing User proxy location, use the same header handling as Auth. If Nginx is behind Cloudflare, reuse Auth's trusted real-IP configuration so `$remote_addr` contains the client address.

```nginx
proxy_set_header Forwarded "";
proxy_set_header X-Forwarded-For $remote_addr;
proxy_set_header X-Forwarded-Host $host;
proxy_set_header X-Forwarded-Proto $scheme;
proxy_set_header X-Forwarded-Port "";
proxy_set_header X-Forwarded-Prefix "";
proxy_set_header X-Forwarded-Ssl "";
```

Test with an `ATHLETE` token and `GET /api/v1/users` through the public URL. The `access_denied` event for the `403` should record the forwarded client address in `ip_address`. A direct request to `127.0.0.1:8081` from the server records the connection peer, which can be the Docker bridge address. Set `SERVER_FORWARD_HEADERS_STRATEGY=none` for a deployment that accepts direct, untrusted HTTP requests.

### gRPC transport / service authentication

The server requires a valid TLS certificate, private key, client CA trust bundle, and exact Auth URI identity at startup in production. Production gRPC validates client certificate chains and authorizes calls by exact URI SAN. Account and credential RPCs require `GRPC_AUTH_SERVICE_IDENTITY`. `ActivatePlanSubscription` requires `GRPC_ORDER_SERVICE_IDENTITY` over mTLS. The [development Compose setup](docs/plan-purchase.md#configuration-and-bruno) allows a plaintext callback from Order's configured private peer address.

```
GRPC_TLS_CERTIFICATE=/app/.keys/user.crt
GRPC_TLS_PRIVATE_KEY=/app/.keys/user.key
GRPC_TLS_TRUST_CERTIFICATE=/app/.keys/service-ca.crt
GRPC_AUTH_SERVICE_IDENTITY=spiffe://vigo.local/service/auth
GRPC_ORDER_SERVICE_IDENTITY=spiffe://vigo.local/service/order
GRPC_BIND_ADDRESS=0.0.0.0
```

Provision certificates through your internal CA: server leaf needs DNS SAN matching the hostname Auth dials plus serverAuth EKU; Auth client leaf needs clientAuth EKU and the **exact URI SAN** above; use only an appropriately restricted service CA trust bundle. Store/mount PEM private keys read-only accessible to the nonroot `vigo` user. Never use Auth's JWT signing private key for service TLS. Renew/redeploy before expiry; no hot certificate reload is implemented. For a local disposable CA, OpenSSL `req -x509` plus `x509 -req -CA ... -CAkey ... -extfile ...` can issue leaves with SAN/EKU extensions, but production keys must come from managed service PKI. The service never generates keys automatically.

**Current Auth plaintext client is incompatible with production mTLS.** To exercise same-host dev only, set BOTH `SPRING_PROFILES_ACTIVE=dev` and `GRPC_DEV_PLAINTEXT_ENABLED=true`; outside dev, the flag fails startup. Prefer loopback `GRPC_BIND_ADDRESS=127.0.0.1` on host. Compose binds inside the container to 0.0.0.0 to support Auth containers, even though host port maps loopback. **Every peer on the shared Docker network can then read/update credentials**; this is an explicit insecure development exception, not a production security boundary. Do not enable on an untrusted network. Production requires upgrading Auth to mTLS client support before integration.

Server is Spring SmartLifecycle-managed with graceful 15-second shutdown and forced cleanup fallback. There is no custom unmanaged executor.

### First administrator bootstrap

No registration field, public admin creation route, or hardcoded account elevates privileges. Create a normal ATHLETE account through authorized Auth→User gRPC. An authorized database operator may perform a one-time controlled bootstrap, with application writes paused and the account ID checked out of band:

```sql
BEGIN;
SELECT id, role, status FROM users WHERE id = :'verified_user_id' FOR UPDATE;
-- Verify the intended ACTIVE ATHLETE and bind their numeric ID in the SQL client.
UPDATE users SET role='ADMIN', updated_at=now(), version=version+1
 WHERE id=:'verified_user_id' AND role='ATHLETE' AND status='ACTIVE';
-- Verify exactly one affected row and record approval/audit evidence before COMMIT.
COMMIT;
```

This exceptional operational bootstrap bypasses the application outbox and must be audited/reconciled separately with Auth. Do not use it as routine role management. Existing token remains ATHLETE; obtain a fresh ADMIN token from Auth. There is no development JWT bypass or seeded password.

## Outbox and operational semantics

Each domain change and outbox row commits in one PostgreSQL transaction. Changes lock the user aggregate and each event receives a monotonically increasing `aggregate_version`. Account events now use version 2, a numeric JSON `aggregate_id`, and its decimal string as the Kafka key. Coach application events carry the application UUID as their aggregate ID and Kafka key. Approval and rejection events use version 2 with a numeric `reviewed_by`. Application submission stays at version 1.

V11 converts existing application reviewers and unpublished event references before dropping `users.public_id`. It fails if a referenced legacy account lacks a numeric mapping. Published outbox entries retain their original payloads and keys. Coordinate the deployment with REST clients and Kafka consumers, and drain the previous relay and any in-flight deliveries before switching Kafka keys to preserve processing order across the cutover.

Relays claim only each aggregate's oldest unpublished head with `FOR UPDATE SKIP LOCKED`, including backoff/lease exclusion; later events cannot bypass an older leased/retrying row. Claims expire after60s; tokens fence stale workers. During send, a DB row lock is retained until the producer reports final broker outcome; reclaim skips locked heads, even after lease expiry. Terminal acknowledgement is awaited before marking published. Failure increments attempts and delays5s without recording sensitive error text. acks=all, idempotence enabled, one in-flight request per producer connection. Crash after ACK/before DB mark may redeliver the same stable event_id: **at-least-once, not exactly-once**. Consumers must deduplicate IDs and enforce aggregate versions, including historical duplicates. Do not change partition counts without an ordering migration plan.

Metrics: `user_outbox_backlog`, `user_outbox_lag_seconds`, `user_outbox_retries_total` (Micrometer Prometheus naming). No last_error payload/exception storage. Retain/monitor published rows operationally; no cleanup deletes unpublished events. The relay deliberately holds one DB connection/row lock while awaiting broker delivery: size the pool and monitor broker outages. Keep producer delivery timeout bounded. External Kafka ACL/TLS/SASL and broker topic durability are deployment requirements; shared dev plaintext broker is not production hardening.

## Bruno / gRPC tooling

In Bruno, use **Open Collection** and select `api-collection/service/`. The **User** collection groups requests by workflow. **Public Coaches and Plans** contains the public coach list, coach profile, and plan details in browsing order. **Health and Metrics** contains the health and private Prometheus requests. The response examples are synthetic fixtures.

For protected requests, copy `api-collection/service/.env.example` to an untracked `.env` in the collection directory and set `USER_BEARER_TOKEN`. Replace the sample numeric IDs with real account IDs as needed. For Prometheus, use the private management endpoint on port 8082.

`GrpcEndpointTest` exercises the account and settlement RPCs in process. To call them manually, point `grpcurl` at the sibling proto file.

```sh
# Authorized mTLS: add -cacert <service-ca.crt> -cert <auth-client.crt> -key <auth-client.key>.
# Dev ONLY: add -plaintext instead; never put real password hashes into saved shell history.
grpcurl -import-path ../api-contracts/grpc -proto users.proto -d '{"user_id":1}' localhost:50051 vigo.user.v1.UserService/GetUserById
```

Equivalent request fields: GetUserLoginInfoByEmail/CheckEmailExists `{email}`, GetUserLoginInfoByPhone/CheckPhoneExists `{phone}`, GetUserLoginInfoById/GetUserById `{user_id}`, CreateUser `{email?,phone?,first_name,last_name,password_hash}`, ChangeUserPassword `{user_id,new_password_hash,expected_credential_version}`. For credential mutations feed synthetic JSON on stdin with `-d @` from a protected temporary source rather than command history; never log real responses. GetUserById contains no hash; only three login RPCs return it to Auth.

## Remaining deployment dependencies

Auth must use contract 3.1.0 numeric subjects, production mTLS, and user status/session handling. REST clients and the external OpenAPI contract need numeric account IDs and camelCase JSON properties. Kafka consumers must handle version 2 events with numeric account identifiers. Docker-dependent database/Kafka behavior and PKI handshakes require infrastructure verification.

## Coach plan management and payment processing

| Route | Access |
|---|---|
| GET /api/v1/coaches/{coach_id} | Public coach profile with all public plan summaries in `data.plans` |
| GET /api/v1/coaches/{coach_id}/plan/{plan_id} | Public details for one plan owned by the coach |
| GET /api/v1/coaches/me/plan | COACH, returns all owned plan summaries in `data` as an unpaginated array |
| GET /api/v1/coaches/me/plan/{plan_id} | COACH, returns full details for one owned plan |
| GET/POST /api/v1/coaches/me/plans | COACH; create requires an approved coach |
| GET /api/v1/coaches/me/plan/form-options | COACH, returns active `includeOptions`, full `generalFields`, and `features` with only `id`, `code`, and `label` |
| GET /api/v1/coaches/me/plan/form-options/features/{id} | COACH, returns the active feature and all its active field definitions in `fields` |
| PATCH /api/v1/coaches/me/plans/{plan_id} | Owner COACH, partial update |
| PUT /api/v1/coaches/me/plans/{plan_id}/recommendation | Owner COACH, marks an active, unarchived plan as the only recommendation |
| DELETE /api/v1/coaches/me/plans/{plan_id} | Owner COACH, archives the plan |
| POST /api/v1/coaches/me/plans/{plan_id}/unarchive | Owner COACH, restores the plan |

The public routes require an approved coach with an active COACH account.
A plan appears when `is_active = true` and `is_archived = false`. The profile
returns `plans: []` when the coach has no public plans. Summaries are ordered by
`display_order`, then `id`. Each summary includes up to three selected feature
labels (`id`, `code`, `label`) ordered by the feature catalog's `display_order`,
then feature `id`.

Plan detail includes the description, first delivery time, included services,
all selected features with their saved field values, and `general_fields` for
saved plan-level values. Select fields return their saved codes in `value` and
the corresponding display labels in `selected_options`. An unavailable plan or
a plan belonging to a different coach returns `404 NOT_FOUND`.

Both public plan views include `price`, `compare_at_price` and `currency` in the
plan's stored currency. For `IRR` plans, `price_rial` and `compare_at_price_rial`
contain the rial amounts. For other currencies both rial fields are `null`.

The `/me/plan` reads use the same summary and detail fields and include both
`is_active` and `is_archived`. They cover every plan owned by the authenticated
coach, including inactive and archived plans. The detail also includes `status`,
`created_at` and `updated_at`. A missing plan or one owned by another coach
returns `404 NOT_FOUND`.

The authenticated coach can edit only their own active, unarchived plans.
PATCH returns 403 for another coach's plan, 404 for an unknown plan,
`409 PLAN_ARCHIVED` for an archived plan, and `409 PLAN_INACTIVE` for an
inactive plan. The catalog of services includes `WORKOUT`, `NUTRITION`,
`SUPPLEMENT`, and `CHAT_SUPPORT`.

The coach completes the form locally and submits one `POST /api/v1/coaches/me/plans`.
A successful transaction returns HTTP 201 with `data.planId`, `status` equal to
`ACTIVE`, `isActive` equal to true and `isArchived` equal to false.
The coach can archive and restore their own plan.

| Request property | Rule |
|---|---|
| `title` | Required text, 3–80 characters after trimming |
| `price`, `durationDays` | Required JSON integers. New plans are priced in Iranian rials with a minimum of 10,000. Duration is 1–365 days. |
| `includes` | One or more distinct active service codes |
| `featureIds` | Optional array of distinct active feature IDs |
| `fieldValues` | One answer per field ID, covering all active required general fields |
| `summary`, `description` | Optional text up to 180 and 1,500 characters respectively |
| `firstDeliveryDays` | Optional nonnegative integer. Zero represents same-day delivery. |

On POST, the server assigns the currency, initial status and `compareAtPrice`.
The initial `compareAtPrice` equals `price`. Sending `compareAtPrice` in the POST
body produces an `UNKNOWN_FIELD` issue. Sending `currency`, `coachId`, or
`isActive` also produces `UNKNOWN_FIELD`. Older plans retain their stored
currency on edit.

On POST, `fieldValues` contains entries with `fieldId` and `value`.
Supply all active required general fields, including `PLAN_LEVEL`. The form-options
response includes `id`, `code`, `label`, `type`, `helpText`, `valueType`, `required`,
and `validationRules` for each field in `generalFields`. Send level selections
as an array of option codes, for example `["BEGINNER", "INTERMEDIATE"]`.
The optional `featureIds` list selects features. Load their optional fields
from `form-options/features/{id}` and submit them only for selected features.

Management responses for listing, creating, and editing plans include
`features` with `id`, `code`, and `label`, alongside `featureIds`. Each entry in
`fieldValues` includes `fieldId`, `code`, `label`, and `value`. `featureId`
identifies the owning feature and is null for general fields. For select fields,
`selectedOptions` contains the stored option codes with their display labels.

#### Partial edits with PATCH

Send `PATCH /api/v1/coaches/me/plans/{planId}` with any subset of the editable
properties. For example, `{"price":130000}` sets both prices to 130000. Send
`compareAtPrice` by itself to change only the comparison price, or with `price`
to set both explicitly. The comparison price can be equal to or higher than
`price`. Omitted properties keep their stored values, with the comparison price
following a supplied `price` when `compareAtPrice` is omitted. An empty object
returns the current plan. Send JSON null to clear `summary`, `description`,
`firstDeliveryDays`, or `compareAtPrice`. Supplied values for `title`, `price`,
and `durationDays` must be non-null. The plan ID belongs in the URL.

Example with illustrative IDs from the form options and feature details

```json
{
  "summary": null,
  "includes": [{"code": "WORKOUT"}],
  "fields": [{"fieldId": 12, "value": 4}],
  "features": [
    {"featureId": 3, "fields": [{"fieldId": 18, "value": 14}]},
    {"featureId": 5, "fields": null}
  ]
}
```

- A supplied `includes` array replaces the selected services. Keep at least one
  service.
- Root `fields` updates only the general answers listed by `fieldId`. Supply a
  non-null `value` for every entry.
- Each entry in `features` targets one feature. Supply its ID and a `fields`
  array with non-null values to add or edit it. Sending `"fields":null` on the
  feature removes it and all its answers.
  Omitted features and answers keep their saved values. An empty `features`
  array applies zero feature changes.
- The server validates the entire patch before applying it. A failed edit
  leaves the plan and its selections intact. A successful edit returns the
  complete plan with `includes`, `featureIds`, `features`, and `fieldValues`.

An `INTEGER` answer must be a JSON integer within the catalog's bounds. A
`SINGLE_SELECT` answer is an option code. A `MULTI_SELECT` answer is a nonempty
array of distinct option codes. A `TEXT` answer is a nonblank string, trimmed
and checked against the field's `minLength` and `maxLength` in Unicode code
points. Omit the entry for an unanswered optional field.

Invalid submissions return HTTP 400 with `code` equal to `VALIDATION_FAILED`.
`data` contains the errors from the submission. Each issue carries a property
path and an English code. Catalog issues also identify the submitted feature
or field when known. A missing required answer uses the path `fieldValues`
and the missing catalog field ID. The front end can map these codes to localized messages.

| Issue codes | Meaning |
|---|---|
| `INVALID_REQUEST_BODY`, `UNKNOWN_FIELD` | Unreadable body or unexpected property |
| `READ_ONLY_FIELD` | PATCH attempted to set a server-managed property such as `planId`, `isActive`, or `currency` |
| `REQUIRED_FIELD_MISSING`, `INVALID_VALUE_TYPE`, `EMPTY_SELECTION` | Missing answer, wrong JSON type or empty required selection |
| `INVALID_ID`, `INVALID_CODE` | Invalid ID or service code format |
| `UNKNOWN_ID`, `UNKNOWN_CODE`, `INACTIVE_ITEM` | Catalog item missing or inactive |
| `DUPLICATE_ID`, `DUPLICATE_CODE` | Repeated field, feature or service |
| `FEATURE_NOT_SELECTED` | Answer belongs to a feature the coach did not select |
| `FIELD_SCOPE_MISMATCH` | PATCH placed a field outside its owning feature or a general field inside a feature |
| `OPTION_NOT_ALLOWED`, `DUPLICATE_OPTION` | Invalid or repeated option within an answer |
| `INTEGER_TOO_SMALL`, `INTEGER_TOO_LARGE` | Integer outside `params.min` or `params.max` |
| `TEXT_TOO_SHORT`, `TEXT_TOO_LONG`, `INVALID_TEXT` | Text outside the length bounds or containing a null character |
| `COMPARE_AT_PRICE_NOT_GREATER_THAN_PRICE` | Submitted comparison price is below the selling price |

Example entries in `data` using illustrative field IDs

```json
[
  {"field":"fieldValues[0].value","fieldId":4,"code":"INTEGER_TOO_LARGE","params":{"max":7}},
  {"field":"fieldValues","fieldId":5,"code":"REQUIRED_FIELD_MISSING"}
]
```

V10 moves existing level selections into `coach_plan_field_values` and removes
`coach_plan_levels`.

Plan endpoints use numeric identifiers. `planId` is the plan's ID and
`coachId` is the coach's numeric user ID.
Authenticated requests still identify the caller through the JWT subject.

### Athlete plan purchases and subscriptions

| Request | Behavior |
|---|---|
| `POST /api/v1/users/me/plans/{plan_id}/purchase` | Creates or reuses an Order and returns its `orderId`. Send an `idempotencyKey` UUID and mandatory `basicInfo` for new purchases; reuse both on retries. |
| `GET /api/v1/users/me/subscriptions` | Lists the athlete's active subscriptions by default. Pass `active=false` for expired and cancelled subscriptions, including archived plans. |
| `vigo.user.v1.UserService/ActivatePlanSubscription` | Order calls this internal gRPC method after committing settlement. User activates access from the settlement timestamp for the duration in the saved quote. |

User creates orders through `order-grpc-contract:2.0.0`, with mTLS by default. The
[purchase guide](docs/plan-purchase.md) describes gRPC authentication,
environment settings, error responses and Bruno requests. The
[Order service](https://github.com/vigo-platform/order) serves order details,
order lists and payments.

### Coach applicant documents

`V4` adds first/last name, a public profile-image file id, and child tables for
certificates and work experience. Certificates are categorical: `UNIVERSITY`
carries `fieldOfStudy` and `degree`, `FEDERATION` and `SKILL` do not, and sending
academic fields for those categories is rejected rather than silently dropped.
Each certificate references a private Storage asset (`fileId`) and requires one;
User stores no file bytes. The admin view exposes the references and the applicant
data; the public status endpoint still exposes neither.

### In-app notifications (Kafka v2)

User can stage signed `NotificationRequested` commands on `notification.commands.v2` alongside existing `user.events` (which remain unchanged). Apply Flyway V34 and configure the User service:

```dotenv
OUTBOX_ENABLED=true
NOTIFICATION_IN_APP_ENABLED=true
NOTIFICATION_SIGNING_KEY=<same hexadecimal key registered for user-service in Notification>
```

Use a dedicated secret of at least 32 random bytes (64 hex characters). The feature is opt-in; enabling it without a valid hexadecimal key fails startup. Enable the existing assessment and/or dynamic program features when those routes are needed. The receiving service must enable its Kafka v2 and IN_APP support and allow the producer, custom template, and channel.

| Successful business operation | Recipient | Command |
|---|---|---|
| First published revision (file or dynamic) | Athlete | انتشار برنامه جدید |
| Later published revision (file or dynamic) | Athlete | به‌روزرسانی برنامه |
| Verified Order settlement | Athlete | تأیید خرید |
| Verified Order settlement | Coach | خرید برنامه |
| Settlement with assessment scope, or coach assignment requiring assessment | Athlete | درخواست ارزیابی |
| First final assessment submission | Coach | تکمیل فرم ارزیابی |

A publication uses one command naming all actually published service kinds. Draft writes, HTTP errors, duplicate settlements, replayed file publications, and assessment draft/replay writes do not produce new commands. Revisions after the initial publication count as program updates; new independently published kinds use the same rule. Assessment edits after the first final submission do not repeat the completion notification. Manual assignments to an unlinked roster entry have no valid JWT subject, so no in-app command is generated until a qualifying operation has a linked account; historical actions are not backfilled.

A committed outbox row stores the exact UTF-8 JSON and lowercase hex HMAC-SHA256 signature of `notification.commands.v2\n<payload>`. Kafka key is `user-service:<event_id>` and the signature is transmitted via `notification-signature`. Retries preserve the payload and signature. Each command has one internal user ID as a string, locale `fa`, and the custom in-app template. The purchase's related commands share a correlation UUID. No assessment answers are included.

Kafka delivery is at least once; Notification must deduplicate by producer/event_id. Rotate the signing key only after draining pending signed commands (or retain verification support for the old key until they finish). Keep the key and outbox contents out of logs. Monitor the existing backlog/retry metrics and verify the actual broker/consumer integration in the deployment environment.
