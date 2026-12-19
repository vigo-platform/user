# Coach dashboard · Athlete roster and invitations

[نسخهٔ فارسی](README.fa.md) · **Pre-development review** · API v3.1 · User `feature/coach-dashboard` at `8a43f20`

**Build the roster first.** A coach can add someone before signup or purchase. Keep the same `athleteId` when an account connects. A single `userId` may appear on several rosters. Only live subscriptions enforce the existing one-active-coach rule. Roster membership grants no access to plans or files.

## 1. Adding an athlete

Use `lookup` for a preview. On Add, recheck the full normalized email, ownership and account eligibility in the write transaction. Derive the coach from the token. Never identify an account by name or phone.

| Lookup result | Send invitation | Result of Add | `invitationResult` |
|---|---|---|---|
| `FOUND`, eligible athlete | Either | `201 CONNECTED`, no invitation or code | `ACCOUNT_ALREADY_EXISTS` |
| `NOT_FOUND` | On | `201 INVITED`, one invitation and code | `QUEUED` |
| `NOT_FOUND` or no email | Off | `201 MANUAL`, no invitation | `NOT_REQUESTED` |
| `ALREADY_ADDED` / `ARCHIVED` | Either | `409` with this coach’s `athleteId`. Open or restore | — |
| `NOT_ELIGIBLE` | Either | Generic `409`, no account details or write | — |

Only `FOUND` and `NOT_FOUND` set `canBeAdded=true`. Only `FOUND` returns an eligible account profile. Require an active `ATHLETE` with a verified email. Reject self, other roles, suspension and unverified email. Coaches can directly add eligible existing accounts without an invitation, OTP or prior coach-link grant; this also applies to an existing account discovered while editing or sending an invitation for an unlinked row. If the coach already has an active unlinked row for this email (for example after another coach’s invitation succeeded), lookup returns `FOUND` with that row’s `athleteId`; Add reuses the row and its description, source and invitation history.

**Proposed validation.** Require an explicit boolean `sendInvitation` on every add. For a person without an account, require both names (1–60 characters each). Use `Identifiers.email` and optional E.164 `phoneNumber`. Reject missing email on send with `400`. For a known account, use its profile and ignore conflicting coach inputs.

**Add response extension** · The coach checked Send, but the account already exists. This excerpt is inside `Envelope.data`.

```json
{
  "athlete": { "id": 125, "userId": 582, "source": "COACH_ADDED", "status": "CONNECTED" },
  "invitationRequested": true,
  "invitationSent": false,
  "invitationResult": "ACCOUNT_ALREADY_EXISTS",
  "invitation": null
}
```

Show “Connected · no invitation needed” for this result. Only render a code when the response contains a newly issued one. For a new invite return `invitationSent=false`, `invitationResult=QUEUED` and `invitation.deliveryStatus=QUEUED`. Notification currently emits no delivery receipt. User retains `QUEUED` and a null `sentAt`; it does not claim delivery or wait for an acknowledgment. Confirmed delivery statuses are deferred.

## 2. Signup and acceptance

### With a coach’s code

The invitee enters **code, OTP, then password**. For a new account, read both names from the selected coach’s row. Preserve existing profiles. No email is required from the invitee, whether entering the code manually or via a link. `ValidateAthleteInvitation` ignores the legacy request email field in contract 3.2.0 and returns the destination from the matching invitation. Never ask for a profile form. Keep the coach-entered phone local and unverified.

| Step | Contract and durable effect |
|---|---|
| Start | Validate `code` against the selected live invitation; check roster, coach, existing-account eligibility and coach-approval signup conflicts before OTP. Send OTP to the stored email. Return `sessionId`, `maskedEmail` and `otpExpiresAt`. Only the session enters `OTP_PENDING`. |
| Verify | Consume the OTP. Return `OTP_VERIFIED`, `nextStep`, `registrationToken` and `expiresIn=900`. Bind the token to session, invitation version, email and purpose. The athlete remains `INVITED` and invitation `PENDING`. |
| Complete | Accept only `registrationToken + password`. For `SET_PASSWORD` Auth validates and hashes the new password. For `ENTER_PASSWORD` it checks the current one without resetting it. Recheck account identity, eligibility and the selected `invitationId + generation + email` under lock. |
| Commit | In one User transaction, create or reuse the account, attach the original row, record `ACCEPTED / DIRECT_OTP`, revoke all other `PENDING` invitations for that email with reason `ACCOUNT_REGISTERED`, and mark the Auth session `COMPLETED`. Other roster rows remain unlinked. Return `201` for new or `200` for existing, with `athleteId`, `userId`, `status=CONNECTED` and `invitationStatus=ACCEPTED`. No login token. |

Wrong password, abandonment or token expiry leaves account, link and invitation untouched. Restart after expiry. If another signup won the race, return `409` and refresh. Never overwrite credentials. Replaying a successful completion with the same proof returns its stored result.

### Without a code

Auth’s `RegistrationService.complete` calls `UserGrpcEndpoint.createUser`. Preserve the existing coach-approval branch and ordinary account creation. On successful email signup, revoke every `PENDING` athlete invitation for the normalized email with reason `ACCOUNT_REGISTERED` in the same transaction. Do not link any coach automatically. Phone-only signup has no email cleanup.

**Multiple invitations.** One email may have simultaneous invitations from different coaches. Prior `REVOKED`, `EXPIRED` or `ACCEPTED` history does not invalidate a selected live invitation. On acceptance only the selected invitation becomes `ACCEPTED`; every other row still marked `PENDING` becomes `REVOKED`, including rows whose expiry time has already passed. Previously closed rows remain unchanged. Other coaches explicitly connect the existing account through lookup and Add, reusing their unlinked roster rows.

**Example** · A and B have pending invitations. A’s code creates/links the account for A, revokes B’s invitation, and leaves B’s roster row unlinked. Ordinary signup revokes both without linking either. Neither path creates a subscription.

**Operational diagnostics.** The structured JSON events below use the existing trace/span correlation and record `operation`, `phase` (where applicable), `duration_ms` and `result`. Known invitation, athlete, coach and user IDs, `stream_id`, generation, status and expiry let operators follow the same invitation across requests and the outbox. Public errors remain generic.

| Event | Diagnostic purpose |
|---|---|
| `athlete_invitation_issued` | Issued/rotated generation; `delivery_status=QUEUED` means saved to the outbox, not delivered by SMTP. |
| `athlete_invitation_validated` / `athlete_invitation_rejected` | `stage=VALIDATE` or `COMPLETE`, exact reason and gRPC status (e.g. `INVITATION_GENERATION_MISMATCH`, `INVITATION_REVOKED_ACCOUNT_REGISTERED`, `ACCOUNT_INACTIVE`). |
| `athlete_invitation_acceptance_completed` | Confirmed transaction outcome, `account_created`, `idempotent_replay`, and the number of competing invitations revoked on a new acceptance. |
| `athlete_invitation_failed` / `grpc_request_completed` | Unexpected failure, safe exception type, SQL state and constraint identifier when available. |
| `coach_athlete_lookup` | Lookup status, `can_be_added` and exact eligibility reason; `SUCCESS` means the lookup itself completed. |
| `coach_athlete_write_completed` / `coach_invitation_write_completed` | Roster changes and coach invitation outcomes, including rejection reason. |
| `user_registration_completed` / `user_registration_failed` | Ordinary registration, revoked invitation count and failure phase. |

Successful writes are logged after commit. No raw email, OTP, password hash, completion key, invitation code or token is added to these events; raw Hibernate JDBC error messages are disabled because they may include failing-row data. Search in Kibana by `event: "athlete_invitation_rejected" and invitation_id: 3` or by Trace ID to follow a request across services.

## 3. PostgreSQL and JPA

Flyway currently ends at V21. Use V22 for roster and permissions, V23 for invitations, and V24 for the durable HMAC key. Acceptance sessions are deferred. Use `BIGINT` identity keys, UTC `timestamptz`, audit timestamps and Lombok entities with `@Version`. Here `?` marks nullable columns.

| New entity and table | Main columns and foreign keys |
|---|---|
| `CoachAthlete` → `coach_athletes` | `coach_id → coach_profiles.user_id`, `user_id? → users.id`, `first_name?`, `last_name?`, `email?`, `phone_number?`, `description?`, `source`, `link_method?`, `linked_at?`, `archived_at?` |
| `AthleteInvitation` → `athlete_invitations` | `athlete_id → coach_athletes.id`, `email`, `code_hmac`, `code_lookup_hmac?`, `generation`, `status`, `expires_at`, `delivery_status`, `sent_at?`, `accepted_user_id? → users.id`, `accepted_at?`, `acceptance_method?`, `revoke_reason?` |
| `AthleteAcceptanceSession` → `athlete_acceptance_sessions` | `invitation_id → athlete_invitations.id`, `generation`, `session_hash`, `auth_challenge_ref`, `completion_key_hash?`, `result_http_status?`, `status`, `expires_at`, `completed_at?`, `result_user_id? → users.id` |
| `CoachLinkGrant` → `coach_link_grants` | `coach_id → coach_profiles.user_id`, `user_id → users.id`, `granted_at`, `revoked_at?`, `evidence_ref` |

One coach owns many rows. A row links to zero or one user and has many historical invitations. One invitation can have multiple sessions. Keep `CoachInvitation` for coach applications. In `plan_subscriptions`, `athlete_id` still points to **users.id**.

- Unique `(coach_id,email)` and `(coach_id,user_id)` when populated, including archived rows. One live grant per pair. Index `(coach_id,archived_at,created_at,id)` and pending `(email,expires_at)`. Allow one `PENDING` invite per row and a globally unique `code_lookup_hmac` for newly issued codes. Expire stale entries before insert.
- Require all three acceptance fields exactly when `ACCEPTED`. Expose `acceptanceMethod`, `acceptedAt` and `acceptedUserId` in coach history. A direct add sets `link_method=EXISTING_ACCOUNT` with no fabricated invitation. Keep initial `source` as `COACH_ADDED` or `PURCHASE` forever.
- Derive roster status from a link first, then the latest invitation. Map pending, expired, revoked or absent to `INVITED`, `INVITATION_EXPIRED`, `INVITATION_REVOKED` or `MANUAL`. Evaluate expiry at read time. Archive is independent.
- **Coach link grants.** Retain `coach_link_grants` and the existing `grantCoachId` opt-in through `PUT /api/v1/users/me` for compatibility and recording explicit consent. Successful acceptance with a code still records consent for the selected coach. No grant is required or created when a coach adds an existing eligible account directly. Ordinary signup revokes pending invitations; no reconciliation or automatic linking is performed.
- **Names.** Current `users` stores only `display_name`. Add nullable `first_name` and `last_name` in V22. Preserve legacy display names without guessing a split. Require both names on unlinked roster rows.

## 4. Rules shared across endpoints

**Record changes.** Only the owner can see `description` (nullable text, max 2,000). Omission preserves it on PATCH. Null or trimmed blank clears it. Exclude it from search, email, events and public output. Connected identity comes from the profile. Changing an unlinked email requires fresh eligibility checks and cancels prior invites and sessions. Archive does the same without deleting history. Restore never revives a code.

**Invitation lifecycle.** Issue a random five-character uppercase alphanumeric code for 72 hours. Show it only on issuance or resend. Resending a pending invite rotates the code, increments the generation, renews expiry and cancels sessions. Revoke cancels pending only. After expiry or revocation issue a new ID. Recheck the account before every send. If already eligible, commit the link, close the obsolete invite, then return `409` for the redundant send and refetch the row.

**Delivery.** Stage `AthleteInvitationRequested` in the same transaction via the existing `OutboxWriter`. The relay publishes to `user.events` with producer `user-service`, event version 1 and the invitation stream UUID as Kafka key. Send exactly `invitation_id`, `generation`, `email`, `code` and `expires_at` in the JSON data, without application-level encryption. Notification owns SMTP, retry and deduplication by invitation/generation. Do not log the code. Keep only keyed HMACs of the code in the invitation row. V27 adds an indexed code-only HMAC for new issuances and resends, without changing the existing email-bound HMAC. During migration, live legacy invitations are matched against their stored email-bound HMAC; ambiguous live codes are rejected and must be resent. Deploy all User replicas together so old issuers cannot bypass global code allocation. V24 stores a randomly initialized 32-byte signing key shared by User replicas; no new environment variable is required. If a valid legacy `ATHLETE_INVITATION_HMAC_KEY` is already configured, retain it for the first issuance after migration to import it. No delivery receipt is implemented; any signup flow dependent on confirmed send is deferred.

**Concurrent requests.** Serialize signup and add by normalized email before lookup, then lock account, roster, invitation and session in order. Never wait for SMTP or Auth under a DB lock. Use `EXPIRED` for timed-out sessions and `CANCELLED` for invalidated ones.

**Auth integration.** Use `users-grpc-contract:3.2.0` unchanged. For direct acceptance, keep the Auth proof bound to the session and generation. Invite-only account creation joins the acceptance transaction and defers cleanup until the selected invitation has been accepted. Store a digest of the completion key and the result in the same commit. A retry can recover a lost response without creating another account.

**Purchases.** In `PlanPurchaseStore.activate`, after settlement validation, upsert by coach and account, then matching unlinked verified email. Preserve the row and its source. Use `PURCHASE` for new rows, restore on a fresh paid term and revoke obsolete invitations with `PURCHASE_LINKED`. Keep `ATHLETE_HAS_ACTIVE_COACH` at preparation and settlement. Checkout and callback replays create nothing.

## 5. Delivery order

| PR | Implement | Ready when |
|---|---|---|
| 1 · Roster | V22, grants, lookup, add without sending, list, detail, edit, archive and restore. Backfill one row per existing live subscription pair with a repeatable insert. | Two simultaneous adds produce one row. Another coach gets `404`. Existing athletes need no code. |
| 2 · Mail | V23–V24, create with invite, outbox, Notification handler, histories, resend and revoke. | Queue atomically; an old code cannot reactivate a replaced invite. Notification handles email retries; receipts are deferred. |
| 3 · Signup | Revoke pending athlete invitations on successful email signup; never auto-link. Add the dashboard refresh. | Ordinary signup revokes A and B, leaving both rows unlinked. Concurrent creation leaves no duplicate. |
| 4 · Acceptance | Add private Auth challenge and password-proof operations. User verifies a short-lived Auth proof, reuses account creation inside the final transaction and saves the result for retries. | Only the session changes at OTP. Test the direct A/B/C case, wrong password, archive, parallel completions and lost responses. |
| 5 · Settlement and release | Integrate settlement, reconcile historical pairs again, update Bruno and enable writes after end-to-end checks. | Replayed payments preserve the row. Another coach’s live subscription still blocks purchase. |

Follow `ir.vigoapp.user` with `athlete` subpackages in `api`, `dto`, `service`, `repository`, `entity` and `domain`. Use `Envelope<T>` and `Errors`. Extend `CredentialServiceTest`, `JwtSecurityTest`, `PersistenceKafkaIT` and `PlanPurchaseFlowTest`. Exercise all routes through the Gateway in `api-collection/service`.

## 6. API checklist · v3.1

Prefix every path with `{base_url}`. In `SecurityConfig` explicitly allow these methods before `denyAll`. Require `@PreAuthorize("hasRole('COACH')")`, active account, approved profile and owner-scoped queries for the first 13. Only the four session POSTs are public. Use generic errors, redact secrets and session paths, limit attempts by IP and destination and return `429` on abuse.

| Method | Path | Success | PR |
|---|---|---|---|
| `POST` | `/api/v1/coaches/me/athletes/lookup` | 200 | 1 |
| `POST` | `/api/v1/coaches/me/athletes` | 201 | 1 + 2 |
| `GET` | `/api/v1/coaches/me/athletes` | 200 | 1 |
| `GET` | `/api/v1/coaches/me/athletes/{athleteId}` | 200 | 1 |
| `PATCH` | `/api/v1/coaches/me/athletes/{athleteId}` | 200 | 1 |
| `DELETE` | `/api/v1/coaches/me/athletes/{athleteId}` | 204 | 1 |
| `POST` | `/api/v1/coaches/me/athletes/{athleteId}/restore` | 200 | 1 |
| `POST` | `/api/v1/coaches/me/athletes/{athleteId}/invitations` | 201 | 2 |
| `GET` | `/api/v1/coaches/me/athletes/{athleteId}/invitations` | 200 | 2 |
| `GET` | `/api/v1/coaches/me/athlete-invitations` | 200 | 2 |
| `GET` | `/api/v1/coaches/me/athlete-invitations/{invitationId}` | 200 | 2 |
| `POST` | `/api/v1/coaches/me/athlete-invitations/{invitationId}/resend` | 200 | 2 |
| `POST` | `/api/v1/coaches/me/athlete-invitations/{invitationId}/revoke` | 204 | 2 |
| `POST` | `/api/v1/auth/athlete-invitations/acceptance-sessions` | 201 | 4 |
| `POST` | `/api/v1/auth/athlete-invitations/acceptance-sessions/{sessionId}/verify-otp` | 200 | 4 |
| `POST` | `/api/v1/auth/athlete-invitations/acceptance-sessions/{sessionId}/complete-registration` | 201 / 200 | 4 |
| `POST` | `/api/v1/auth/athlete-invitations/acceptance-sessions/{sessionId}/resend-otp` | 200 | 4 |

- Lists default to `page=0&size=20&sort=createdAt,desc`. Cap at 100 and break ties by ID. Search `q` across normalized names, email, phone or exact roster ID. Combine filters with AND. Use `status`, `source`, `archived=false` on the roster and `status`, `athleteId` on invitation history.
- Allow `resend-otp` only in `OTP_PENDING`. Invalidate the prior OTP. Return `400` for bad input or OTP, `401` for invalid token or current password, `409` for invalid state and `503` for temporary dependency failure. Retry interrupted completion with the same proof.
