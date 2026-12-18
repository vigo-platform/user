# Athlete Assessment — local integration collection

SCRUM-155–158. Companion to [User PR #18](https://github.com/vigo-platform/user/pull/18) and [REST contract PR #8](https://github.com/vigo-platform/api-contracts/pull/8).
The existing `service` collection is not changed. Open this directory as its own Bruno collection. All requests are deliberately pinned to `http://127.0.0.1:8080` (local Gateway). Do NOT point them at production or a proxy/tunnel that forwards to production. No requests are run by importing the collection.

## Preconditions
- Disposable local stack and PostgreSQL; coordinated V22 migration and runtime grants; User built from the assessment branch with `APP_ASSESSMENT_ENABLED=true`; local Gateway on port 8080.
- A fresh, active paid subscription created **after** enabling capture, for a synthetic athlete and approved coach, with `WORKOUT`, `HOME_WORKOUT_ADAPTATION`, and `PROGRESS_TRACKING` selected at checkout. In this fixture, `progressFocus` is optional and `homeEquipment` is required. Old or invitation-only records are not eligible. Use an authorized synthetic settlement or the local test payment flow, never a production order.
- Set the following values in an **untracked** collection-local `.env` or private process environment before opening/running Bruno. Never commit or share tokens. Obtain short-lived tokens from the local Auth service. No secrets or real health records are included.

```dotenv
ASSESSMENT_SUBSCRIPTION_ID=<fresh-local-numeric-subscription-id>
ASSESSMENT_ATHLETE_TOKEN=<local-athlete-access-token>
ASSESSMENT_COACH_TOKEN=<local-assigned-coach-access-token>
```

Run requests once, in numerical order, against the same fresh subscription:

| # | Operation | Expected |
|---|---|---|
| 01 | Read initial assessment | 200 NOT_STARTED, revision 0; returned dynamic questions |
| 02 | Save partial draft | 200 DRAFT, revision 1 |
| 03 | Coach attempts draft read | 404 NOT_FOUND |
| 04 | Submit incomplete assessment | 400 VALIDATION_FAILED; required field issue |
| 05 | Submit complete synthetic assessment | 200 SUBMITTED, revision 2 |
| 06 | Retry identical submission | 200 SUBMITTED, revision 2 (no duplicate revision) |
| 07 | Coach reads submitted assessment | 200 SUBMITTED, revision 2, same answers |
| 08 | Coach attempts athlete endpoint | 403 FORBIDDEN |

These are request examples and assertions, **not execution evidence**. The first three state-changing operations assume a fresh record; use another fresh test subscription to rerun the entire collection. Do not send live requests until the team has confirmed the test environment. In addition to this sequence, verify the real local checkout/settlement flow and UI integration when available. Stop if eligibility/scope differs; use the actual returned questions rather than modifying the fixture to bypass validation.
