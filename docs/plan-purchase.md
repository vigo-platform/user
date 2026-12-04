# Athlete plan purchases

## Start an order

Send an active athlete's access token to the User API through the Gateway.

```http
POST /api/v1/users/me/plans/42/purchase
Authorization: Bearer <athlete-access-token>
Content-Type: application/json

{"idempotencyKey":"7ebda44d-e116-4cfd-a29a-c31e9333c7c4"}
```

Generate a UUID per intended purchase and reuse it on retries. The UUID can also
be sent in the `Idempotency-Key` header with an empty body. If both are supplied,
they must match. User reads the price and duration from its catalog and saves
an internal purchase reference and the quote. It then calls
`vigo.order.v1.OrderService/CreatePlanOrder` over mTLS using
`order-grpc-contract:2.0.0` from `grpc/order/v2.0.0`.

A successful request returns HTTP `200` with `data: {"orderId":9001}`.
Order handles payment. If order creation returns `503 ORDER_UNAVAILABLE` or the
client times out, retry the same POST with the same UUID. An earlier call may
already have created the order.

## Activate access after settlement

After committing verified settlement, Order calls User directly on its internal
API over private, encrypted transport.

```http
POST /internal/v1/orders/9001/settlement
Authorization: Bearer <order-callback-token>
Content-Type: application/json

{"purchaseReference":204,"settledAt":"2026-12-04T16:30:00Z"}
```

Order sends the `purchase_reference` originally received in `CreatePlanOrder`.
User uses the saved quote duration and starts access at `settledAt`. Success
returns `204 No Content`. A replay returns `204` without extending access.
Order should retry a timeout or temporary failure using the same path and body.

## List my subscriptions

| Request | Result |
| --- | --- |
| `GET /api/v1/users/me/subscriptions` or `?active=true` | Started subscriptions that have yet to expire. |
| `GET /api/v1/users/me/subscriptions?active=false` | Expired and cancelled subscriptions, including those for archived plans. |

Archiving a plan preserves an existing subscription's access window. The
`planArchived` response field indicates the current catalog state. Lists are
scoped to the authenticated athlete and ordered newest first. The default is
`page=0&size=20`. Sizes 1 through 100 are accepted. Amounts in `IRR` are in
whole rials. Quote fields may be null for older subscriptions.

## Errors

| HTTP status | Condition |
| --- | --- |
| `400` | Invalid key, ID, pagination or settlement payload. |
| `401`, `403` | Invalid credentials or missing required athlete role. The internal endpoint requires the Order bearer token. |
| `404 NOT_FOUND` | Plan or internal purchase reference cannot be found. |
| `409 PURCHASE_KEY_REUSED` | The athlete used the same purchase UUID for another plan. |
| `409 PLAN_PURCHASE_ALREADY_OPEN` | The athlete already has an active subscription to the plan. |
| `409 PLAN_ARCHIVED`, `409 PLAN_INACTIVE` | The plan is unavailable for new purchases. |
| `409 ORDER_PRECONDITION`, `409 ORDER_QUOTE_CONFLICT` | Order rejected creation. |
| `409 ORDER_ID_MISMATCH`, `409 ORDER_SUBSCRIPTION_CANCELLED` | The callback conflicts with the saved purchase. |
| `502 ORDER_INVALID_RESPONSE` | Order returned an invalid ID. |
| `503 ORDER_UNAVAILABLE` | Order is unavailable or creation could not be confirmed. |

## Configuration and Bruno

Set `ORDER_GRPC_HOST`, `ORDER_GRPC_PORT` (default `50052`) and the readable
certificate, private-key and trust-certificate paths in
`ORDER_GRPC_TLS_CERTIFICATE`, `ORDER_GRPC_TLS_PRIVATE_KEY` and
`ORDER_GRPC_TLS_TRUST_CERTIFICATE`. Order must authorize the User client
certificate. User checks the server certificate against `ORDER_GRPC_HOST`.
Set the same strong `ORDER_CALLBACK_TOKEN` in User and in Order's callback
client. Flyway applies the purchase migrations at startup.

Open **Athlete Checkout and Subscriptions** in the [User Bruno collection](../api-collection/service/bruno.json)
and select `Local.example`. Set `USER_BEARER_TOKEN`, `USER_PURCHASE_PLAN_ID`
and `USER_PURCHASE_KEY` in the collection's local `.env`. Run **Start Plan Purchase**.
Use the two list requests to verify the default active view and the past view.
The **Order Settlement** folder contains a separate internal callback request
for a test order with a known purchase reference. Its variables are listed in
the collection's `.env.example`.
