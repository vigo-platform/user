# Vigo User service

Java 21, Spring Boot **4.1.2**, Maven wrapper 3.9.16 copied from API Gateway. Group `ir.vigoapp`, package `ir.vigoapp.user`; HTTP **8081**, gRPC **50051**, private management **8082**. No commits, remote or infrastructure provisioning is performed by this implementation.

## Approved scope / backlog mapping

| Ticket | Implementation | Verification |
|---|---|---|
| SCRUM-40 — Project skeleton, DB migrations, Docker Compose, health metrics | `pom.xml`, wrapper, `domain/`, `V1__users_coaches_outbox.sql`, Dockerfile, compose.yml, actuator/Prometheus | compile/package; PostgreSQL migration IT; static Compose validation |
| SCRUM-41 — Account registration for athletes and coaches | All eight `UserGrpcEndpoint` RPCs and `CredentialService`; gRPC CreateUser creates ATHLETE/ACTIVE; authenticated coach application creates PENDING without changing role | CredentialServiceTest, GrpcEndpointTest, uniqueness/CAS IT |
| SCRUM-42 — RBAC/security filter chain | `SecurityConfig`: RS256 signature, issuer, audience, numeric subject and role validation against the database | JwtSecurityTest uses real signed RSA tokens |
| SCRUM-43 — Admin user list, vetting, suspension | UserController/ProfileService, locked state transitions, self/admin protections | ProfileServiceTest; secured HTTP tests |
| SCRUM-44 — Self profile and public coach profile | readonly email/phone, validation, self views, approved-active public view | ProfileServiceTest, validation and route-order HTTP tests |
| SCRUM-45 — Transactional outbox/Kafka user.events | OutboxWriter/OutboxRelay; aggregate sequences, stable IDs, head-of-line leasing/fencing, broker ACK before mark | rollback, retry/reclaim, concurrent worker, real Kafka IT |
| SCRUM-46 — Unit/integration/security review | `src/test/`, explicit integration profile; security decisions below | exact commands/results below; live infra limitations remain |

**No public registration or auth endpoint.** No login, password policy/hashing/verification, OTP, token issuance/refresh, plans, relations, media, or internal REST APIs. Password change/reset authorization belongs to Auth; User stores the complete encoded hash unchanged. Credential values are never part of REST DTOs, event payloads or application logging. Unknown request fields are rejected, including role/status/email/phone in profile updates.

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

Both public coach endpoints return `has_active_plan`, `price`, `compare_at_price`, and `currency`. Only active, unarchived plans qualify. The eligible plan with the lowest ID sets the currency for the quote. Within that currency, the lowest price wins, with ties broken by plan ID. `compare_at_price` is nullable. When no plan qualifies, `has_active_plan` is `false` and both amounts and `currency` are `null`.

### Subscription program delivery

| Method and path | Access and response data |
| --- | --- |
| `GET /api/v1/coaches/me/subscriptions?page=0&size=20` | COACH. One row per owned subscription, newest first, size 1–100. Each row includes `subscription_id`, `athlete_id`, `athlete_display_name`, `plan_id`, `plan_title`, `subscription_status`, `starts_at`, `ends_at`, `delivery_status`, `program_revision` and `program_assigned_at`. |
| `POST /api/v1/coaches/me/subscriptions/{subscription_id}/program-files` | **Proposed**, disabled by default. Owning COACH with an active subscription. Send one `file` part in `multipart/form-data`. Returns `201 Created` with `data.file_id` (UUID) and `Cache-Control: no-store`. |
| `PUT /api/v1/coaches/me/subscriptions/{subscription_id}/program` | Owning COACH. Send `file_id` (UUID) and `expected_revision` (integer, `0` for the first assignment). Returns `subscription_id`, `file_id`, `delivery_status`, `program_revision` and `program_assigned_at`. |
| `GET /api/v1/users/me/subscriptions/{subscription_id}/program/download-url` | The subscribing ATHLETE. Returns `subscription_id`, `program_revision`, `url` and `expires_at` with `Cache-Control: no-store`. |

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
does not erase the delivery record. User expects the authoritative purchase flow to
create and activate subscriptions separately.

Use an active `PRIVATE` file uploaded through internal Storage gRPC with
purpose `ATHLETE_PROGRAM` and `owner_user_id` set to the authenticated coach. User
accepts only Storage creation timestamps strictly after the cutoff saved by V17.
Older UUIDs receive `409 PROGRAM_FILE_BEFORE_CUTOVER` because User lacks a history
of shared files detached before V17. Malformed creation timestamps receive
`503 STORAGE_INVALID_FILE_METADATA`. Keep the User PostgreSQL and Storage clocks
synchronized for this cutoff. Upload a fresh file UUID for each subscription and
each replacement. The first assignment
publishes revision `1`. Repeating the current file returns the current revision and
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

#### Proposed coach upload

Enable `PROGRAM_UPLOAD_ENABLED=true` only after the route, response, and deployed
Storage integration are approved. User requires a valid access token whose signed
COACH role matches the active User account. User takes the owner ID from the
authenticated numeric subject and checks subscription ownership and the active
window before reading the body. User checks persisted account role, account
status, and subscription eligibility again immediately before and after the RPC.

The route accepts exactly one file part named `file`. A second part, unexpected
field, conflicting multipart headers, or nested multipart receives `400`.
User stages at most 20 MiB of file data from a request of at most 21 MiB.
Staging has a 15-second elapsed budget and the route admits two uploads per User
replica without queueing. Excess concurrency receives `429`, over-limit bodies
receive `413`, and wrong request media types receive `415`. The upload-specific
parser and errors apply only to this route.

User sends a server-generated correlation UUID in the existing `UploadMetadata`
and forwards file data in 32 KiB chunks. Storage validates type and content.
User validates the returned ID, owner, visibility, purpose, size, and SHA-256
before recording the result. V18 records the attempt and reserves a successful
file UUID for its originating subscription. The assignment API still checks the
expected revision, Storage metadata, and V17 cutoff. The database rejects new
assignments of bound uploads to other subscriptions and rejects shared-plan use
of those UUIDs. V19 hardens both write guards.

##### Shared activation requirements

Keep the route disabled until ingress can enforce these settings for this exact
method and path. They apply to the upload route only.

- Stream requests to User without buffering the body at ingress. Cap the body
  at 22,020,096 bytes, allow two upstream uploads per User replica with no queue,
  and cancel the upstream body as soon as either side rejects the request.
- Enforce a 15-second absolute request-body deadline and an idle body timeout of
  at most five seconds. Stop forwarding and reset or close the body stream on
  timeout. The application also checks elapsed time between reads. Ingress
  deadlines interrupt stalled socket reads. Allow up to 60 seconds for the
  upstream response with the default 30-second Storage RPC deadline.
- Set `PROGRAM_UPLOAD_STAGING_DIRECTORY` to a dedicated per-replica mount, for
  example `/run/vigo-program-uploads` on a 48 MiB tmpfs owned by the User
  process with mode `0700`. Two admitted files require up to 40 MiB of staged
  data. For a non-tmpfs mount, check for abandoned staging files on restart
  before reopening ingress. Files use delete-on-close during normal operation.
- Apply Flyway V18 and V19 before enabling the route and run the corrected version on
  every User replica. V19 targets the `public` schema for User tables and guard
  functions. Flyway must apply it to the same schema and history as V17 and V18.
  User's unqualified Hibernate and JDBC queries must resolve those `public` tables.
  The migration role needs the authority to update existing attempts, create the
  evidence table and helpers, and replace the existing trigger functions.
  Besides the V17 grants, the User writer needs
  `SELECT`, `INSERT`, and `UPDATE` on `subscription_program_uploads` and
  `UPDATE` on the assignment table's `subscription_id`, `revision`, and
  `assigned_at` columns. The database guards lock the coach's existing user
  row and require that writer's normal user-row locking privileges.
- V19 requires `READ COMMITTED` for guarded subscription assignments and new
  shared-file reservations, including direct writers. The account row lock
  serializes the decision with upload admission. At higher isolation levels,
  locking that row alone can leave subsequent reads on an older snapshot.
  Have the database owner approve this isolation policy before rollout.
- The guards run with invoker rights and a fixed `pg_catalog, pg_temp` search
  path. Runtime roles need `USAGE` on `public`, access to the qualified
  relations, and `EXECUTE` on the guard helpers if function grants are restricted.
  V19 revokes access to `public.subscription_program_storage_evidence` from
  `PUBLIC`. Before rollout, approve the effective grants, including memberships
  and default privileges. Give the trusted User service `SELECT` and `INSERT`
  for evidence from authenticated Storage metadata. Other guarded writers need
  read access only. Keep evidence immutable and restrict evidence writes to
  the trusted User service.
  Verify that the deployed Storage build keeps byte count and SHA-256 immutable
  for each UUID.

##### Orphan reconciliation

An `OPEN` attempt is committed in User before sending data to Storage. The
attempt records the correlation ID, coach, subscription, start time, byte count,
and SHA-256. User's own validation and size checks can reject a request before
the RPC. After dispatch, a gRPC status alone supplies no pre-commit receipt.
All failed RPCs return a safe `503` and leave the attempt `OPEN`. This includes
`RESOURCE_EXHAUSTED` when User cannot read an oversized Storage response after
Storage has committed the file. A broken stream can also leave partial data
for Storage to discard. V19 reopens V18 `REJECTED` rows because the older
records provide no reliable distinction between these outcomes.

An invalid success response or failed User binding also leaves the attempt
`OPEN`. After a binding write fails, User makes a separate attempt to record
the validated UUID on the open record for reconciliation. User never retries a
Storage upload automatically.

When the returned ID is validated, User records it as `READY` or `QUARANTINED`.
A failed final authorization or UUID reservation withholds the file ID and
quarantines the upload. An assignment failure for a `READY` upload can be retried
with the same ID on its originating subscription.

An `OPEN` attempt with a recorded UUID holds that UUID. For unidentified
attempts, the coach's new legacy assignments and shared attachments can proceed
when authenticated Storage metadata proves a different byte count or SHA-256
from every unidentified attempt. Identical fingerprints and missing evidence
remain held. Existing attachments and historical assignments stay in place.
Attaching a detached file again is a new guarded write. Its prior unscoped
reservation supplies no provenance. User does not use timestamps to rule out
a candidate.

For reconciliation, coordinate with the Storage owner after the client deadline
and any in-flight Storage work have settled. The contract accepts a correlation
ID and provides no lookup by that ID. The inspected Storage implementation
does not persist it. Use Storage-side evidence to match private
`ATHLETE_PROGRAM` assets by owner, byte count, checksum, and the attempt time.
Treat repeated matching uploads as ambiguous unless independent evidence
identifies the exact file. Keep ambiguous attempts open. The smallest Storage
capability that would resolve these cases is an authenticated attempt lookup by
correlation UUID, backed by a durable record of the committed file UUID or a
definitive pre-commit rejection.

For a confirmed candidate, inspect all `plan_file_assignments` rows for the
UUID, including historical revisions, shared reservations, and upload
reservations. Check current `coach_plans.file_id` references as well. With
operator approval, record a verified unassigned candidate as `QUARANTINED` and
reserve its UUID for the originating subscription in the same coach-locked
transaction. Close an attempt without a file only when Storage evidence
establishes that no upload committed. This workflow does not delete assets.
Any deletion requires verified ownership and a separately approved retention
decision.

#### User-to-Storage mTLS

| Environment variable | Configuration |
| --- | --- |
| `STORAGE_GRPC_HOST`, `STORAGE_GRPC_PORT` | Internal listener address. The host must match a DNS or IP SAN in Storage's server certificate. Defaults to `127.0.0.1:9090`. |
| `STORAGE_GRPC_TLS_TRUST_CERTIFICATE` | PEM bundle for the CA that issues Storage's server certificate. |
| `STORAGE_GRPC_TLS_CERTIFICATE` | PEM client certificate chain, with the leaf first. The leaf must be valid for TLS client auth and its SPIFFE URI SAN must exactly match Storage's `STORAGE_GRPC_CALLER_IDENTITY`. |
| `STORAGE_GRPC_TLS_PRIVATE_KEY` | Matching unencrypted PEM private key from a restricted, read-only secret mount. |
| `STORAGE_GRPC_TIMEOUT_MS`, `STORAGE_GRPC_UPLOAD_TIMEOUT_MS` | Positive deadlines in milliseconds. Defaults are 3,000 for metadata and URLs, 30,000 for upload. The streaming download deadline is ten times the metadata deadline. |
| `STORAGE_GRPC_PLAINTEXT` | Defaults to false. True is accepted only with `dev` as the only active Spring profile and `127.0.0.1` or `::1` as the host. |

Storage must trust the CA that issues the User client certificate. Configure both
ends before starting User, even if HTTP upload is disabled. User fails startup for
missing or invalid local TLS material and rejects failed server authentication
without fallback. Mount the PEMs in the User container at readable paths, such as
under its existing read-only `/app/.keys` mount. Restart User after certificate
rotation so it reloads the material.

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
login by email/phone/ID, GetUserById and CreateUser. There is no new REST enrollment
endpoint, factor secret storage, OTP generation or Auth change in this fix. Only
mark an account enrolled after the Auth-owned factor setup has completed; do not
use ordinary profile updates to change this security setting.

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

Prerequisites are JDK 21 (or newer targeting release 21) and Maven Central access. To download the published `users-grpc-contract:3.1.0`, configure GitHub Packages credentials under server ID `github-vigo-contracts` in `~/.m2/settings.xml`. A locally installed contract also works.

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

Default is **fail closed**: without valid TLS certificate/key/trust and exact Auth URI identity, server startup fails; plaintext flag defaults false. All eight RPCs are Auth-only. Production uses grpc-netty-shaded TLS, REQUIRED client certificate, CA chain verification, certificate validity, and exact URI SAN `GRPC_AUTH_SERVICE_IDENTITY` (example `spiffe://vigo.local/service/auth`). No CN fallback, metadata/header trust, reflection endpoint or anonymous health RPC. Configure:

```
GRPC_TLS_CERTIFICATE=/app/.keys/user.crt
GRPC_TLS_PRIVATE_KEY=/app/.keys/user.key
GRPC_TLS_TRUST_CERTIFICATE=/app/.keys/service-ca.crt
GRPC_AUTH_SERVICE_IDENTITY=spiffe://vigo.local/service/auth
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

`GrpcEndpointTest` exercises all eight gRPC methods in process. To call them manually, point `grpcurl` at the sibling proto file.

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

Internally, `PlanPurchaseService` creates a `PENDING_PAYMENT` subscription and calls Order. The request
carries numeric plan, coach and athlete IDs. The Order response and
`OrderPaid.data.order_id` use the numeric order ID. A payment-success event
activates access idempotently. The integration is disabled by default. If Order
is unavailable, the pending subscription is rolled back.

### Coach applicant documents

`V4` adds first/last name, a public profile-image file id, and child tables for
certificates and work experience. Certificates are categorical: `UNIVERSITY`
carries `fieldOfStudy` and `degree`, `FEDERATION` and `SKILL` do not, and sending
academic fields for those categories is rejected rather than silently dropped.
Each certificate references a private Storage asset (`fileId`) and requires one;
User stores no file bytes. The admin view exposes the references and the applicant
data; the public status endpoint still exposes neither.
