# Athlete plan purchases

## Start an order

Send an active athlete's access token to the User API through the Gateway.

```http
POST /api/v1/users/me/plans/42/purchase
Authorization: Bearer <athlete-access-token>
Content-Type: application/json

{"idempotencyKey":"7ebda44d-e116-4cfd-a29a-c31e9333c7c4",
 "basicInfo":{"ageYears":28,"heightCm":178.5,"weightKg":75.2}}
```

Generate a UUID per intended purchase and reuse it on retries. The UUID can also
be sent in the `Idempotency-Key` header; include `basicInfo` in the JSON body for new orders. If both keys are supplied,
they must match. User reads the price and duration from its catalog and saves
an internal purchase reference and the quote. It then calls
`vigo.order.v1.OrderService/CreatePlanOrder` using
`order-grpc-contract:2.0.0` from `grpc/order/v2.0.0`.

A successful request returns HTTP `200` with `data: {"orderId":9001}`.
Use the returned `orderId` with the [Order service](https://github.com/vigo-platform/order)
to view order details and complete checkout. If order creation returns
`503 ORDER_UNAVAILABLE` or the client times out, retry the same POST with the
same UUID and original basicInfo. An earlier call may already have created the order. See [basic information](subscription-basic-info-api.md).

## Activate access after settlement

After committing verified settlement, Order calls
`vigo.user.v1.UserService/ActivatePlanSubscription` using
`users-grpc-contract:3.1.1`. The request below uses protobuf JSON field names.

```json
{"purchaseReference":"204","orderId":"9001","settledAt":"2026-12-04T16:30:00Z"}
```

Order sends the `purchase_reference` originally received in `CreatePlanOrder`,
its `order_id`, and the actual `settled_at`. User starts access at `settled_at`
and calculates expiry from the saved quote duration. A successful call returns
gRPC `OK` with an empty message. Replays return the same success without
extending access. Retry `UNAVAILABLE` or `DEADLINE_EXCEEDED` with the same
request.

| gRPC status | Condition |
| --- | --- |
| `INVALID_ARGUMENT` | A nonpositive ID or missing, invalid, or future settlement timestamp. |
| `NOT_FOUND` | Purchase reference cannot be found. |
| `FAILED_PRECONDITION` | Purchase belongs to a different order or the subscription is cancelled. |
| `PERMISSION_DENIED` | Caller lacks the configured Order certificate identity or, for dev plaintext, the configured Order peer address. |

## List my subscriptions

| Request | Result |
| --- | --- |
| `GET /api/v1/users/me/subscriptions` or `?active=true` | Started subscriptions that have yet to expire. |
| `GET /api/v1/users/me/subscriptions?active=false` | Expired and cancelled subscriptions, including those for archived plans; soft-deleted subscriptions are excluded. |

Archiving a plan preserves an existing subscription's access window. The
`planArchived` response field indicates the current catalog state. Lists are
scoped to the authenticated athlete and ordered newest first. The default is
`page=0&size=20`. Sizes 1 through 100 are accepted. Amounts in `IRR` are in
whole rials. Quote fields may be null for older subscriptions.

Multiple coaches can have independent active subscriptions for one account.
After settlement, match the returned `orderId` to an active row. Keep the two
file actions separate on the athlete dashboard.

| Field | Client action |
| --- | --- |
| `basicInfoStatus`, `basicInfoResponder` | When REQUIRED, show the separate basic info form to the assigned responder. |
| `assessmentStatus` | For REQUIRED, open the existing assessment for this subscription. SUBMITTED satisfies the assessment prerequisite; basic info must also be ready. SCOPE_UNAVAILABLE requires purchase review. NOT_REQUIRED covers manual terms without a form and legacy terms without orders. |
| `workflowStatus`, `source` | Display the current step. COACH_ASSIGNED terms have a null orderId. SITE_PURCHASE and LEGACY are also supported. |
| `requiredServices`, `publishedServices` | Show a download action for each published service of a live term. Draft files remain private. |
| `deliveryStatus`, `programRevision`, `programAssignedAt` | Show the personal download when active and DELIVERED. Request `GET /api/v1/users/me/subscriptions/{subscription_id}/program/download-url?service=WORKOUT` using the selected service code. A waiting subscription has revision zero. |
| `sharedFileAvailable` | When true, use `GET /api/v1/coaches/plans/{plan_id}/file/download-url` with `planId`. This is independent of personal delivery. |

Obtain a fresh signed URL on each click. Keep it out of persisted client state.
The [delivery guide](../README.md#subscription-program-delivery) describes
coach operations and the assessment prerequisite.

## User REST errors

| HTTP status | Condition |
| --- | --- |
| `400` | Invalid purchase key, plan ID, filter or pagination. |
| `401`, `403` | Invalid credentials or missing required athlete role. |
| `404 NOT_FOUND` | Plan cannot be found. |
| `409 PURCHASE_KEY_REUSED` | The athlete used the same purchase UUID for another plan or changed the original basic info. |
| `409 ASSESSMENT_DISABLED` | New checkout is blocked while APP_ASSESSMENT_ENABLED is disabled. No order is created. |
| `409 ASSESSMENT_SCOPE_UNAVAILABLE` | Assessment scope capture failed for this plan. |
| `409 PLAN_PURCHASE_ALREADY_OPEN` | The athlete already has an active subscription to the plan. |
| `409 PLAN_ARCHIVED`, `409 PLAN_INACTIVE` | The plan is unavailable for new purchases. |
| `409 ORDER_PRECONDITION`, `409 ORDER_QUOTE_CONFLICT` | Order rejected creation. |
| `502 ORDER_INVALID_RESPONSE` | Order returned an invalid ID. |
| `503 ORDER_UNAVAILABLE` | Order is unavailable or creation could not be confirmed. |

## Configuration and Bruno

Set `ORDER_GRPC_HOST`, `ORDER_GRPC_PORT` (default `50052`) and the readable
certificate, private-key and trust-certificate paths in
`ORDER_GRPC_TLS_CERTIFICATE`, `ORDER_GRPC_TLS_PRIVATE_KEY` and
`ORDER_GRPC_TLS_TRUST_CERTIFICATE`. Order must authorize the User client
certificate. User checks the server certificate against `ORDER_GRPC_HOST`.
For gRPC activation, set `GRPC_ORDER_SERVICE_IDENTITY` on User to the exact URI
SAN of Order's client certificate, for example `spiffe://vigo.local/service/order`.
User's `GRPC_TLS_TRUST_CERTIFICATE` must trust the issuers of both service client
certificates.
Flyway applies the purchase migrations at startup.

For local Compose development, use `docker compose -f compose.yml -f compose.order-dev.yml up -d user`
to attach User to the internal `vigo-order-dev` network. In the Order Compose
project, join that network as an external network with alias `order` and assign
Order the static IPv4 address `172.30.52.3`. Configure its gRPC server to listen
on `50052` and its plaintext callback to target `user-order:50051`. Do not
publish the Order gRPC port to the host.

Set these values in the User project's `.env` for that setup:

```dotenv
SPRING_PROFILES_ACTIVE=dev
ORDER_GRPC_HOST=order
ORDER_GRPC_DEV_PLAINTEXT_ENABLED=true
GRPC_DEV_PLAINTEXT_ENABLED=true
GRPC_DEV_ORDER_PEER_ADDRESS=172.30.52.3
```

User checks the callback's TCP peer address. Reserve the configured address
for the Order container on the internal network.

Open **Athlete Checkout and Subscriptions** in the [User Bruno collection](../api-collection/service/bruno.json)
and select `Local.example`. Set `USER_BEARER_TOKEN`, `USER_PURCHASE_PLAN_ID`
and `USER_PURCHASE_KEY` in the collection's local `.env`. Run **Start Plan Purchase**.
Use the two list requests to verify the default active view and the past view.

Coach soft-deletion (S87) retains the purchase and order association, removes the subscription from both active and past lists, and allows a fresh checkout with a new idempotency key if the plan is still purchasable. Replaying settlement for the original order is a no-op; no refund is initiated.
