# Settlements And Returns

This document contains planning notes for returns, refunds, custody and settlement. Some extended states and automation below are proposals for later work, not the current runtime. The signed PDF defines scope. See [Task 19 evidence](/Users/muhirwagabooreste/AndroidStudioProjects/SequoService/sequo-api/docs/TASK19_CUSTOMER_RETURNS.md) for the implemented customer request/status API and pending decisions.

Current customer return states are Requested, AwaitingRelayDropoff, DroppedAtRelay, CollectedBySequo, ReceivedBySequo, RefundPending and Rejected. Task 20 adds explicit collection, physical receipt, condition inspection and one authorized refund instruction; see [Task 20 evidence](/Users/muhirwagabooreste/AndroidStudioProjects/SequoService/sequo-api/docs/TASK20_RETURN_CUSTODY.md). A durable refundInstruction plus REQUESTED state records an instruction, with provider payment NOT_SUBMITTED. RefundPending alone is insufficient proof; legacy pending/key records require reconciliation even if their other status is Requested or ReceivedBySequo. A request or relay deposit does not itself authorize or complete a refund. Whole-order requests, server-owned deadlines and scoped history are implemented; item-level selection and later provider execution are separate work.

Task26 status: electronic refunds and rider payouts remain NOT_CONNECTED because approved capabilities/specifications and authorized sandbox access are unavailable. See [Task26 evidence and provider limitations](/Users/muhirwagabooreste/AndroidStudioProjects/SequoService/sequo-api/docs/TASK26_REFUNDS_RIDER_PAYOUTS.md). No outgoing operation reference, successful transfer or automatic refund is inferred from an instruction, ledger entry, raw Paid label or adapter Pending result.

## Authoritative Rules

| Topic | Rule |
| --- | --- |
| Return window | 72 hours after delivery/customer receipt |
| Return intake | Eligible relay drop-off or explicit approved instructions; Click-and-collect treatment remains pending agreement |
| Relay eligibility | Food, perishable and sensitive items are excluded by the existing relay policy; this is separate from requesting a return |
| Delayed relay parcels | Configured fees strictly after 8 days; operator review at 30 days, without automatic disposition |
| Refund trigger | Recorded SEQUO collection and physical receipt, explicit ACCEPTED inspection and admin instruction; no payment provider execution |
| Refund instruction deadline | UNCONFIGURED; signed clause 66 omits the unit after “3”; no due date until written clarification |
| Merchant payout | Scheduled within 1 week of package receipt, net of holds and adjustments |
| Shortfall | Sequo covers delivery fee shortfall when customer delivery payment is lower than courier fee |
| Wallet rails | Yas Togo and Moov Africa only for current backend scope |
| Cash | No cash withdrawal operations |

## Return Eligibility

Eligible when all are true:

- Order items satisfy the explicitly approved configured return policy. No blanket food-return exclusion is inferred from the PDF's relay rules.
- Delivery or pickup receipt occurred less than or equal to 72 hours ago.
- Item is not already returned, refunded, or under unresolved fraud lock.
- Customer is the order owner.
- Merchant and product policy allow return or admin override applies.

Ineligible by default:

- Return requested after 72 hours.
- Categories explicitly excluded by an approved return policy (RETURN_EXCLUDED_CATEGORIES defaults empty).
- Customer cannot provide required reason/evidence.
- Item was previously refunded.

## Proposed Extended Operational State Machine (Later Work)

| State | Meaning | Next states |
| --- | --- | --- |
| `REQUESTED` | Customer opened return request | `AWAITING_RELAY_DROPOFF`, `REJECTED` |
| `AWAITING_RELAY_DROPOFF` | Return reference and PIN issued | `DROPPED_AT_RELAY`, `EXPIRED` |
| `DROPPED_AT_RELAY` | Point de Relai accepted parcel | `IN_SEQUO_COLLECTION`, `RELAY_EXCEPTION` |
| `IN_SEQUO_COLLECTION` | Waiting for Sequo collection from relay | `RECEIVED_BY_SEQUO`, `LOST_IN_TRANSIT` |
| `RECEIVED_BY_SEQUO` | Physical item received and inspected | `REFUND_APPROVED`, `REFUND_REJECTED`, `DISPUTED` |
| `REFUND_APPROVED` | Refund decision made | `REFUND_PENDING` |
| `REFUND_PENDING` | Wallet refund in progress | `REFUNDED`, `REFUND_FAILED` |
| `REFUNDED` | Refund completed | terminal |
| `REJECTED` | Return denied | terminal |
| `EXPIRED` | Customer missed drop-off deadline | terminal |
| `DISPUTED` | Support/admin investigation | `REFUND_APPROVED`, `REFUND_REJECTED` |

## Proposed Extended Return Flow (Later Provider Work)

1. Customer requests return from order history.
2. API validates 72-hour eligibility.
3. Customer selects reason and preferred refund provider.
4. API creates return reference and short-lived return PIN.
5. Customer drops item at Point de Relai.
6. Relay partner validates return reference and PIN.
7. Relay creates custody event and assigns locker/case.
8. Sequo collects item from relay.
9. Admin or automated intake confirms physical receipt through `ReturnProcessingService`.
10. Refund responsibility is assigned.
11. Wallet refund is triggered through Yas Togo or Moov Africa.
12. Settlement ledger posts refund and payout adjustment.

## Physical Receipt Rule

Automated refunds must not be triggered merely because the customer opened a return or relay accepted a parcel. The current refund instruction requires actual recorded SEQUO receipt and a separate accepted inspection; receipt alone does not authorize an instruction. The runtime operator actions use authenticated actors and server timestamps. Original legacy receipt notes are preserved, with no inferred inspection approval.

The domain service validates and records the following physical receipt data:

- Return ID.
- Receiving operator or automated intake ID.
- Timestamp.
- Relay/deposit reference.
- Condition assessment.
- Photos or evidence when applicable.
- Responsibility decision or pending dispute marker.

## Refund Responsibility

| Scenario | Default responsible party |
| --- | --- |
| Wrong item | Merchant |
| Wrong size/model from catalog error | Merchant |
| Damaged before merchant handoff | Merchant |
| Damaged in Sequo custody | Sequo |
| Lost after courier pickup | Courier or Sequo policy |
| Lost during programmed consolidation | Sequo |
| Customer preference change | Configurable policy |
| Suspected fraud | Support/admin decision |

## Recorded instructions and provider confirmation

After recorded receipt and accepted inspection, `POST /api/returns/{returnId}/refund` lets an authorized operator record one durable instruction on the locked return row. The API reports `REQUESTED / NOT_SUBMITTED`. It also blocks a new instruction when another return already carries a refund instruction or legacy pending refund for the whole order. Customer history displays `INSTRUCTION_RECORDED` for a current instruction and `UNCONFIRMED` for legacy refund state without provider proof.

Merchant cancellation records `refundExecuted=false` and preserves the verified purchase. A grouped or dispatched cancellation review preserves existing fulfillment and settlement records and holds the reviewed part’s handoff. Operations reads these cases through `GET /api/merchant/sub-orders/cancellation-operations` and the part’s escalation history. Review resolution and payment allocation require an approved operational workflow.

The gated KKiaPay full-refund adapter is available separately. Connecting either durable workflow to provider submission, reconciliation and settlement posting remains release-gated. Keep `KKIAPAY_REFUNDS_ENABLED` disabled until Finance and Operations approve the flow and confirm it with an isolated provider transaction. Use the durable instruction ID as the provider retry identity.

## Shop confirmation expiry refunds

An order that expires before any shop confirms and before a delivery mission exists is eligible for a full refund of its verified KKiaPay order amount. The expiry transaction records the refund on the cancelled order. After commit, the API requests the reversal of the original live transaction. A scheduled scan recovers queued requests after a restart. A committed request claim allows only one automatic submission across API instances.

`KKIAPAY_REFUNDS_ENABLED` and the existing live provider readiness checks gate submission. Keep live refunds disabled until the isolated provider acceptance test is complete. A timeout, unsupported route, or other unverified outcome requires payment review through the original transaction. Previously expired orders require review before any refund is initiated. Orders with confirmed work or a delivery mission go to operations review for allocation. Test orders and sandbox payments are ineligible.

Customer Order progress distinguishes a queued request, provider acceptance, and review. KKiaPay's request acknowledgement does not establish that the wallet was credited. The documented reversal excludes provider transaction fees. [KKiaPay Admin SDK](https://docs.kkiapay.me/v1/en-1.0.0/plugin-et-sdk/admin-sdks-server-side/node.js-admin-sdk#refund-a-transaction)

## Proposed provider refund execution

Refunds:

- Use original payment provider where possible.
- Otherwise use customer wallet rail allowed by policy.
- Must bind the existing durable refund-instruction UUID to the provider's approved idempotency mechanism. A transport retry must not increment an attempt number or create a fresh money instruction; ambiguous outcomes require authoritative reconciliation first.
- Store provider reference, amount, status, request payload hash, and callback result.
- Emit audit and settlement ledger events.

Refund states:

| State | Meaning |
| --- | --- |
| `PENDING` | Refund command created |
| `SENT_TO_PROVIDER` | Provider accepted request |
| `SUCCEEDED` | Provider confirmed refund |
| `FAILED_RETRYABLE` | Retry is allowed |
| `FAILED_FINAL` | Manual intervention required |

## Merchant Payout Lifecycle

These are planned workflow meanings. Current stored status labels are records, not independent evidence that an operator accepted or transferred funds. Approved provider references, status/reconciliation proof and financial posting are still required for live execution.

| State | Meaning |
| --- | --- |
| `ACCRUED` | Order delivered/received and merchant payable calculated |
| `HELD_RETURN_WINDOW` | Optional hold during 72-hour return window |
| `HELD_DISPUTE` | Support/admin hold due to issue |
| `ELIGIBLE` | Can be included in payout batch |
| `BATCHED` | Included in payout batch |
| `APPROVED` | Finance/admin approved batch |
| `SENT_TO_PROVIDER` | Wallet payout sent |
| `PAID` | Provider confirmed payout |
| `FAILED` | Retry/manual correction needed |
| `ADJUSTED` | Corrected by ledger adjustment |

Payout rule:

- Eligible merchant amounts should be scheduled within 1 week of package receipt.
- Package receipt is delivery confirmed, customer pickup confirmed, or Sequo custody confirmation depending on workflow.
- Active returns and disputes create holds.

## Courier Settlement

Courier payable is based on delivery mission policy and actual completed work.

Record:

- Mission ID.
- Courier ID.
- Estimated courier fee.
- Final courier fee.
- Customer delivery fee collected.
- Delivery shortfall.
- Proof of pickup/drop-off.
- Incident responsibility if any.

Shortfall:

```text
delivery_shortfall = max(0, final_courier_fee - customer_delivery_fee)
```

The shortfall is posted as Sequo expense.

## Point de Relai Settlement

Relay partners can earn:

- Relay handling fee.
- Share of relay pickup/delay penalties if configured.
- Return intake fee if configured.

Relay custody events must be tracked for:

- Merchant deposit.
- Courier deposit.
- Customer pickup.
- Customer return drop-off.
- Sequo collection.
- Lost/damaged parcel report.

Relay pickup restrictions:

- Food and perishable products are not eligible for Point de Relai pickup by default.
- Pickup release requires a valid hashed numeric code or QR payload and an identity validation event when policy requires it.
- Delayed parcels can generate storage-fee ledger entries only after a configured threshold.
- Return-to-seller automation must wait for a product-approved threshold because the owner note still leaves the exact 1-month timing discussable.

## Ledger Requirements

The settlement ledger is append-only.

Entry fields:

- Entry ID.
- Ledger account.
- Debit amount.
- Credit amount.
- Currency.
- Source domain.
- Source ID.
- Actor ID.
- Idempotency key.
- Reason code.
- Created timestamp.

Never update or delete ledger entries to correct money. Add a reversing or adjustment entry.

## Reconciliation

Daily reconciliation should compare:

- Wallet provider payment confirmations.
- Wallet provider refund confirmations.
- Payout provider references.
- Internal settlement ledger.
- Order payment status.
- Return/refund status.

Mismatches create admin alerts.

## Required Tests

- Return request allowed at exactly 72 hours.
- Return request rejected after 72 hours.
- Relay drop-off requires valid return PIN.
- Refund not triggered before physical receipt.
- Duplicate physical receipt event is idempotent.
- Merchant-liable refund reduces merchant payout.
- Sequo-liable refund reduces Sequo revenue.
- Payout generated within configured 1-week window.
- Delivery shortfall posts Sequo expense.
- Ledger correction uses adjustment entry, not mutation.
