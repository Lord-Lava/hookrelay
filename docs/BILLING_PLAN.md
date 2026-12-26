# HookRelay — Billing Plan (Phase B: metering, plans, caps, overage, 14-day trial, Razorpay)

**Plan date:** 2026-12-04 · **Revised:** 2026-12-10 (market, provider and currency decisions D-B16 to D-B20; currency-aware amounts from B.1; step B.9; `main` @ `dc37cd6`) · **Baseline:** `main` @ `db52615` · **Status:** DRAFT for maintainer review · **Nature:** engineering execution plan; it changes no code. Each step is implemented later as one pull request by a coding agent that reads this document, `AGENTS.md`, `docs/AUTH_PLAN.md` and the files the step names.

**Companion plans.** `docs/AUTH_PLAN.md` owns the overall architecture and trust boundaries (its Section 5), the role and permission matrix (Section 6, including the billing permissions `USAGE_READ`, `BILLING_READ`, `BILLING_MANAGE`), the console API conventions, the typed problem URNs (Section 5.9), the audit log (ADR-031) and the ADR numbering (Section 11). `docs/FRONTEND_PLAN.md` builds the usage and billing pages (F.8). This document does not repeat them; it references them by section and step ID.

**Conventions.** As `docs/AUTH_PLAN.md` Section 0: step IDs `B.n`; migrations `V<next>__<name>.sql` with `SET LOCAL lock_timeout = '5s'` and the "Locks taken / Populated-table safety / Rollback" header; BDD test names; *red first*; **PROPOSED** for maintainer-approved defaults; **VERIFY AT IMPLEMENTATION** with the exact check and the official URL. Money is always an integer in the currency's **minor unit** (paise for INR, 1 rupee = 100 paise; cents for USD) together with an explicit ISO 4217 currency (D-B18): a `BIGINT` column named `*_minor` in PostgreSQL, whose currency is a `CHAR(3)` column of the same row or of the plan or account the amount belongs to, and, in Java, a `Money` value type (`billing.domain.Money`: a `billing.domain.Currency` and a non-negative `long minor`). Every `Money` operation uses `Math.addExact`/`Math.multiplyExact`/`Math.subtractExact`, so an overflow throws `ArithmeticException` and never wraps, and an operation on two different currencies throws `IllegalArgumentException`, so amounts in different currencies are never combined. Worked examples are INR amounts in paise unless they say otherwise. `float`, `double` and `BigDecimal` are not used for money (AGENTS.md section 10), and no `RoundingMode` is ever applied: ceil and floor are the integer formulas of Section 7, and a non-integer intermediate is a programming error that throws.

**Production-guard rule labels.** `ProductionConfigurationGuard` rules added by this plan are named here by symbolic labels (`CFG-BILL-METERING`, `CFG-BILL-ENFORCEMENT`, `CFG-BILL-MAIL`, `CFG-BILL-RAZORPAY`, `CFG-BILL-TAX`, `CFG-BILL-INTERNATIONAL`). Each label receives the next free CFG number at implementation, after the AUTH plan's rules (`remediation/phase8` already uses CFG-01 to CFG-13). The implementing PR writes the number into the guard and `docs/configuration.md`; test names use the label (for example `…_thenFailsWithBillingTaxRule`), never a number.

**ADR numbers.** ADR-033 to ADR-036 are fixed numbers assigned in `docs/AUTH_PLAN.md` Section 11. A number whose step has not landed is a gap, filled later by its owning step; ADRs may therefore be appended to `docs/architecture.md` out of numeric order. An amendment is appended to its ADR as a dated "Amendment (step B.n)" subsection.

---

## Contents

1. Purpose, scope and non-goals
2. Relationship to the remediation plan and the other product plans
3. Decision log
4. Glossary
5. Billing architecture
6. Usage and billing data model
7. Pricing illustration and worked overage examples (ILLUSTRATIVE)
8. Configuration summary
9. Steps B.1 to B.9
10. Implementation order and parallelism
11. ADRs written by this plan
12. Dependency admission notes
13. Risks and open questions
14. Step summary table
15. External facts: verified and to verify
16. Appendix: Review disposition

---

## 1. Purpose, scope and non-goals

### 1.1 Purpose
Charge organizations through Razorpay — in INR at launch, and in USD for operator-enabled foreign business customers from step B.9 (D-B16 to D-B19) — for plans with included monthly usage plus overage, with a free tier that stops at a hard cap, spend alerts and an optional customer spend cap on paid tiers, and a 14-day trial of paid plans — without ever dropping an event HookRelay has accepted.

### 1.2 Scope (Phase B)
1. Usage metering (accepted events, PROPOSED), counted in the ingestion transaction, with a durable per-period counter, daily per-project rollups and reconciliation.
2. A versioned plan catalogue, one billing account per organization, plan limits on projects and endpoints.
3. Quota enforcement: free and trial hard caps and paid spend caps reject **new** ingestion with 429 and a typed problem; spend alerts.
4. Notifications to owners: in-app and email.
5. Razorpay integration: customer checkout for a subscription (fixed monthly fee), checkout signature verification, a webhook receiver (HMAC-SHA256, constant-time comparison, event-ID deduplication, maximum event age), an asynchronous webhook processor, a command outbox for Razorpay calls outside database transactions.
6. The 14-day trial and the billing-account state machine, dunning on failed payments, cancellation, downgrade, scheduled plan changes.
7. Period close into immutable statements, overage invoices through Razorpay Invoices, a payment ledger from webhooks, refunds recording, daily reconciliation with Razorpay.
8. The tax-invoice boundary (GST) flagged for maintainer and legal decision, billing observability, runbooks, data retention, PCI scope statement.

The Phase B launch (B.1 to B.8) charges INR only. The schema, domain model and console API are currency-aware from B.1 (D-B18), so step B.9 (after the Phase B gate) adds USD plans for foreign businesses without altering `billing_accounts` or renaming any field.

### 1.3 Non-goals
- Foreign customers in the Phase B launch: foreign customers (USD plans, operator-enabled, businesses only, D-B19) are step B.9, after B.8; the schema and API are currency-aware from B.1. Consumers and unregistered businesses abroad are not offered paid plans at all (D-B19); currencies other than INR and USD, currency conversion and multi-currency accounts are not planned.
- Usage-based pricing on anything other than the metering unit chosen in D-B05 (no per-endpoint, per-attempt or storage pricing).
- Proration of the fixed fee on mid-cycle plan changes (Q-B08), coupons, credits, annual plans, enterprise contracts, purchase orders.
- Self-service refunds (operator only, through the Razorpay Dashboard).
- Generating GST tax invoices (Razorpay states that invoices created through its API cannot be GST-compliant; verified 2026-12-04 at https://razorpay.com/docs/api/payments/invoices/create-with-customer-id.md). The process is decided under Q-B03 and implemented, if in-house, in a follow-up step.
- Any change to delivery semantics: billing never cancels, pauses or drops accepted events or their deliveries.
- Storing card, UPI or bank data: payment details are entered only in Razorpay Checkout.

---

## 2. Relationship to the remediation plan and the other product plans

| Item | Rule |
|---|---|
| Phase 9 | **Phase B starts after R9.3's release decision** (maintainer decision D-B04, 2026-12-04). The private beta is free. B.2 merges after R9.3, so metering can only be switched on after the release decision; if the beta is still running then, metering may be switched on for measurement only (`hookrelay.billing.metering.enabled=true`, enforcement off). Beta organizations are FREE, so their statements are `NO_CHARGE` and nothing is invoiced. Metering is switched on **at a period start** (00:00 IST on the 1st) only, through the fenced cutover of B.2 H.5; no historical backfill or mid-period switch (B.2 H.5, the B.8 runbook). |
| Phase A | Required: A.3 (organizations, roles, audit, lock order of ADR-030), A.5 (projects, explicit actor), A.7 (deactivation; B.6 adds the billing check), A.8 (action quotas). Each billing step adds its actions to A.8's action list: `spend-cap-change` (B.3), `checkout-start` (B.5), `trial-start`, `subscription-cancel`, `plan-change` (B.6). Charging follows A.8's charging rule: `checkout-start` is charge-on-attempt (charged in its own statement before the transaction); every other billing action is charge-on-success (charged as the first statement inside the transaction, so only a committed operation counts). The billing console routes follow `docs/AUTH_PLAN.md` Sections 5.6, 5.9 and 6. |
| Phase F | F.8 (usage and billing pages, Razorpay Checkout in the browser) is gated on B.1 to B.7; it formats every amount in the account's billing currency from B.1's fields, so B.9 needs no frontend step (USD plans appear only for USD accounts). |
| Public documentation | Public developer documentation is a prerequisite for onboarding any external customer (maintainer decision D-DD17 of [`DEVELOPER_DOCS_PLAN.md`](DEVELOPER_DOCS_PLAN.md), 2026-12-11): live mode takes no paying customer before that plan's launch step DD.6 has passed. Its plans and billing pages are step DD.7, after B.8 (INR) and B.9 (USD). |
| Transactional email | Billing email reuses the backend's transactional email subsystem of [`EMAIL_PLAN.md`](EMAIL_PLAN.md) (maintainer decision Q-E05, 2026-12-12, recorded there as D-E33): B.4 keeps its in-app notification rows and enqueues each email through `EmailNotificationService` (the `email_messages` outbox, its worker, templates, retention and the Resend HTTPS adapter) instead of its own `billing_notifications` email columns, `EmailSender` and SMTP option. B.4 is amended accordingly when it is next revised; until then, where B.4 and EMAIL_PLAN.md differ on email delivery, EMAIL_PLAN.md applies. |
| Market and currency | The Phase B launch (B.1 to B.8, gate B.8) charges INR only; the schema, domain and console API are currency-aware from B.1 (D-B18). Foreign business customers in USD are step B.9, after the gate and behind Q-B18 and `CFG-BILL-INTERNATIONAL` (D-B16 to D-B20). |
| Shared files | `event/application/EventIngestionService` (B.2, B.3), the exception handler in the `api` package (X-09 follow-up), `docs/openapi.yaml`, `OpenApiContractTest`, `application.yml` (scheduler pool and connection budget), `ProductionConfigurationGuard`, `deploy/compose.prod.yml`. Steps touching the same file merge in plan order. |
| Guarantees | G1 (at-least-once delivery) and G2 (202 only after commit) are unchanged: a cap refusal happens before commit and returns 429, never 202. G5 (tenant isolation) — usage reads bind the organization from the membership lookup. G11 — Razorpay key secret and webhook secret are file secrets, never logged. G17 — every billing mutation writes an organization audit row (ADR-031). |
| ADRs | This plan writes ADR-033 to ADR-036, whose numbers are fixed in `docs/AUTH_PLAN.md` Section 11 (gaps allowed, append order may differ from numeric order). Amendments: ADR-033 by B.2, B.3 and B.9; ADR-034 by B.7; ADR-036 by B.8 and B.9. |

---

## 3. Decision log

| ID | Date | Source | Decision |
|---|---|---|---|
| D-B01 | 2026-12-03 | maintainer | Payment provider Razorpay; currency INR only to begin with (refined by D-B17 to D-B19, 2026-12-10). |
| D-B02 | 2026-12-04 | maintainer (AskUserQuestion, approved recommended option) | Tiers with included monthly usage plus overage. Free tier: hard cap. Paid tiers: overage billed, spend alerts, optional customer spend cap. Accepted events are never dropped: a cap rejects new ingestion with 429 and a stable problem type; it never discards accepted work. |
| D-B03 | 2026-12-04 | maintainer | 14-day trial of paid plans at launch (chosen over the "no trial" recommendation). |
| D-B04 | 2026-12-04 | maintainer | Phase B after Phase 9; the beta is free. |
| D-B05 | 2026-12-04 | plan, **PROPOSED** | Metering unit: **accepted events** (a `POST /v1/events` that creates a new event and returns 202). Idempotent repeats, rejected requests and deliveries/attempts are not metered. Reasons in Section 5.2. |
| D-B06 | 2026-12-04 | plan, **PROPOSED** | Usage period: calendar month in `Asia/Kolkata`, computed by PostgreSQL from the ingestion transaction's `now()` (the same clock as `events.created_at`), subject to the period-close fence (B.2 H.1, B.7 H.2): if the counter for that period already has `closed_at` set when ingestion reads it under the counter lock, the event is counted in the current open period by `clock_timestamp()` instead. An event's **billed period** is always the period of the counter row it was counted in. The zone is a code constant (`BillingPeriods.ZONE`), not a setting: changing it is a migration with a customer notice. |
| D-B07 | 2026-12-04 | plan, **PROPOSED** | Fixed monthly fee through Razorpay **Subscriptions**; overage through Razorpay **Invoices** issued after period close. Razorpay's Subscriptions FAQ states that the Add-ons feature is deprecated (verified 2026-12-04, https://razorpay.com/docs/payments/subscriptions/faqs.md), so metered amounts cannot be attached to a subscription charge. Alternative (Section 5.4): Razorpay Recurring Payments with a token and HookRelay-initiated charges. |
| D-B08 | 2026-12-04 | plan, **PROPOSED** | Trial **without a card upfront**; the trial runs on a hard cap at the trial plan's included events and converts only when an owner subscribes. Trade-off in Section 5.5. |
| D-B09 | 2026-12-04 | plan, **PROPOSED** | Call Razorpay's REST API with Spring's `RestClient` over the existing HttpClient 5; do not add the `com.razorpay:razorpay-java` SDK (Section 12). |
| D-B10 | 2026-12-04 | plan | Money in integer minor units of one currency (paise at launch; D-B18); overage = `ceil(overage_events / block_size) × rate_per_block`; a spend cap converts to an event cap by `included + floor(spend_cap / rate) × block_size` (Section 7). Enforcement and billing use the same **billing plan of the period** (the largest included allowance among the paid plans held in the period). Trial conversion is an exception: the paid calculation uses only usage after the captured converting-period baseline and whole paid allowance (D-B15). |
| D-B11 | 2026-12-04 | plan | Plan prices are stored and charged as the amounts Razorpay collects; how GST is computed, displayed and invoiced is not decided by this plan (Q-B03). No tax rate is hard-coded. |
| D-B12 | 2026-12-04 | plan | Every Razorpay call happens outside a database transaction, from a command outbox claimed with `FOR UPDATE SKIP LOCKED` and a lease (the outbox pattern of ADR-003/ADR-021); webhooks are stored first and processed asynchronously; processing re-reads the entity from Razorpay and applies a snapshot only if it was fetched after the last applied snapshot **of the same subscription** (`razorpay_subscription_snapshots`), so out-of-order, replayed and concurrently processed events cannot regress state. |
| D-B13 | 2026-12-04 | orchestrator, **PROPOSED** (maintainer to confirm, Q-B16) | **A spend-cap change never reduces overage already accrued; the cap bounds the period's total overage from the change on.** The spend cap is the maximum overage of the whole period; overage already accrued when the cap changes is always billed. A new cap below the overage already accrued means "stop accepting new over-quota events now"; it never reduces the accrued amount. Period close bills per cap segment (B.7 H.1); worked examples E7 and E11 to E14. |
| D-B14 | 2026-12-04 | orchestrator (round 2), **PROPOSED** (maintainer to set the values, Q-B12 and Q-B15) | **Two controls bound unpaid overage on paid accounts** (free and trial accounts have hard caps and neither control). (1) **Outstanding-balance block.** The *outstanding overage* is the sum of `overage_minor` of the organization's statements from **closed** periods whose overage invoice has been **issued and is unpaid** (statement status `INVOICED` or `UNPAID`); the current period's accrual is **not** counted. While the outstanding overage exceeds the plan's ceiling (`billing_plans.credit_ceiling_minor`, PROPOSED 2 × the monthly fee: Starter 299,800, Growth 999,800, Scale 2,999,800 paise) **or** any overage invoice is overdue (past its due date, which also moves an ACTIVE account to PAST_DUE, T6), over-quota ingestion is refused with 429 `urn:hookrelay:problem:spend-cap-reached`, `reason: "OUTSTANDING_BALANCE"`, `liftable: true`, detail naming payment of the outstanding invoice (an expired invoice is reissued automatically so that one is payable; only if that reissue fails is `liftable` `false`, with a "contact support" detail, round 3). (2) **Default spend cap.** On activation into a paid plan (T3, T5, T12) an account whose cap was not set by an owner gets `spend_cap_minor` = the plan's `default_spend_cap_minor` (PROPOSED 2 × the monthly fee) with `spend_cap_source = 'DEFAULT'`; an owner may raise or remove it explicitly (audited; the raise or removal is the customer's explicit acceptance of more overage), which sets `spend_cap_source = 'OWNER'`. A DEFAULT cap is the default of the billing plan of the period: an upgrade applies the new plan's default at once, a downgrade from the next period (E19); an OWNER cap is kept; a move to FREE keeps the cap in force for the closing period's bill and period close clears both columns. An owner can reset to the default with `{"source": "DEFAULT"}`. The default cap is a cap segment like any other under D-B13. Refusals by it carry `reason: "SPEND_CAP"`, `liftable: true`, detail naming raising the cap. Included events are always accepted, and accepted events are never dropped. Examples E15, E16 and E18. A reissue retains the overdue marker through PENDING_INVOICE and INVOICED and never reopens over-quota ingestion; the outstanding item must be paid; reissue alone never removes it (existing operator waiver/void remains a separate exceptional procedure). A requested checkout cap is persisted and atomically applied at activation if not superseded by a later owner mutation (B.5); an explicit null is an OWNER no-cap choice, not omission. |
| D-B15 | 2026-12-04 | maintainer (C4) | Events accepted during a trial are never billed. At first paid conversion in a period touched by the trial, capture the locked raw counter as the baseline; paid overage uses only subsequent events against the full, unprorated paid plan allowance. A trial ending into FREE then converting in that same period has the same rule. To keep the existing single-rate statement shape and preserve earlier paid charges, PROPOSED (Q-B17): do not start a trial in a period that already had a paid interval; retry next period. |
| D-B16 | 2026-12-10 | maintainer | The business is registered only in India (INR settlement account). The market is mainly Indian customers, with occasional foreign business customers. |
| D-B17 | 2026-12-10 | maintainer (AskUserQuestion 2026-12-10, approved recommended option) | Razorpay remains the only payment provider, for Indian and foreign customers; no merchant of record (MoR) at launch. Reasons, each verified in Section 5.3 and Section 5.8: Razorpay holds RBI PA-CB authorisation for inward cross-border payments and accepts international cards; Plans/Subscriptions, Invoices and Payment Links support foreign currencies on cards, settled in INR; Stripe is invite-only for Indian businesses and Stripe Managed Payments (its MoR) excludes India; Lemon Squeezy closes on 31 March 2027; an MoR costs about 5 % + a fixed fee per transaction and pays out in foreign currency only (Paddle has no INR payout; Dodo discontinued INR payouts), which is not justified for occasional foreign B2B customers whose VAT is mostly handled by reverse charge. |
| D-B18 | 2026-12-10 | maintainer (AskUserQuestion 2026-12-10, approved recommended option) | Amounts are currency-aware from B.1: every amount is an integer in the currency's minor unit (paise for INR, cents for USD) with an explicit ISO 4217 currency; the schema admits INR and USD only (both two minor digits). Each paid plan is priced in one currency (a USD plan is its own plan code); a billing account has one billing currency (default INR) that changes only under the billing-currency change rule of B.1 H; spend caps, credit ceilings and outstanding balances are in the account's currency; statements and payments record their currency and never mix currencies. Phase B's launch charges INR only (D-B01 unchanged for launch); no USD plan is active until B.9. |
| D-B19 | 2026-12-10 | maintainer (AskUserQuestion 2026-12-10, approved recommended option) | Foreign customers are businesses only, enabled per organization by an operator (audited) after checking a business tax registration (for example an EU VAT number verified in VIES, a UK VAT number, an Australian ABN, a Singapore GST number) and the billing country; they pay by card only (UPI and eMandate are INR-only) in USD on USD plans; GST treatment (export of services, zero-rated under an LUT) is confirmed by the CA under Q-B18 before the first foreign charge. Consumers and unregistered foreign businesses are not offered paid plans (EU and UK VAT give a non-established seller of B2C digital services no threshold: VAT is due from the first such sale, and the EU's non-Union OSS scheme is only an optional way to declare it; Singapore treats sales to businesses that are not GST-registered as B2C; and from 1 April 2027 overseas suppliers charge VAT to UK businesses that are not VAT-registered, a reform HMRC states will take effect on that date, Section 5.8). |
| D-B20 | 2026-12-10 | maintainer (AskUserQuestion 2026-12-10, approved recommended option) | Revisit an MoR (Paddle first: India-based sellers supported, 5 % + 50¢, UPI for INR, a one-time-charge API on subscriptions for overage; Dodo Payments only after a fresh maturity review) when any of these holds: the business wants foreign consumer or unregistered-business customers; foreign revenue exceeds 20 % of total billed revenue over the last three calendar months (Q-B19); a foreign tax registration duty is triggered or close (for example a US state economic-nexus threshold, commonly USD 100,000 of sales, in some states also 200 transactions, a test several states have repealed; USD 500,000 in Texas; Section 5.8); the CA advises that PA-CB INR settlement does not evidence export proceeds and a wire/MoR route is needed; or Razorpay refuses, withdraws or limits international activation (bank-partner approval, purpose code, the card networks or recurring charges available on international cards; B.9 B). |

---

## 4. Glossary

| Term | Meaning |
|---|---|
| Accepted event | A `POST /v1/events` request that inserted a new `events` row and committed (202). An idempotent repeat that returns the stored event is not a new accepted event. |
| Billing account | One row per organization: plan, state (Section 5.6), trial, spend cap, Razorpay references. |
| Block | The overage unit: 1,000 accepted events (PROPOSED). Partial blocks round up. |
| Cap | A limit on accepted events per period: the **usage cap** (free and trial: included events) or the **spend cap** (paid: included events plus the overage blocks the customer's maximum overage spend buys). Reaching it makes new `POST /v1/events` return 429. |
| Checkout | The browser flow in which an owner authorises a Razorpay subscription (Razorpay Checkout, `checkout.razorpay.com`). |
| Command | A row in `billing_commands` that tells a worker to make one Razorpay API call. |
| Included events | The accepted events a plan covers per period at no extra charge. |
| Inbox | `razorpay_webhook_events`: every verified webhook, keyed by Razorpay's event ID. |
| Overage | Accepted events above the included events in a period on a paid plan. |
| Paise | INR's minor unit, 1/100 rupee. Razorpay INR amounts are integers in paise. |
| Minor unit | The smallest unit of a currency; every amount is an integer of them (`*_minor` columns, `…Minor` JSON fields, `Money.minor`): paise for INR, cents for USD. Both admitted currencies (INR, USD) have two minor digits (D-B18). |
| Billing currency | The one currency of a billing account (`billing_accounts.billing_currency`, default INR): every paid plan it holds, trials or schedules, its spend cap, credit ceiling, outstanding balance, statements and payments are in it. It changes only under the billing-currency change rule of B.1 H; USD only for operator-enabled foreign businesses (B.9, D-B19). |
| Period | A calendar month in `Asia/Kolkata` (D-B06). |
| Statement | The immutable record of one organization's usage and overage charge for one closed period. |
| Spend cap | Maximum overage charge per period, in minor units of the account's billing currency (excludes the fixed fee): either the plan's default cap set at activation (`spend_cap_source = 'DEFAULT'`, D-B14) or a value an owner set, raised or removed (`'OWNER'`). A change never reduces overage already accrued and bounds the period's total overage from the change on (D-B13). |
| Accrued overage | The overage of the events accepted so far in the current period, computed with the period's billing plan (Section 7). Always billed. |
| Billing plan of the period | The paid plan whose allowance applies to the whole period: the largest `included_events` among the paid plans held during the period (ties: the lower rate); with no paid interval, the plan at period end. Used by both enforcement (`EventCapCalculator`) and statements (`StatementCalculator`). |
| Outstanding overage | Sum of `overage_minor` of statements from closed periods whose overage invoice is issued and unpaid (`INVOICED` or `UNPAID`); excludes the current period's accrual (D-B14). |
| Credit ceiling | The maximum outstanding overage HookRelay tolerates before refusing over-quota ingestion (D-B14 control 1); `billing_plans.credit_ceiling_minor`. |
| Overdue overage invoice | An issued overage invoice past its `invoice_due_at` and unpaid (`overdue_applied_at` set by `OverdueInvoiceJob`), or one that expired unpaid (`UNPAID`). Any overdue invoice refuses over-quota ingestion (D-B14). An expired invoice being reissued (PENDING_INVOICE or newly INVOICED) remains overdue until paid; its replacement due date does not reset the block. |
| Cap segment | A part of a period between two spend-cap changes; period close clamps each segment's overage separately (B.7 H.1). |
| MoR | Merchant of record: a provider that sells to the customer in its own name and collects and remits the customer's sales taxes (Paddle, Dodo Payments, Lemon Squeezy, FastSpring). Not used at launch (D-B17, D-B20). |
| PA-CB | Payment Aggregator – Cross Border: the RBI authorisation under which Razorpay processes inward (and outward) cross-border payments for Indian merchants (Section 5.3). |

---

## 5. Billing architecture

### 5.1 Components (overall diagram: `docs/AUTH_PLAN.md` Section 5.1)

```
 POST /v1/events (X-Api-Key)                                      Razorpay
        |                                                      ^           |
        v                                                      | REST      | webhooks (HMAC)
 EventIngestionService.accept (one transaction)                |           v
   INSERT events ... ON CONFLICT DO NOTHING                    |   POST /v1/billing/razorpay/webhooks
   requireDeliverableBody, INSERT outbox_messages              |           |
   AcceptedEventMeter.recordAcceptedEvent (last operation) --lock then conditional increment--> usage_period_counters
   (cap reached -> UsageCapExceededException -> rollback -> 429)                     v
                                                               |   razorpay_webhook_events (inbox)
        |                                                      |           |
        v                                                      |           v
 billing housekeeping loop (5 min)                             |   billing events loop (2 s)
   usage rollups, alerts, trial expiry, dunning grace,         +-- billing_commands worker (Razorpay calls)
   period close -> billing_statements -> commands               |   webhook processor -> billing_accounts,
   reconciliation (daily)                                       |   billing_payments, billing_statements
        |                                                                  |
        v                                                                  v
 billing_notifications (in-app + email, B.4)               organization_audit_events (ADR-031)

 BFF (F.8) --Bearer--> /v1/console/organizations/{id}/billing/*  --> billing services
 Browser   --------------------------------------------> checkout.razorpay.com (card/UPI entry)
```

Packages (AGENTS.md section 6): `com.hookrelay.billing.domain` (plans, states, money, statement math), `billing.application` (services, jobs, listeners), `billing.repository` (JDBC), `billing.api` (console controllers, webhook controller), `billing.razorpay` (REST client, signature verification, DTOs of Razorpay's API). The metering port points the right way: `event` declares `event.application.AcceptedEventMeter` (one method, `recordAcceptedEvent(UUID organizationId)`) with a no-op default bean, and `billing.application.CountingUsageMeter` implements it, so `event` never depends on `billing` (the X-09 dependency-inversion pattern and its package-direction rule). `billing` never depends on `event`, `endpoint` or `delivery` internals (it reads `events` counts through its own repository statement). `organization` and `endpoint` declare listener and policy interfaces that `billing` implements (the dependency-inversion pattern of ruling X-09 and `EndpointDeliveryHooks`).

### 5.2 Why accepted events (D-B05, PROPOSED)

| Criterion | Accepted events | Delivery attempts | Deliveries (event × endpoint) |
|---|---|---|---|
| Customer can predict and control it | yes: they send it | no: receiver failures cause retries the customer may not control | partly: depends on subscriptions |
| Enforceable synchronously with 429 before acceptance | yes, in the ingestion transaction | no: attempts happen after acceptance; capping them would drop accepted work (violates D-B02) | no: fan-out runs after acceptance |
| Penalises the customer for HookRelay or receiver failures | no | yes | no |
| Reflects HookRelay's cost | partly (fan-out multiplies cost) | closely | closely |
| Exact and durable to count | yes: same transaction as the event | yes, but large volume | yes |

Recommendation: meter accepted events and bound fan-out cost through plan limits on endpoints per project (B.1); revisit with cost data. The alternative "deliveries" would require caps that act after acceptance and therefore cannot reject anything.

### 5.3 Razorpay capabilities this plan relies on (verified 2026-12-04 unless marked)

| Fact | Source |
|---|---|
| Subscriptions: plans with a billing period; a subscription per customer charged automatically; payment methods cards, UPI Autopay, eMandate | https://razorpay.com/docs/payments/subscriptions/ , https://razorpay.com/docs/payments/subscriptions/supported-payment-methods.md |
| Create Subscription parameters `plan_id`, `total_count` (required), `quantity`, `start_at` ("If not passed, the Subscription starts immediately after the authorisation payment"), `expire_by`, `customer_notify`, `addons` (upfront amount collected with the authorisation), `offer_id`, `notes` (≤ 15 pairs); statuses `created`, `authenticated`, `active`, `pending`, `halted`, `cancelled`, `completed`, `expired` (plus `paused` in the states page) | https://razorpay.com/docs/api/payments/subscriptions/create-subscription/ , https://razorpay.com/docs/payments/subscriptions/states.md |
| Trial = a future `start_at`; with a future start and no upfront amount the authentication charge is ₹5 and auto-refunded; with an immediate start the plan amount is charged | https://razorpay.com/docs/payments/subscriptions/create.md , https://razorpay.com/docs/payments/subscriptions/workflow.md |
| "You are unable to use the Add-Ons feature since it is deprecated." | https://razorpay.com/docs/payments/subscriptions/faqs.md |
| Failed charge → `pending`, retries on T+1, T+2, T+3, then `halted`. In `pending`, a card change triggers a charge of the last invoice ("We automatically charge the last invoice if the customer changes the card when the Subscription is in the `pending` state"). In `halted`, invoices are created but not charged, and reactivation (a card change moves the subscription to `active`) does not charge them ("You will have to charge them manually") | https://razorpay.com/docs/payments/subscriptions/payment-retries.md (re-read 2026-12-04), states page |
| `customer_id` is not a Create Subscription parameter; it "is populated automatically once the customer completes the authorisation transaction"; `start_at` "cannot be lesser than the current time" | https://razorpay.com/docs/api/payments/subscriptions/create-subscription/ (re-read 2026-12-04) |
| Invoice `expire_by` "should be at least 15 minutes after current time"; `receipt` appears in the invoice response but is not documented as a request parameter | https://razorpay.com/docs/api/payments/invoices/create-with-customer-id.md (re-read 2026-12-04) |
| Cancel API parameter `cancel_at_cycle_end` | https://razorpay.com/docs/api/payments/subscriptions/cancel-subscription.md |
| Checkout signature for subscriptions: `hmac_sha256(razorpay_payment_id + "|" + subscription_id, key_secret)` compared with `razorpay_signature` | https://razorpay.com/docs/payments/subscriptions/integration-guide.md |
| Webhook signature: header `X-Razorpay-Signature`, HMAC-SHA256 of the **raw** body with the webhook secret; header `x-razorpay-event-id` unique per event; at-least-once delivery; non-2xx or no answer within 5 seconds is a failure; retries with exponential backoff for 24 hours, then the webhook is disabled; order not guaranteed; old secret needed for retries of events sent before a secret change | https://razorpay.com/docs/webhooks/validate-test.md , https://razorpay.com/docs/webhooks/best-practices.md , https://razorpay.com/docs/webhooks/faqs.md |
| Subscription webhook events `subscription.authenticated`, `.activated`, `.charged`, `.completed`, `.updated`, `.pending`, `.halted`, `.cancelled`, `.paused`, `.resumed` | https://razorpay.com/docs/payments/subscriptions/subscribe-to-webhooks.md |
| Invoices API (`POST /v1/invoices`, `type: invoice`, `customer_id`, `line_items` with `name`, `amount`, `currency`, `quantity`, `expire_by`, `sms_notify`, `email_notify`, `partial_payment`, `notes`); "You cannot create GST compliant invoices using APIs" (no tax rate, cess, HSN or SAC) | https://razorpay.com/docs/api/payments/invoices/create-with-customer-id.md |
| Recurring Payments (token after authorisation; merchant-initiated charges of variable amounts; `max_amount`, `frequency` including `as_presented`; pre-debit notification and a 36 h 5 min debit lead time when the `notification` object is used; no automatic retry in that case) | https://razorpay.com/docs/payments/recurring-payments.md , https://razorpay.com/docs/api/payments/recurring-payments/cards/create-authorization-transaction.md , https://razorpay.com/docs/api/payments/recurring-payments/cards/create-subsequent-payments.md |
| Card and UPI mandates: debits up to ₹15,000 without Additional Factor Authentication; above that AFA per debit (₹1,00,000 for listed categories); UPI Autopay frictionless debits ₹15,000 | https://razorpay.com/docs/payments/subscriptions/supported-payment-methods.md , FAQ "maximum monetary limit" |
| International payments (verified 2026-12-10): "If you are an eligible registered business with a valid website, you can accept international payments made using: Cards issued by domestic banks or foreign banks, International Bank Transfer, PayPal, Local Payment Methods." and "For Indian businesses, international payments are settled in INR." | https://razorpay.com/docs/payments/international-payments/ |
| International activation (verified 2026-12-10): international cards need bank-partner approval and website Terms, Privacy, Refund and Shipping pages; a purpose code is mandatory at enablement, and one purpose code applies to all international transactions; FIRS certificates are downloaded from the Dashboard | https://razorpay.com/docs/payments/international-payments/international-debit-credit-cards.md , https://razorpay.com/docs/payments/international-payments/purpose-codes.md , https://razorpay.com/docs/payments/international-payments/firs-automated-process.md |
| RBI authorisation (verified 2026-12-10): Razorpay Payments Private Limited is listed in RBI's register of payment aggregators for cross-border payments (PA-CB), inward and outward | https://www.rbi.org.in/scripts/PublicationsView.aspx?Id=12043 |
| Subscriptions in other currencies (verified 2026-12-10): "Can I accept Subscription payments in currencies other than INR? Yes." "Only card payments support international currencies. UPI payments do not support international currencies."; eMandate is INR only; "The RBI guidelines apply only to domestic cards and not international cards."; plans can be created in any supported currency | https://razorpay.com/docs/payments/subscriptions/faqs.md , https://razorpay.com/docs/payments/subscriptions/create-plans.md |
| Invoices in other currencies (verified 2026-12-10): "You can create non-GST invoices in any of the supported international currencies" and "You cannot add tax rates for invoices created using international currencies." | https://razorpay.com/docs/payments/invoices.md |
| Pricing (verified 2026-12-10, informational, not used by any calculation): domestic payments 2 % + GST; international cards 3 % + 1 % chargeback protection + FX charges; recurring card payments 0.9 % + a platform fee | https://razorpay.com/pricing/ |
| **Not verified** on 2026-12-10: which card networks support recurring charges on international cards, and Razorpay's FX markup percentage. Both are checked with Razorpay before B.9 (Section 15) | — |

### 5.4 Why Subscriptions plus Invoices (D-B07, PROPOSED)

| Option | How overage is collected | Pros | Cons |
|---|---|---|---|
| **A. Subscriptions (fixed fee) + Invoices (overage, after period close)** — proposed | HookRelay creates a Razorpay invoice with a payment link; the customer pays it | Razorpay schedules, retries and invoices the fixed fee; HookRelay owns only the overage math; no mandate amount ceiling on overage; simplest dunning (Razorpay's) for the fee | overage is not auto-debited (collection depends on the customer paying a link); two payment artefacts per month |
| B. Recurring Payments token, HookRelay charges fee + overage monthly | one merchant-initiated debit per month | one charge; overage auto-collected | HookRelay schedules every charge, sends or relies on pre-debit notifications (36 h 5 min lead), owns retries ("no retry" when the notification object is used), must keep charges under the AFA limit (₹15,000) or get AFA per debit; more code, more failure modes |
| C. Subscription add-ons for overage | — | — | deprecated by Razorpay (FAQ) |

Unpaid-overage risk in option A is bounded by three mechanisms: the **default spend cap** (D-B14 control 2, PROPOSED 2 × the plan's monthly fee), which bounds each period's overage unless an owner explicitly raises or removes it; the **outstanding-balance block** (D-B14 control 1), which refuses over-quota ingestion while issued, unpaid overage invoices of closed periods exceed the credit ceiling (PROPOSED 2 × the fee) or any of them is overdue; and dunning: an overage invoice unpaid at its due date moves the account to `PAST_DUE` (the invoice stays payable through the grace period) and, after the grace period, to the free plan (B.6, B.7). Revisit option B if unpaid overage exceeds 5 % of overage billed over two months (PROPOSED trigger, measured by B.7's reconciliation).

### 5.5 Trial: card upfront or not (D-B08, PROPOSED)

| | Card (or UPI mandate) upfront | No card upfront (proposed) |
|---|---|---|
| Razorpay mechanics | create the subscription at trial start with `start_at` = trial end; ₹5 authorisation, auto-refunded; Razorpay charges the plan amount at trial end | no Razorpay object until the owner subscribes; subscribing during the trial creates the subscription with `start_at` = trial end, so the remaining trial days are kept |
| Conversion | automatic unless cancelled | explicit (owner subscribes) |
| Friction | higher: mandate set-up for a trial; some cards and banks do not support mandates (Razorpay FAQ lists card-mandate errors) | lowest |
| Abuse | lower (a payment instrument per trial) | higher (new organizations for new trials); mitigated by one trial per organization, `max-owned-per-user` (A.3) and per-user organization-creation quota (A.8) |
| Usage during trial | hard cap at the trial plan's included events (no overage is billed in a trial) | same |
| End of trial without subscription | — | `TRIALING → FREE`; events above the free cap are refused with 429 for the rest of the period |

Recommendation: no card upfront for the launch; reconsider if more than 30 % of trials come from organizations whose owner already used a trial in another organization (PROPOSED metric).

### 5.6 Billing-account state machine (ADR-035)

```
                 start trial (owner, once per organization)
      +-------+ -----------------------------------------> +----------+
      | FREE  |                                            | TRIALING |
      +-------+ <----------------------------------------- +----------+
        |  ^      trial ended, no authenticated subscription      |
        |  |                                                      | subscription activated at trial end
        |  | grace elapsed (unpaid) / cancelled period ended      v
        |  +----------------------------------------------- +----------+
        |   subscribe (immediate start), activated           |  ACTIVE  | <--+ payment recovered
        +--------------------------------------------------> +----------+    |
                                                               |      |      |
                                       owner cancels           |      | charge failed /
                                       (at cycle end)          v      v overage invoice overdue
                                                       +------------+ +----------+
                                                       | CANCELLING | | PAST_DUE |-+
                                                       +------------+ +----------+
                                                         | cycle end       | grace elapsed
                                                         v                 v
                                                       FREE              FREE
```

| # | From | To | Trigger | Who | Effects (one transaction unless noted) |
|---|---|---|---|---|---|
| T1 | FREE | TRIALING | `POST …/billing/trial` with a trial-eligible plan, `trial_consumed = false` | owner | plan := trial plan; `trial_started_at`, `trial_ends_at = now() + 14 days`; `trial_consumed := true`; event cap := trial plan's included events; history row; audit; notification `TRIAL_STARTED` Require no earlier billable interval in this period (Q-B17, PROPOSED). |
| T2 | TRIALING | TRIALING | owner subscribes during the trial; checkout authenticated (webhook `subscription.authenticated` or verified checkout) | owner, Razorpay | subscription created with `start_at = trial_ends_at` (command; immediate start when `trial_ends_at < now() + 1 h`, B.5 H.4); `pending_subscription_id`, `pending_subscription_status`, `pending_subscription_start_at` recorded; no state change |
| T3 | TRIALING | ACTIVE | `subscription.activated` (or `.charged`) for the account's pending subscription | Razorpay webhook | snapshot fields rule (below; moves `pending_subscription_id` to `razorpay_subscription_id`); plan := subscribed plan; caps recomputed (`EventCapCalculator`) Before computing paid caps, apply the trial-conversion baseline rule (Section 5.6) when this period was touched by the trial; apply the matched checkout spend cap in the activation transaction. |
| T4 | TRIALING | FREE | `trial_ends_at <= now()`, no `pending_subscription_id` and no open checkout in `CLIENT_VERIFIED`/`AUTHENTICATED` (B.6 H.3) | housekeeping job | plan := free; event cap := free included; notification `TRIAL_ENDED` |
| T5 | FREE | ACTIVE | `subscription.activated` after an immediate-start checkout, matched through the checkout | Razorpay webhook | snapshot fields rule (takes `razorpay_subscription_id` from the checkout; checkout → `AUTHENTICATED`); plan := subscribed plan; caps recomputed Before computing paid caps, apply the trial-conversion baseline rule (Section 5.6) when this period was touched by the trial; apply the matched checkout spend cap in the activation transaction. |
| T6 | ACTIVE | PAST_DUE | `subscription.pending` or `.halted`; or an overage statement still unpaid after its `invoice_due_at` | Razorpay webhook / B.7 `OverdueInvoiceJob` | `past_due_since := now()`; scheduled-change clearing rule; notification `PAYMENT_FAILED`; caps unchanged during grace |
| T6b | PAST_DUE | PAST_DUE | a further failure while in grace (`subscription.pending`/`.halted` again, or another overdue overage statement) | Razorpay webhook / B.7 job | self-loop: `past_due_since` kept (the grace is not extended); snapshot fields rule; no new `PAYMENT_FAILED` notification within the same grace |
| T7 | PAST_DUE | ACTIVE | snapshot `active` (after `.activated`/`.charged`) **and** no outstanding statement has the overdue marker or UNPAID status; or the last overdue statement is paid (`invoice.paid`) while the subscription is `active` | Razorpay webhook / B.7 job | `past_due_since := null`; caps recomputed |
| T8 | PAST_DUE | FREE | `past_due_since + grace (7 days, PROPOSED) <= now()` | housekeeping `DunningJob` | command `CANCEL_SUBSCRIPTION_NOW` (enqueued `ON CONFLICT DO NOTHING`); scheduled-change clearing rule; plan := free; event cap := free included; notification `DOWNGRADED`; unpaid statements stay `INVOICED`/`UNPAID` for collection |
| T9 | ACTIVE | CANCELLING | `POST …/billing/subscription/cancel` with `{"when": "cycle_end"}` | owner | command `CANCEL_SUBSCRIPTION_AT_CYCLE_END` (`cancel_at_cycle_end = true`); `cancel_at := current_cycle_end`; scheduled-change clearing rule |
| T10 | CANCELLING | FREE | `subscription.cancelled` / `.completed`, or `cancel_at <= now()` with Razorpay status confirmed `cancelled` | Razorpay webhook / `CancellationFinalizerJob` | plan := free; event cap := free included; `cancel_at := null` |
| T11 | ACTIVE | ACTIVE | scheduled plan change (B.6 H.5) takes effect | Razorpay webhook | plan := new plan; scheduled fields cleared; caps recomputed (the period's billing plan may still be the larger previous plan, Section 7) |
| T12 | TRIALING | PAST_DUE | the subscription created during the trial (T2) goes `pending` at its start (first charge failed) | Razorpay webhook | snapshot fields rule (moves `pending_subscription_id` to `razorpay_subscription_id` and clears it); plan := subscribed plan; `past_due_since := now()`; paid caps apply during grace Before computing paid caps, apply the trial-conversion baseline rule (Section 5.6) when this period was touched by the trial; apply the matched checkout spend cap in the activation transaction. |
| T13 | PAST_DUE | FREE | `POST …/billing/subscription/cancel` with `{"when": "now"}` | owner | command `CANCEL_SUBSCRIPTION_NOW` (`ON CONFLICT DO NOTHING`); scheduled-change clearing rule; `past_due_since := null`; plan := free; event cap := free included; unpaid statements stay for collection |
| T14 | ACTIVE or PAST_DUE | FREE | snapshot of the current subscription is `cancelled`, `completed` or `expired` (cancelled in the Razorpay Dashboard, `total_count` cycles completed, or a HookRelay cancel whose own transition was lost) | Razorpay webhook / reconciliation | reason `SUBSCRIPTION_ENDED`; scheduled-change clearing rule; `past_due_since := null`; plan := free; event cap := free included; alert `reconciliation_mismatches{check="subscription"}` when HookRelay did not request the cancellation |
| T15 | CANCELLING | CANCELLING | an overage statement is unpaid after its `invoice_due_at` | B.7 `OverdueInvoiceJob` | self-loop by design: CANCELLING ignores overdue overage invoices for its state (the account ends at cycle end anyway); notification `PAYMENT_FAILED`; the statement stays collectable and the outstanding-balance block (D-B14) refuses over-quota ingestion meanwhile, because the invoice is overdue |
| T16 | TRIALING (with pending subscription) | TRIALING | snapshot of the pending subscription is `cancelled`, `expired` or `completed` before activation | Razorpay webhook / B.6 H.3 fetch | `pending_subscription_id`, `pending_subscription_status`, `pending_subscription_start_at := null`; the checkout → `EXPIRED`; trial continues; T4 applies at trial end |

The table has sixteen numbered transitions (T1 to T16) plus the PAST_DUE self-loop T6b; T15 is a deliberate CANCELLING self-loop. The diagram above shows the main paths only; the table is authoritative.

**Snapshot fields rule** (applied by every transition computed from a fetched Razorpay subscription, and by `SubscriptionSnapshotApplier` even when no state changes): (1) when the snapshot is the pending subscription and its status is `active` or `pending`: `razorpay_subscription_id := pending_subscription_id`, then `pending_subscription_id`, `pending_subscription_status`, `pending_subscription_start_at := null`; for T5 the ID comes from the matched checkout; (2) `razorpay_subscription_status := snapshot.status` (or `pending_subscription_status` while it is still pending); (3) `razorpay_customer_id := snapshot.customer_id` when the column is null and the snapshot has one; when it is set to a different value: no overwrite, WARN log with both IDs, `reconciliation_mismatches{check="subscription"}`; (4) `current_cycle_end := snapshot.current_end`; (5) `payment_method` from the snapshot's payment method when present; (6) the matching checkout → `AUTHENTICATED` (fenced `WHERE status IN ('READY','CLIENT_VERIFIED')`); superseded and expired checkouts are never matched for a transition (B.5 H.3); (7) the provider-data ordering guard is per subscription (B.5 H.2); compare the stored provider progress vector, never client fetch time. Strictly older comparable snapshots do not change state; equal or incomparable snapshots schedule one bounded refetch and its result is applied subject to the legal transition and concurrent revision fence; (8) on activation into a paid plan (T3, T5, T12), under the account and period counter locks, load the matched checkout by its subscription ID, including AUTHENTICATED pending checkouts. If it has `requested_spend_cap_set` and its `spend_cap_revision_at_request` still equals the account revision, apply the stored cap (including explicit NULL) as OWNER in the same activation transaction via `SpendCapService.apply`, append the cap segment and audit with checkout ID and requesting user; increment the owner revision. Otherwise preserve a later owner cap or explicit reset (revision changed) and apply the paid plan default only when there is no requested cap to apply and the current source is not OWNER. A later reset to DEFAULT applies the paid plan default, not the older checkout request. Repeated snapshots cannot reapply the request because only the activation transition does this.

**Scheduled-change clearing rule** (T6, T8, T9, T13, T14): `scheduled_plan_code` and `scheduled_change_at := null`. If the fetched snapshot reports `has_scheduled_changes = true`, the transition also enqueues `CANCEL_SCHEDULED_CHANGE` for the subscription (**VERIFY AT IMPLEMENTATION** the "cancel an update" endpoint at https://razorpay.com/docs/api/payments/subscriptions/cancel-scheduled-changes.md; if it does not exist, the cancellation or downgrade supersedes the pending update, which is documented in `docs/billing.md`).

**Spend-cap rule** (D-B14 control 2, applied through `SpendCapService.apply` as a cap segment under D-B13): a DEFAULT cap is always the `default_spend_cap_minor` of the **billing plan of the period** (D-B10). Activation into a paid plan (T3, T5, T12) applies the matched checkout's requested cap if its revision still matches, otherwise preserves a later owner setting, and uses the default when no applicable request or OWNER preference remains (snapshot fields rule). A plan change (T11) keeps an OWNER cap; for a DEFAULT cap it changes the value only if the period's billing plan changes (an upgrade to a larger allowance applies the new plan's default at once, as a new segment); after a downgrade the default of the larger plan the period is billed on stays until period close, and the new plan's default applies from the next period (B.7 H.2; example E19). A transition to FREE (T4, T8, T10, T13, T14) does **not** clear the cap at once and writes no cap segment, so the cap in force (OWNER or DEFAULT) still bounds the closing period's bill; FREE enforcement uses the hard cap anyway, and period close clears `spend_cap_minor` and `spend_cap_source` (history reason `SPEND_CAP_CLEARED`, which is not a cap segment). T6, T6b, T7, T9 and T15 leave the cap unchanged. An owner can also reset the cap to the default (`PUT …/spend-cap` with `{"source": "DEFAULT"}`, B.3 F).
**Trial-conversion baseline rule (D-B15).** For T3/T12, or T5 after trial expiry when the current IST period overlaps a TRIALING interval in history, under the organization/account locks create the period counter if absent and lock it `FOR UPDATE` (B.3 H.2). Capture the raw `accepted_events` as `trial_conversion_baseline_events` on the transition history row together with `trial_conversion_period_start`, once for that period (unique partial index); subsequent paid transitions reuse the same baseline, never reset it. Compute the period using the database transaction clock and retry the transition in a new transaction if the lock wait crosses the IST period boundary, before recording history. Ingestion serializes on the same counter; requests that commit before this lock count in the baseline, those that acquire it after the conversion commit use the new paid cap. The raw counter never decreases. The paid allowance is whole (no mid-period proration); the new plan's allowance applies to post-baseline usage, subsequent paid plan changes follow D-B10 within that paid epoch. A period wholly TRIALING or FREE has no billable overage; the baseline never carries into a later period. PROPOSED Q-B17 prevents a trial from starting in a period with a prior paid interval, so no earlier accrued paid charge is erased by the baseline.

**Lock order rule** (consistent with ADR-030 in `docs/AUTH_PLAN.md` A.3): a console mutation charges its A.8 action limit as the **first statement inside the transaction** (charge-on-success: a failed or rolled-back operation is not counted), except the charge-on-attempt actions of A.8 (`invitation-accept`, and among the billing actions only `checkout-start`), which are charged in their own statement committed before the transaction; in both cases the limiter row comes first, and then the transaction locks, in this order, the acting user's row when the operation is per user, the organization row (`SELECT 1 FROM organizations WHERE id = ? FOR NO KEY UPDATE`; console requests add `AND deactivated_at IS NULL`, no row → 404), the billing account (`SELECT … FROM billing_accounts WHERE organization_id = ? FOR NO KEY UPDATE`), then dependent billing rows (counter, checkout, statement, command). Jobs and webhook processing start at the organization row except payment/refund writers (B.7 H.4/H.5), which acquire the provider-payment advisory lock first; no path acquires that lock after an organization/account lock. `FOR NO KEY UPDATE` is used on organization, project and billing-account rows because their keys never change, so the lock does not block the `FOR KEY SHARE` that foreign-key checks on the ingestion path (`events`, `usage_period_counters`) and from the billing child tables and audit inserts take, while two such locks on the same row still serialize. Deactivation (A.7) holds the organization row (`FOR NO KEY UPDATE`) and then calls the billing guard, which locks the billing account the same way, so both paths take the same order and cannot deadlock (test in B.6). Any mutation of the current-period cap or trial-conversion baseline, and `PeriodCloseJob` closing an old period (B.7 H.2), locks that period's counter (`FOR UPDATE`) after the account; ingestion locks only the counter row (`FOR UPDATE`), re-reads `closed_at` in a separate READ COMMITTED statement (rolling to the current open period by `clock_timestamp()` if closed), and reads the account in a separate statement after acquiring the open counter lock (B.2 H.1, B.3 H.1).

**Deactivated organizations.** A deactivated organization (A.7) is FREE or CANCELLING (the guard of B.6 H.7). Jobs and webhook processing lock its organization row without the `deactivated_at` filter and apply only transitions to FREE (T10, T14, T16) and ledger records (payments, refunds, statements); a snapshot that would move it into TRIALING, ACTIVE or PAST_DUE (for example a late activation of a superseded checkout) changes no state, records `outcome_code = 'ORGANIZATION_DEACTIVATED'`, enqueues `CANCEL_SUBSCRIPTION_NOW` for that subscription and raises the reconciliation alert. No notification is emailed to a deactivated organization.

Terminal states: none (an organization always has a billing state while it exists); a deactivated organization (A.7) must be FREE or CANCELLING first (deactivation of an ACTIVE, TRIALING-with-subscription or PAST_DUE account → 409 `billing-state-conflict`). Illegal transitions are rejected in code (`BillingAccountStateMachine.transition(from, event)` returns the target or throws) and by `CHECK` constraints on the status columns; the webhook processor ignores events that do not imply a legal transition and records them as `IGNORED` with a reason.

### 5.7 Quota enforcement path (ADR-033)

1. `EventIngestionService.accept` inserts the event (unchanged); if the insert returned no row (idempotent repeat), nothing is metered.
2. For a new row it runs `requireDeliverableBody` and the outbox INSERT unchanged, and then, as the **last operation before commit**, calls `AcceptedEventMeter.recordAcceptedEvent(organizationId)` in the same transaction (`EventIngestionService.accept` is bounded by a **PROPOSED** `10 s` transaction/statement timeout, B.2 D/H.1). Every rollback-causing check (413 after insert, unique conflicts) therefore runs first, and the per-organization counter row lock is held only for the rest of the transaction and the commit. After acquiring the counter lock `FOR UPDATE`, the meter re-reads `closed_at` in a separate READ COMMITTED statement; if the period is already closed, it advances to the current open period by `clock_timestamp()` (applying that period's caps when enforcement is enabled and recording the rollover). An event's billed period is the period of the counter it was counted in. With metering only, B.2 uses an insert-if-absent, lock, `closed_at` re-read and increment. With enforcement, B.3 H.1 performs the same close-fence check before its separate READ COMMITTED conditional cap increment. The counter lock is held through commit.
3. No row returned → the cap is reached → `UsageCapExceededException(kind, reason, liftable, retryAfterSeconds, periodEndsAt, limit)`, an **unchecked** exception (`RuntimeException`), because Spring rolls back `@Transactional` methods only on unchecked exceptions by default → the transaction rolls back (the event and its outbox row disappear) → the exception handler returns 429 `urn:hookrelay:problem:usage-cap-reached` (FREE, TRIALING) or `urn:hookrelay:problem:spend-cap-reached` (paid states; `reason` `SPEND_CAP` or `OUTSTANDING_BALANCE`) with `Retry-After` = seconds until the next period starts for USAGE_CAP/SPEND_CAP; omitted for OUTSTANDING_BALANCE, which does not reset at the boundary, `Cache-Control: no-store`, problem extensions `periodEndsAt` (date-time), `limit` (integer), `reason` (string) and `liftable` (boolean: whether an owner action can lift the refusal (not a promise of reset at `periodEndsAt`)). Reason vocabulary: `USAGE_CAP` (FREE: `liftable: true`, subscribing lifts it; TRIALING: `liftable: false`), `SPEND_CAP` (`liftable: true`: raise or remove the cap), `OUTSTANDING_BALANCE` (`liftable: true`: pay the outstanding or overdue invoice, reissued automatically when it expired; `liftable: false` with a "contact support" detail only when that reissue failed, B.3 F).
4. Already accepted events (committed before the cap was reached) are fanned out and delivered as usual. Nothing else in the pipeline reads billing state.
5. The counter row is held locked from the increment until the ingestion transaction commits (milliseconds); concurrent requests of one organization serialize on it, across all of its projects. B.2 measures the cost with the B3 HTTP-ingest procedure of `docs/capacity/README.md`.

### 5.8 Provider and market choice (D-B16 to D-B20)

The business is registered only in India and settles in INR; customers are mainly Indian, with occasional foreign businesses (D-B16). The table compares the options considered on 2026-12-10. "MoR" (merchant of record) means the provider is the seller to the customer and handles the customer's sales taxes; with a payment gateway HookRelay stays the seller.

| Provider | Model | Fit for an India-registered seller | Fees (informational) | Recurring and overage | Verdict |
|---|---|---|---|---|---|
| Razorpay | Payment gateway; RBI PA-CB authorised for inward and outward cross-border payments | Indian merchant account; international payments settled in INR (Section 5.3) | domestic 2 % + GST; international cards 3 % + 1 % chargeback protection + FX charges | Subscriptions and Invoices in foreign currencies on cards (Section 5.3) | **Chosen** (D-B17): one provider for Indian and foreign customers |
| Paddle | MoR | India-based sellers supported; payouts in foreign currency, no INR payout | 5 % + 50¢ per transaction | one-time charges on a subscription (usable for overage); usage-based billing in beta; UPI for INR buyers, one-time and subscriptions, at most ₹15,000 per renewal | First candidate if D-B20 triggers |
| Dodo Payments | MoR | INR payouts discontinued | — | — | Only after a fresh maturity review (pre-seed USD 1.1 million, February 2025) |
| Stripe | Gateway; Stripe Managed Payments is its MoR | Invite-only for Indian businesses; India is not listed as eligible for Managed Payments | — | — | Not available |
| Lemon Squeezy | MoR | — | — | — | Excluded: stops processing on 31 March 2027 |
| FastSpring | MoR | — | pricing by quote | — | Not pursued: an MoR is not justified at this volume (D-B17) |

Sources (verified 2026-12-10): Stripe India invite-only https://docs.stripe.com/india-accept-international-payments ; Stripe Managed Payments eligibility (India not listed) https://docs.stripe.com/payments/managed-payments/eligibility.md ; Paddle supported countries https://www.paddle.com/help/start/intro-to-paddle/which-countries-are-supported-by-paddle , payout currencies (no INR) https://www.paddle.com/help/manage/get-paid/can-i-be-paid-in-my-local-currency , pricing https://www.paddle.com/pricing , one-time charges https://developer.paddle.com/build/subscriptions/bill-add-one-time-charge.md ; Paddle UPI (INR, one-time and subscriptions, at most ₹15,000 per renewal) https://developer.paddle.com/concepts/payment-methods/upi.md , usage-based billing (beta) https://developer.paddle.com/build/usage-based-billing.md ; Dodo Payments MoR https://docs.dodopayments.com/features/mor-introduction.md , INR payouts discontinued https://docs.dodopayments.com/features/payouts/payout-structure.md , pre-seed round https://dodopayments.com/blogs/dodo-payments-raises-1-1m-to-simplify-global-payments ; Lemon Squeezy closure https://www.lemonsqueezy.com/blog/saying-goodbye-to-lemon-squeezy ; FastSpring pricing https://fastspring.com/pricing/ . Razorpay sources are in Section 5.3.

**Tax facts (background for the maintainer and the CA, not legal advice).** The plan decides nothing legal (as Q-B03): it records where the rules are, keeps foreign charges off in live mode until Q-B18 is answered, and limits foreign customers to registered businesses (D-B19).

| Topic | Fact as read on 2026-12-10 (for the CA to confirm) | Source |
|---|---|---|
| India: export of services | IGST Act s.2(6) lists the conditions for an export of services, among them (iv) payment received in convertible foreign exchange or in INR where RBI permits; s.2(17) defines OIDAR services | https://taxinformation.cbic.gov.in/content/html/tax_repository/gst/acts/2017_IGST_Act/active/chapteri/section2_v1.00.html |
| India: place of supply | IGST Act s.13 sets the place of supply when the supplier or the recipient is outside India; s.13(12) places OIDAR services at the recipient's location | https://taxinformation.cbic.gov.in/content/html/tax_repository/gst/acts/2017_IGST_Act/active/chapterv/section13_v1.00.html |
| India: zero rating | IGST Act s.16 zero-rates exports; CGST Rules Rule 96A allows export under a letter of undertaking (LUT) without paying IGST | https://taxinformation.cbic.gov.in/content/html/tax_repository/gst/rules/cgst_rules/active/chapter10/rule96a_v1.00.html |
| India: registration threshold | CGST Act s.2(6): aggregate turnover includes exports, so foreign revenue counts toward the registration threshold | https://taxinformation.cbic.gov.in/content/html/tax_repository/gst/acts/2017_CGST_act/active/chapter1/section2_v1.00.html |
| India: export declaration and realisation (FEMA) | Notification FEMA 23(R)/2026-RB, the Foreign Exchange Management (Export and Import of Goods and Services) Regulations, 2026, in force from 1 October 2026 and amended on 22 September 2026 and 2 November 2026 (read 2026-12-10 on both pages): an exporter of services other than a resident individual is deemed to have submitted the EDF when the inward remittance is not more than ₹10 lakh, otherwise submits it within 30 days from the end of the month of the invoice (Regulation 3(2)); services must be realised within nine months from the invoice date, twelve months when invoiced or settled in INR (Regulation 5(1), periods substituted on 22 September 2026, previously fifteen and eighteen months); reduction or non-realisation needs the authorised dealer, by the exporter's declaration up to ₹10 lakh per invoice (Regulation 6). Details and open points in Q-B18 (4) and (7) | https://www.rbi.org.in/Scripts/BS_FemaNotifications.aspx?Id=13277 , https://www.rbi.org.in/Scripts/FAQView.aspx?Id=181 |
| EU | The EUR 10,000 threshold applies only to sellers established in the EU; a non-EU seller of B2C digital services owes VAT in the customer's Member State from the first sale and may declare it through the non-Union One Stop Shop scheme, which is optional. B2B supplies to VAT-registered businesses fall under the reverse charge | https://vat-one-stop-shop.ec.europa.eu/one-stop-shop_en , https://europa.eu/youreurope/business/taxation/vat/cross-border-vat/index_en.htm |
| United Kingdom | Notice 741A: no registration threshold for non-established suppliers of B2C services; B2B supplies to UK businesses are reverse-charged. HMRC states that the reform of the business-to-business reverse charge will take effect from 1 April 2027: from then overseas suppliers charge VAT to UK businesses that are not VAT-registered | https://www.gov.uk/guidance/vat-place-of-supply-of-services-notice-741a , https://www.gov.uk/government/publications/reverse-charge-on-supplies-received-from-abroad/reform-of-the-business-to-business-reverse-charge-for-supplies-of-services-from-overseas |
| United States | Remote sellers owe state sales-tax registration once a state's economic-nexus threshold is reached (commonly USD 100,000 of sales; some states also count 200 transactions, and several states have repealed that transaction test, per the Streamlined Sales Tax guidance as reported by the independent review of 2026-12-10, not re-read for this change; Texas USD 500,000). | https://www.streamlinedsalestax.org/for-businesses/remote-seller-faqs/remote-seller-state-guidance , https://comptroller.texas.gov/taxes/sales/remote-sellers.php |
| Singapore | An overseas vendor registers when its global turnover exceeds S$1 million and its B2C supplies of digital services to Singapore exceed S$100,000; supplies to businesses that are not GST-registered count as B2C; GST-registered businesses account for imported services by reverse charge where they are not entitled to full input tax claims | https://www.iras.gov.sg/taxes/goods-services-tax-(gst)/gst-and-digital-economy/overseas-businesses |

---

## 6. Usage and billing data model

```
organizations 1---1 billing_accounts *---1 billing_plans (current plan, trial plan)
      |                   |
      |                   +---* billing_account_history (append-only snapshots)
      |                   +---* billing_checkouts
      |                   +---* billing_alerts_sent (one per period and threshold)
      |                   +---* billing_statements 1---0..1 Razorpay invoice
      |                   +---* billing_payments (ledger from webhooks)
      |                   +---* billing_commands (outbox of Razorpay calls)
      |                   +---* billing_notifications (outbox of messages)
      |                   +---0..1 billing_tax_registrations (country and tax registration, B.9)
      +---* usage_period_counters (organization, period_start)
projects 1---* usage_daily_project (project, day)
razorpay_webhook_events (inbox, keyed by Razorpay event ID; organization_id once matched)
```

| Table | Written by | Key columns | Notes |
|---|---|---|---|
| `billing_plans` | B.1 migration (seed), later migrations | `code` PK, `currency` (null for FREE), fee, included, block size, rate, `hard_cap`, limits, `trial_days`, `default_spend_cap_minor`, `credit_ceiling_minor`, `active` | prices and currency never change in place (trigger): a new price is a new code (grandfathering, Q-B06); a plan has one currency, so a USD price is its own code (D-B18, B.9) |
| `billing_accounts` | B.1, B.3, B.5, B.6, B.7, B.9 (currency and enablement only) | `organization_id` PK, `status`, `plan_code`, `event_cap` with `event_cap_period_start` and `event_cap_later_periods`, trial columns, `spend_cap_minor` and `spend_cap_source`, `outstanding_overage_minor` and `has_overdue_overage_invoice`, Razorpay IDs (current and pending subscription, customer), billing contact, `billing_currency` and `international_billing_enabled_at` (USD only when enabled, CHECK; set by B.9), `version` | every column a later step needs is created in B.1 (including B.9's currency columns; B.9's tax registrations live in their own table), so no later migration alters this table on the ingestion read path; the caps and the outstanding-balance columns are denormalised and recomputed in every transaction that changes plan, state, spend cap or a statement's invoice status; a trigger keeps every paid plan of the account in its billing currency |
| `billing_account_history` | every state, plan or cap change | `(organization_id, valid_from)` | used by period close to determine the plans held and the cap segments of a period (`accepted_events_at_change` on spend-cap rows) Trial conversion history also stores the converting period and raw counter baseline (unique per organization/period). |
| `usage_period_counters` | ingestion (B.2), close (`closed_at`, B.7) | `(organization_id, period_start)` | authoritative metered quantity; `closed_at` fences late pre-boundary transactions |
| `usage_daily_project` | rollup job (B.2) | `(project_id, day)` | display and reconciliation; frozen after 2 days; retention 25 months (`hookrelay.retention.usage-daily-age`) |
| `billing_job_runs` | housekeeping jobs (B.2) | `job` PK | per-job lease (`locked_until`, `locked_by`), cursor and last completion |
| `billing_alerts_sent` | alert job (B.3) | `(organization_id, period_start, kind)` | idempotent alerts |
| `billing_notifications` | B.3, B.4, B.6, B.7 | `id`, status, attempts | in-app list and email outbox |
| `billing_checkouts` | B.5 | `id`, `razorpay_subscription_id`, status, `(plan_code, currency)` | one per checkout attempt, in its plan's currency (composite foreign key) and the account's billing currency when written (trigger); idempotency key and request fingerprint; terminal rows deleted after 90 days (`hookrelay.retention.billing-checkout-age`) |
| `razorpay_webhook_events` | webhook endpoint (B.5) | `event_id` PK | inbox; 90-day retention |
| `razorpay_subscription_snapshots` | snapshot applier (B.5) | `subscription_id` PK | per-subscription provider progress vector and revision fence (B.5 H.2) |
| `billing_commands` | B.5, B.6, B.7 | `id`, kind, status, lease, `last_attempt_started_at` | outbox of Razorpay calls |
| `billing_statements` | period close (B.7) | `(organization_id, period_start)` unique, `currency`, `(id, currency)` unique | amounts and currency immutable (trigger); currency equals the plan's and the account's at insert (trigger); only status and invoice columns change; never deleted |
| `billing_tax_registrations` | B.9 operator action (or the Q-B03 step, whichever lands first) | `organization_id` PK and foreign key, `billing_country`, `scheme`, `registration_number`, `verified_at`, `verification_reference` | one current row per organization; a registration number can be personal data (never logged, returned by an API or written to audit details); retained with the statements and tax records it supports (Q-B05) |
| `billing_payments` | webhook processor (B.5, B.7, B.9) | `razorpay_payment_id` or refund ID PK, `currency`, `currency_mismatch`, `statement_id` (B.7) | money ledger in the charged currency (from Razorpay's payment entity), complete also for currency-mismatch payments (recorded flagged, never linked to a statement); a refund and a statement link are always in the payment's currency (composite foreign keys, B.5, B.7); never updated except status (and, from B.9, `dispute_status`) |

Full DDL is in the steps (B.1, B.2, B.3, B.4, B.5, B.7, B.9).

---

## 7. Pricing illustration and worked overage examples (ILLUSTRATIVE / PROPOSED)

**ILLUSTRATIVE / PROPOSED — every number below is a placeholder for the maintainer to set in B.1's PR. Nothing here is a price commitment.**

Every amount in this section is INR in paise: the launch catalogue is INR only (D-B18). USD plans (B.9, prices from Q-B19) use the same formulas with amounts in cents; B.9 J has a USD worked example.

| Tier (`code`) | Fixed fee per month | Included accepted events per month | Overage per 1,000 events | Default spend cap and credit ceiling (D-B14, each 2 × fee) | Cap behaviour | Max projects | Max endpoints per project | Trial |
|---|---|---|---|---|---|---|---|---|
| Free (`free-v1`) | ₹0 | 10,000 | — | — (hard cap) | hard cap: event 10,001 of the month → 429 `usage-cap-reached` until the 1st of next month (IST) | 2 | 5 | — |
| Starter (`starter-v1`) | ₹1,499 (149,900 paise) | 250,000 | ₹40 (4,000 paise) | ₹2,998 (299,800 paise) each | overage billed after month end; the default spend cap (owner may raise or remove it) → 429 `spend-cap-reached` with `reason: "SPEND_CAP"` when reached, so with the default cap at most 324,000 events per month (74 blocks, ₹2,960.00); outstanding issued invoices above the ceiling, or any overdue one → the same 429 with `reason: "OUTSTANDING_BALANCE"` above the included events; alerts at 80 % and 100 % of included events and of the spend cap | 5 | 25 | 14 days, hard cap at 250,000 events during the trial |
| Growth (`growth-v1`) | ₹4,999 (499,900 paise) | 1,500,000 | ₹25 (2,500 paise) | ₹9,998 (999,800 paise) | as Starter | 20 | 100 | 14 days |
| Scale (`scale-v1`) | ₹14,999 (1,499,900 paise) | 6,000,000 | ₹15 (1,500 paise) | ₹29,998 (2,999,800 paise) | as Starter | 50 | 250 | 14 days |

Design notes: every fixed fee stays at or below ₹15,000 so card and UPI mandate debits need no Additional Factor Authentication per debit (Razorpay's mandate limits, Section 5.3). Overage invoices are paid through a link and are not subject to the mandate limit. Whether these amounts include GST is open (Q-B03).

**Formulas** (`billing.domain.OverageCalculator`, `EventCapCalculator` and `StatementCalculator`; all `long` with `Math.*Exact`, no rounding mode). The math is per currency in minor units: `rate`, spend caps, the credit ceiling and outstanding amounts are all in the account's billing currency, which is also the currency of the billing plan of the period (B.1's trigger and currency-change rule guarantee it), so a spend cap converts to events with the same currency's rate; `Money` refuses any mixed-currency operation, and nothing is ever converted between currencies:
- **Billing plan of the period** `P`: the paid plan with the largest `included_events` among the plans held in ACTIVE, PAST_DUE or CANCELLING during the period (ties: the lower rate); `included`, `block` and `rate` below are `P`'s. For a period in which only the current plan is held, `P` is the current plan.
- `overage_events(N) = max(0, N − T − included)` for a counter value `N`. `T` is the converting-period trial baseline from the transition history (0 otherwise); raw `N` remains the measured counter. For a nonbillable period overage is zero.
- `overage_blocks(N) = ceil(overage_events / block)` = `(overage_events + block − 1) / block`
- `O(N) = overage_blocks(N) × rate` (the uncapped overage of `N` events; the **accrued overage** when `N` is the current counter)
- `events_for(amount) = T + included + floor(amount / rate) × block` (the largest counter whose overage does not exceed `amount`)
- **Spend-cap events** `S = events_for(spend_cap_minor)` when a spend cap is set, otherwise unlimited
- **Outstanding-balance block** (D-B14 control 1): `blocked = has_overdue_overage_invoice OR (credit_ceiling_minor IS NOT NULL AND outstanding_overage_minor > credit_ceiling_minor)`, where `outstanding_overage_minor` is the sum of `overage_minor` of statements of closed periods in `INVOICED` or `UNPAID` (and in `PENDING_INVOICE` with `reissue_count > 0`, a reissue in progress), `has_overdue_overage_invoice` is true when any such outstanding statement is `UNPAID` or has `overdue_applied_at` set, including reissued PENDING_INVOICE and INVOICED statements, and `credit_ceiling_minor` is the **current** plan's. When blocked, `B = T + included`; otherwise `B` is unlimited. The current period's accrual never counts. The replacement invoice's later due date does not clear the original marker or authorize over-quota ingestion.
- **Event cap** (paid states) `= min(S, B)`; (FREE, TRIALING) `= included_events` of the current plan (no overage). `NULL` means unlimited. Current-period paid caps are raw-counter limits and include `T`; later-period caps use `T = 0`. FREE/TRIALING hard caps remain unchanged.
- **Default spend cap** (D-B14 control 2): at activation into a paid plan, `spend_cap_minor := default_spend_cap_minor` of the billing plan of the period (PROPOSED 2 × fee) with `spend_cap_source = 'DEFAULT'` unless the matched checkout has an applicable owner request or the owner already set the cap (`'OWNER'`, including an explicit removal to `NULL`); a later owner change wins over the checkout (Section 5.6). A DEFAULT cap follows the billing plan of the period: an upgrade applies the larger plan's default at once (a new cap segment); after a downgrade the larger plan's default stays until period close and the new plan's default applies from the next period, whose opening cap is the default of that period's plan (E19). An OWNER cap is kept across plan changes. A downgrade to FREE keeps the cap in force for the closing period's bill and period close clears both columns.
- **Spend-cap change** (D-B13): the new cap changes `S` only. If the counter is already at or above the new event cap, the next over-quota event is refused (the conditional increment of B.3 H.1 never lowers the counter), so the accrued overage `O(N_change)` stays billed. Setting, recomputing, raising or removing the default cap is a spend-cap change like any other.
- **Statement** (B.7 H.1): with cap segments `1..k` (segment `i` has spend cap `c_i`, `NULL` meaning none, and ends with counter `N_i`; `N_k` is the final counter): `A_0 = 0`, `A_i = min(O(N_i), max(c_i, A_(i−1)))` (with `c_i = NULL`: `A_i = O(N_i)`); `overage_minor = A_k`. The outstanding-balance block never clamps the bill: it is HookRelay's risk control, not a promise to the customer. With enforcement on, the clamp never bites (the event cap already stopped ingestion); it matters only when enforcement was switched off. For converting periods use `O(N_i)` with the same `T` in every paid cap segment; ignore cap segments before conversion, open the first paid segment at the recorded baseline and include only post-conversion usage. No paid interval means NO_CHARGE.

**Worked examples** (Starter unless stated: included 250,000, block 1,000, rate 4,000 paise. "Default cap" means the D-B14 default spend cap of 299,800 paise, so `S = 250,000 + floor(299,800/4,000) × 1,000 = 250,000 + 74 × 1,000 = 324,000`; "no cap" means an owner removed the cap explicitly (`spend_cap_source = 'OWNER'`, `spend_cap_minor = NULL`). Unless stated, nothing is outstanding, so `B` is unlimited):

| # | Situation | Computation | Result |
|---|---|---|---|
| E1 | Free, 10,000 events accepted, one more sent | counter 10,000 = cap 10,000 → conditional increment fails | the 10,001st request → 429 `usage-cap-reached` (`reason: "USAGE_CAP"`, `liftable: true`), `Retry-After` = seconds to the next 1st 00:00 IST; statement overage 0 paise |
| E2 | Starter, default cap, 312,345 accepted | `S = 324,000 > 312,345`; overage 62,345 → blocks `ceil(62,345/1,000)` = 63 → 63 × 4,000 | 252,000 paise (₹2,520.00) overage invoice; the fixed fee 149,900 paise is charged separately by the subscription |
| E3 | Starter, 251,000 accepted | overage 1,000 → 1 block | 4,000 paise |
| E4 | Starter, 251,001 accepted | overage 1,001 → 2 blocks | 8,000 paise |
| E5 | Starter, owner spend cap ₹1,000 (100,000 paise) | `S = 250,000 + floor(100,000/4,000) × 1,000 = 250,000 + 25 × 1,000 = 275,000` | event 275,001 → 429 `spend-cap-reached`; overage at most 25 × 4,000 = 100,000 paise |
| E6 | Starter, owner spend cap ₹1,500 (150,000 paise) | `S = 250,000 + floor(150,000/4,000) × 1,000 = 250,000 + 37 × 1,000 = 287,000` | overage at most 37 × 4,000 = 148,000 paise (below the cap; the cap is never exceeded) |
| E7 | Starter, no cap, 300,000 accepted; owner then sets a spend cap of ₹500 (50,000 paise) | accrued `O(300,000)` = 50 blocks × 4,000 = 200,000; new `S = 250,000 + floor(50,000/4,000) × 1,000 = 250,000 + 12 × 1,000 = 262,000 ≤ 300,000` | the next event → 429 `spend-cap-reached` (`reason: "SPEND_CAP"`); final counter 300,000; segments: `A_1 = O(300,000) = 200,000` (no cap), `A_2 = min(200,000, max(50,000, 200,000)) = 200,000`; **statement 200,000 paise (₹2,000.00)**: the accrued overage is billed, the late cap only stops new over-quota events (D-B13) |
| E8 | Starter trial, 260,000 events attempted | trial cap = 250,000 | events 250,001 onward → 429 `usage-cap-reached` (`liftable: false`); nothing billed |
| E9 | Starter until the scheduled change, Growth afterwards, same month, default caps, 1,700,000 accepted (at most 324,000 of them before the change, while Starter's default cap applied) | billing plan of the period = Growth: included = max(250,000, 1,500,000) = 1,500,000 at Growth's rate (2,500); the DEFAULT cap is recomputed for Growth: `S = 1,500,000 + floor(999,800/2,500) × 1,000 = 1,500,000 + 399 × 1,000 = 1,899,000`; overage 200,000 → 200 blocks | 500,000 paise (₹5,000.00) |
| E10 | Growth, 0 events | — | overage 0; no overage invoice is created |
| E11 | Starter, owner spend cap ₹1,000 (100,000 paise) at period start, counter reaches `S = 275,000` and requests are refused; owner raises the cap to ₹2,000 (200,000 paise) | new `S = 250,000 + floor(200,000/4,000) × 1,000 = 250,000 + 50 × 1,000 = 300,000` | ingestion resumes up to 300,000; segments: `A_1 = min(O(275,000) = 25 × 4,000 = 100,000, max(100,000, 0)) = 100,000`; `A_2 = min(O(300,000) = 200,000, max(200,000, 100,000)) = 200,000`; statement 200,000 paise |
| E12 | Starter, owner spend cap ₹1,000 reached at 275,000; owner removes the cap (`null`); 310,000 accepted by period end | `S` unlimited, nothing outstanding → event cap unlimited | `A_1 = 100,000`; `A_2 = O(310,000) = 60 × 4,000 = 240,000`; statement 240,000 paise (₹2,400.00) |
| E13 | Starter, no cap, 260,000 accepted (accrued `O = 10 × 4,000 = 40,000`); owner sets a cap of ₹1,000; events continue | new `S = 250,000 + 25 × 1,000 = 275,000 > 260,000` | ingestion continues to 275,000, then 429; `A_1 = 40,000`; `A_2 = min(O(275,000) = 100,000, max(100,000, 40,000)) = 100,000`; statement 100,000 paise: the cap bounds the whole period's overage, including the part accrued before the change (60,000 paise more after the change, not 100,000) |
| E14 | Starter, no cap, 320,000 accepted (accrued `O = 70 × 4,000 = 280,000`); on the last day the owner sets the cap to ₹0 | `S = 250,000 + floor(0/4,000) × 1,000 = 250,000 < 320,000` | every further event → 429 `spend-cap-reached`; `A_2 = min(280,000, max(0, 280,000)) = 280,000`; statement 280,000 paise (₹2,800.00), not 0 |
| E15 | Starter, default cap; the previous month's overage invoice of 250,000 paise is issued and unpaid. Row 1: before its due date. Row 2: after its due date | row 1: outstanding 250,000 ≤ ceiling 299,800 and nothing overdue → `B` unlimited → event cap `S = 324,000`; row 2: `OverdueInvoiceJob` sets `overdue_applied_at` → `has_overdue_overage_invoice = true` → `B = 250,000` → event cap `min(324,000, 250,000) = 250,000`; the account also moves ACTIVE → PAST_DUE (T6) | row 1: no refusal from the outstanding balance; row 2: the first event above 250,000 → 429 `spend-cap-reached` with `reason: "OUTSTANDING_BALANCE"`, `liftable: true`; events accepted before the block (if the counter was already above 250,000) stay billed; when the invoice is paid, the `invoice.paid` transaction recomputes the cap to 324,000, ingestion resumes and T7 applies |
| E16 | Starter, the month after E18: the 920,000-paise overage invoice is issued, unpaid and not yet due (outstanding 920,000 > ceiling 299,800); default cap | `B = 250,000` → event cap `min(324,000, 250,000) = 250,000` | over-quota ingestion refused from the first event above 250,000 (`OUTSTANDING_BALANCE`, `liftable: true`, the invoice is payable); events up to the included 250,000 are still accepted; paying the invoice (outstanding 0) lifts the block; nothing accepted is dropped. (Two separate unpaid invoices that are both not yet overdue would need payment terms longer than a month; with the default 15 days an earlier invoice is overdue before the next is issued.) |
| E17 | Growth until a scheduled change to Starter on the 15th, owner spend cap ₹1,000 (100,000 paise), 1,560,000 events attempted in the month | billing plan of the period = Growth (included 1,500,000, rate 2,500); `S = 1,500,000 + floor(100,000/2,500) × 1,000 = 1,500,000 + 40 × 1,000 = 1,540,000`; the OWNER cap is kept across the plan change | events above 1,540,000 → 429; statement: `O(1,540,000) = 40 × 2,500 = 100,000` paise; next month the billing plan is Starter: `S = 250,000 + 25 × 1,000 = 275,000` |
| E19 | Growth, default cap 999,800 paise; scheduled downgrade to Starter takes effect on the 15th (T11); 1,850,000 events accepted in the month | the billing plan of the period stays Growth, so the DEFAULT cap stays Growth's 999,800 until period close: `S = 1,500,000 + floor(999,800/2,500) × 1,000 = 1,500,000 + 399 × 1,000 = 1,899,000`; no segment is written at the downgrade | all 1,850,000 accepted; statement `O(1,850,000) = 350 × 2,500 = 875,000` paise (₹8,750.00); from the next period the DEFAULT cap is Starter's 299,800: `S = 250,000 + 74 × 1,000 = 324,000` |
| E20 | Growth trial accepts 1,000,000 events then converts mid-month to Starter; 0 later events, then a separate case with 260,000 later events | `T = 1,000,000`; whole included 250,000; raw counters 1,000,000 and 1,260,000; billable counters 0 and 260,000; overage events 0 and 10,000 | 0 paise and 10 × 4,000 = 40,000 paise (₹400.00); trial events never billed; with default cap raw event limit 1,324,000 |
| E18 | Starter, paying customer (every earlier invoice paid, nothing outstanding); default cap reached at 324,000; the owner raises the cap to ₹10,000 (1,000,000 paise) and 480,000 events are accepted by period end | new `S = 250,000 + floor(1,000,000/4,000) × 1,000 = 250,000 + 250 × 1,000 = 500,000`; `B` unlimited (nothing outstanding); segments: `A_1 = min(O(324,000) = 74 × 4,000 = 296,000, max(299,800, 0)) = 296,000`; `A_2 = min(O(480,000) = 230 × 4,000 = 920,000, max(1,000,000, 296,000)) = 920,000` | statement **920,000 paise (₹9,200.00)**, more than 2 × the fee, billed in full; no outstanding-balance block this month, because previous invoices are paid and the current accrual does not count. Next month, while this invoice is issued and unpaid, the outstanding 920,000 exceeds the ceiling, so over-quota ingestion is refused until it is paid (included events are accepted) |

GST illustration (ILLUSTRATIVE ONLY, for Q-B03; not implemented until decided): if prices were declared GST-inclusive at a rate of 18 %, a 149,900-paise fee would split into a taxable value of round(149,900 × 100 / 118) = 127,034 paise and tax of 22,866 paise (half-up rounding to the paisa). The rate, rounding, place-of-supply rules and invoice format are for the maintainer and a tax advisor.

---

## 8. Configuration summary (Phase B)

| Key | Type | Default | Unit | Env var | Secret | `prod` rule (`ProductionConfigurationGuard`) | Step |
|---|---|---|---|---|---|---|---|
| `hookrelay.billing.metering.enabled` | boolean | `false` | — | `BILLING_METERING_ENABLED` | no | `CFG-BILL-METERING`: set explicitly in `application-prod.yml` (no default) | B.2 |
| `hookrelay.billing.enforcement.enabled` | boolean | `false` | — | `BILLING_ENFORCEMENT_ENABLED` | no | `CFG-BILL-ENFORCEMENT`: requires metering enabled | B.3 |
| `hookrelay.events.ingestion-transaction-timeout` | duration | `10s` (**PROPOSED**) | s | — | no | 1 to 30 s (`EventIngestionService.accept` enforces Spring `@Transactional(timeout)`, `SET LOCAL statement_timeout`, and PostgreSQL 18 `SET LOCAL transaction_timeout`; matches `EventFanoutService`/`RetentionStore`; `backend/src/main/java/com/hookrelay/event/**` currently defines no timeout) | B.2 |
| (no key) usage-period zone | constant | `BillingPeriods.ZONE = ZoneId.of("Asia/Kolkata")` | — | — | no | not configurable (D-B06): the counters' periods depend on it, so a change is a migration with a customer notice | B.2 |
| `hookrelay.billing.alerts.thresholds-percent` | list<int> | `80,100` (PROPOSED) | % | — | no | each 1..100, ascending | B.3 |
| `hookrelay.billing.notifications.email.enabled` | boolean | `false` | — | `BILLING_EMAIL_ENABLED` | no | — | B.4 |
| `spring.mail.host`, `.port`, `.username`, `.properties.mail.smtp.starttls.required` | Boot keys | empty / `587` / empty / `true` | — | `SPRING_MAIL_HOST`, … | no | `CFG-BILL-MAIL`: `starttls.required=true`, host, from address and password present when email is enabled | B.4 |
| `spring.mail.properties.mail.smtp.connectiontimeout` / `.timeout` / `.writetimeout` | Boot keys (Jakarta Mail properties, milliseconds) | `5000` / `10000` / `10000` | ms | — | no | each 1,000 to 30,000 when email is enabled | B.4 |
| `spring.mail.password` | string | empty | — | none (file secret) | **yes** | non-blank when email enabled | B.4 |
| `hookrelay.billing.notifications.from` | email | empty | — | `BILLING_EMAIL_FROM` | no | non-blank when email enabled | B.4 |
| `hookrelay.billing.razorpay.enabled` | boolean | `false` | — | `RAZORPAY_ENABLED` | no | explicit | B.5 |
| `hookrelay.billing.razorpay.mode` | `test`/`live` | `test` | — | `RAZORPAY_MODE` | no | `CFG-BILL-RAZORPAY`: enabled ⇒ key ID, key secret, webhook secret and a plan ID for every active paid INR plan present (and, when `international.enabled=true`, for every active paid plan in another currency, B.9), and the key ID prefix matches the mode (`rzp_test_`/`rzp_live_`; **VERIFY AT IMPLEMENTATION** https://razorpay.com/docs/api/authentication/) | B.5 |
| `hookrelay.billing.razorpay.base-url` | URI | `https://api.razorpay.com` | — | — | no | `https://` | B.5 |
| `hookrelay.billing.razorpay.key-id` | string | empty | — | `RAZORPAY_KEY_ID` | no (public, used by Checkout) | non-blank when enabled | B.5 |
| `hookrelay.billing.razorpay.key-secret` | string | empty | — | none (file secret) | **yes** | non-blank when enabled | B.5 |
| `hookrelay.billing.razorpay.webhook-secret` / `webhook-secret-previous` | string | empty | — | none (file secrets) | **yes** | current non-blank when enabled | B.5 |
| `hookrelay.billing.razorpay.plan-ids.<plan code>` | map | empty | — | — | no | when enabled, every active paid INR plan has an ID; an active plan in another currency needs one only when `international.enabled=true` (B.9) | B.5 |
| `hookrelay.billing.razorpay.connect-timeout` / `response-timeout` | duration | `3s` / `10s` | s | — | no | 1 to 30 s | B.5 |
| `hookrelay.billing.razorpay.webhook-max-age` | duration | `72h` (PROPOSED) | h | — | no | 24 h to 30 d | B.5 |
| `hookrelay.billing.razorpay.subscription-total-count` | int | `120` (PROPOSED: 10 years of monthly cycles) | cycles | — | no | 1 to 1,200 | B.5 |
| `hookrelay.billing.razorpay.checkout-expiry` | duration | `24h` | h | — | no | 15 min to 7 d | B.5 |
| `hookrelay.billing.trial.days` | int | `14` | days | — | no | maintainer decision D-B03; 1 to 60 | B.6 |
| `hookrelay.billing.dunning.grace` | duration | `7d` (PROPOSED) | days | — | no | 1 to 30 d | B.6 |
| `hookrelay.billing.overage-invoice.payment-terms` | duration | `15d` (PROPOSED) | days | — | no | 3 to 60 d; `invoice_due_at = issued + payment-terms`; Razorpay `expire_by = invoice_due_at + dunning.grace + 1 d` | B.7 |
| `hookrelay.billing.overage-invoice.retry-quiet-period` | duration | `30s` (**PROPOSED**) | s | — | no | strictly greater than `razorpay.connect-timeout + razorpay.response-timeout` (default 13 s + 17 s margin; up to 5 min) | B.7 |
| `hookrelay.billing.tax.mode` | enum `NOT_CONFIGURED`, values decided in Q-B03 | `NOT_CONFIGURED` | — | — | no | `CFG-BILL-TAX`: live mode refuses `NOT_CONFIGURED` | B.8 |
| `hookrelay.billing.international.enabled` | boolean | `false` | — | `BILLING_INTERNATIONAL_ENABLED` | no | `CFG-BILL-INTERNATIONAL`: live mode with international enabled requires a `tax.mode` value configured for exports (values decided under Q-B03 and Q-B18); its database part (`InternationalBillingConsistencyCheck`, after Flyway) fails start-up when the key is `false` while any billing account is billed in a currency other than INR (B.9 G) | B.9 |
| `hookrelay.billing.period-close.enabled` | boolean | `true` | — | `BILLING_PERIOD_CLOSE_ENABLED` | no | — | B.7 |
| `hookrelay.retention.usage-daily-age` | duration | `760d` (25 months) | days | — | no | at least 400 d (one year of dashboard history plus a closed period) | B.2 |
| `hookrelay.retention.billing-webhook-age` / `billing-command-age` / `billing-notification-age` / `billing-checkout-age` | duration | `90d` / `90d` / `400d` / `90d` | days | — | no | at least 30 d / 30 d / 90 d / 30 d | B.8 |
| `hookrelay.billing.housekeeping.interval` | duration | `5m` | min | — | no | 1 to 60 min | B.2 |
| `hookrelay.billing.housekeeping.job-lease` | duration | `10m` | min | — | no | at least 2 × `housekeeping.interval` | B.2 |
| `hookrelay.billing.events-loop.interval` | duration | `2s` | s | — | no | 250 ms to 60 s | B.4 |
| `hookrelay.billing.events-loop.items-per-kind` | int | `5` | items | — | no | 1 to 20 (webhooks, commands and emails claimed per tick, each) | B.4 |
| `hookrelay.billing.events-loop.tick-budget` | duration | `30s` | s | — | no | 5 to 60 s; no new item is started after the budget | B.4 |
| `hookrelay.billing.events-loop.lease` | duration | `120s` | s | — | no | at least 2 × `tick-budget` + the longest item (Razorpay connect + response timeout, or SMTP connect + read), and at least 3 × the Razorpay response timeout | B.4 |

Binding: one class, `BillingProperties`, owns the **entire** `hookrelay.billing` tree with `@ConfigurationProperties(prefix = "hookrelay.billing", ignoreUnknownFields = false)` (the codebase pattern, for example `RetentionProperties` and `OutboxProperties`), so an unknown or misspelt key anywhere under the prefix fails start-up (`hookrelay.events.ingestion-transaction-timeout` sits under the existing `hookrelay.events` prefix on `EventIngestionService`, alongside `max-payload-bytes`). Each billing subtree is a nested record (`Metering`, `Enforcement`, `Alerts`, `Notifications`, `Razorpay`, `Trial`, `Dunning`, `OverageInvoice`, `Tax`, `PeriodClose`, `Housekeeping`, `EventsLoop`, `International`); B.2 creates the class with its own records and each later step adds its nested record and keys in the same PR. `BillingProperties.Razorpay` replaces a separate properties class (its `toString` omits the secrets). Tests: `givenUnknownBillingKey_whenStarted_thenStartupFails` (B.2) and `givenFullyConfiguredProdProfile_whenBound_thenAllBillingKeysBind` (each step from B.3 on extends the fixture `application-prod.yml` with its keys, and B.7 validates `overage-invoice.retry-quiet-period > razorpay.connect-timeout + razorpay.response-timeout`). New retention ages extend `RetentionProperties` (one field per age, with the existing minimum checks) and `RetentionTable` (closed enum used as a metric tag) in the step that introduces the rule.

Secrets (Compose file secrets in `HOOKRELAY_SECRETS_DIR`, rendered by `render-secrets.sh`): `hookrelay.billing.razorpay.key-secret`, `hookrelay.billing.razorpay.webhook-secret`, `hookrelay.billing.razorpay.webhook-secret-previous` (optional), `spring.mail.password`. Placeholders in `deploy/.env.prod.example`: `BILLING_METERING_ENABLED`, `BILLING_ENFORCEMENT_ENABLED`, `RAZORPAY_ENABLED`, `RAZORPAY_MODE`, `RAZORPAY_KEY_ID`, `BILLING_EMAIL_ENABLED`, `SPRING_MAIL_HOST`, `BILLING_EMAIL_FROM`, `BILLING_INTERNATIONAL_ENABLED` (B.9).

Scheduler loops: Phase B adds two (`billing-events` and `billing-housekeeping`); `spring.task.scheduling.pool.size` goes from 6 (after A.7) to 8, the start-up loop check and `ConnectionBudgetValidator` count them (8 + fan-out 2 + workers 8 + web floor 4 = 22 ≤ `DB_POOL_MAX_SIZE` 24).

---

## 9. Steps B.1 to B.9

Headings per step as in `docs/AUTH_PLAN.md` Section 9: A Objective · B Preconditions · C Existing implementation · D Files · E Database · F API · G Configuration · H Behaviour · I Security and abuse cases · J Tests · K Documentation and ADR · L Verification and PR evidence · M Acceptance criteria · N Risk, rollback, scope.

---

### Step B.1 — Plan catalogue, billing accounts, plan limits, billing read API

**Effort:** M · **Risk:** MEDIUM · **Independent review:** not required · **ADR:** ADR-033 (first part)

#### A. Objective
Create the versioned plan catalogue with the maintainer-approved numbers, give every organization (existing and future, however created) a FREE billing account, replace the fixed project and endpoint limits with plan limits, and expose read-only billing information to owners and admins.

#### B. Preconditions
R9.3 release decision recorded (D-B04). A.3, A.5 merged. The maintainer has set the Section 7 numbers in the PR (or approved them unchanged).

#### C. Existing implementation (verify on the branch before writing)
`organizations` (V1 + A.3 columns); `project/application/ProjectService` with `hookrelay.console.projects.max-per-organization` (A.5); `endpoint/application/EndpointService.createValidatedEndpoint` locks the project row and refuses with `EndpointCapacityException` (409) at 1,000 endpoints (R5.2/ADR-021 addendum); `billing/package-info.java` only.

#### D. Files
Create: `billing/domain/Currency` (enum `INR`, `USD`, each with `minorDigits() = 2` and its ISO 4217 code as `name()`; a HookRelay type, distinct from `java.util.Currency`, so the admitted set is closed and matches the schema's CHECKs), `billing/domain/Money` (record of `Currency currency` and a non-negative `long minor`; `plus`, `minus` (throws below zero), `times(long)`, `min`, `max`, `minor()`, `of(Currency, long)`; every operation through `Math.*Exact`; `plus`, `minus`, `min` and `max` of two different currencies throw `IllegalArgumentException`), `billing/domain/PlanCode`, `billing/domain/Tier`, `billing/domain/Plan`, `billing/domain/BillingStatus` (enum FREE, TRIALING, ACTIVE, PAST_DUE, CANCELLING), `billing/domain/BillingPeriods` (`ZONE = ZoneId.of("Asia/Kolkata")`, period start and end of an instant), `billing/domain/EventCapCalculator` (Section 7: billing plan of the period, `S`, the outstanding-balance block `B`, `min(S, B)`, hard caps for FREE/TRIALING; returns the cap for the current period and the cap for later periods, and `explain()` naming the binding limit and reason (`USAGE_CAP`, `SPEND_CAP`, `OUTSTANDING_BALANCE`) for 429 bodies), `billing/domain/SpendCapSource` (enum `DEFAULT`, `OWNER`), `billing/repository/PlanRepository`, `billing/repository/BillingAccountRepository`, `billing/application/BillingAccountService` (read view, `recomputeCaps(organizationId)` used by every later step that changes plan, state, spend cap or a statement's invoice status, history append, and `changeBillingCurrency(organizationId, currency, actor)` with the D-B18 rule of H, called only by B.9's operator action), `billing/application/PlanLimitsPolicy` (implements the two policy interfaces below), `billing/api/BillingConsoleController` (`GET …/billing`, `GET …/billing/plans`), DTOs; `project/application/ProjectCapacityPolicy` and `endpoint/application/EndpointCapacityPolicy` (interfaces; defaults keep today's numbers when no billing bean is present); migration `V<next>__billing_plans_and_accounts.sql`.
Change: `ProjectService` (uses `ProjectCapacityPolicy.maxProjects(organizationId)` instead of the A.5 property; the property is removed and `docs/configuration.md` updated; the removal relies on `ConsoleProperties` binding with `ignoreUnknownFields = false`, as all `hookrelay.*` property classes do, and this step adds the test that a stale key fails start-up), `EndpointService` (uses `EndpointCapacityPolicy.maxEndpoints(projectId)`, which returns `min(plan limit, 1,000)`), the exception handler (no new mapping), `docs/openapi.yaml` (two operations; `post /v1/endpoints 409` description adds "or the plan's endpoint limit"), `OpenApiContractTest`, matrix test (`docs/AUTH_PLAN.md` A.3), `docs/architecture.md` (ADR-033).

#### E. Database
```sql
-- Plan catalogue and one billing account per organization (step B.1, ADR-033).
-- Locks taken. CREATE TABLE/INDEX on new tables. The foreign keys to organizations and the trigger
-- creation take SHARE ROW EXCLUSIVE on organizations until commit (blocks organization creation and
-- A.7 deactivation briefly; reads continue). The backfill reads organizations (one row per customer).
-- Populated-table safety: organizations is small. Rollback: forward-only and additive; an older build
-- ignores the tables; the organizations trigger only inserts into billing_accounts, the
-- billing_accounts currency trigger only rejects a mismatched plan, and the billing_plans trigger
-- only rejects an in-place price or currency change.
SET LOCAL lock_timeout = '5s';

CREATE TABLE billing_plans (
    code VARCHAR(32) PRIMARY KEY CHECK (code ~ '^[a-z][a-z0-9-]{1,31}$'),
    display_name VARCHAR(60) NOT NULL,
    tier VARCHAR(16) NOT NULL CHECK (tier IN ('FREE', 'STARTER', 'GROWTH', 'SCALE')),
    -- ISO 4217 currency of every amount of a paid plan (D-B18); NULL for FREE, which has no price.
    -- A USD plan is its own plan code (B.9).
    currency CHAR(3) CHECK (currency IN ('INR', 'USD')),
    -- Amounts are integers in the minor unit of currency (paise for INR, cents for USD).
    monthly_fee_minor BIGINT NOT NULL CHECK (monthly_fee_minor >= 0),
    included_events BIGINT NOT NULL CHECK (included_events > 0),
    overage_block_size INTEGER NOT NULL DEFAULT 1000 CHECK (overage_block_size > 0),
    overage_minor_per_block BIGINT CHECK (overage_minor_per_block IS NULL OR overage_minor_per_block > 0),
    hard_cap BOOLEAN NOT NULL,
    trial_days INTEGER NOT NULL DEFAULT 0 CHECK (trial_days BETWEEN 0 AND 60),
    max_projects INTEGER NOT NULL CHECK (max_projects BETWEEN 1 AND 1000),
    max_endpoints_per_project INTEGER NOT NULL CHECK (max_endpoints_per_project BETWEEN 1 AND 1000),
    -- D-B14 control 1: outstanding-overage ceiling (PROPOSED 2 x monthly fee); NULL = no ceiling
    -- (an overdue invoice still blocks).
    credit_ceiling_minor BIGINT CHECK (credit_ceiling_minor IS NULL OR credit_ceiling_minor >= 0),
    -- D-B14 control 2: spend cap given to an account at activation (PROPOSED 2 x monthly fee);
    -- NULL = no default cap.
    default_spend_cap_minor BIGINT CHECK (default_spend_cap_minor IS NULL OR default_spend_cap_minor >= 0),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_plan_free_shape CHECK (
        (tier = 'FREE') = (monthly_fee_minor = 0 AND hard_cap AND overage_minor_per_block IS NULL
                           AND trial_days = 0 AND credit_ceiling_minor IS NULL
                           AND default_spend_cap_minor IS NULL AND currency IS NULL)),
    CONSTRAINT ck_plan_paid_shape CHECK (
        tier = 'FREE' OR (NOT hard_cap AND overage_minor_per_block IS NOT NULL
                          AND default_spend_cap_minor IS NOT NULL AND currency IS NOT NULL)),
    -- Target of the composite foreign key (plan_code, currency) of billing_checkouts (B.5), so that a
    -- checkout's currency always equals its plan's.
    CONSTRAINT uq_billing_plans_code_currency UNIQUE (code, currency)
);
CREATE UNIQUE INDEX uq_billing_plans_one_active_free ON billing_plans (tier)
    WHERE tier = 'FREE' AND active;

-- Values approved by the maintainer in this step's PR (docs/BILLING_PLAN.md Section 7).
-- Launch catalogue: INR only (D-B18); USD plans are seeded by B.9.
INSERT INTO billing_plans (code, display_name, tier, currency, monthly_fee_minor, included_events,
                           overage_block_size, overage_minor_per_block, hard_cap, trial_days,
                           max_projects, max_endpoints_per_project, credit_ceiling_minor,
                           default_spend_cap_minor, active, sort_order)
VALUES ('free-v1', 'Free', 'FREE', NULL, 0, 10000, 1000, NULL, TRUE, 0, 2, 5, NULL, NULL, TRUE, 10),
       ('starter-v1', 'Starter', 'STARTER', 'INR', 149900, 250000, 1000, 4000, FALSE, 14, 5, 25, 299800, 299800, TRUE, 20),
       ('growth-v1', 'Growth', 'GROWTH', 'INR', 499900, 1500000, 1000, 2500, FALSE, 14, 20, 100, 999800, 999800, TRUE, 30),
       ('scale-v1', 'Scale', 'SCALE', 'INR', 1499900, 6000000, 1000, 1500, FALSE, 14, 50, 250, 2999800, 2999800, TRUE, 40);

-- Plans are immutable catalogue rows (Q-B06, ADR-033): a new price or currency is a new plan code.
-- The price and currency columns cannot change in place, so an UPDATE of a plan's currency can never
-- bypass trg_billing_accounts_currency below. display_name, trial_days, the project and endpoint
-- limits, active and sort_order stay changeable by a reviewed migration.
CREATE FUNCTION hookrelay_billing_plan_immutable() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.code, NEW.tier, NEW.currency, NEW.monthly_fee_minor, NEW.included_events, NEW.overage_block_size,
        NEW.overage_minor_per_block, NEW.hard_cap, NEW.credit_ceiling_minor, NEW.default_spend_cap_minor)
       IS DISTINCT FROM
       (OLD.code, OLD.tier, OLD.currency, OLD.monthly_fee_minor, OLD.included_events, OLD.overage_block_size,
        OLD.overage_minor_per_block, OLD.hard_cap, OLD.credit_ceiling_minor, OLD.default_spend_cap_minor) THEN
        RAISE EXCEPTION 'prices and currency of billing plan % are immutable; create a new plan code', OLD.code
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER trg_billing_plans_immutable BEFORE UPDATE ON billing_plans
    FOR EACH ROW EXECUTE FUNCTION hookrelay_billing_plan_immutable();

CREATE TABLE billing_accounts (
    organization_id UUID PRIMARY KEY REFERENCES organizations(id),
    status VARCHAR(16) NOT NULL
        CHECK (status IN ('FREE', 'TRIALING', 'ACTIVE', 'PAST_DUE', 'CANCELLING')),
    plan_code VARCHAR(32) NOT NULL REFERENCES billing_plans(code),
    -- Event cap for the period starting event_cap_period_start (NULL = unlimited); any other period
    -- uses event_cap_later_periods (the cap when only the current plan is held). Both recomputed by
    -- BillingAccountService.recomputeCaps (Section 7).
    event_cap BIGINT CHECK (event_cap IS NULL OR event_cap > 0),
    event_cap_period_start DATE CHECK (event_cap_period_start IS NULL OR extract(day FROM event_cap_period_start) = 1),
    event_cap_later_periods BIGINT CHECK (event_cap_later_periods IS NULL OR event_cap_later_periods > 0),
    trial_plan_code VARCHAR(32) REFERENCES billing_plans(code),
    trial_started_at TIMESTAMPTZ,
    trial_ends_at TIMESTAMPTZ,
    trial_consumed BOOLEAN NOT NULL DEFAULT FALSE,
    spend_cap_minor BIGINT CHECK (spend_cap_minor IS NULL OR spend_cap_minor >= 0),
    -- DEFAULT: the plan's default cap applied at activation (D-B14); OWNER: set, raised or removed by an
    -- owner (an OWNER row with a NULL cap is an explicit "no cap"); NULL: no paid plan yet, or FREE.
    spend_cap_source VARCHAR(8) CHECK (spend_cap_source IS NULL OR spend_cap_source IN ('DEFAULT', 'OWNER')),
    -- Monotonic owner mutation revision; checkout captures it to give later owner changes precedence.
    spend_cap_revision BIGINT NOT NULL DEFAULT 0 CHECK (spend_cap_revision >= 0),
    -- Outstanding-balance block inputs (D-B14 control 1), maintained by recomputeCaps from statements.
    outstanding_overage_minor BIGINT NOT NULL DEFAULT 0 CHECK (outstanding_overage_minor >= 0),
    has_overdue_overage_invoice BOOLEAN NOT NULL DEFAULT FALSE,
    razorpay_customer_id VARCHAR(64),
    razorpay_subscription_id VARCHAR(64),
    razorpay_subscription_status VARCHAR(16),
    -- Subscription authorised during a trial and not yet active (T2, B.5/B.6); created here so that no
    -- later migration alters this table, which ingestion reads from B.3 on.
    pending_subscription_id VARCHAR(64),
    pending_subscription_status VARCHAR(16),
    pending_subscription_start_at TIMESTAMPTZ,
    payment_method VARCHAR(16) CHECK (payment_method IS NULL OR payment_method IN ('card', 'upi', 'emandate', 'nach')),
    current_cycle_end TIMESTAMPTZ,
    cancel_at TIMESTAMPTZ,
    past_due_since TIMESTAMPTZ,
    scheduled_plan_code VARCHAR(32) REFERENCES billing_plans(code),
    scheduled_change_at TIMESTAMPTZ,
    -- Billing contact, written by the checkout transaction (B.5 H.4); used for B.4 recipients and the
    -- F.8 prefill.
    billing_name VARCHAR(50) CHECK (billing_name IS NULL OR char_length(billing_name) >= 3),
    billing_email VARCHAR(64),
    -- D-B18: the one currency of every paid plan held, trialled or scheduled (trigger below), of the
    -- spend cap, credit ceiling and outstanding balance, and of statements and payments. Changed only by
    -- BillingAccountService.changeBillingCurrency (B.1 H); USD only after the operator enablement of B.9.
    billing_currency CHAR(3) NOT NULL DEFAULT 'INR' CHECK (billing_currency IN ('INR', 'USD')),
    -- Set by the audited operator action of B.9 after checking the business's tax registration and
    -- country, which B.9 stores in its own table billing_tax_registrations (not here: the launch is
    -- INR-only and a registration number can be personal data); created here so that no later
    -- migration alters this table.
    international_billing_enabled_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_billing_accounts_subscription UNIQUE (razorpay_subscription_id),
    CONSTRAINT uq_billing_accounts_pending_subscription UNIQUE (pending_subscription_id),
    CONSTRAINT ck_billing_pending_fields CHECK ((pending_subscription_id IS NULL) =
        (pending_subscription_status IS NULL)),
    CONSTRAINT ck_billing_spend_cap_source CHECK ((spend_cap_source IS NOT NULL OR spend_cap_minor IS NULL)
        AND (spend_cap_source IS DISTINCT FROM 'DEFAULT' OR spend_cap_minor IS NOT NULL)),
    CONSTRAINT ck_billing_trial_fields CHECK (status <> 'TRIALING'
        OR (trial_plan_code IS NOT NULL AND trial_started_at IS NOT NULL
            AND trial_ends_at > trial_started_at AND trial_consumed)),
    CONSTRAINT ck_billing_paid_subscription CHECK (status NOT IN ('ACTIVE', 'PAST_DUE', 'CANCELLING')
        OR razorpay_subscription_id IS NOT NULL),
    CONSTRAINT ck_billing_past_due CHECK ((status = 'PAST_DUE') = (past_due_since IS NOT NULL)),
    CONSTRAINT ck_billing_cancelling CHECK ((status = 'CANCELLING') = (cancel_at IS NOT NULL)),
    CONSTRAINT ck_billing_scheduled_change CHECK ((scheduled_plan_code IS NULL) = (scheduled_change_at IS NULL)),
    -- D-B19: an account is billed in USD only after the operator enablement of B.9.
    CONSTRAINT ck_billing_currency_international CHECK (billing_currency = 'INR'
        OR international_billing_enabled_at IS NOT NULL)
);
CREATE INDEX idx_billing_accounts_status ON billing_accounts (status) WHERE status <> 'FREE';

-- D-B18: a paid plan the account holds, schedules or (while TRIALING) trials is priced in the account's
-- billing currency. FREE plans have no currency and are exempt. A CHECK cannot read billing_plans, so a
-- trigger enforces it; the services check first and answer 409 (B.5 H.4, B.6 H.1, B.6 H.5, B.9).
CREATE FUNCTION hookrelay_check_billing_account_currency() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    mismatched_plan VARCHAR(32);
BEGIN
    SELECT p.code INTO mismatched_plan
    FROM billing_plans p
    WHERE p.tier <> 'FREE'
      AND p.currency IS DISTINCT FROM NEW.billing_currency
      AND (p.code = NEW.plan_code
           OR p.code = NEW.scheduled_plan_code
           OR (NEW.status = 'TRIALING' AND p.code = NEW.trial_plan_code))
    LIMIT 1;
    IF mismatched_plan IS NOT NULL THEN
        RAISE EXCEPTION 'plan % is not priced in the billing currency %', mismatched_plan, NEW.billing_currency
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER trg_billing_accounts_currency
    BEFORE INSERT OR UPDATE OF status, plan_code, trial_plan_code, scheduled_plan_code, billing_currency
    ON billing_accounts FOR EACH ROW EXECUTE FUNCTION hookrelay_check_billing_account_currency();

CREATE TABLE billing_account_history (
    organization_id UUID NOT NULL REFERENCES organizations(id),
    valid_from TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL,
    plan_code VARCHAR(32) NOT NULL REFERENCES billing_plans(code),
    event_cap BIGINT,
    spend_cap_minor BIGINT,
    spend_cap_source VARCHAR(8) CHECK (spend_cap_source IS NULL OR spend_cap_source IN ('DEFAULT', 'OWNER')),
    -- Counter value when the spend cap changed (cap segments of B.7 H.1); set on SPEND_CAP_CHANGED rows.
    accepted_events_at_change BIGINT CHECK (accepted_events_at_change IS NULL OR accepted_events_at_change >= 0),
    -- Set once on the paid activation transition for a converting period (D-B15).
    trial_conversion_period_start DATE CHECK (trial_conversion_period_start IS NULL OR extract(day FROM trial_conversion_period_start) = 1),
    trial_conversion_baseline_events BIGINT CHECK (trial_conversion_baseline_events IS NULL OR trial_conversion_baseline_events >= 0),
    CONSTRAINT ck_history_trial_baseline CHECK ((trial_conversion_period_start IS NULL) = (trial_conversion_baseline_events IS NULL)),
    change_reason VARCHAR(48) NOT NULL CHECK (change_reason ~ '^[A-Z][A-Z_]{2,47}$'),
    PRIMARY KEY (organization_id, valid_from),
    CONSTRAINT ck_history_cap_segment CHECK (change_reason <> 'SPEND_CAP_CHANGED'
        OR accepted_events_at_change IS NOT NULL)
);
CREATE UNIQUE INDEX uq_history_trial_conversion_period
    ON billing_account_history (organization_id, trial_conversion_period_start)
    WHERE trial_conversion_period_start IS NOT NULL;

-- Every organization, including ones an operator inserts by SQL, gets a FREE account.
CREATE FUNCTION hookrelay_create_free_billing_account() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    free_plan billing_plans%ROWTYPE;
BEGIN
    SELECT * INTO STRICT free_plan FROM billing_plans WHERE tier = 'FREE' AND active;
    INSERT INTO billing_accounts (organization_id, status, plan_code, event_cap, event_cap_later_periods)
    VALUES (NEW.id, 'FREE', free_plan.code, free_plan.included_events, free_plan.included_events);
    INSERT INTO billing_account_history (organization_id, valid_from, status, plan_code, event_cap, change_reason)
    VALUES (NEW.id, clock_timestamp(), 'FREE', free_plan.code, free_plan.included_events, 'ORGANIZATION_CREATED');
    RETURN NULL;
END
$$;
CREATE TRIGGER trg_organizations_billing_account
    AFTER INSERT ON organizations FOR EACH ROW EXECUTE FUNCTION hookrelay_create_free_billing_account();

INSERT INTO billing_accounts (organization_id, status, plan_code, event_cap, event_cap_later_periods)
SELECT o.id, 'FREE', p.code, p.included_events, p.included_events
FROM organizations o CROSS JOIN billing_plans p WHERE p.tier = 'FREE' AND p.active;
INSERT INTO billing_account_history (organization_id, valid_from, status, plan_code, event_cap, change_reason)
SELECT o.id, now(), 'FREE', p.code, p.included_events, 'BACKFILL'
FROM organizations o CROSS JOIN billing_plans p WHERE p.tier = 'FREE' AND p.active;
```
History rows are appended by `BillingAccountService.appendHistory` with `valid_from = clock_timestamp()` in every transaction that changes `status`, `plan_code`, `event_cap` or `spend_cap_minor`. Every later step that changes plan, state, spend cap or an organization's unpaid overage statements calls `recomputeCaps` in the same transaction, under the lock order of Section 5.6.

#### F. API
| Operation | Permission | Success | Errors |
|---|---|---|---|
| `GET /v1/console/organizations/{organizationId}/billing` | BILLING_READ | 200 `BillingAccount {status, plan Plan, billingCurrency "INR"\|"USD" (the currency of every amount of this object and of its paid plans, D-B18), trial {planCode, startedAt, endsAt}\|null, trialAvailable boolean, spendCapMinor integer\|null, spendCapSource "DEFAULT"\|"OWNER"\|null (null while no paid plan has been held, and on FREE once the period close that follows a move to FREE has cleared the cap; until then source stays non-null: set cap with DEFAULT/OWNER, or null amount with OWNER for explicit removal, Section 5.6 spend-cap rule), eventCap integer\|null (the cap of the current period), creditCeilingMinor integer\|null (the current plan's outstanding-overage ceiling), outstandingOverageMinor integer (issued, unpaid overage invoices of closed periods; the current period's accrual is not included), hasOverdueOverageInvoice boolean, hasFailedOverageReissue boolean (false until B.7, true when an outstanding statement has a current failed reissue), subscription {status, paymentMethod, currentCycleEnd, cancelAt}\|null, pendingSubscription {status string (Razorpay status, normally "authenticated"), startAt date-time\|null}\|null, scheduledChange {planCode, at}\|null, pastDueSince\|null, billingContact {name, email}\|null}` (B.2 adds `currentPeriod`, B.4 adds `unreadNotifications`). B.1 returns `pendingSubscription: null` until B.5 writes the columns; F.8 polls it after checkout. | 401, 403, 404 |
| `GET /v1/console/organizations/{organizationId}/billing/plans` | BILLING_READ | 200 `{"plans": [Plan]}` active plans by `sortOrder` whose `currency` is null (FREE) or equals the account's `billingCurrency` (until B.9 every paid plan is INR); `Plan {code, displayName, tier, currency "INR"\|"USD"\|null (null for the FREE plan, which has no price), monthlyFeeMinor integer, includedEvents integer, overageBlockSize integer, overageMinorPerBlock integer\|null, creditCeilingMinor integer\|null, defaultSpendCapMinor integer\|null, hardCap boolean, trialDays integer, maxProjects integer, maxEndpointsPerProject integer}` | 401, 403, 404 |

Amounts are JSON integers in the currency's minor unit (documented: "integer in the currency's minor unit (paise for INR, cents for USD), never fractional"), and every object that carries amounts names their currency (`Plan.currency`, `BillingAccount.billingCurrency`; later `Checkout.currency` and `Statement.currency`). The console billing API is not implemented yet (B.1 is unmerged), so the `…Minor` field names and the currency fields are not a breaking change. `Cache-Control: no-store`.

#### G. Configuration
None new. The A.5 property `hookrelay.console.projects.max-per-organization` is removed; a stale key fails start-up because `ConsoleProperties` binds with `ignoreUnknownFields = false` (test `givenRemovedProjectLimitKey_whenStarted_thenStartupFails`).

#### H. Behaviour
`EventCapCalculator` implements Section 7's formulas; `recomputeCaps` reads the plans held this period from `billing_account_history`, the spend cap, the current plan's `credit_ceiling_minor`, and the organization's statements (from B.7 on; none before), writes `outstanding_overage_minor` (sum over closed-period statements in `INVOICED`, `UNPAID`, or `PENDING_INVOICE` with `reissue_count > 0`) and `has_overdue_overage_invoice` (any of them `UNPAID` or with `overdue_applied_at` set, including during and after reissue until paid), and then `event_cap` and `event_cap_period_start` (the current IST period) and `event_cap_later_periods` (the cap with only the current plan held). `PlanLimitsPolicy.maxProjects(organizationId)` = the current plan's `max_projects`; `maxEndpoints(projectId)` = `min(plan.max_endpoints_per_project, 1000)`. Over-limit existing rows stay; only creation is refused (409, existing problem types). The machine API's `POST /v1/endpoints` therefore also follows the plan limit (documented contract change: the 409 can now come earlier than 1,000). For the current period, look up the unique trial-conversion baseline and compute the raw paid cap using the offset in Section 7; later periods never use the offset. Every amount `recomputeCaps` reads (plan rates, spend cap, credit ceiling, outstanding statements) is in the account's `billing_currency`; a value in another currency is an invariant violation (`IllegalStateException`, `Money` refuses to combine it), never converted.

**Billing-currency change (D-B18).** `BillingAccountService.changeBillingCurrency` runs in one transaction with the lock order of Section 5.6: the organization row `FOR NO KEY UPDATE`, then the billing account `FOR NO KEY UPDATE`, then it reads the dependent billing rows (history, statements, checkouts, commands, subscription snapshots). It changes `billing_currency` only when, under the account lock, every condition holds:

1. the status is FREE;
2. `spend_cap_source` is null (no closing-period cap in the old currency is left, B.7 H.2);
3. no history row shows a billable interval (ACTIVE, PAST_DUE or CANCELLING) overlapping the current IST period, so no period's statement can mix currencies;
4. (from B.7) no statement is in PENDING_INVOICE, INVOICED or UNPAID, and the previous IST period is closed for the account (its statement exists, or the account was created in the current period), so period close never writes a statement in a currency other than the one in force during that period;
5. (from B.5) no checkout is open (`CREATING`, `READY`, `CLIENT_VERIFIED`), so no new subscription in the old currency can be authorised;
6. (from B.5) no `AUTHENTICATED` checkout's subscription is still pending or live: its `razorpay_subscription_id` is not the account's `pending_subscription_id`, and its row in `razorpay_subscription_snapshots` exists with `status` `cancelled`, `completed` or `expired`. `AUTHENTICATED` is the terminal status of every successful checkout and B.8 never purges it, so only the subscription's own state decides; a USD account that has paid, or a former INR customer, can therefore change currency once that subscription has ended;
7. (from B.5) no `CANCEL_SUBSCRIPTION_AT_CYCLE_END` or `CANCEL_SUBSCRIPTION_NOW` command of the organization is `PENDING`, `IN_FLIGHT` or `FAILED` (T8 and T13 move the account to FREE at once and only enqueue the cancellation), and the account's last subscription (`razorpay_subscription_id`, when not null) has a snapshot row whose `status` is `cancelled`, `completed` or `expired`: a succeeded cancel command is not enough, the terminal status must come from a fetched snapshot (webhook or the daily reconciliation, B.7 H.5 (1), which keeps fetching the subscription of a FREE account with an `AUTHENTICATED` checkout). The snapshot applier writes `razorpay_subscription_snapshots.status` on every applied snapshot, also when no state changes. Until then a real `subscription.charged` in the old currency could still arrive, so the rule waits rather than producing a `CURRENCY_MISMATCH`.

Every writer that could make a condition fail before commit (a checkout insert or authentication, a cancel command enqueued by a transition, a snapshot application, period close) holds the same account lock; the remaining concurrent changes (a command finishing, a checkout expiring) only move rows towards a terminal state, so the decision taken under the lock stays valid until commit. Otherwise it refuses with 409 `billing-state-conflict`, names the failing condition in the operator output and changes nothing; the operator retries after the subscription has ended or the period has closed. A change to USD also requires `international_billing_enabled_at` (CHECK `ck_billing_currency_international`); B.9's operator action sets both in one transaction. The change is audited (ADR-031). No console route changes the currency.

#### I. Security and abuse cases
Billing reads require owner or admin; another organization → 404; plan catalogue rows cannot be changed through any API; account rows are created by the database for every organization; no console route changes `billing_currency` or `international_billing_enabled_at` (only B.9's audited operator action); a paid plan in another currency can never be attached to an account (trigger), and amounts of two currencies can never be combined (`Money`).

#### J. Tests
Unit: `MoneyTest` — `givenNegativeAmount_whenCreated_thenRejected`, `givenSubtractionBelowZero_whenComputed_thenRejected`, `givenOverflowingProduct_whenMultiplied_thenArithmeticExceptionNotWraparound`, `givenDifferentCurrencies_whenAdded_thenRejected` (also for `minus`, `min` and `max`); `CurrencyTest` — `givenEachCurrency_whenMinorDigitsRead_thenTwo`; `EventCapCalculatorTest` — `@ParameterizedTest @CsvSource` of Section 7 rows E1, E5, E6, E7, E11 to E17 and trial/free: `givenPlanSpendCapAndOutstandingBalance_whenCapComputed_thenMatchesWorkedExample` (E1, E2, E5 to E7, E9, E11 to E18); `givenPlanChangedMidPeriod_whenCapComputed_thenLargestIncludedPlanAppliesUntilPeriodEnd` (E17); `givenNullCreditCeilingAndNoOverdueInvoice_whenCapComputed_thenOnlySpendCapApplies`; `givenOverdueInvoiceBelowCeiling_whenCapComputed_thenIncludedOnly` (E15 row 2); `givenCurrentPeriodAccrualAboveCeiling_whenNothingOutstanding_thenNotBlocked` (E18). Integration: `givenDefaultSourceWithoutCap_whenUpdated_thenCheckViolation`. Integration (`billing/repository/BillingAccountRepositoryIntegrationTest`): *red first* `givenOrganizationInsertedBySql_whenCommitted_thenFreeBillingAccountAndHistoryExist`; `givenExistingOrganizations_whenMigrated_thenEachHasFreeAccount`; `givenSecondActiveFreePlan_whenInserted_thenUniqueViolation`; `givenTrialingWithoutTrialFields_whenUpdated_thenCheckViolation`; `givenFreePlanWithCurrency_whenInserted_thenCheckViolation`; `givenPaidPlanWithoutCurrency_whenInserted_thenCheckViolation`; *red first* `givenUsdPaidPlan_whenAssignedToInrAccount_thenTriggerRejects` (for `plan_code`, `scheduled_plan_code` and a TRIALING `trial_plan_code`, inserting a USD plan row in the test only); `givenFreePlan_whenAssignedToUsdAccount_thenAccepted`; *red first* `givenPlanPriceOrCurrencyUpdatedInSql_whenCommitted_thenRejected` (`@ParameterizedTest` over `currency`, `monthly_fee_minor`, `included_events`, `overage_block_size`, `overage_minor_per_block`, `credit_ceiling_minor`, `default_spend_cap_minor`); `givenPlanActiveOrDisplayNameUpdated_whenCommitted_thenAccepted`; `givenUsdBillingCurrencyWithoutInternationalEnablement_whenUpdated_thenCheckViolation`. Service (`billing/application/BillingAccountServiceIntegrationTest`): *red first* `givenFreeAccountWithNothingOutstanding_whenBillingCurrencyChanged_thenChangedUnderAccountLockAndAudited`; `givenPaidAccount_whenBillingCurrencyChanged_then409AndUnchanged`; `givenFreeAccountWithClosingPeriodCap_whenBillingCurrencyChanged_then409`; `givenPaidIntervalEarlierInPeriod_whenBillingCurrencyChanged_then409`; `givenUsdWithoutInternationalEnablement_whenBillingCurrencyChanged_thenRejected`. The steps that create the other tables of the rule extend this class with its remaining conditions, each test landing with its table: B.5 adds `givenOpenCheckout_whenBillingCurrencyChanged_then409` (`@ParameterizedTest @EnumSource` over `CREATING`, `READY`, `CLIENT_VERIFIED`), *red first* `givenAuthenticatedCheckoutOfEndedSubscription_whenBillingCurrencyChanged_thenChanged` (condition 6: a USD account that has paid is moved back to INR, and a former INR customer is moved to USD), `givenAuthenticatedCheckoutOfPendingOrLiveSubscription_whenBillingCurrencyChanged_then409` (pending subscription ID, no snapshot row, snapshot `authenticated`, `active`, `pending` or `halted`), *red first* `givenCancelSubscriptionCommandNotSucceeded_whenBillingCurrencyChanged_then409` (condition 7, `@ParameterizedTest @EnumSource` over `PENDING`, `IN_FLIGHT`, `FAILED`, for both cancel kinds, after T8 and after T13), *red first* `givenCancelSucceededButSnapshotNotTerminal_whenBillingCurrencyChanged_then409`, `givenLastSubscriptionSnapshotCancelled_whenBillingCurrencyChanged_thenChanged`, `givenCheckoutStartAndCurrencyChangeConcurrently_whenRun_thenSerializedOnAccountLockAndNoMixedCurrency` (`Races`); B.7 adds `givenStatementOutstanding_whenBillingCurrencyChanged_then409` (`@EnumSource` over `PENDING_INVOICE`, `INVOICED`, `UNPAID`) and `givenPreviousPeriodNotClosed_whenBillingCurrencyChanged_then409`. HTTP (`billing/api/BillingConsoleHttpIntegrationTest`): `givenAdmin_whenGetBilling_then200FreePlan` (asserts `billingCurrency: "INR"` and `plan.currency: null`), `givenInrAccountAndUsdPlanRow_whenGetPlans_thenOnlyFreeAndInrPlansListed`, `givenDeveloper_whenGetBilling_then403`, `givenOtherOrganization_whenGetBilling_then404`, `givenFreePlanTwoProjects_whenThirdCreated_then409ProjectLimit`, `givenFreePlanFiveEndpoints_whenSixthCreatedThroughMachineApi_then409`. Matrix test extended.

#### K. Documentation and ADR
`docs/billing.md` (new, customer- and operator-facing: plans, limits, what counts as an accepted event, period, 429 semantics — completed in B.3 and B.8). Append ADR-033 part one:

> **ADR-033: Billing model — accepted-event metering, calendar-month periods, plan catalogue, caps that never drop accepted work**
>
> *Context.* HookRelay charges through Razorpay (decisions D-B01 and D-B17): in INR at launch, and in USD for operator-enabled foreign businesses from B.9 (D-B18, D-B19), for tiers with included usage plus overage, a free tier with a hard cap and optional spend caps on paid tiers; accepted events must never be dropped (D-B02).
>
> *Decision.* The metering unit is the accepted event: a new `events` row committed by `POST /v1/events` (PROPOSED, D-B05). Usage periods are calendar months in `Asia/Kolkata` computed by PostgreSQL from the ingestion transaction's clock (D-B06). Plans are immutable catalogue rows (a new price is a new plan code) with a monthly fee, included events, an overage rate per 1,000 events, a default spend cap and an outstanding-overage credit ceiling (D-B14, each PROPOSED 2 × the fee), project and endpoint limits and trial days; each paid plan is priced in one currency (INR at launch; USD for foreign businesses from B.9), and money is an integer in the currency's minor unit (paise, cents) held in `long` with exact arithmetic, never combined across currencies. Each billing account has one billing currency (default INR) that every paid plan it holds and all its amounts share; it changes only under the billing-currency change rule (`docs/BILLING_PLAN.md` B.1 H). Every organization has exactly one billing account, created by a database trigger, with denormalised event caps (one for the current period, one for later periods) recomputed whenever plan, state, spend cap or a statement's invoice status changes, and an append-only history. Enforcement and statements use the same billing plan of the period (the largest included allowance held). Caps are enforced inside the ingestion transaction by a conditional counter increment (B.3): when the counter is at the cap, the transaction rolls back and the request gets 429 with a typed problem (`Retry-After` until the next period for period-bound caps `USAGE_CAP` and `SPEND_CAP`, omitted for `OUTSTANDING_BALANCE` which persists until payment); events committed before the cap are delivered normally. Billing never touches fan-out, delivery or replay. Trial usage is never billed; the converting period uses the baseline and whole allowance of D-B15.
>
> *Consequences.* One extra row update per accepted event, serialised per organization (B.2 measures it). Delivery cost scales with fan-out, which plan limits on endpoints bound. Changing the period time zone or the metering unit later is a migration with a customer notice, not a setting.

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.billing.*' --tests 'com.hookrelay.project.*' --tests 'com.hookrelay.endpoint.*'`; `clean check bootJar`; compose smoke. Evidence: red run; the approved price table in the PR description.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. Every organization has exactly one billing account after the migration and after any SQL insert into `organizations`.
3. Seeded plan values equal the maintainer-approved table; every paid plan has a currency (INR at launch) and the FREE plan none.
4. A paid plan whose currency differs from the account's billing currency cannot be held, trialled or scheduled (trigger test), and the billing currency changes only under the D-B18 rule (service tests).
5. Plan limits apply to console and machine endpoint creation; existing over-limit rows untouched.
6. A plan's prices and currency cannot be changed in place (trigger test).
7. ADR-033 (part one) appended; `clean check bootJar` green.

#### N. Risk, rollback, scope
Risk MEDIUM (contract change of the endpoint 409 threshold). Rollback: revert code; tables stay (the trigger keeps creating FREE accounts, harmless). Not here: metering (B.2), caps (B.3).

---

### Step B.2 — Usage metering in the ingestion transaction, daily rollups, reconciliation, usage API

**Effort:** M · **Risk:** HIGH · **Independent review:** required (ingestion hot path) · **ADR:** ADR-033 amendment

#### A. Objective
Count every accepted event exactly once per organization and period in the same transaction that accepts it, provide per-project daily usage for the dashboard, detect drift between the counter and the events table, and measure the cost on the ingestion path.

#### B. Preconditions
B.1 merged.

#### C. Existing implementation (verify on the branch before writing)
`event/application/EventIngestionService.accept` (`@Transactional`; `INSERT_EVENT_SQL … ON CONFLICT (project_id, idempotency_key) … DO NOTHING`; an empty result means an idempotent repeat answered by `replayOf`; a new row continues to `requireDeliverableBody` (re-encodes the stored payload and can throw 413 after the insert) and then the outbox insert); `ProjectIdentity.organizationId()`; `events.created_at DEFAULT now()`; `idx_events_project_created`; the B3 HTTP-ingest procedure of `docs/capacity/README.md` (`scripts/bench/ingest_load.py` against a disposable Compose stack; one API key per run through `--key`/`--key-env`; `scripts/bench/compose.bench.yml` already raises `PROJECT_REQUESTS_PER_WINDOW`); `RetentionJob`, `RetentionProperties` and the closed enum `RetentionTable`; scheduler pool (6 after A.7).

#### D. Files
Create: `event/application/AcceptedEventMeter` (interface in the `event` package: `void recordAcceptedEvent(UUID organizationId)`) and `event/application/NoOpAcceptedEventMeter` (the default bean, `@ConditionalOnMissingBean`, also used when `hookrelay.billing.metering.enabled=false`), `billing/application/CountingUsageMeter` (implements `AcceptedEventMeter`; B.2: unconditional increment; B.3 adds the cap), `billing/repository/UsageCounterRepository`, `billing/repository/UsageRollupRepository`, `billing/application/UsageRollupJob`, `billing/application/UsageReconciliationJob`, `billing/application/BillingHousekeepingLoop` (`@Scheduled(fixedDelayString = "${hookrelay.billing.housekeeping.interval:5m}")`, runs the jobs in sequence, each bounded and in its own short transactions), `billing/api/UsageConsoleController`, DTOs, `billing/BillingProperties` (`@ConfigurationProperties(prefix = "hookrelay.billing", ignoreUnknownFields = false)`: `metering.enabled`, `housekeeping.interval`, `housekeeping.job-lease`), `billing/application/BillingJobLease` (per-job lease on `billing_job_runs`; on first use for a job name it inserts the row with `INSERT INTO billing_job_runs (job) VALUES (?) ON CONFLICT DO NOTHING`, so jobs added by later steps need no seed migration); migration `V<next>__usage_counters.sql`.
Change: `EventIngestionService` (constructor receives `AcceptedEventMeter` and `hookrelay.events.ingestion-transaction-timeout` = `10 s` **PROPOSED**; enforces `@Transactional(timeout = …)`, `SET LOCAL statement_timeout = …`, and PostgreSQL 18 `SET LOCAL transaction_timeout = …` on `accept` — `backend/src/main/java/com/hookrelay/event/**` currently defines no timeout — so PostgreSQL aborts the entire transaction even on Java-side pauses after the final statement; and for a new row, **after `requireDeliverableBody` and after the outbox INSERT, as the last statement before commit**, calls `acceptedEventMeter.recordAcceptedEvent(projectIdentity.organizationId())`; the organization ID is passed from the controller with the project ID; nothing changes for repeats), `EventController` (passes `TenantContext.require().organizationId()`), `application.yml` (`hookrelay.billing` block, `hookrelay.events.ingestion-transaction-timeout: 10s`; scheduler pool 7 with the loop list), the pool and connection-budget checks, `RetentionProperties` (new field `usageDailyAge`, key `hookrelay.retention.usage-daily-age`, default 760 d, minimum 400 d), `RetentionTable` (new constant `USAGE_DAILY_PROJECT("usage_daily_project")`), `RetentionStore` (rule: `usage_daily_project` rows whose `day` is older than `usage-daily-age`), `scripts/bench/ingest_load.py` (new `--keys-file PATH` option: one API key per line, requests spread round-robin over the keys, keys never printed; `scripts/test_bench_ingest_load.py` gains `test_keys_file_round_robin_and_keys_not_logged`), `docs/openapi.yaml` (usage operation), `docs/observability.md`, `docs/capacity/README.md` (new B3 metering rows).

#### E. Database
```sql
-- Usage counters and daily rollups (step B.2, ADR-033 amendment).
-- Locks taken: CREATE TABLE on new tables; their foreign keys take SHARE ROW EXCLUSIVE on
-- billing_accounts, projects and organizations until commit (blocks writes to those tables, i.e.
-- billing changes, A.5 project creation and organization creation, for the migration's duration;
-- reads, including ingestion, continue). Rollback: additive.
SET LOCAL lock_timeout = '5s';

CREATE TABLE usage_period_counters (
    organization_id UUID NOT NULL REFERENCES billing_accounts(organization_id),
    period_start DATE NOT NULL CHECK (extract(day FROM period_start) = 1),
    accepted_events BIGINT NOT NULL CHECK (accepted_events >= 0),
    closed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id, period_start)
);
CREATE INDEX idx_usage_counters_period_updated ON usage_period_counters (period_start, updated_at);

CREATE TABLE usage_daily_project (
    project_id UUID NOT NULL REFERENCES projects(id),
    day DATE NOT NULL,
    organization_id UUID NOT NULL REFERENCES organizations(id),
    accepted_events BIGINT NOT NULL CHECK (accepted_events >= 0),
    computed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    frozen BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (project_id, day)
);
CREATE INDEX idx_usage_daily_org_day ON usage_daily_project (organization_id, day);

CREATE TABLE billing_job_runs (
    job VARCHAR(48) PRIMARY KEY CHECK (job ~ '^[a-z][a-z-]{2,47}$'),
    last_completed_at TIMESTAMPTZ,
    -- Per-job lease: only the holder runs the job; an expired lease may be taken over.
    locked_until TIMESTAMPTZ,
    locked_by VARCHAR(80),
    -- Round-robin cursor of jobs that work through organizations in batches.
    cursor_organization_id UUID
);
-- Rows of the jobs this step adds; later jobs are inserted by BillingJobLease on first use.
INSERT INTO billing_job_runs (job) VALUES ('usage-rollup'), ('usage-reconciliation')
ON CONFLICT DO NOTHING;
```

#### F. API
`GET /v1/console/organizations/{organizationId}/usage` (USAGE_READ; query `period` = `YYYY-MM`, default the current period, at most 24 months back) → 200 `{"period": "2027-03", "periodStart": date-time, "periodEnd": date-time, "acceptedEvents": integer, "trialConversionBaselineEvents": integer, "billableAcceptedEvents": integer, "includedEvents": integer, "eventCap": integer|null, "projects": [{"projectId", "name", "acceptedEvents"}], "daily": [{"day": "2027-03-01", "acceptedEvents"}], "rollupComputedAt": date-time|null}`. `acceptedEvents` is the counter (exact); per-project and daily values come from the rollup (lag up to one housekeeping interval). Errors 400 (bad period), 401, 403, 404. `GET …/billing` gains `currentPeriod {start, end, acceptedEvents, includedEvents, estimatedOverageMinor}` (estimate from `OverageCalculator`, B.3). These two fields are 0/raw by default for paid usage (no baseline), zero billable for FREE/TRIALING; B.5/B.6 fill the baseline on conversion. Paid allowance and estimated overage use billable usage, while raw accepted events and raw eventCap remain the measured count and enforcement limit.

#### G. Configuration
Section 8: `metering.enabled` (default false; `CFG-BILL-METERING`: must be explicit in `prod`), `housekeeping.interval`, `housekeeping.job-lease`, `hookrelay.retention.usage-daily-age`, `hookrelay.events.ingestion-transaction-timeout` (`10s`, **PROPOSED**). The period zone is the constant `BillingPeriods.ZONE` (D-B06), not a key.

#### H. Behaviour
**H.1 Counting statement** (`UsageCounterRepository.increment`, in the ingestion transaction, bounded by the `10 s` **PROPOSED** ingestion lifetime enforced via Spring `@Transactional(timeout = …)`, `SET LOCAL statement_timeout = …`, and PostgreSQL 18 `SET LOCAL transaction_timeout = …` so PostgreSQL aborts the entire transaction even if the application pauses after its final statement):
```sql
INSERT INTO usage_period_counters AS c (organization_id, period_start, accepted_events, updated_at)
VALUES (:organizationId, :period, 0, now())
ON CONFLICT (organization_id, period_start) DO NOTHING;

SELECT accepted_events FROM usage_period_counters
WHERE organization_id = :organizationId AND period_start = :period
FOR UPDATE;

-- Separate READ COMMITTED statement AFTER acquiring the lock: sees the latest committed close fence.
SELECT closed_at FROM usage_period_counters
WHERE organization_id = :organizationId AND period_start = :period;

UPDATE usage_period_counters
SET accepted_events = accepted_events + 1, updated_at = now()
WHERE organization_id = :organizationId AND period_start = :period;
```
First compute `:period = (date_trunc('month', now() AT TIME ZONE ?))::date` (with `BillingPeriods.ZONE`), create the row with zero if absent, lock it `FOR UPDATE`, and re-read `closed_at` in a separate READ COMMITTED statement. If `closed_at IS NOT NULL` (period close in B.7 already finalized this period's counter and created its statement), do **not** increment the closed row: compute the current open period from **`clock_timestamp()`** (`(date_trunc('month', clock_timestamp() AT TIME ZONE ?))::date`), create-if-absent and lock that open counter `FOR UPDATE`, confirm `closed_at IS NULL` in a separate statement (advancing once more only if that boundary also closed), increment that open counter instead, record the reason in a structured log (`originalPeriod`, `billedPeriod`, `reason="PERIOD_CLOSED"`, no payload) and increment `hookrelay.billing.usage.period_rollovers` (catalogued in B.8). An event's **billed period** is always the period of the `usage_period_counters` row it was counted in (D-B06). Under normal timing `now()` and the counter period match (`events.created_at` and `period_start` share the same IST month). The row lock is held to commit; concurrent ingestions of one organization serialize on it (never across organizations). Rollback of the ingestion transaction (413 after insert, unique conflicts, statement timeout, database errors) rolls the count back with it.

**H.2 Rollup** (`UsageRollupJob`, per run at most 200 organizations whose counter `updated_at` is within the last two days or whose unfrozen days exist, taken in `organization_id` order after `billing_job_runs.cursor_organization_id` and wrapping around, so no organization starves when more than 200 are active; the cursor is saved after each batch): for each such organization, `SELECT project_id, (created_at AT TIME ZONE ?)::date AS day, count(*) FROM events WHERE project_id = ANY(?) AND created_at >= ? AND created_at < ? GROUP BY 1, 2` over the unfrozen days, then upsert into `usage_daily_project` `WHERE NOT frozen`; days that ended more than 48 hours ago are set `frozen = true` after their last computation (retention deletes events after 30 days; frozen rows keep the numbers). Each organization is its own transaction with `SET LOCAL statement_timeout = '10s'`.

**H.3 Reconciliation** (`UsageReconciliationJob`, daily, gated by `billing_job_runs`): reconciles a closed period only when `now() >= period_end + 48 h + housekeeping.interval`, that is after the period's last day has frozen (H.2); earlier runs skip it. It compares each counter with the sum of its frozen daily rows; a difference sets gauge `hookrelay.billing.reconciliation_mismatches{check="usage"}` (count of organizations; the single gauge name used from this step on, B.7 adds the other `check` values) and logs organization IDs at WARN. The counter is authoritative for billing (including events that rolled over a closed boundary via `closed_at`); a mismatch is investigated (runbook B.8; matching `+1`/`-1` deltas on adjacent periods correlate with `period_rollovers`), never auto-corrected.

**H.4 Housekeeping loop** is scheduler loop 7 (`billing-housekeeping`): runs only when `hookrelay.billing.metering.enabled=true`. Several instances may run the loop, but each job runs on one instance at a time: before running, a job takes its row in `billing_job_runs` with `UPDATE billing_job_runs SET locked_until = now() + job-lease, locked_by = ? WHERE job = ? AND (locked_until IS NULL OR locked_until < now())` (one row updated → run; none → skip this tick) and releases it at the end; a crashed holder's lease expires. Each job is also idempotent (upserts, `ON CONFLICT DO NOTHING`, fenced status updates), so a run after a lease takeover is harmless.

**H.5 Switching metering on (period-start cutover only).** Do not backfill from `events`: retention can already have removed rows, and additive retries after an uncertain commit can double count. The B.8 runbook requires a planned maintenance window spanning 00:00 IST on the first day of a month (`BillingPeriods.ZONE`). Before the boundary, block all machine ingestion at the edge (including any internal callers), stop/drain every unmetered backend and wait for all ingestion transactions to finish; record the boundary and the maintenance fence in the operator record. Keep enforcement off. At or after the boundary, with the fence still in place, deploy/start all backends with `BILLING_METERING_ENABLED=true`, confirm the effective configuration on every instance, then reopen ingestion. No request can be accepted unmetered in the new period. Never reset, overwrite or add historical counts: the first accepted event creates its own row and existing metered counts stay intact. On an uncertain cutover result keep the fence closed, inspect the deployed configuration and transaction drain, confirm that no unmetered path was reopened since the boundary, and repeat only the configuration/deployment checks (not counter writes); if completeness cannot be proven, do not enable enforcement or bill that period, label it incomplete and retry at the next period boundary. A previously enabled meter stays enabled across restarts; never replay a backfill. A missing-counter warning from retained events is diagnostic only, not proof of complete history. Enabling enforcement in B.3 requires recorded evidence of a complete metered period since its start.

#### I. Security and abuse cases
Idempotent repeats never count (test); failed requests never count; usage of another organization → 404; no per-organization metric tags; the counter is not writable through any API.

#### J. Tests
Integration (`event/application/EventIngestionMeteringIntegrationTest`, Testcontainers): *red first* `givenMeteringEnabled_whenEventAccepted_thenCounterIncrementedInSameTransaction`; `givenIdempotentRepeat_whenAccepted_thenCounterUnchanged`; `givenOversizedEventRolledBack_whenRejected_thenCounterUnchanged`; `givenBodyTooLargeAfterInsert_whenAccepted_then413AndCounterUnchanged` (and a spy asserting that the meter is called after the outbox INSERT); `givenMeterCall_whenIngested_thenItIsTheLastStatementBeforeCommit` (statement-order spy on the `JdbcTemplate`); `givenConcurrentIngestionOfOneOrganization_whenThousandEventsAccepted_thenCounterIsThousand` (`Races`, 32 threads, also asserts `count(events)` equals the counter); `givenTwoOrganizations_whenIngestingConcurrently_thenCountersIndependent`; `givenTimestampsAroundIstMonthBoundary_whenPeriodExpressionEvaluated_thenCorrectMonth` (evaluates the counting statement's period expression in PostgreSQL for fixed instants: `2027-03-31T18:29:59.999Z` → `2027-03-01`, `2027-03-31T18:30:00Z` → `2027-04-01`); `givenAcceptedEvent_whenCompared_thenEventCreatedAtAndCounterPeriodUseSameTransactionClock` (asserts `date_trunc('month', events.created_at AT TIME ZONE 'Asia/Kolkata')` equals the counter's `period_start` for the inserted event); `givenClosedPeriodCounter_whenEventAcceptedWithPreBoundaryNow_thenCountedInOpenPeriodAndRolloverRecorded`; *red first* `givenIngestionPausedAfterCounterIncrementBeyondTransactionTimeout_whenTimeoutExpires_thenTransactionRolledBackCounterLockReleasedAndPoolRecovers` (set a short test `ingestion-transaction-timeout`, pause inside the transaction after `CountingUsageMeter` executes the counter increment while holding the `FOR UPDATE` lock before commit, and verify PostgreSQL terminates the transaction via `transaction_timeout`, counter and event rows roll back, a waiting `PeriodCloseJob` acquires the lock immediately afterward, and subsequent Hikari-pooled requests succeed cleanly without leaked connections); `givenMeteringDisabled_whenEventAccepted_thenNoCounterRow`. Jobs (`billing/application/UsageRollupJobIntegrationTest`): `givenEventsAcrossDays_whenRolledUp_thenDailyRowsPerProject`, `givenFrozenDay_whenEventsPurged_thenRollupUnchanged`, `givenCounterAndRollupDiffer_whenReconciled_thenMismatchGaugeSet`, `givenPeriodEndedLessThan48HoursAgo_whenReconciled_thenPeriodSkipped`, `givenMoreThan200ActiveOrganizations_whenRolledUpRepeatedly_thenEveryOrganizationProcessed` (cursor), `givenTwoInstances_whenJobDue_thenOnlyLeaseHolderRuns`, `givenJobWithoutRow_whenLeaseRequested_thenRowInsertedAndJobRuns`, `givenUsageDailyRowOlderThanRetention_whenRetentionRuns_thenDeleted`. HTTP: `givenViewer_whenGetUsage_then200`, `givenOtherOrganization_whenGetUsage_then404`, `givenPeriodBeyond24Months_whenGetUsage_then400`. Unit: `BillingPropertiesTest` — `givenUnknownBillingKey_whenStarted_thenStartupFails`; `BillingPeriodsTest` — `givenInstantsAroundIstMonthBoundary_whenPeriodComputed_thenMatchesDatabaseExpression`. Script: `scripts/test_bench_ingest_load.py::test_keys_file_round_robin_and_keys_not_logged`. Benchmark (operator-run, not in `check` or the nightly job): the **B3** HTTP-ingest procedure of `docs/capacity/README.md` with `BILLING_METERING_ENABLED` false and then true, at 200/s and 400/s, for (a) one organization with one project (`--key-env`) and (b) one organization with ten projects (`--keys-file` with ten keys of the same organization), because the counter contends per organization. Operational cutover test (B.2/B.8 runbook rehearsal, bounded clock and synthetic ingestion): `givenFencedPeriodBoundary_whenMeteringCutoverRetried_thenNoUnmeteredEventsAndExistingCountsPreserved`; `givenMissedBoundaryOrUnknownUnmeteredTraffic_whenCutoverAttempted_thenEnforcementAndBillingRefusedUntilNextCompletePeriod` (including expired source events, proving the procedure never depends on retained events).

#### K. Documentation and ADR
ADR-033 amendment (dated "Amendment (step B.2)"): the counting statement (with `closed_at` lock-then-re-read rollover to `clock_timestamp()` open period and the `10 s` PROPOSED total ingestion transaction lifetime enforced via PostgreSQL 18 `SET LOCAL transaction_timeout`, `SET LOCAL statement_timeout`, and Spring `@Transactional(timeout)`), its position as the last statement before commit, the shared clock and the measured cost, and that an event's billed period is the period of the counter row it was counted in. `docs/billing.md` (what is counted), `docs/capacity/README.md` (B3 metering rows and their non-reference or reference status), `docs/observability.md`, the B.8 runbook stub "switching metering on" (fenced period-start cutover only; no backfill; recovery on uncertain result).

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.event.*' --tests 'com.hookrelay.billing.*'`; `python3 -m pytest scripts/test_bench_ingest_load.py` (or the repository's existing script-test command); `clean check bootJar`; compose smoke `--fanout --e2e`; the B3 runs of J on the stack of `docs/capacity/README.md` section B3 (`bench_compose up -d --build --wait`, then `ingest_load.py` per configuration). Evidence: red run; B3 table (p50/p99 latency from scheduled send time and achieved rate, metering off vs on, 200/s and 400/s, one project vs ten projects of one organization), stating the environment (reference or non-reference, as `docs/capacity/README.md` requires).

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. Counter equals `count(events)` per organization and period in every concurrency test.
3. Benchmark (B3 procedure): with metering on, p99 ingest latency increases by at most 2 ms against the **same-run** metering-off baseline at 200/s and at 400/s, for one project and for ten projects of one organization, and the approved B3 floor (≥ 200 events/s with p99 ≤ 100 ms, `docs/capacity/README.md` section 5) is still met (PROPOSED thresholds; the maintainer approves the measured numbers in the PR). If not met, the PR stops and proposes the sharded-counter alternative (Q-B07) instead of merging.
4. Repeats and failed requests are not counted.
5. Scheduler pool 7 and connection budget updated; `clean check bootJar` green.
6. The fenced period-start procedure passes its rehearsal; retrying the configuration never adds historical counts and a missed/uncertain unfenced cutover cannot admit an incomplete period for enforcement or billing.

#### N. Risk, rollback, scope
Risk HIGH (every ingestion writes one more row). Rollback: `BILLING_METERING_ENABLED=false` (no-op meter) only with ingestion fenced or the affected period marked incomplete and not billed/enforced as in H.5; revert code; tables stay. Not here: caps (B.3).

---

### Step B.3 — Caps and spend caps on ingestion, overage calculation, spend alerts

**Effort:** M · **Risk:** HIGH · **Independent review:** required · **ADR:** ADR-033 amendment

#### A. Objective
Refuse new ingestion with typed 429 problems when the free or trial usage cap or a paid spend cap is reached, never touching accepted events; compute overage exactly in minor units; let owners set a spend cap; raise alerts at thresholds.

#### B. Preconditions
B.2 merged and its benchmark approved.

#### C. Existing implementation (verify on the branch before writing)
B.2's `CountingUsageMeter` and counting statement; B.1's `EventCapCalculator`, `recomputeCaps` and the cap columns; `ProjectRateLimiter`'s 429 (`about:blank`, "Project request limit exceeded", `Retry-After`); `docs/openapi.yaml` `post /v1/events 429` (`components.responses.RateLimited`); `ApiStatusContractIntegrationTest`.

#### D. Files
Create: `billing/domain/OverageCalculator` (Section 7 formulas over `Money`), `billing/domain/UsageCapKind` (`USAGE_CAP`, `SPEND_CAP`), `billing/domain/CapReason` (`USAGE_CAP`, `SPEND_CAP`, `OUTSTANDING_BALANCE`), `billing/application/UsageCapExceededException` (unchecked, extends `RuntimeException`; kind, reason, `liftable`, `retryAfterSeconds`, `periodEndsAt`, `limit`), `billing/application/SpendCapService` (`changeByOwner` for the console route and `apply(account, spendCap, source, reason)` (a `Money` in the account's billing currency, or null for no cap) used by the activation and plan-change transitions of B.5 and B.6 for the default cap), `billing/application/UsageAlertJob` (housekeeping), `billing/domain/BillingAlertKind` (`INCLUDED_80`, `INCLUDED_100`, `SPEND_CAP_80`, `SPEND_CAP_100`, `USAGE_CAP_REACHED`), `billing/repository/BillingAlertRepository`, `billing/api/SpendCapConsoleController` (`PUT …/billing/spend-cap`); migration `V<next>__billing_alerts.sql`.
Change: `CountingUsageMeter` (conditional statement when `hookrelay.billing.enforcement.enabled=true`; counter `hookrelay.billing.usage.cap_rejections{kind=usage_cap|spend_cap|outstanding_balance}` introduced here), the exception handler (`UsageCapExceededException` → 429 with headers and extensions), `ProductionConfigurationGuard` rule `CFG-BILL-ENFORCEMENT`, `docs/openapi.yaml` (`post /v1/events 429` now lists three problem variants with examples: `RateLimited`, `UsageCapReached`, `SpendCapReached` (one example per `reason`: `SPEND_CAP`, `OUTSTANDING_BALANCE`); the response description explains how a client tells them apart by `type`, documents `Retry-After` for period-based caps only; for OUTSTANDING_BALANCE omit it and state settlement, not a new month, lifts the block and documents the `reason` and `liftable` extensions), `OpenApiContractTest` and `ApiStatusContractIntegrationTest` (proofs and example reproduction), `docs/billing.md`, A.8's action list (`spend-cap-change`: 20 per organization per 24 h).

#### E. Database
```sql
-- Spend alerts, one per organization, period and threshold (step B.3).
-- Locks taken: CREATE TABLE; its foreign key takes SHARE ROW EXCLUSIVE on billing_accounts until
-- commit (blocks billing-account writes, not ingestion's reads, for the migration's duration).
-- Rollback: additive.
SET LOCAL lock_timeout = '5s';
CREATE TABLE billing_alerts_sent (
    organization_id UUID NOT NULL REFERENCES billing_accounts(organization_id),
    period_start DATE NOT NULL,
    kind VARCHAR(24) NOT NULL CHECK (kind IN ('INCLUDED_80', 'INCLUDED_100', 'SPEND_CAP_80',
                                               'SPEND_CAP_100', 'USAGE_CAP_REACHED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id, period_start, kind)
);
```
(The threshold percentages are configuration; the kinds name the default thresholds. If the maintainer changes the thresholds, the kinds become `INCLUDED_<n>`/`SPEND_CAP_<n>` and the CHECK is changed by a forward migration in the same PR.)

#### F. API
- `POST /v1/events` 429 variants (machine API): `urn:hookrelay:problem:usage-cap-reached` (detail "The organization's monthly event allowance is used up."), `urn:hookrelay:problem:spend-cap-reached` (detail "The organization's spend cap for this month is reached; an owner can raise or remove the spend cap to continue." for `reason: "SPEND_CAP"`; "The organization has an overdue or outstanding overage invoice; pay the outstanding invoice to continue." for `reason: "OUTSTANDING_BALANCE"`); headers `Retry-After` (integer seconds until the next period start, up to 31 days, for USAGE_CAP/SPEND_CAP only; omitted for OUTSTANDING_BALANCE, which persists across periods until settlement), `Cache-Control: no-store`, `X-Request-Id`; extensions `periodEndsAt` (date-time), `limit` (integer, the event cap), `reason` (`USAGE_CAP`, `SPEND_CAP` or `OUTSTANDING_BALANCE`) and `liftable` (boolean: `true` when an owner action can lift the refusal — `USAGE_CAP` on FREE (subscribe to a paid plan), `SPEND_CAP` (raise or remove the cap), `OUTSTANDING_BALANCE` (pay the outstanding invoice; when the blocking invoice has expired, B.7 H.4 reissues it automatically so that a payable invoice exists); `false` for `USAGE_CAP` on TRIALING, whose hard cap lasts until conversion, and for `OUTSTANDING_BALANCE` when an automatic reissue has failed).

  | `reason` | Account state | `liftable` | Detail names |
  |---|---|---|---|
  | `USAGE_CAP` | FREE | `true` | subscribing to a paid plan |
  | `USAGE_CAP` | TRIALING | `false` | the trial's monthly allowance (until conversion or the next period) |
  | `SPEND_CAP` | paid | `true` | raising or removing the spend cap |
  | `OUTSTANDING_BALANCE` | paid, every blocking statement has a payable invoice or a reissue in progress | `true` | paying the outstanding invoice |
  | `OUTSTANDING_BALANCE` | paid, a blocking statement's reissue failed (its `REISSUE_OVERAGE_INVOICE` command is `FAILED`) | `false` | "An overdue overage invoice could not be reissued; contact support." |
 When both the spend cap and the outstanding balance bind, `reason` is `OUTSTANDING_BALANCE` (raising the cap would not help). Only `POST /v1/events` can return them.
- `PUT /v1/console/organizations/{organizationId}/billing/spend-cap` (BILLING_MANAGE) accepts **exactly one** of two body forms: (a) `{"spendCapMinor": integer 0..100000000000 | null}` (minor units of the account's `billingCurrency`; the currency cannot change while a cap can be set, because FREE accounts cannot set one and the currency changes only while FREE) — an owner cap: sets `spend_cap_source = 'OWNER'` (a number equal to the plan default is still an OWNER cap; `null` removes the cap), which is the customer's explicit acceptance of the new limit; (b) `{"source": "DEFAULT"}` — reset to the default: sets `spend_cap_source = 'DEFAULT'` and `spend_cap_minor` = the default of the billing plan of the period. Both properties, neither, `source` with any other value, or a non-integer amount → 400 (other unknown properties are ignored like the rest of the console API). Either form is a cap segment under D-B13 and is audited (`BILLING_SPEND_CAP_CHANGED` with `details.form` `OWNER_VALUE` or `RESET_TO_DEFAULT`). → 200 `BillingAccount`; 400, 401, 403, 404, 409 `billing-state-conflict` (FREE accounts cannot set a spend cap: their cap is the hard cap), 429 (`spend-cap-change`, charge-on-success). A cap below the overage already accrued is accepted (200): it stops new over-quota events at once and the accrued overage is still billed (D-B13); the response's `eventCap` shows the effect and the dashboard explains it (F.8).

#### G. Configuration
`hookrelay.billing.enforcement.enabled` (`CFG-BILL-ENFORCEMENT`: requires metering), `hookrelay.billing.alerts.thresholds-percent`.

#### H. Behaviour
**H.1 Conditional counting** (enforcement on, READ COMMITTED, in the same ingestion transaction as the event and outbox INSERT, bounded by B.2's `10 s` **PROPOSED** total transaction lifetime via PostgreSQL 18 `SET LOCAL transaction_timeout`, `SET LOCAL statement_timeout`, and `@Transactional(timeout)`; candidate period uses transaction `now()`). First create the counter with zero if absent, lock it `FOR UPDATE`, then re-read `closed_at` in a separate READ COMMITTED statement. If `closed_at IS NOT NULL` (B.7 `PeriodCloseJob` has already closed that period and created its statement), advance `:period` to the current open period by **`clock_timestamp()`** (`(date_trunc('month', clock_timestamp() AT TIME ZONE ?))::date`), create-if-absent and lock that open counter `FOR UPDATE`, confirm `closed_at IS NULL` in a separate statement, record the rollover in a structured log (`originalPeriod`, `billedPeriod`, `reason="PERIOD_CLOSED"`) and increment `hookrelay.billing.usage.period_rollovers`. Only after acquiring the lock on the open counter (`:billedPeriod`) run the conditional update in another statement, so the cap lookup takes a fresh READ COMMITTED snapshot after any spend-cap transaction that held the counter has committed and applies `:billedPeriod`'s effective cap (`event_cap` if `event_cap_period_start = :billedPeriod`, else `event_cap_later_periods`). Do not lock the account on ingestion (the H.2 lock order is account then counter). All parameters are bound:
```sql
INSERT INTO usage_period_counters (organization_id, period_start, accepted_events, updated_at)
VALUES (:organizationId, :period, 0, now())
ON CONFLICT (organization_id, period_start) DO NOTHING;

SELECT accepted_events FROM usage_period_counters
WHERE organization_id = :organizationId AND period_start = :period
FOR UPDATE;

-- Separate READ COMMITTED statement AFTER acquiring the lock: if closed_at IS NOT NULL, switch
-- :billedPeriod to the current open period from clock_timestamp(), insert/lock/confirm it open,
-- and record the rollover; otherwise :billedPeriod = :period.
SELECT closed_at FROM usage_period_counters
WHERE organization_id = :organizationId AND period_start = :period;

-- A separate statement AFTER the open counter lock; no account row lock.
UPDATE usage_period_counters AS c
SET accepted_events = c.accepted_events + 1, updated_at = now()
WHERE c.organization_id = :organizationId AND c.period_start = :billedPeriod
  AND c.closed_at IS NULL
  AND EXISTS (SELECT 1 FROM billing_accounts a WHERE a.organization_id = c.organization_id)
  AND c.accepted_events < COALESCE(
      (SELECT CASE WHEN a.event_cap_period_start = c.period_start THEN a.event_cap
                   ELSE a.event_cap_later_periods END
       FROM billing_accounts a WHERE a.organization_id = c.organization_id),
      9223372036854775807)
RETURNING c.accepted_events;
```
An event's **billed period** is always the period of the counter it was counted in (D-B06). Even the first event checks the committed cap after locking the counter; the conditional update applies the cap of the counter's own period (`event_cap` while `event_cap_period_start` is that period, otherwise `event_cap_later_periods`), so a mid-period plan change keeps the larger allowance until the period ends and the next period starts with the current plan's cap without any rollover job. The counter never decreases, so a cap that is already below the counter refuses the next over-quota event at once. No row → read `status`, the caps and the end of `:billedPeriod` (`(:billedPeriod::timestamp + interval '1 month') AT TIME ZONE ?`) → `EventCapCalculator.explain` names the binding limit → throw `UsageCapExceededException` with kind `USAGE_CAP` for FREE/TRIALING (reason `USAGE_CAP`), otherwise kind `SPEND_CAP` with reason `OUTSTANDING_BALANCE` when the block `B` binds, else `SPEND_CAP`; `Retry-After = max(1, ceil(period_end − clock_timestamp()))` for USAGE_CAP/SPEND_CAP only; omit for OUTSTANDING_BALANCE; `cap_rejections{kind}` incremented. A missing billing account (impossible after B.1's trigger) throws `IllegalStateException` and increments `hookrelay.billing.accounts_missing`.

**H.2 Spend cap change** (`SpendCapService`, one transaction, lock order of Section 5.6: the A.8 action limit `spend-cap-change` is charged on success, as the first statement inside the transaction, then the organization row `FOR NO KEY UPDATE` with `deactivated_at IS NULL` (else 404), then the billing account `FOR NO KEY UPDATE`); state must be TRIALING (stored, applies after conversion), ACTIVE, PAST_DUE or CANCELLING; then lock the current open period's counter row (using `clock_timestamp()` in `BillingPeriods.ZONE` and requiring `closed_at IS NULL`; `INSERT INTO usage_period_counters … VALUES (?, <openPeriod>, 0, now()) ON CONFLICT DO NOTHING`, then `SELECT accepted_events … FOR UPDATE`) so that the change instant and the counter value at the change are exact (ingestion of this organization waits for the few milliseconds of this transaction; the order counter-after-account is the same as ingestion's, which locks only the counter); set `spend_cap_minor` and `spend_cap_source = 'OWNER'`; `recomputeCaps` (paid states; TRIALING keeps the trial cap); append history (`SPEND_CAP_CHANGED`, `accepted_events_at_change` = the locked counter value); audit `BILLING_SPEND_CAP_CHANGED` with `details {"currency": "INR"|"USD", "spendCapMinor": n|null, "previousSpendCapMinor": n|null, "previousSource": "DEFAULT"|"OWNER"|null, "acceptedEventsAtChange": n, "accruedOverageMinor": n}`. Semantics (D-B13): a change never reduces overage already accrued and bounds the period's total overage from the change on; a cap below the accrued overage stops new over-quota events at once (E7, E11 to E14). The reset form `{"source": "DEFAULT"}` runs the same steps with `spend_cap_source = 'DEFAULT'` and the default of the billing plan of the period. `SpendCapService.apply` performs the same counter lock, history row (`SPEND_CAP_CHANGED`, with `spend_cap_source`) and audit (actor SYSTEM, `BILLING_DEFAULT_SPEND_CAP_APPLIED`) inside the caller's transaction for the default cap of D-B14: at activation (T3, T5, T12) following the checkout precedence and trial baseline in Section 5.6, and at a plan change (T11) when the source is `DEFAULT` and the period's billing plan changes (an upgrade); a downgrade keeps the current period's default and the new plan's default applies from the next period (E19). Each of these is a cap segment under D-B13. A transition to FREE (T4, T8, T10, T13, T14) writes **no** cap segment and keeps the columns, so the closing period is still billed under the cap in force; period close clears them (B.7 H.2, history reason `SPEND_CAP_CLEARED`, ignored by `StatementCalculator`). All paid-cap changes and trial conversions that change the current-period effective cap serialize with ingestion on this same counter lock before recomputing it. Ingestion never locks the billing account; the separate post-lock cap read in H.1 sees the committed lower cap. An explicit owner cap set/removal/reset increments `spend_cap_revision` even if the numeric amount is unchanged (B.5 checkout precedence).

**H.3 Alerts** (`UsageAlertJob`): for each billing account whose current-period counter changed since the last run (`updated_at` index), compute the crossed thresholds in integers: included events (paid: `(accepted − T) × 100 ≥ threshold × included`; trial: `accepted × 100 ≥ threshold × included`), spend cap (when set and positive: `accrued_overage_minor × 100 ≥ threshold × spend_cap_minor`; when the cap is 0: `SPEND_CAP_100` as soon as the included events are reached, and no `SPEND_CAP_80`), `USAGE_CAP_REACHED` (FREE and TRIALING at the cap); `INSERT … ON CONFLICT DO NOTHING RETURNING` per kind; for each new row create a notification (B.4) and an audit row (actor SYSTEM, action `BILLING_ALERT_RAISED`, `details {"kind": …}`). An alert is raised at most once per organization, period and kind. No division is performed.

**H.4 Overage** (`OverageCalculator`): pure functions over `Money` (`long` minor units with `Math.*Exact`, one currency per calculation; no rounding mode), used by the billing view's estimate and by period close (B.7). An impossible overflow throws `ArithmeticException` instead of wrapping.

#### I. Security and abuse cases
Caps only ever refuse requests before commit (test asserts no event row and no outbox row for a refused request, and that previously accepted events are delivered after the cap is reached); the 429 bodies reveal nothing beyond the organization's own limit and reason (never the unpaid amount); spend-cap changes owner-only and rate-limited; a FREE organization cannot lift its cap by any API except subscribing; a late or zero spend cap cannot erase overage already accrued (D-B13, E7, E14); unpaid overage is bounded by the default spend cap per period unless an owner explicitly raises or removes it, and by the outstanding-balance block across periods (D-B14, E15, E16, E18).

#### J. Tests
Unit: `OverageCalculatorTest` — `@ParameterizedTest @CsvSource` with the overage rows of Section 7 (E2 to E7, E9 to E14, E17): `givenWorkedExample_whenCalculated_thenMinorUnitsMatch`; `givenOverflowingCounts_whenMultiplied_thenArithmeticExceptionNotWraparound`. Integration (`billing/application/UsageCapIntegrationTest`): *red first* `givenFreeAccountAtCap_whenEventPosted_then429UsageCapReachedAndNoEventStored` (E1); `givenStarterTrialAtCap_whenEventPosted_then429UsageCapReachedAndNothingBilled` (E8); `givenFreeAccountAtCapMinusOne_whenTwoConcurrentEventsPosted_thenExactlyOneAccepted`; `givenPaidAccountWithSpendCapE5_whenEvent275001Posted_then429SpendCapReached`; `givenNewPaidAccount_whenActivated_thenDefaultSpendCapAppliedAndEvent324001Refused` (default cap, `reason: "SPEND_CAP"`); `givenOwnerRemovedCap_whenFarBeyondIncluded_thenAccepted`; `givenOwnerRaisedCapAndNothingOutstanding_whenAccrualExceedsTwiceFee_thenAcceptedAndBilledInFull` (E18); `givenOverdueInvoice_whenOverQuotaEventPosted_then429OutstandingBalanceLiftable` (E15 row 2); `givenOutstandingAboveCeilingE16_whenIncludedEventPosted_thenAccepted`; `givenOutstandingBalanceBlock_whenInvoicePaid_thenCapRecomputedAndEventAccepted` (B.7 path stubbed by updating the statement through the repository); `givenSpendCapAndOutstandingBothBind_whenRefused_thenReasonOutstandingBalance`; `givenDefaultCap_whenPlanChanged_thenDefaultRecomputedAndOwnerCapKept`; `givenDowngradeToFree_whenApplied_thenCapKeptUntilPeriodCloseThenCleared`; `givenDowngradeToFreeWithEnforcementOff_whenStatementComputed_thenOwnerCapStillClamps` (R3-3); `givenDefaultCapAndDowngradeMidPeriod_whenCapComputed_thenLargerPlanDefaultUntilPeriodEnd` (E19); `givenResetToDefaultBody_whenPut_thenSourceDefaultAndPeriodPlanDefault`; `givenBothBodyFormsOrNeither_whenPut_then400`; `givenOwnerValueEqualToDefault_whenPut_thenSourceOwner`; `givenSpendCapChangeRolledBack_whenQuotaRead_thenNotCharged` (charge-on-success); `givenUnpaidStatementAndReactivation_whenOverQuotaEvent_thenReissuedInvoiceAndLiftableTrue`; `givenReissueFailed_whenOverQuotaEvent_then429OutstandingBalanceLiftableFalseContactSupport`; `givenPlanChangedMidPeriod_whenNextPeriodStarts_thenLaterPeriodCapAppliesWithoutJob` (E17); `givenAcceptedEventsBeforeCap_whenCapReached_thenTheyAreStillDelivered` (dispatcher-enabled base, TLS receiver); `givenIdempotentRepeatAfterCap_whenPosted_then202ReplayedOriginalEvent` (asserts `Idempotent-Replayed: true`, the original event ID and an unchanged counter); `givenEnforcementDisabled_whenBeyondCap_thenAccepted`; `givenCapReached_whenRetryAfterRead_thenSecondsUntilNextIstMonth`; `givenSpendCapChangeAndIngestionConcurrently_whenRun_thenHistoryCounterValueExactAndNoDeadlock` (`Races`). HTTP: `givenUsageCap_whenPostEvent_thenProblemMatchesDocumentedExample` (contract example reproduction, one per `reason`), `givenFreeAccount_whenSetSpendCap_then409BillingStateConflict`, `givenOwner_whenSpendCapBelowAccruedOverage_then200AndNextOverQuotaEvent429` (E7), `givenOwner_whenSpendCapRaisedAfterRefusal_thenIngestionResumes` (E11), `givenAdmin_whenSetSpendCap_then403`, `givenTrialing_whenCapReached_thenLiftableFalse`, `givenFree_whenCapReached_thenUsageCapLiftableTrue`, `givenOwner_whenDefaultCapRaised_thenSourceOwnerAndAudited`. Alerts (`UsageAlertJobIntegrationTest`): `givenUsageCrosses80Percent_whenJobRunsTwice_thenOneAlertAndOneNotification`, `givenNewPeriod_whenThresholdCrossedAgain_thenNewAlert`, `givenSpendCapZero_whenIncludedReached_thenSpendCap100AlertWithoutDivision`. *red first* `givenIngestionWaitingForCounterLock_whenLowerSpendCapCommits_thenNoNewOverQuotaEventAccepted` (hold the account and counter in the cap-change transaction, start ingestion before commit and observe it waiting on the counter with bounded polling, commit the lower cap, then assert 429, no event/outbox row and unchanged count; repeat with the counter initially absent); *red first* `givenClosedPeriodCounter_whenEnforcedIngestionRollsToOpenPeriod_thenOpenPeriodCapAppliedAndRolloverRecorded` (pre-close old period counter, post event with pre-boundary `now()`, verify old counter unchanged, open-period cap enforced—both acceptance and 429 refusal cases—and rollover logged/metered).

#### K. Documentation and ADR
ADR-033 amendment, appended as "Amendment (step B.3), <date>":

> Caps are enforced by a conditional increment of the period counter against the cap of the counter's own period. Problem types `usage-cap-reached` and `spend-cap-reached` carry `periodEndsAt`, `limit`, `reason` (`USAGE_CAP`, `SPEND_CAP`, `OUTSTANDING_BALANCE`) and `liftable`; `Retry-After` is the next automatic reset for USAGE_CAP/SPEND_CAP only; OUTSTANDING_BALANCE has no automatic period reset and omits the header. A spend cap is the maximum overage of the whole period; a change never reduces overage already accrued and bounds the period's total overage from the change on, so a cap below the accrued overage stops new over-quota events at once without reducing the bill (D-B13). Two controls bound unpaid overage (D-B14): every account activated into a paid plan starts with a default spend cap (2 × the monthly fee, PROPOSED) that only an owner's explicit, audited change raises or removes; and over-quota ingestion is refused while issued, unpaid overage invoices of closed periods exceed the plan's credit ceiling (2 × the fee, PROPOSED) or any of them is overdue, until the invoice is paid. The current period's accrual never counts toward the outstanding balance. Enforcement and statements use the same billing plan of the period (the largest included allowance held). Nothing accepted is ever dropped. The conditional update reads the cap in a fresh READ COMMITTED statement after locking the counter; cap-changing transactions follow account-then-counter order.

`docs/billing.md` (customer-facing: what the 429s mean, `reason` and `liftable`, `Retry-After` as the next reset only for period-based caps; OUTSTANDING_BALANCE persists until settlement and omits the header, how to raise limits, the late-cap rule with E7). `README.md` "Events" section: the new 429 variants.

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.billing.*' --tests 'com.hookrelay.event.*' --tests 'com.hookrelay.contract.*' --tests 'com.hookrelay.http.*'`; `clean check bootJar`; compose smoke `--fanout --e2e`. Evidence: red run; concurrency output.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. Under concurrency, exactly `event_cap` events are accepted in a period.
3. A refused request leaves no event, outbox or delivery row; earlier events are delivered.
4. Every overage example (E2 to E7, E9 to E14, E17) reproduces in `OverageCalculatorTest`; E1, E8, E15 and E16 reproduce in `UsageCapIntegrationTest`; a late cap never reduces accrued overage (E7, E14).
5. `post /v1/events 429` documents all three variants with reproduced examples; `clean check bootJar` green.
6. Ingestion queued before a lower cap commits reads that committed cap after acquiring the counter lock, and ingestion hitting a `closed_at` period rolls to the current open period by `clock_timestamp()` and applies that open period's caps; both concurrent/rollover regression tests pass.

#### N. Risk, rollback, scope
Risk HIGH (customers can be refused). Rollback: `BILLING_ENFORCEMENT_ENABLED=false` (counting continues, nothing refused). Not here: notifications delivery (B.4), Razorpay (B.5).

---

### Step B.4 — Billing notifications: in-app list and email

**Effort:** S · **Risk:** MEDIUM · **Independent review:** not required · **ADR:** none (ADR-033 consequences note)

#### A. Objective
Deliver billing alerts, trial and payment messages to an organization's owners (and its billing email) in the dashboard and by email, through a durable outbox, without network calls in transactions.

#### B. Preconditions
B.3 merged. Q-B04 answered (email provider; same as Q-A03). Without a provider the step merges with email disabled (in-app only).

#### C. Existing implementation (verify on the branch before writing)
B.3's alert rows; owners' verified emails in `users`/`organization_memberships`; the outbox claim pattern of `outbox/OutboxStore` (lease, `SKIP LOCKED`).

#### D. Files
Build: `implementation("org.springframework.boot:spring-boot-starter-mail")` (BOM-managed) **only if** Q-B04 chooses SMTP; otherwise an HTTP adapter for the chosen provider with `RestClient` (no SDK). Admission record either way (Section 12; the Jakarta Mail implementation's licence must be reviewed by the maintainer).
Create: `billing/domain/NotificationKind` (`TRIAL_STARTED`, `TRIAL_ENDING_3_DAYS`, `TRIAL_ENDED`, `INCLUDED_80`, `INCLUDED_100`, `SPEND_CAP_80`, `SPEND_CAP_100`, `USAGE_CAP_REACHED`, `PAYMENT_FAILED`, `PAST_DUE_FINAL_NOTICE`, `DOWNGRADED`, `SUBSCRIPTION_ACTIVATED`, `SUBSCRIPTION_CANCELLED`, `OVERAGE_INVOICE_ISSUED`), `billing/repository/NotificationRepository`, `billing/application/NotificationService` (`enqueue(organizationId, kind, params, dedupeKey)` inside the caller's transaction), `billing/application/EmailSender` (interface) with `SmtpEmailSender` or the provider adapter, `billing/application/BillingEventsLoop` (scheduler loop 8, `billing-events`, `@Scheduled(fixedDelayString = "${hookrelay.billing.events-loop.interval:2s}")`; B.5 adds webhook processing and commands to it), `billing/api/NotificationConsoleController` (`GET …/billing/notifications`), plain-text templates `src/main/resources/billing/templates/<kind>.txt` (no HTML, no tracking, no secrets; placeholders `${organizationName}` etc. rendered by a 20-line substitution that escapes nothing because the output is text/plain and every parameter is a server value).
Change: `application.yml` (pool 8, mail keys including the Jakarta Mail connect/read/write timeouts of Section 8, events-loop budget keys), budget checks, `ProductionConfigurationGuard` rule `CFG-BILL-MAIL`, `docs/openapi.yaml`, `deploy/compose.prod.yml` (mail env and secret; backend egress: the nft policy allows public 443 only — **SMTP on 587 needs an nft rule from the backend's egress address to port 587/465**, added here with the same bogon drops as R8.3; an HTTPS provider API needs no rule).

#### E. Database
```sql
-- Billing notification outbox (step B.4). Locks taken: CREATE TABLE; its foreign key takes SHARE ROW
-- EXCLUSIVE on organizations until commit (blocks organization creation and deactivation briefly).
-- Rollback: additive.
SET LOCAL lock_timeout = '5s';
CREATE TABLE billing_notifications (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id),
    kind VARCHAR(32) NOT NULL CHECK (kind ~ '^[A-Z][A-Z0-9_]{2,31}$'),
    dedupe_key VARCHAR(96) NOT NULL,
    params JSONB NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(params) = 'object' AND octet_length(params::text) <= 1024),
    email_status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (email_status IN ('PENDING', 'IN_FLIGHT', 'SENT', 'FAILED', 'SKIPPED')),
    email_attempts INTEGER NOT NULL DEFAULT 0 CHECK (email_attempts >= 0),
    available_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at TIMESTAMPTZ,
    read_at TIMESTAMPTZ,
    CONSTRAINT uq_billing_notification_dedupe UNIQUE (organization_id, dedupe_key)
);
CREATE INDEX idx_billing_notifications_email_due ON billing_notifications (available_at)
    WHERE email_status IN ('PENDING', 'IN_FLIGHT');
CREATE INDEX idx_billing_notifications_org_created
    ON billing_notifications (organization_id, created_at DESC, id DESC);
```

#### F. API
`GET /v1/console/organizations/{organizationId}/billing/notifications` (BILLING_READ; `limit` 1..100, `cursor`) → 200 `{"notifications": [{id, kind, params, createdAt}], "nextCursor"}`. `GET …/billing` adds `unreadNotifications` (count of the last 30 days).

#### G. Configuration
Section 8 mail keys; `hookrelay.billing.notifications.email.enabled`, `.from`.

#### H. Behaviour
Enqueue in the caller's transaction with a dedupe key (for example `alert:2027-03:INCLUDED_80`), so a retried job never enqueues twice. **Delivery is at least once**: each notification is sent at least once and resent only after a crash or a lease expiry; two healthy instances never both send it (test). The events loop (one scheduler thread, shared with B.5's webhook processing and commands) works in ticks: per tick it claims at most `events-loop.items-per-kind` (5) due rows of each kind, starts no new item after `events-loop.tick-budget` (30 s), and claims with `FOR UPDATE SKIP LOCKED`, `locked_until = now() + events-loop.lease` (120 s, at least 2 × the tick budget plus the longest item), `email_status = 'IN_FLIGHT'`, then commits. It sends each email outside the transaction (SMTP connect timeout 5 s, read and write timeouts 10 s; an HTTP provider adapter uses the same values) as **one message** to the owners' verified emails plus `billing_email` (deduplicated, at most 10 recipients), with `Message-ID: <notification-<id>@hookrelay.invalid>` derived from the notification ID, so that a resend after a crash carries the same ID and receivers can deduplicate it; then marks `SENT` (fenced on `email_status = 'IN_FLIGHT' AND locked_until` unchanged), or on failure `PENDING` with `available_at = now() + min(2^attempts minutes, 6 h)`, `FAILED` after 8 attempts (metric `hookrelay.billing.notifications{outcome=sent|retried|failed|skipped}`, alert in B.8). Email disabled → `SKIPPED` at enqueue. Owners without verified email are skipped. A notification of a deactivated organization (A.7) is `SKIPPED` at send time. No payload data, no secrets, no links containing tokens; links point to `${dashboard-base-url}/organizations/<id>/billing`.

#### I. Security and abuse cases
Recipients are derived server-side (never from a request); templates are fixed; per-organization deduplication prevents floods; SMTP credentials are a file secret; TLS required (`starttls.required=true`); email bodies never logged (only kind, organization ID and outcome).

#### J. Tests
`billing/application/NotificationOutboxIntegrationTest`: *red first* `givenAlertRaised_whenLoopRuns_thenOneEmailToEachVerifiedOwner` (SMTP: `testsupport/mail/SmtpStub`, a loopback `ServerSocket` that speaks EHLO, MAIL, RCPT, DATA and QUIT and records messages, with `starttls.required=false` in the test profile only; HTTP provider: a `com.sun.net.httpserver` stub); `givenSameDedupeKeyTwice_whenEnqueued_thenOneNotification`; `givenSmtpDown_whenSending_thenRetriedWithBackoffAndEventuallyFailed`; `givenTwoHealthyInstances_whenClaiming_thenEachNotificationSentOnce`; `givenCrashAfterSmtpAccepted_whenLeaseExpires_thenResentWithSameMessageId`; `givenSmtpSlowerThanReadTimeout_whenSending_thenTimeoutAndRetried`; `givenTickBudgetExceeded_whenLoopRuns_thenNoNewItemStarted`; `givenDeactivatedOrganization_whenSending_thenSkipped`; `givenEmailDisabled_whenEnqueued_thenSkippedAndInAppVisible`; `givenSending_whenLogsCaptured_thenNoBodyOrRecipientListLogged`; `givenNoTransactionOpen_whenSending_thenAsserted` (spy). HTTP: `givenAdmin_whenListNotifications_then200NewestFirst`.

#### K. Documentation and ADR
`docs/billing.md` (notification list); `docs/configuration.md`; dependency admission record.

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.billing.*'`; `clean check bootJar`; `nft -c -f deploy/egress/hookrelay-egress.nft`; `python3 scripts/verify-compose-prod.py`. Evidence: red run; licence review note for the mail dependency.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. No email is sent inside a database transaction (spy assertion).
3. Each notification is emailed at least once; it is resent only after a crash or lease expiry, always with the same `Message-ID`, and two healthy instances never both send it (tests). No exactly-once claim is made (AGENTS.md sections 1.10 and 16).
4. Mail dependency admitted with a recorded licence decision, or not added (HTTP adapter).
5. `clean check bootJar` green.

#### N. Risk, rollback, scope
Risk MEDIUM (new egress, personal data in emails). Rollback: `BILLING_EMAIL_ENABLED=false`. Not here: marketing email, digest emails.

---

### Step B.5 — Razorpay integration: REST client, checkout, signature verification, webhook receiver, inbox and command outbox

**Effort:** L · **Risk:** HIGH · **Independent review:** required · **ADR:** ADR-034

#### A. Objective
Let an owner subscribe an organization to a paid plan through Razorpay Checkout; receive Razorpay webhooks safely (authentic, deduplicated, replay-bounded, acknowledged within Razorpay's 5-second window); apply subscription state changes idempotently and in any arrival order; make every Razorpay API call outside database transactions through a leased command outbox.

#### B. Preconditions
B.1 to B.4 merged. A Razorpay account in **test mode** with: the three paid plans created in the Razorpay Dashboard (monthly, interval 1, amounts equal to the catalogue), a webhook pointing at `https://<api host>/v1/billing/razorpay/webhooks` subscribed to the events of Section 5.3 plus `invoice.paid`, `invoice.expired`, `refund.processed`, a webhook secret, and API keys. Creating these is an operator task (the agent never creates accounts or keys); their IDs and secrets enter through `deploy/.env.prod` and the secrets directory.

#### C. Existing implementation (verify on the branch before writing)
`auth/ApiKeyAuthenticationFilter` (default-deny for every path except the console prefix after A.2); `AdmissionPath`; `RequestBodySizeLimitFilter` (264 KiB); the HttpClient 5 dependency; Jackson 3 (`tools.jackson.*`) configured by Boot; the outbox lease pattern (`outbox/OutboxStore`); B.4's `BillingEventsLoop`.

#### D. Files
Create (`com.hookrelay.billing`):
- `BillingProperties.Razorpay` (the nested record of B.2's `BillingProperties` for the `hookrelay.billing.razorpay.*` keys of Section 8; `planIds` map; compact-constructor validation; `toString` omits secrets). There is no separate properties class for Razorpay, so `ignoreUnknownFields = false` on `hookrelay.billing` stays correct.
- `razorpay/RazorpayClient` — `RestClient` with `HttpComponentsClientHttpRequestFactory` (connect 3 s, response 10 s, no redirects), base URL from configuration, HTTP Basic with key ID and key secret, JSON via the Boot `JsonMapper`; methods `createSubscription`, `fetchSubscription`, `cancelSubscription(id, boolean atCycleEnd)`, `fetchPlan`; B.6 adds `updateSubscription`; B.7 adds `createInvoice`, `fetchInvoice`, `listInvoices`, `cancelInvoice`. Error mapping: HTTP 4xx → `RazorpayRejectedException(errorCode)` (permanent; the Razorpay `error.code` is a bounded string), 429/5xx/timeouts/IO → `RazorpayUnavailableException` (retryable). Response bodies read at most 1 MiB. Logs carry operation name, HTTP status and Razorpay error code only.
- `razorpay/RazorpayModels` — records for the request and response shapes used (`RazorpaySubscription(id, status, planId, customerId, currentStart, currentEnd, startAt, chargeAt, hasScheduledChanges, notes)`, `RazorpayPlan(id, period, interval, item(amount, currency))`, `RazorpayPayment(id, amount, currency, status, method)`), snake_case mapping, unknown properties ignored (forward compatibility of a third-party API is the documented reason).
- `razorpay/RazorpaySignatures` — `boolean webhookSignatureValid(byte[] rawBody, String header, List<String> secrets)` and `boolean checkoutSignatureValid(String paymentId, String subscriptionId, String signature, String keySecret)`: `javax.crypto.Mac` HMAC-SHA256, lower-case hex, `MessageDigest.isEqual` on ASCII bytes, header trimmed and lower-cased, length checked (64) before comparison.
- `api/RazorpayWebhookController` (`POST /v1/billing/razorpay/webhooks`, `consumes = application/json`, `@RequestBody byte[]`).
- `application/WebhookInboxService`, `application/WebhookProcessor`, `application/SubscriptionSnapshotApplier` (state changes and the snapshot fields rule of Section 5.6 from a fetched subscription, including the default spend cap at activation through `SpendCapService.apply`; B.6 completes the trial transitions), `repository/SubscriptionSnapshotRepository` (per-subscription provider ordering and durable refetch intent), `application/BillingCommandService` (enqueue with the target keys of H.6, `ON CONFLICT (kind, target_id) DO NOTHING`), `application/BillingCommandWorker`, `application/CheckoutService`, `application/CheckoutExpiryJob` (housekeeping, H.8), `application/RazorpayPlanVerifier`, `api/CheckoutConsoleController`, DTOs.
- `domain/BillingCommandKind` (`CREATE_SUBSCRIPTION`, `CANCEL_SUBSCRIPTION_AT_CYCLE_END`, `CANCEL_SUBSCRIPTION_NOW`, `UPDATE_SUBSCRIPTION_PLAN`, `CANCEL_SCHEDULED_CHANGE`, `CREATE_OVERAGE_INVOICE`, `REISSUE_OVERAGE_INVOICE`, `CANCEL_INVOICE`; the handlers of the last four kinds arrive in B.6 and B.7, the CHECK lists all of them now so that no later migration changes it), `domain/CheckoutStatus`, `domain/BillingAccountStateMachine` (pure transition function of Section 5.6; B.5 wires T3, T5, T6, T6b, T7, T10, T14).
- Test support: `backend/src/test/java/com/hookrelay/testsupport/razorpay/RazorpayStub` (loopback `com.sun.net.httpserver` emulating the endpoints used, with scripted statuses, latency and failures; signs webhook bodies with a test secret and posts them to the application).
- Migration `V<next>__razorpay_checkout_inbox_commands.sql`.
Change: `ApiKeyAuthenticationFilter` (when `hookrelay.billing.razorpay.enabled=true`, the resolved path equals `/v1/billing/razorpay/webhooks` **and** the method is POST: pass through without API key, rate limit or tenant context; every other method on that path keeps the normal 401), `BillingEventsLoop` (per tick: at most 5 webhooks, then at most 5 commands, then at most 5 notifications, a 30 s tick budget after which no new item starts, and the 120 s lease of Section 8 for all three claims), A.8's action list (`checkout-start`: 10 per organization per hour, PROPOSED), `ProductionConfigurationGuard` rule `CFG-BILL-RAZORPAY`, metrics `hookrelay.billing.webhooks{outcome}`, `hookrelay.billing.webhook_processing{outcome=processed|ignored|unmatched|unknown_plan|currency_mismatch|superseded|failed|retried}`, `hookrelay.billing.subscription_anomalies{kind=paused|resumed|unrequested_cancel|superseded_checkout_active|non_card_foreign_currency}` (the last raised from B.9 on, B.9 H.2), `hookrelay.billing.commands{kind,outcome}`, `hookrelay.billing.razorpay_requests{operation,outcome}` and the gauge `hookrelay.billing.plan_verification_failed` (introduced here, catalogued in B.8), `application.yml`, `deploy/compose.prod.yml` (env, secrets), `deploy/.env.prod.example`, `render-secrets.sh`, the exception handler, `docs/openapi.yaml`, `OpenApiContractTest`, matrix test, `docs/architecture.md` (ADR-034), `docs/dependency-review.md` (decision not to use the SDK).

#### E. Database
```sql
-- Razorpay checkout, webhook inbox, command outbox and payment ledger (step B.5, ADR-034).
-- Locks taken: CREATE TABLE on new tables only; their foreign keys take SHARE ROW EXCLUSIVE on
-- billing_accounts, billing_plans, users and organizations until commit (blocks writes to those
-- tables, such as billing changes, user provisioning and organization creation, for the migration's
-- duration; ingestion only reads billing_accounts and is not blocked). billing_accounts itself is
-- not altered: its pending-subscription and snapshot columns exist since B.1. Rollback: additive.
SET LOCAL lock_timeout = '5s';

CREATE TABLE billing_checkouts (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES billing_accounts(organization_id),
    plan_code VARCHAR(32) NOT NULL REFERENCES billing_plans(code),
    -- The plan's currency (D-B18), equal to the account's billing currency when created (H.4); the
    -- composite foreign key keeps it equal to the plan's. Amounts below are in its minor unit.
    currency CHAR(3) NOT NULL CHECK (currency IN ('INR', 'USD')),
    idempotency_key VARCHAR(128) NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9._:-]{1,128}$'),
    -- sha256 hex of the canonical request (planCode, billingName, billingEmail, requestedSpendCap presence and value): same key, other body -> 409.
    request_fingerprint CHAR(64) NOT NULL CHECK (request_fingerprint ~ '^[a-f0-9]{64}$'),
    requested_by_user_id UUID NOT NULL REFERENCES users(id),
    requested_spend_cap_set BOOLEAN NOT NULL DEFAULT FALSE,
    requested_spend_cap_minor BIGINT CHECK (requested_spend_cap_minor IS NULL OR requested_spend_cap_minor BETWEEN 0 AND 100000000000),
    spend_cap_revision_at_request BIGINT NOT NULL CHECK (spend_cap_revision_at_request >= 0),
    CONSTRAINT ck_checkout_requested_cap CHECK (requested_spend_cap_set OR requested_spend_cap_minor IS NULL),
    CONSTRAINT fk_checkout_plan_currency FOREIGN KEY (plan_code, currency)
        REFERENCES billing_plans (code, currency),
    status VARCHAR(24) NOT NULL CHECK (status IN ('CREATING', 'READY', 'CLIENT_VERIFIED',
        'AUTHENTICATED', 'FAILED', 'EXPIRED', 'SUPERSEDED')),
    start_at TIMESTAMPTZ,
    razorpay_subscription_id VARCHAR(64),
    failure_code VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_checkout_idempotency UNIQUE (organization_id, idempotency_key),
    CONSTRAINT uq_checkout_subscription UNIQUE (razorpay_subscription_id),
    CONSTRAINT ck_checkout_has_subscription CHECK (
        status IN ('CREATING', 'FAILED', 'SUPERSEDED', 'EXPIRED') OR razorpay_subscription_id IS NOT NULL)
);
CREATE INDEX idx_checkouts_open_expiry ON billing_checkouts (expires_at)
    WHERE status IN ('CREATING', 'READY', 'CLIENT_VERIFIED');
CREATE UNIQUE INDEX uq_checkout_open_per_organization ON billing_checkouts (organization_id)
    WHERE status IN ('CREATING', 'READY', 'CLIENT_VERIFIED');

-- D-B18: a checkout is created in the account's billing currency (H.4 checks first and answers 409;
-- this trigger is the backstop). It is checked when the row is written, not on account changes: the
-- currency change rule (B.1 H) refuses while a checkout is open, and a terminal checkout keeps the
-- currency it was created in after a later, legitimate change.
CREATE FUNCTION hookrelay_check_checkout_currency() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM billing_accounts a
                   WHERE a.organization_id = NEW.organization_id AND a.billing_currency = NEW.currency) THEN
        RAISE EXCEPTION 'checkout currency % is not the billing currency of the organization', NEW.currency
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER trg_billing_checkouts_currency
    BEFORE INSERT OR UPDATE OF organization_id, currency ON billing_checkouts
    FOR EACH ROW EXECUTE FUNCTION hookrelay_check_checkout_currency();

CREATE TABLE razorpay_webhook_events (
    event_id VARCHAR(64) PRIMARY KEY CHECK (event_id ~ '^[A-Za-z0-9_-]{1,64}$'),
    -- Two to four dot-separated segments (for example payment.dispute.created, supported from B.9);
    -- unsupported types are stored as IGNORED / UNSUPPORTED_TYPE and answered 200, never rejected.
    event_type VARCHAR(132) NOT NULL CHECK (event_type ~ '^[a-z_]{2,32}(\.[a-z_]{2,32}){1,3}$'),
    event_created_at TIMESTAMPTZ,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    payload_sha256 CHAR(64) NOT NULL CHECK (payload_sha256 ~ '^[a-f0-9]{64}$'),
    status VARCHAR(16) NOT NULL DEFAULT 'RECEIVED'
        CHECK (status IN ('RECEIVED', 'IN_FLIGHT', 'PROCESSED', 'IGNORED', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_until TIMESTAMPTZ,
    organization_id UUID REFERENCES organizations(id),
    outcome_code VARCHAR(48),
    processed_at TIMESTAMPTZ
);
CREATE INDEX idx_razorpay_webhooks_due ON razorpay_webhook_events (available_at)
    WHERE status IN ('RECEIVED', 'IN_FLIGHT');
CREATE INDEX idx_razorpay_webhooks_received ON razorpay_webhook_events (received_at);

-- Per-subscription provider ordering guard (snapshot fields rule (7)); no fetch timestamp ordering.
CREATE TABLE razorpay_subscription_snapshots (
    subscription_id VARCHAR(64) PRIMARY KEY CHECK (subscription_id ~ '^[A-Za-z0-9_]{1,64}$'),
    organization_id UUID NOT NULL REFERENCES billing_accounts(organization_id),
    paid_count BIGINT CHECK (paid_count >= 0),
    current_end TIMESTAMPTZ,
    charge_at TIMESTAMPTZ,
    status VARCHAR(16) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0 CHECK (revision >= 0),
    refetch_required BOOLEAN NOT NULL DEFAULT FALSE,
    applied_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE billing_commands (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES billing_accounts(organization_id),
    kind VARCHAR(40) NOT NULL CHECK (kind IN ('CREATE_SUBSCRIPTION', 'CANCEL_SUBSCRIPTION_AT_CYCLE_END',
        'CANCEL_SUBSCRIPTION_NOW', 'UPDATE_SUBSCRIPTION_PLAN', 'CANCEL_SCHEDULED_CHANGE',
        'CREATE_OVERAGE_INVOICE', 'REISSUE_OVERAGE_INVOICE', 'CANCEL_INVOICE')),
    -- Target keys (H.6): checkout ID; subscription ID; <subscription ID>:<scheduled_change_at epoch>;
    -- statement ID; <statement ID>:<reissue number>; invoice ID.
    target_id VARCHAR(96) NOT NULL,
    params JSONB NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(params) = 'object' AND octet_length(params::text) <= 2048),
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'IN_FLIGHT', 'SUCCEEDED', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_until TIMESTAMPTZ,
    locked_by VARCHAR(80),
    last_attempt_started_at TIMESTAMPTZ,
    last_error_code VARCHAR(64),
    result_ref VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ,
    CONSTRAINT uq_billing_command_target UNIQUE (kind, target_id)
);
CREATE INDEX idx_billing_commands_due ON billing_commands (available_at)
    WHERE status IN ('PENDING', 'IN_FLIGHT');

CREATE TABLE billing_payments (
    id VARCHAR(64) PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES billing_accounts(organization_id),
    kind VARCHAR(24) NOT NULL CHECK (kind IN ('SUBSCRIPTION_CHARGE', 'INVOICE_PAYMENT', 'REFUND')),
    -- Charged amount and currency from Razorpay's payment entity (D-B18); the INR settlement of an
    -- international payment is not recorded here (VERIFY AT IMPLEMENTATION, Section 15).
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency CHAR(3) NOT NULL CHECK (currency IN ('INR', 'USD')),
    -- TRUE when the payment's currency differs from its subscription's plan or its statement (H.2,
    -- B.7 H.4): still recorded in its own currency so the ledger is complete, but never linked to a
    -- statement (B.7 CHECK) and never counted in a balance; the B.8 runbook refunds or reconciles it.
    currency_mismatch BOOLEAN NOT NULL DEFAULT FALSE,
    razorpay_status VARCHAR(24) NOT NULL,
    razorpay_subscription_id VARCHAR(64),
    razorpay_invoice_id VARCHAR(64),
    refunded_payment_id VARCHAR(64),
    occurred_at TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    source_event_id VARCHAR(64), -- null for reconciliation-derived provider facts
    -- Target of the composite foreign keys that keep a refund (below) and, from B.7, a statement link
    -- in the payment's own currency, so the ledger never mixes currencies.
    CONSTRAINT uq_billing_payments_id_currency UNIQUE (id, currency),
    CONSTRAINT ck_payment_refund_link CHECK ((kind = 'REFUND') = (refunded_payment_id IS NOT NULL)),
    -- A refund is in the currency of the payment it refunds.
    CONSTRAINT fk_payment_refund_currency FOREIGN KEY (refunded_payment_id, currency)
        REFERENCES billing_payments (id, currency)
);
CREATE INDEX idx_billing_payments_org_occurred ON billing_payments (organization_id, occurred_at DESC);
-- B.7 adds the statement link and pending_refunds; payment facts remain deduplicated by provider ID.
```
(No statement alters `billing_accounts`: every column B.5 to B.7 need was created by B.1, before ingestion read the table.)

#### F. API
| Operation | Auth | Request | Success | Errors |
|---|---|---|---|---|
| `POST /v1/billing/razorpay/webhooks` | none (`security: []`); HMAC | headers `X-Razorpay-Signature` (64 hex), `X-Razorpay-Event-Id` (`^[A-Za-z0-9_-]{1,64}$`); raw JSON body (≤ 264 KiB, the global cap) | 200, empty body, for every stored, duplicate or stale-but-authentic event | 400 (missing or malformed headers, body not a JSON object, no `event` field), 401 `webhook-signature-invalid`, 413, 500, 503 |
| `POST /v1/console/organizations/{organizationId}/billing/checkouts` | BILLING_MANAGE | header `Idempotency-Key` (required, `^[A-Za-z0-9._:-]{1,128}$`); `{"planCode": string, "billingName": 3..50 chars (Razorpay's customer-name rule), "billingEmail": email ≤ 64 chars (Razorpay's rule), "requestedSpendCap"?: {"spendCapMinor": integer 0..100000000000 or null}}` (minor units of the plan's currency); unknown JSON properties are ignored like the rest of the console API | 202 `{"checkout": Checkout}`; a repeat with the same key and the same body returns 200 with the same checkout | 400, 401, 403, 404, 409 `billing-state-conflict` (state not FREE or TRIALING, plan not purchasable, plan priced in a currency other than the account's `billingCurrency`, checkout unavailable because plan verification failed), 409 `about:blank` "Idempotency-Key was already used with a different request" (same key, different fingerprint; the pattern of `IdempotencyConflictException`), 429 `console-rate-limited` (A.8 action `checkout-start`, 10 per organization per hour, PROPOSED, with `Retry-After`) |
| `GET /v1/console/organizations/{organizationId}/billing/checkouts/{checkoutId}` | BILLING_MANAGE | — | 200 `Checkout {id, status, planCode, currency "INR"\|"USD", startAt, expiresAt, razorpayKeyId (READY or later), razorpaySubscriptionId (READY or later)}` | 401, 403, 404 |
| `POST /v1/console/organizations/{organizationId}/billing/checkouts/{checkoutId}/verify` | BILLING_MANAGE | `{"razorpayPaymentId": ^pay_[A-Za-z0-9]{1,40}$, "razorpaySignature": 64 hex}` | 200 `Checkout` (status `CLIENT_VERIFIED`) | 400 (shape, or "Checkout signature is not valid"), 401, 403, 404, 409 (not READY) |

The webhook route is documented under tag `billing-webhooks` with the note that only Razorpay calls it. **VERIFY AT IMPLEMENTATION** the event-ID format and header capitalisation on a real test-mode delivery (https://razorpay.com/docs/webhooks/validate-test.md) and relax the pattern only as far as observed.

#### G. Configuration
Section 8 `hookrelay.billing.razorpay.*` (bound by the nested record `BillingProperties.Razorpay`; `ignoreUnknownFields = false` on the whole tree). `prod`: `CFG-BILL-RAZORPAY` (enabled ⇒ key ID, key secret, webhook secret and the plan IDs of every active paid INR plan present, extended by B.9 to other currencies only when international billing is enabled; key-ID prefix matches mode). Secrets as files. Backend egress to `api.razorpay.com:443` is allowed by R8.3's policy (public 443); no rule change.

#### H. Behaviour
**H.1 Webhook receipt** (request thread, one short transaction, no outbound call): (1) headers present and well-formed, else 400; (2) signature valid against the current or previous secret, else 401 (metric `hookrelay.billing.webhooks{outcome="invalid_signature"}`, WARN log with event ID only); (3) parse the body with the Boot mapper as a tree; `event` (string) and `created_at` (epoch seconds) read; (4) `INSERT INTO razorpay_webhook_events (…) VALUES (…) ON CONFLICT (event_id) DO NOTHING`; a conflict with a different `payload_sha256` increments `outcome="conflicting_duplicate"`; (5) an event older than `webhook-max-age` is stored with `status = 'IGNORED'`, `outcome_code = 'STALE'`; an event type outside the supported set (the subscription events of Section 5.3 plus B.7's `invoice.paid`, `invoice.expired`, `refund.processed` and, from B.9, the `payment.dispute.*` events of B.9 H.6) is stored with `status = 'IGNORED'`, `outcome_code = 'UNSUPPORTED_TYPE'` (an operator who subscribes to more events never causes a 500, which would make Razorpay retry for 24 hours and then disable the webhook); (6) 200. Steps 1 to 6 touch no other table, so the answer stays far inside Razorpay's 5-second window.

**H.2 Webhook processing** (`WebhookProcessor` in `BillingEventsLoop`): claim up to 5 rows (`events-loop.items-per-kind`) `RECEIVED` or lease-expired `IN_FLIGHT` ordered by `received_at` (`FOR UPDATE SKIP LOCKED`, set `IN_FLIGHT`, `locked_until = now() + events-loop.lease` (120 s), `attempts + 1`), commit. For each, outside any transaction: resolve the entity ID (`payload.subscription.entity.id`, or `payload.invoice.entity.id` / `payload.refund.entity.id` for B.7's types), **fetch the current entity from Razorpay** (the snapshot, not the event body, decides state). Then one transaction, lock order of Section 5.6: from B.7 on, if recording a charge or refund/invoice payment, acquire the provider-payment advisory lock before any organization/account locks (B.7 H.4/H.5); find the billing account by `razorpay_subscription_id`, `pending_subscription_id` or the checkout's subscription ID (matching rules for invoices and refunds in B.7 H.4); lock the organization row `FOR NO KEY UPDATE`, then the account `FOR NO KEY UPDATE`, then the subscription's row in `razorpay_subscription_snapshots` (`INSERT … ON CONFLICT DO NOTHING` with `status = 'unknown'`, revision zero, then `SELECT … FOR UPDATE`); for every matched `subscription.charged`, independently of snapshot recency, validate the signed `payload.payment.entity` and compare its `currency` with the subscribed plan's currency, which is the account's `billing_currency`; a different currency changes no state, but the payment is still recorded (below) with `currency_mismatch = true`, so the money ledger stays complete in exactly this anomaly; the inbox row is `PROCESSED` with `outcome_code = 'CURRENCY_MISMATCH'`, `webhook_processing{outcome="currency_mismatch"}` and `reconciliation_mismatches{check="subscription"}` raise the reconciliation alert, and the B.8 runbook's currency-mismatch procedure applies (refund or manual reconciliation); insert its Razorpay payment ID into `billing_payments` as `SUBSCRIPTION_CHARGE` with the entity's amount and currency (and the mismatch flag) (`INSERT … ON CONFLICT (id) DO NOTHING`; verify a conflicting ID has the same kind and organization or raise a reconciliation mismatch, never overwrite), under the same transaction and inbox-attempt fence; invoke the provider ordering algorithm below. Strictly older comparable snapshots skip only state application (`SUPERSEDED_SNAPSHOT`); equal or incomparable snapshots persist refetch intent instead of finalizing the state decision; the first snapshot (revision zero) or a newer comparable snapshot updates the progress vector and revision and `SubscriptionSnapshotApplier.apply(account, snapshot, eventType)` computes the legal transition (or none); append history, audit (`actor_type SYSTEM`, actions `BILLING_SUBSCRIPTION_ACTIVATED`, `BILLING_PAST_DUE`, `BILLING_DOWNGRADED`, …), notifications; mark the event `PROCESSED` with the organization only once the ordering decision is complete; an outstanding refetch remains durable. No matching account → `IGNORED`/`UNMATCHED` (metric). `RazorpayUnavailableException` → back to `RECEIVED` with `available_at = now() + min(2^attempts × 10 s, 1 h)`; after 20 attempts `FAILED` (alert, runbook). Every finalization of an inbox row is fenced on `status = 'IN_FLIGHT' AND attempts = ?` (the claimant's attempt number), like the command worker. The B.6 and B.7 jobs that fetch and apply snapshots use the same per-subscription provider-ordering rule and lock order.

**Provider ordering (maintainer D2, 2026-12-04).** Compare `paid_count`, `current_end`, `charge_at` and the status position within the verified provider subscription lifecycle, per subscription. VERIFY AT IMPLEMENTATION the exact field semantics, nullable/reset behavior and legal transitions at https://razorpay.com/docs/api/payments/subscriptions/fetch-subscription/ ; only use fields proven monotonic for that lifecycle/epoch. Statuses that can recur (such as active and pending) are not a global numeric order; only proven forward transitions within the same cycle are comparable. A vector is strictly newer when no comparable dimension moves backward and at least one moves forward; strictly older when the reverse holds; missing, reset, conflicting or ambiguous dimensions make it incomparable. Equal or incomparable results must not be discarded: set `refetch_required=true` under the snapshot lock, record the revision and keep the inbox event recoverable (`RECEIVED` with bounded backoff). Schedule one coalesced bounded refetch per comparison episode using the existing leased billing worker; the provider call is outside any transaction. On return take organization/account/snapshot locks and apply the freshly refetched provider state through the legal state machine, even if equal/incomparable, provided the captured revision still matches and it is not provably older. Increment revision on application, clear the flag and finalize the inbox fence. If a concurrent application advanced revision, recompare against the current vector; do not apply a provably older state, and persist a new coalesced reconciliation episode for unresolved ambiguity, with bounded attempts and alert on exhaustion. Never loop on equal results of the same episode, and never use request start/return times as ordering evidence. Jobs in B.6/B.7 and checkout expiry use the same guard and durable refetch path; no destructive expiry/dunning transition is based on an unresolved snapshot. Record the signed payment fact independently of state ordering.

**H.3 Snapshot mapping** (B.5 part; every case also applies the snapshot fields rule of Section 5.6, which sets `razorpay_customer_id` from `customer_id` on the first snapshot that carries it — Razorpay fills `customer_id` only after authorisation, and Create Subscription has no customer parameter): `active` → T3/T5 (plan from the reverse `planIds` map; unknown plan ID → `IGNORED`/`UNKNOWN_PLAN` and alert; a plan whose currency differs from the account's `billing_currency`, which a checkout cannot create (H.4), → no transition, `IGNORED`/`CURRENCY_MISMATCH`, `CANCEL_SUBSCRIPTION_NOW` (`ON CONFLICT DO NOTHING`) and the reconciliation alert) and T7; `pending`/`halted` → T6 (from ACTIVE), T6b (from PAST_DUE) and T12 (from TRIALING, B.6); `cancelled`/`completed`/`expired` of the account's current subscription → T10 (from CANCELLING) or T14 (from ACTIVE/PAST_DUE, reason `SUBSCRIPTION_ENDED`; `subscription_anomalies{kind="unrequested_cancel"}` and alert when no HookRelay cancel command exists); of the pending subscription → T16 (B.6); `authenticated` → checkout `AUTHENTICATED`, `pending_subscription_id`/`pending_subscription_status`/`pending_subscription_start_at` (from `start_at`) when TRIALING, `payment_method` from the payment in the payload, `razorpay_customer_id`; `paused`/`resumed` (HookRelay never pauses) → no state change, `subscription_anomalies{kind}` and alert; any other combination → no change, `outcome_code = 'NO_TRANSITION'`. For a deactivated organization the rule of Section 5.6 applies. **Superseded and expired checkouts are never matched for a transition**: a snapshot of a subscription whose only match is a `SUPERSEDED` or `EXPIRED` checkout changes no state; if it is `authenticated` or `active` (the customer may have been charged), it records `outcome_code = 'SUPERSEDED_CHECKOUT_ACTIVE'`, enqueues `CANCEL_SUBSCRIPTION_NOW` (`ON CONFLICT DO NOTHING`), raises `subscription_anomalies{kind="superseded_checkout_active"}` and an alert, and the B.8 runbook's refund procedure applies.

**H.4 Checkout**: the A.8 action quota `checkout-start` is **charge-on-attempt**: it is charged in its own statement before the transaction (like `invitation-accept` in `docs/AUTH_PLAN.md` A.8), so every attempt counts whether or not the transaction later succeeds, and an exhausted quota returns 429 before any lock is taken. Then one transaction, lock order of Section 5.6 (organization row `FOR NO KEY UPDATE` with `deactivated_at IS NULL`, else 404; billing account `FOR NO KEY UPDATE`): an existing checkout with the same `(organization_id, idempotency_key)` → same `request_fingerprint` returns it (200), a different fingerprint → 409 "Idempotency-Key was already used with a different request"; state FREE or TRIALING, plan paid, active, has a Razorpay plan ID, verifier OK, and the plan's `currency` equals the account's `billing_currency` (D-B18; detail "This plan is priced in <plan currency>; the organization is billed in <billing currency>."; exercised with USD plans in B.9), else 409 `billing-state-conflict`; an open checkout with the same canonical request and not expired → return it (idempotent); a different canonical request (including a changed requested cap) in `CREATING` or `READY` → `SUPERSEDED` (allowed from `CREATING` without a subscription ID; if it has one, `CANCEL_SUBSCRIPTION_NOW` for it, enqueued `ON CONFLICT DO NOTHING`; Razorpay also expires it at `expire_by`); an open checkout in `CLIENT_VERIFIED` (the customer may already have paid) is **never** superseded → 409 `billing-state-conflict`, detail "A payment for another checkout is being processed; try again when it completes"; write `billing_name` and `billing_email` to the billing account (the latest checkout's contact is kept; B.4 adds `billing_email` to the recipients and F.8 pre-fills Razorpay Checkout with them); validate the optional `requestedSpendCap` object (omitted means use default/current owner preference, present means its `spendCapMinor` field is required and may be null for explicit removal); persist its presence, value and the locked account's `spend_cap_revision` with the checkout and include all three request fields plus presence/value in the canonical fingerprint (revision is server-side, not fingerprinted); insert the checkout (`CREATING`, `currency` = the plan's currency, `expires_at = now() + checkout-expiry`, `start_at = trial_ends_at` when TRIALING); enqueue `CREATE_SUBSCRIPTION` (target = checkout ID); audit `BILLING_CHECKOUT_STARTED`; 202. The worker then calls `POST /v1/subscriptions` with `plan_id`, `total_count` (configuration), `quantity: 1`, `customer_notify: true`, `start_at` (epoch seconds, only when set **and** at least 1 hour in the future at the time of the call; Razorpay rejects a `start_at` earlier than the current time, and command retries can back off for hours, so when `trial_ends_at < now() + 1 h` the worker omits `start_at` — the subscription starts immediately after authorisation and the remaining trial minutes are forfeited — and records `params.start_at_omitted = true` and an audit detail), `expire_by` (epoch of `expires_at`), `notes {organization_id, checkout_id}`. Finalization is fenced: `UPDATE billing_checkouts SET status = 'READY', razorpay_subscription_id = ? WHERE id = ? AND status = 'CREATING'`; zero rows updated (the checkout was superseded or expired meanwhile) → enqueue `CANCEL_SUBSCRIPTION_NOW` for the new subscription and finalize the command as succeeded, so a late success never resurrects a checkout or breaks `uq_checkout_open_per_organization`. A duplicate subscription created by a retried command is harmless: it is never authorised and expires at `expire_by`; the checkout adopts the last created ID while still `CREATING`. The BFF polls `GET …/checkouts/{id}` (every 1 s, at most 30 s) and opens Razorpay Checkout with `key` = `razorpayKeyId` and `subscription_id`. An AUTHENTICATED checkout backing a pending subscription is retained and cannot be superseded or purged until that subscription activates or terminates; activation uses the matching subscription's checkout, not the newest checkout.

**H.5 Verify**: recompute `HMAC_SHA256(razorpay_payment_id + "|" + razorpay_subscription_id, key_secret)` (formula verified, Section 5.3) and compare in constant time; success → `CLIENT_VERIFIED` (informational: the UI shows "processing"; the webhook stays the source of truth for state).

**H.6 Command worker** (`BillingCommandWorker`): claim up to 5 due commands (`events-loop.items-per-kind`; `FOR UPDATE SKIP LOCKED`, set ONLY `status = 'IN_FLIGHT'`, lease `locked_until = now() + events-loop.lease` = 120 s — at least 3 × the 10 s Razorpay response timeout — `locked_by` = instance ID, `attempts = attempts + 1`, returning the command row with its **untouched prior `last_attempt_started_at`**; never overwrite `last_attempt_started_at` on claim), commit. For handlers that evaluate a prior attempt fence (specifically B.7 H.3's `overage-invoice.retry-quiet-period`), check the fence against that preserved prior `last_attempt_started_at` first — if deferred, run a fenced reschedule back to `PENDING` restoring the prior `attempts` (`attempts = GREATEST(0, attempts - 1)`), clearing lease columns, setting `available_at = ?`, and keeping `last_attempt_started_at` unchanged. Otherwise, right before issuing any Razorpay call for this attempt (outside the provider HTTP call, in its own short committed transaction), stamp `UPDATE billing_commands SET last_attempt_started_at = clock_timestamp() WHERE id = ? AND status = 'IN_FLIGHT' AND locked_by = ? AND attempts = ?` (zero rows updated → abort because lease was reclaimed), then call Razorpay outside any transaction, then finalize fenced by `status = 'IN_FLIGHT' AND locked_by = ? AND attempts = ?` (a command reclaimed after a lease expiry is finalized only by its latest claimant). Retryable failures back off (`min(2^attempts × 30 s, 6 h)`, `FAILED` after 12 attempts); permanent failures (`RazorpayRejectedException`) `FAILED` immediately with the error code; both raise `hookrelay.billing.commands{kind,outcome}` and, for checkout commands, set the checkout `FAILED` (fenced on `status = 'CREATING'`). **Target keys** (unique `(kind, target_id)`): `CREATE_SUBSCRIPTION` → checkout ID; `CANCEL_SUBSCRIPTION_AT_CYCLE_END`, `CANCEL_SUBSCRIPTION_NOW`, `CANCEL_SCHEDULED_CHANGE` → subscription ID; `UPDATE_SUBSCRIPTION_PLAN` → `<subscription ID>:<scheduled_change_at epoch seconds>` (so a second plan change on the same subscription in a later cycle is a new command); `CREATE_OVERAGE_INVOICE` → statement ID; `REISSUE_OVERAGE_INVOICE` → `<statement ID>:<n>` (n = 1, 2, …); `CANCEL_INVOICE` → invoice ID. Every enqueue is `INSERT … ON CONFLICT (kind, target_id) DO NOTHING`: a second request for the same target (for example T8 and T13 both cancelling one subscription) is a no-op. An operator **reset** of a `FAILED` command (B.8 runbook) is `UPDATE billing_commands SET status = 'PENDING', attempts = 0, available_at = now(), last_error_code = NULL, locked_until = NULL, locked_by = NULL WHERE id = ? AND status = 'FAILED'` on the same row, never a second insert.

**H.8 Checkout expiry** (`CheckoutExpiryJob`, housekeeping, per-job lease of B.2): checkouts with `expires_at <= now()` and status `CREATING` or `READY` → `EXPIRED` (`UPDATE … WHERE id = ? AND status IN (…)`, batches of 100). A `CLIENT_VERIFIED` checkout past `expires_at` is first resolved from a fetched snapshot of its subscription (per-subscription provider-ordering rule): `authenticated` or `active` → applied as a normal match (T2, T3 or T5), `created` or `expired` → `EXPIRED`. An expired checkout with a subscription ID gets `CANCEL_SUBSCRIPTION_NOW` (`ON CONFLICT DO NOTHING`) unless that subscription is the account's current or pending subscription. `AUTHENTICATED` checkouts never expire (the webhook path owns them).

**H.7 Plan verification** (`RazorpayPlanVerifier`, on `ApplicationReadyEvent` in a background task and daily in housekeeping): for each configured plan ID, `GET /v1/plans/{id}` must return `period = monthly`, `interval = 1`, `item.currency` = the catalogue row's `currency` (INR at launch, USD for B.9's plans), `item.amount = monthly_fee_minor`; any mismatch disables new checkouts (409) and sets gauge `hookrelay.billing.plan_verification_failed`. An active paid INR plan without a configured ID is a verification failure; from B.9, plans in another currency are required and verified only when `international.enabled=true` (otherwise they stay in the catalogue but no account is billed in their currency, so none is offered, B.9 G). Start-up does not fail because Razorpay may be briefly unreachable.

#### I. Security controls and abuse cases
Webhook: forged signature (401), body tampering after signing (401), unexpected event types (stored as ignored, 200, so Razorpay never disables the webhook), replay of an old captured webhook (deduplicated by event ID; a new event ID with an old body cannot be forged without the secret; stale `created_at` ignored; processing reads the live entity so a replay cannot regress state), duplicate deliveries (one row), out-of-order deliveries (snapshot), oversize bodies (413), non-POST methods (normal 401), secret rotation (previous secret accepted until removed). Checkout: only owners; the browser never receives the key secret; checkout signature verified server-side in constant time; a forged `verify` call changes nothing durable. No card or UPI data reaches HookRelay (TB-8, PCI note in B.8). Razorpay credentials only as files; never logged (log-capture tests). The webhook route performs no tenant action before the payload is matched to an account created by HookRelay.

#### J. Tests
Unit: `RazorpaySignaturesTest` — `givenRazorpayDocumentedVector_whenVerified_thenValid` (build the vector with a fixed secret and body and an independently computed HMAC with `openssl dgst -sha256 -hmac` recorded in the test), `givenOneFlippedByte_whenVerified_thenInvalid`, `givenUppercaseHexHeader_whenVerified_thenValid`, `givenWrongLengthHeader_whenVerified_thenInvalidWithoutException`, `givenPreviousSecret_whenVerified_thenValid`, `givenCheckoutSignature_whenComputedForPaymentAndSubscription_thenMatchesDocumentedFormula`; `BillingAccountStateMachineTest` — `@ParameterizedTest` over every (state, snapshot status, event) combination against the Section 5.6 table: `givenStateAndSnapshot_whenApplied_thenLegalTransitionOrNone`; `RazorpayClientTest` (against `RazorpayStub`) — `givenTimeout_whenFetchSubscription_thenUnavailableException`, `given400WithErrorCode_whenCreateSubscription_thenRejectedExceptionWithCode`, `givenResponseOver1MiB_whenRead_thenRejected`, `givenAnyCall_whenLogged_thenNoKeySecret`.
HTTP (`billing/api/RazorpayWebhookHttpIntegrationTest`): *red first* `givenSignedSubscriptionActivated_whenPosted_then200AndAccountActiveAfterProcessing`; `givenInvalidSignature_whenPosted_then401AndNothingStored`; `givenSameEventTwice_whenPosted_thenOneRowAndOneTransition`; `givenActivatedThenPendingDeliveredOutOfOrder_whenProcessed_thenStateFollowsFetchedSnapshot`; `givenTwoSnapshotsFetchedConcurrently_whenOlderAppliedLast_thenStateNotRegressed` (two processors, provider progress proves older); *red first* `givenEarlierFetchReturnsLastWithNewerProviderState_whenApplied_thenNewerStateWins`; `givenEqualOrIncomparableSnapshots_whenCompared_thenOneBoundedRefetchApplied`; `givenConcurrentRevisionChangeDuringRefetch_whenApplied_thenRecomparedWithoutRegression`; `givenNewerSnapshotOfOtherSubscription_whenActivationApplied_thenActivationNotSuppressed` (a superseded checkout's subscription fetched later must not discard the real activation); `givenSupersededCheckoutSubscriptionActivated_whenProcessed_thenNoTransitionCancelEnqueuedAndAlert`; `givenNewPaidAccount_whenActivated_thenDefaultSpendCapSegmentRecorded`; `givenSubscriptionAuthenticated_whenProcessed_thenCustomerIdRecordedFromSnapshot` (the customer ID comes from the stub's subscription, not from fixture SQL); `givenCustomerIdAlreadyDifferent_whenSnapshotApplied_thenNotOverwrittenAndMismatchCounted`; `givenUnsupportedEventType_whenPosted_then200AndIgnored` (`order.paid`, which stays unsupported after B.9); `givenChargedPaymentInOtherCurrency_whenProcessed_thenFlaggedLedgerRowInItsCurrencyNoStateChangeAndAlert`; `givenDeactivatedOrganization_whenLateActivationProcessed_thenNoStateChangeAndCancelEnqueued`; `givenStaleEvent_whenPosted_then200AndIgnored`; `givenNoApiKey_whenPostedToWebhookPath_thenNotAnApiKey401`; `givenGetOnWebhookPath_whenCalled_then401ApiKeyChallenge`; `givenRazorpayFetchFailing_whenProcessed_thenRetriedThenFailedAfterTwentyAttempts`; `givenWebhookReceipt_whenTimed_thenAnsweredWithoutOutboundCall` (asserts the stub received no request before the 200). Checkout (`CheckoutConsoleHttpIntegrationTest`): `givenOwnerOnFreePlan_whenCheckoutStarted_then202AndReadyWithSubscriptionAfterWorker`; `givenSameIdempotencyKey_whenRepeated_thenSameCheckout`; `givenSameIdempotencyKeyDifferentPlan_whenRepeated_then409AndNoNewCheckout`; `givenCreatingCheckout_whenOtherPlanChosen_thenSupersededWithoutSubscription`; `givenClientVerifiedCheckout_whenOtherPlanChosen_then409AndSubscriptionKept`; `givenClientVerifiedCheckoutPastExpiry_whenJobRuns_thenResolvedFromSnapshotNotExpiredBlindly`; `givenCheckoutQuotaCharged_whenTransactionFails_thenAttemptStillCounted`; `givenSupersededCheckout_whenWorkerSucceedsLate_thenNotResurrectedAndSubscriptionCancelled`; `givenOpenCheckoutPastExpiry_whenJobRuns_thenExpired`; `givenTrialEndingWithinOneHour_whenSubscriptionCreated_thenStartAtOmittedAndRecorded`; `givenCheckout_whenStarted_thenBillingContactStoredOnAccount`; `givenCheckoutQuotaExhausted_whenCheckoutStarted_then429ConsoleRateLimited`; `givenAdmin_whenCheckoutStarted_then403`; `givenActiveAccount_whenCheckoutStarted_then409BillingStateConflict`; `givenValidCheckoutSignature_whenVerified_thenClientVerified`; `givenForgedCheckoutSignature_whenVerified_then400AndNoChange`; `givenPlanVerificationFailed_whenCheckoutStarted_then409`; `givenPlanInOtherCurrency_whenCheckoutStarted_then409BillingStateConflict` (a USD plan row inserted in the test only); `givenCheckout_whenCreated_thenCurrencyCopiedFromPlanAndForeignKeyHolds`; `givenCheckoutInOtherCurrencyThanAccount_whenInsertedInSql_thenTriggerRejects`; `givenRefundInOtherCurrencyThanPayment_whenInsertedInSql_thenForeignKeyViolation`; `givenRefundWithoutRefundedPayment_whenInsertedInSql_thenCheckViolation`; `givenRazorpayPlanInOtherCurrency_whenVerified_thenCheckoutsDisabled`. Commands: `givenLeaseExpired_whenTwoWorkersFinalize_thenOnlyLatestClaimantWins`; `givenClaimedCommand_whenClaimed_thenPriorLastAttemptStartedAtPreservedUntilProviderAttempt`; `givenPlanChangedTwiceOnOneSubscription_whenScheduled_thenSecondCommandEnqueued`; `givenCancelRequestedTwice_whenEnqueued_thenOneCommand`; `givenFailedCommand_whenOperatorResets_thenSameRowPendingAndUniqueNotViolated`; `givenNoTransaction_whenRazorpayCalled_thenAsserted` (spy on every `RazorpayClient` method). Lock order: `givenWebhookProcessingAndDeactivationConcurrently_whenRun_thenNoDeadlock` (`Races`). *red first* `givenOlderChargedSnapshotAppliedAfterNewerSnapshot_whenProcessed_thenPaymentRecordedOnceAndStateNotRegressed` (replay same payment ID through another event, assert exactly one SUBSCRIPTION_CHARGE ledger row and PROCESSED/SUPERSEDED_SNAPSHOT). *red first* `givenCheckoutWithLowerCapAndBrowserClosedAfterPayment_whenSubscriptionActivates_thenRequestedOwnerCapAppliedAtomically`; `givenCheckoutRequestedCapAndLaterOwnerChange_whenSubscriptionActivates_thenLaterChangeWins` (including explicit reset); `givenCheckoutWithoutRequestedCapAndNoOwnerPreference_whenSubscriptionActivates_thenDefaultApplied`; `givenExplicitNullCheckoutCap_whenSubscriptionActivates_thenOwnerNoCap`; `givenSameCheckoutKeyAndDifferentRequestedCap_whenRetried_then409`. Billing-currency change: the B.5 tests listed in B.1 J.

#### K. Documentation and ADR
`docs/billing.md` (checkout flow, webhook configuration for the operator, test-mode set-up), `docs/dependency-review.md` (SDK not adopted, Section 12), `deploy/README.md` (Razorpay secrets). Append:

> **ADR-034: Razorpay integration — Subscriptions for the fixed fee, Invoices for overage, REST without the SDK, webhook inbox and command outbox**
>
> *Context.* Razorpay is the payment provider (D-B01). Razorpay Subscriptions charge plans on a schedule with retries and invoices; subscription add-ons, which could have carried metered charges, are deprecated. Razorpay webhooks are signed with HMAC-SHA256 over the raw body, delivered at least once, possibly out of order, and must be answered within 5 seconds. HookRelay's rules forbid network calls inside database transactions.
>
> *Decision.* The monthly plan fee is a Razorpay subscription created per organization at checkout (a future `start_at` keeps a running trial); overage is invoiced after period close (ADR-036). The backend calls Razorpay's REST API with Spring's `RestClient` over HttpClient 5 (no `razorpay-java` SDK), through a command outbox claimed with `FOR UPDATE SKIP LOCKED` and a lease, finalized only by the latest claimant. Webhooks are verified against the current or previous secret with a constant-time comparison, stored in an inbox keyed by Razorpay's event ID (unsupported event types are stored as ignored, never rejected), answered 200 at once, and processed asynchronously; processing fetches the current entity from Razorpay, applies it using the per-subscription provider-data ordering guard and bounded refetch (B.5 H.2), never client fetch timestamps, and applies only legal state-machine transitions, so duplicates, replays, reordering and concurrent processing are harmless. Billing transactions lock the organization row and then the billing account, both `FOR NO KEY UPDATE`, the lock order of ADR-030; superseded or expired checkouts never drive a transition. The Razorpay customer ID is taken from the first subscription snapshot that carries it. Checkout signatures are verified server-side but only the webhook changes durable billing state. Card and UPI details are entered in Razorpay Checkout only. A signed matched subscription charge records its payment independently of snapshot recency; the payment ID deduplicates the ledger while only state application is skipped. The checkout stores the requested spend cap and captured owner revision, applying it atomically at paid activation only if no later owner mutation superseded it.
>
> *Consequences.* Each processed webhook costs one Razorpay API read. Razorpay disables a webhook after 24 hours of failed deliveries, so receipt failures are alerted. The REST surface HookRelay uses is small and pinned by tests against a local stub and by the test-mode run of B.8; Razorpay API changes are caught there. A second payment provider would implement the same command and snapshot interfaces.

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.billing.*' --tests 'com.hookrelay.http.*' --tests 'com.hookrelay.contract.*'`; `clean check bootJar`; `dependencyCheckAnalyze` (no new dependency expected); `python3 scripts/verify-compose-prod.py`; compose smoke. Evidence: red run; signature test vector with the `openssl` command used; a manual test-mode delivery log (maintainer-run, optional here, mandatory in B.8).

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. Webhook receipt makes no outbound call and touches only the inbox table (test).
3. Duplicates, replays and reordering produce exactly the transitions of the fetched snapshots (tests).
4. No Razorpay call inside a transaction (spy over every client method).
5. Credentials never appear in logs, responses or `toString` (tests).
6. `razorpay_customer_id` is set from fetched snapshots and never overwritten; an older snapshot applied after a newer one cannot regress subscription state but independently records a matched charge once (tests).
7. A superseded or expired checkout is never resurrected; the same `Idempotency-Key` with another body returns 409 (tests).
8. OpenAPI documents the webhook and checkout routes with proofs; `clean check bootJar` green; ADR-034 appended.
9. Checkout cap presence/value survive browser closure; activation applies the matched cap in the same transaction, a later owner revision wins, omitted cap defaults only when no OWNER preference remains, and explicit removal remains distinct from omission (J).

#### N. Risk, rollback, scope
Risk HIGH (money, public unauthenticated route). Rollback: `RAZORPAY_ENABLED=false` (the webhook path returns to the normal 401; Razorpay retries for 24 hours, then disables the webhook — re-enable it in the Dashboard after recovery); revert code. Not here: trial and cancellation (B.6), invoices (B.7).

---

### Step B.6 — Trial lifecycle and the billing-account state machine: trial, conversion, cancellation, dunning, scheduled plan change, deactivation guard

**Effort:** M · **Risk:** HIGH · **Independent review:** required · **ADR:** ADR-035

#### A. Objective
Implement the remaining transitions of Section 5.6: 14-day trials without a card (D-B03, D-B08), conversion through checkout during the trial, expiry to FREE, cancellation at cycle end, dunning grace and downgrade, scheduled plan changes, and the rule that an organization with an active paid subscription cannot be deactivated.

#### B. Preconditions
B.5 merged.

#### C. Existing implementation (verify on the branch before writing)
`BillingAccountStateMachine` (B.5, T3/T5/T6/T6b/T7/T10/T14), `SubscriptionSnapshotApplier`, `BillingCommandWorker`, `CheckoutExpiryJob`, `NotificationService`, A.7's `OrganizationDeactivationService`.

#### D. Files
Create: `billing/application/TrialService`, `billing/application/SubscriptionLifecycleService` (cancel, plan change), `billing/application/TrialExpiryJob`, `billing/application/DunningJob`, `billing/application/CancellationFinalizerJob` (housekeeping fallbacks that fetch the subscription when a webhook is overdue), `billing/application/BillingDeactivationGuard` (implements `organization.application.OrganizationDeactivationGuard`, an interface added to `organization` in this step with a default "allow" bean), `billing/api/TrialConsoleController`, `billing/api/SubscriptionConsoleController`, DTOs. `RazorpayClient.updateSubscription(id, planId, scheduleAtCycleEnd)`.
Change: `BillingAccountStateMachine` (T1, T2, T4, T8, T9, T11, T12, T13, T16), `SubscriptionSnapshotApplier`, `BillingCommandWorker` (`UPDATE_SUBSCRIPTION_PLAN` and `CANCEL_SCHEDULED_CHANGE` handlers), `OrganizationDeactivationService` (calls the guard), A.8 action list (`trial-start` 1 per organization per 365 days — the column `trial_consumed` already enforces once; the quota stops bursts; `subscription-cancel` 5 per day; `plan-change` 5 per day; all three charge-on-success, as the first statement inside the operation's transaction), `docs/openapi.yaml`, `OpenApiContractTest`, matrix test, `docs/billing.md`, `docs/architecture.md` (ADR-035).

#### E. Database
None (columns exist since B.1/B.5).

#### F. API
| Operation | Permission | Request | Success | Errors |
|---|---|---|---|---|
| `POST /v1/console/organizations/{organizationId}/billing/trial` | BILLING_MANAGE | `{"planCode": string}` (paid, `trial_days > 0`, in the account's `billingCurrency`) | 200 `BillingAccount` (TRIALING) | 400, 401, 403, 404, 409 `billing-state-conflict` (not FREE, trial already consumed, plan not trial-eligible, plan in another currency (D-B18) or earlier paid interval in current period (Q-B17)), 429 |
| `POST /v1/console/organizations/{organizationId}/billing/subscription/cancel` | BILLING_MANAGE | `{"when": "cycle_end"}` (ACTIVE, T9) or `{"when": "now"}` (PAST_DUE only, T13) | 200 `BillingAccount` (CANCELLING, or FREE for `now`) | 400, 401, 403, 404, 409, 429 |
| `POST /v1/console/organizations/{organizationId}/billing/subscription/plan-change` | BILLING_MANAGE | `{"planCode": string}` (another paid plan in the account's `billingCurrency`) | 202 `BillingAccount` with `scheduledChange` | 400, 401, 403, 404, 409 (not ACTIVE, payment method not `card`, a change already scheduled, plan in another currency), 429 |
| `POST /v1/console/organizations/{organizationId}/deactivate` (A.7, changed) | ORG_DEACTIVATE | as A.7 | as A.7 | adds 409 `billing-state-conflict` when the billing state is TRIALING with a pending subscription or an open `CLIENT_VERIFIED`/`AUTHENTICATED` checkout, ACTIVE or PAST_DUE |

#### G. Configuration
`hookrelay.billing.trial.days` (14), `hookrelay.billing.dunning.grace` (7d).

#### H. Behaviour
Every transaction of this step follows the lock order rule of Section 5.6 (organization row first, then the billing account `FOR NO KEY UPDATE`) and the scheduled-change clearing rule where the table says so.

**H.1 Start trial (T1)**, one transaction: lock the organization row, then the account (both `FOR NO KEY UPDATE`); FREE, `trial_consumed = false`, plan eligible and priced in the account's `billing_currency` (D-B18; the B.1 trigger is the backstop); PROPOSED (Q-B17) check history under the account lock for no billable interval overlapping the current IST period (otherwise 409 `billing-state-conflict`, detail "Start the trial in the next usage period"; no mutation, trial not consumed); set `status = TRIALING`, `plan_code = trial plan`, `trial_plan_code`, `trial_started_at = now()`, `trial_ends_at = now() + trial.days`, `trial_consumed = true`, `event_cap = trial plan included` (spend cap irrelevant during the trial); history `TRIAL_STARTED`; audit; notification `TRIAL_STARTED`.

**H.2 Subscribe during a trial (T2)**: B.5's checkout with `start_at = trial_ends_at` (omitted, with an immediate start, when the trial ends within the hour, B.5 H.4); Razorpay charges ₹5 (auto-refunded) at authorisation and the plan amount at `start_at` (Section 5.3). `subscription.authenticated` → `pending_subscription_id`, `pending_subscription_status`, `pending_subscription_start_at` (shown to the BFF as `pendingSubscription {status, startAt}`); state stays TRIALING (hard cap until conversion). At `start_at` Razorpay activates and charges → `subscription.activated` → T3 (the snapshot fields rule moves the pending ID to `razorpay_subscription_id`). If the first charge fails → `pending` → T12. If the pending subscription is cancelled or expires before activation → T16. For T3/T12 the trial-conversion baseline and checkout cap are persisted under the counter lock in the same activation transaction (Section 5.6).

**H.3 Trial expiry (T4, T16)** (`TrialExpiryJob`, housekeeping; the per-job lease of B.2 makes it exclusive, so it reads batches of 100 candidate IDs without locks and then runs one transaction per account with the lock order of Section 5.6, re-checking the conditions under the locks): accounts in TRIALING with `trial_ends_at <= now()`, no `pending_subscription_id` **and no checkout in `CLIENT_VERIFIED` or `AUTHENTICATED`** → FREE (free plan, free cap), history `TRIAL_ENDED`, notification `TRIAL_ENDED`. With a pending subscription, or an open `CLIENT_VERIFIED`/`AUTHENTICATED` checkout whose `subscription.authenticated` webhook is not processed yet, the job waits up to 6 hours past `trial_ends_at` for the webhook, then fetches the subscription (the checkout's subscription when no pending ID is recorded; a read outside the transaction with the provider-ordering rule of B.5 H.2) and applies the snapshot: `active` → T3, `pending` → T12, `authenticated` → keep waiting (alert after 24 h), `cancelled`/`expired` → T16 and then T4, `created` (the payment was verified in the browser but authentication never completed) → the checkout becomes `EXPIRED` with `CANCEL_SUBSCRIPTION_NOW` (`ON CONFLICT DO NOTHING`), and then T4. Three days before `trial_ends_at` it enqueues `TRIAL_ENDING_3_DAYS` (dedupe key per account). If T4 later leads to T5 in this same period, the paid activation captures the raw baseline using the retained trial history; no trial usage becomes billable.

**H.4 Cancellation (T9, T10, T13)**: ACTIVE + `cycle_end` → enqueue `CANCEL_SUBSCRIPTION_AT_CYCLE_END` (Razorpay cancel with `cancel_at_cycle_end = true`, parameter verified; target = subscription ID, `ON CONFLICT DO NOTHING`), `status = CANCELLING`, `cancel_at = current_cycle_end`, scheduled-change clearing rule; the `subscription.cancelled` webhook (or `CancellationFinalizerJob` after `cancel_at + 6 h` with a fetched `cancelled` snapshot) → FREE (T10). PAST_DUE + `now` → `CANCEL_SUBSCRIPTION_NOW` (`ON CONFLICT DO NOTHING`, so a concurrent T8 enqueue is a no-op), FREE at once (T13; unpaid statements stay collectable). The period's overage is still invoiced at period close (B.7).

**H.5 Scheduled plan change (T11)**: ACTIVE, the new plan priced in the account's `billing_currency` (D-B18; a change of currency is never a plan change), payment method `card` (Razorpay: "You can only update a Subscription authorised using cards and not via UPI and Emandate", verified in the Subscriptions FAQ); enqueue `UPDATE_SUBSCRIPTION_PLAN` (target = `<subscription ID>:<scheduled_change_at epoch seconds>`, `ON CONFLICT DO NOTHING`, params `{plan_id, schedule_change_at: "cycle_end"}`); set `scheduled_plan_code`, `scheduled_change_at = current_cycle_end`. When a fetched snapshot shows the new `plan_id` and `current_start >= scheduled_change_at`, apply: `plan_code` := new, a DEFAULT spend cap recomputed for the new plan through `SpendCapService.apply` (an OWNER cap is kept), caps recomputed (the period's billing plan stays the larger plan until the period ends, Section 7), scheduled fields cleared. A later change on the same subscription has another `scheduled_change_at` and therefore another target key. T6, T8, T9, T13 and T14 clear a scheduled change (Section 5.6), and enqueue `CANCEL_SCHEDULED_CHANGE` when the snapshot reports `has_scheduled_changes`. **VERIFY AT IMPLEMENTATION** the update parameters (`plan_id`, `schedule_change_at` values) and the webhook that signals the applied change at https://razorpay.com/docs/api/payments/subscriptions/update-subscription.md and https://razorpay.com/docs/api/payments/subscriptions/fetch-pending-update-details.md. UPI and eMandate subscriptions: 409 with detail "Plan changes need a card subscription; cancel and subscribe again" (Q-B08).

**H.6 Dunning (T6, T6b, T8)**: on PAST_DUE the account keeps its paid caps for `dunning.grace`; while the cause is an overdue overage invoice, the outstanding-balance block of D-B14 refuses over-quota ingestion (included events are accepted); notifications `PAYMENT_FAILED` at entry (not again for T6b) and `PAST_DUE_FINAL_NOTICE` 2 days before the end; `DunningJob` (per-job lease) moves accounts with `past_due_since + grace <= now()` to FREE (T8), clears a scheduled change and enqueues `CANCEL_SUBSCRIPTION_NOW` (`ON CONFLICT DO NOTHING`). Recovery before the end (T7) clears `past_due_since`.

**H.7 Deactivation guard**: `OrganizationDeactivationService` calls `guard.check(organizationId)` inside its transaction after locking the organization and before any change; the billing guard locks the billing account `FOR NO KEY UPDATE` (the same order as every billing transaction: organization first, then billing account, so the two cannot deadlock) and refuses (409) when the state is TRIALING with `pending_subscription_id` or an open `CLIENT_VERIFIED`/`AUTHENTICATED` checkout, ACTIVE or PAST_DUE; CANCELLING and FREE are allowed.

#### I. Security and abuse cases
One trial per organization (column + quota); trials always on a hard cap (no unpaid overage); only owners change billing; plan changes only through Razorpay-confirmed snapshots; a forged webhook cannot move state (B.5); deactivation cannot leave a live subscription charging a deactivated organization.

#### J. Tests
Unit: `BillingAccountStateMachineTest` extended to all sixteen numbered transitions plus the self-loop T6b (table-driven over Section 5.6) and every illegal pair (`givenIllegalTransition_whenRequested_thenRejected`). Integration (`billing/application/TrialLifecycleIntegrationTest`, `RazorpayStub`): *red first* `givenFreeAccount_whenTrialStarted_thenTrialingWithTrialCapAndNotification`; `givenTrialAlreadyConsumed_whenTrialStarted_then409`; `givenTrialEnded_whenJobRuns_thenFreeAndFreeCap`; `givenSubscriptionAuthenticatedDuringTrial_whenStartAtReachedAndActivated_thenActive`; `givenFirstChargeFailsAtTrialEnd_whenPendingArrives_thenPastDueWithPaidPlan`; `givenActive_whenCancelledAtCycleEnd_thenCancellingThenFreeAfterWebhook`; `givenCancellingAndWebhookLost_whenFinalizerRuns_thenFreeFromFetchedSnapshot`; `givenPastDueBeyondGrace_whenDunningRuns_thenFreeAndSubscriptionCancelled`; `givenPastDueAndCharged_whenProcessed_thenActive`; `givenCardSubscription_whenPlanChangeScheduledAndApplied_thenNewPlanFromCycleStart`; `givenUpiSubscription_whenPlanChange_then409`; `givenPlanInOtherCurrency_whenTrialStartedOrPlanChanged_then409AndNothingChanged`; `givenActiveSubscription_whenOrganizationDeactivated_then409BillingStateConflict`; `givenTrialDuringWhichUsageExceedsTrialCap_whenEventsPosted_then429UsageCapReached`; `givenPastDue_whenOwnerCancelsNow_thenFreeAndCancelEnqueuedOnce` (T13, with a concurrent `DunningJob`); `givenActiveAndSubscriptionCancelledInDashboard_whenProcessed_thenFreeAndAnomalyAlert` (T14); `givenPendingSubscriptionExpired_whenProcessed_thenTrialingWithoutPending` (T16); `givenPastDueAndSecondFailure_whenProcessed_thenPastDueSinceKept` (T6b); `givenClientVerifiedCheckoutAtTrialEnd_whenJobRuns_thenNotDowngradedBeforeWebhookOrFetch`; `givenCheckoutSubscriptionStillCreatedAfterWait_whenJobRuns_thenCheckoutExpiredSubscriptionCancelledAndFree` (N8); `givenScheduledChange_whenPastDue_thenScheduledFieldsCleared`; `givenSpendCapChangeAndDeactivationConcurrently_whenRun_thenNoDeadlock` (`Races`, A.3's lock-order test pattern). Matrix test extended.

#### K. Documentation and ADR
`docs/billing.md` (trial, cancellation, dunning, plan changes, what happens to usage on downgrade). Append:
Trial conversion tests (state machine and real counter locks): *red first* `givenGrowthTrialWithMillionEvents_whenConvertedToStarter_thenBaselineCapturedAndWholePaidAllowanceAvailable`; `givenExpiredTrialThenFree_whenSubscribedInSamePeriod_thenPreconversionUsageExcluded`; `givenTrialConversionAtMonthBoundary_whenNextPeriodStarts_thenOffsetNotCarried`; `givenEarlierPaidIntervalInCurrentPeriod_whenTrialRequested_then409AndTrialNotConsumed` (Q-B17); `givenConcurrentIngestionAndTrialConversion_whenCounterLocked_thenBeforeAndAfterCountsPartitionExactly` (bounded latches; test T3 and T12).

> **ADR-035: Trial and billing-account state machine**
>
> *Context.* The maintainer decided on a 14-day trial of paid plans at launch (D-B03). Razorpay supports trials only as a future subscription start, with a mandate authorisation at creation. Free organizations have a hard cap; paid ones are billed for overage; failed payments must not drop accepted work.
>
> *Decision.* Five states (FREE, TRIALING, ACTIVE, PAST_DUE, CANCELLING) and sixteen numbered legal transitions plus one PAST_DUE self-loop (`docs/BILLING_PLAN.md` Section 5.6, T1 to T16 and T6b) implemented by one pure function, enforced by CHECK constraints and applied only from owner actions, housekeeping jobs or fetched Razorpay snapshots (applied only if newer than the last applied snapshot). Every snapshot-driven transition applies one snapshot-fields rule (subscription IDs, status, customer ID, cycle end, payment method); billing transactions lock the organization row before the billing account; scheduled plan changes are cleared on past-due, downgrade, cancellation and external termination. Trials need no card (PROPOSED, D-B08), run once per organization on a hard cap at the trial plan's included events, and convert only when an owner subscribes (the subscription starts at trial end, so no trial day is lost); otherwise the account returns to FREE. Cancellation takes effect at cycle end; failed payments give a 7-day grace (PROPOSED) with paid limits, then a downgrade to FREE and cancellation; plan changes are scheduled for the next cycle and limited to card subscriptions. An organization with a live paid subscription cannot be deactivated.
>
> *Consequences.* Trial conversion is explicit, so some trials lapse; abuse by repeated organizations is bounded by per-user organization limits. Downgrades never delete data or deliveries; they only lower the cap, which may refuse new events until the next period. Immediate upgrades and proration are not supported (Q-B08).

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.billing.*' --tests 'com.hookrelay.organization.*'`; `clean check bootJar`. Evidence: red run; the transition table with the test covering each row.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit.
2. Every row T1 to T16 and the self-loop T6b has a named passing test; every illegal pair is rejected; the lock-order race test passes without deadlock.
3. No overage can accrue in TRIALING (cap test).
4. Deactivation refused for live subscriptions.
5. ADR-035 appended; `clean check bootJar` green.

#### N. Risk, rollback, scope
Trial-conversion and prior-paid-period guard tests pass; the same locked baseline governs cap enforcement and period close.
Risk HIGH (customer-visible state and charges). Rollback: revert; operator SQL procedures in `docs/runbooks/billing-operations.md` (B.8) correct individual accounts. Not here: proration, immediate upgrades (Q-B08), coupons.

---

### Step B.7 — Period close, statements, overage invoices, payment ledger, refunds recording, reconciliation

**Effort:** L · **Risk:** HIGH · **Independent review:** required · **ADR:** ADR-036

#### A. Objective
Close each period exactly once per organization into an immutable statement, invoice positive overage through Razorpay Invoices without duplicates, record payments and refunds from webhooks, react to unpaid invoices, and reconcile HookRelay's records with Razorpay daily.

#### B. Preconditions
B.6 merged.

#### C. Existing implementation (verify on the branch before writing)
`usage_period_counters`, `billing_account_history`, `OverageCalculator`, `BillingCommandWorker`, `WebhookProcessor`, `billing_payments`, `NotificationService`.

#### D. Files
Create: `billing/domain/StatementCalculator` (H.1), `billing/repository/StatementRepository`, `billing/application/PeriodCloseJob`, `billing/application/OverageInvoiceCommandHandler` (`CREATE_OVERAGE_INVOICE` and `REISSUE_OVERAGE_INVOICE`), `billing/application/InvoiceSnapshotApplier`, `billing/application/OverdueInvoiceJob` (H.6), `billing/application/BillingReconciliationJob`, `billing/api/StatementConsoleController`, DTOs; `RazorpayClient.createInvoice`, `fetchInvoice`, `listInvoices`, `cancelInvoice`; migration `V<next>__billing_statements.sql`.
Change: `WebhookProcessor` (types `invoice.paid`, `invoice.expired`, `refund.processed` and their matching rules, H.4), `BillingAccountStateMachine` (T6/T6b/T15 from overdue overage statements, T7 on payment), `EventCapCalculator` callers (`recomputeCaps` after every statement status change and after `overdue_applied_at` is set, because issued unpaid invoices and overdue invoices feed the outstanding-balance block of D-B14), `docs/openapi.yaml`, `OpenApiContractTest`, matrix test, `docs/billing.md`, `docs/architecture.md` (ADR-036 and the ADR-034 amendment).

#### E. Database
```sql
-- Statements of closed periods (step B.7, ADR-036).
-- Locks taken: CREATE TABLE; its foreign keys take SHARE ROW EXCLUSIVE on billing_accounts and
-- billing_plans until commit (blocks billing-account writes briefly; ingestion only reads them).
-- ALTER TABLE billing_payments (a nullable column, a composite foreign key and a CHECK) takes ACCESS
-- EXCLUSIVE on billing_payments, which only the billing events loop writes and no request path reads;
-- validating the new constraints scans billing_payments once, and every row has a NULL statement_id.
-- Rollback: additive.
SET LOCAL lock_timeout = '5s';

CREATE TABLE billing_statements (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES billing_accounts(organization_id),
    period_start DATE NOT NULL,
    period_end DATE NOT NULL CHECK (period_end > period_start),
    plan_code VARCHAR(32) NOT NULL REFERENCES billing_plans(code),
    -- The account's billing currency at close, which is also the billing plan's (D-B18, H.1); every
    -- amount of the statement and of its invoice is in it, and a statement never mixes currencies.
    currency CHAR(3) NOT NULL CHECK (currency IN ('INR', 'USD')),
    included_events BIGINT NOT NULL CHECK (included_events >= 0),
    accepted_events BIGINT NOT NULL CHECK (accepted_events >= 0),
    trial_conversion_baseline_events BIGINT NOT NULL DEFAULT 0 CHECK (trial_conversion_baseline_events >= 0 AND trial_conversion_baseline_events <= accepted_events),
    billable_accepted_events BIGINT NOT NULL CHECK (billable_accepted_events >= 0 AND billable_accepted_events <= accepted_events),
    overage_events BIGINT NOT NULL CHECK (overage_events >= 0),
    overage_block_size INTEGER NOT NULL CHECK (overage_block_size > 0),
    overage_blocks BIGINT NOT NULL CHECK (overage_blocks >= 0),
    overage_minor_per_block BIGINT CHECK (overage_minor_per_block IS NULL OR overage_minor_per_block > 0),
    spend_cap_minor BIGINT CHECK (spend_cap_minor IS NULL OR spend_cap_minor >= 0),
    overage_minor BIGINT NOT NULL CHECK (overage_minor >= 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('NO_CHARGE', 'PENDING_INVOICE', 'INVOICED', 'PAID',
                                                  'UNPAID', 'WAIVED', 'VOID')),
    razorpay_invoice_id VARCHAR(64),
    razorpay_invoice_url VARCHAR(512) CHECK (razorpay_invoice_url IS NULL OR razorpay_invoice_url LIKE 'https://%'),
    -- Due date (payment terms) and Razorpay expiry (due + grace + 1 day) are separate (H.3).
    invoice_due_at TIMESTAMPTZ,
    invoice_expires_at TIMESTAMPTZ,
    reissue_count INTEGER NOT NULL DEFAULT 0 CHECK (reissue_count >= 0),
    reissue_failed_at TIMESTAMPTZ,
    -- Set once when the original outstanding invoice becomes overdue (H.6); retained across every
    -- reissue until payment; historical marker may remain after PAID, which is no longer outstanding.
    overdue_applied_at TIMESTAMPTZ,
    -- TRUE when a cap segment clamped the bill below blocks x rate (B.7 H.1).
    capped BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    paid_at TIMESTAMPTZ,
    CONSTRAINT uq_statement_period UNIQUE (organization_id, period_start),
    CONSTRAINT uq_statement_invoice UNIQUE (razorpay_invoice_id),
    -- Target of billing_payments' composite foreign key (statement_id, currency) below.
    CONSTRAINT uq_statement_id_currency UNIQUE (id, currency),
    CONSTRAINT ck_statement_overage_events CHECK (overage_events = greatest(0, billable_accepted_events - included_events)),
    CONSTRAINT ck_statement_billable_events CHECK (billable_accepted_events = 0 OR billable_accepted_events = accepted_events - trial_conversion_baseline_events),
    CONSTRAINT ck_statement_blocks CHECK (
        overage_blocks = (overage_events + overage_block_size - 1) / overage_block_size),
    CONSTRAINT ck_statement_charge CHECK ((status = 'NO_CHARGE') = (overage_minor = 0)),
    CONSTRAINT ck_statement_amount CHECK (overage_minor <= overage_blocks * coalesce(overage_minor_per_block, 0)
        AND (capped OR overage_minor = overage_blocks * coalesce(overage_minor_per_block, 0))),
    CONSTRAINT ck_statement_invoice_dates CHECK (status <> 'INVOICED'
        OR (invoice_due_at IS NOT NULL AND invoice_expires_at > invoice_due_at)),
    CONSTRAINT ck_statement_invoice CHECK (
        status NOT IN ('INVOICED', 'PAID', 'UNPAID') OR razorpay_invoice_id IS NOT NULL),
    CONSTRAINT ck_statement_paid CHECK ((status = 'PAID') = (paid_at IS NOT NULL))
);
CREATE INDEX idx_statements_status ON billing_statements (status)
    WHERE status IN ('PENDING_INVOICE', 'INVOICED');
CREATE INDEX idx_statements_org_period ON billing_statements (organization_id, period_start DESC);

-- Only the invoice and payment columns of a statement may change after it is written.
CREATE FUNCTION hookrelay_statement_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.organization_id, NEW.period_start, NEW.period_end, NEW.plan_code, NEW.currency, NEW.included_events,
        NEW.accepted_events, NEW.trial_conversion_baseline_events, NEW.billable_accepted_events, NEW.overage_events, NEW.overage_block_size, NEW.overage_blocks,
        NEW.overage_minor_per_block, NEW.spend_cap_minor, NEW.overage_minor, NEW.capped, NEW.created_at)
       IS DISTINCT FROM
       (OLD.organization_id, OLD.period_start, OLD.period_end, OLD.plan_code, OLD.currency, OLD.included_events,
        OLD.accepted_events, OLD.trial_conversion_baseline_events, OLD.billable_accepted_events, OLD.overage_events, OLD.overage_block_size, OLD.overage_blocks,
        OLD.overage_minor_per_block, OLD.spend_cap_minor, OLD.overage_minor, OLD.capped, OLD.created_at) THEN
        RAISE EXCEPTION 'billing statement amounts are immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER trg_statement_immutable BEFORE UPDATE ON billing_statements
    FOR EACH ROW EXECUTE FUNCTION hookrelay_statement_immutable();
-- D-B18: a statement is in its plan's currency and in the account's billing currency at close.
-- A composite foreign key (plan_code, currency) -> billing_plans (code, currency) would reject the
-- NO_CHARGE statement of a FREE-only period, whose plan has no currency, so a trigger checks it at
-- insert; plan prices and currency (trg_billing_plans_immutable, B.1) and a statement's plan_code and
-- currency (trg_statement_immutable) never change afterwards, so the check holds for the row's life.
CREATE FUNCTION hookrelay_check_statement_currency() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM billing_plans p
               WHERE p.code = NEW.plan_code AND p.currency IS DISTINCT FROM NEW.currency
                 AND p.currency IS NOT NULL)
       OR NOT EXISTS (SELECT 1 FROM billing_accounts a
                      WHERE a.organization_id = NEW.organization_id AND a.billing_currency = NEW.currency) THEN
        RAISE EXCEPTION 'statement currency % differs from its plan or billing account', NEW.currency
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER trg_statement_currency BEFORE INSERT ON billing_statements
    FOR EACH ROW EXECUTE FUNCTION hookrelay_check_statement_currency();
-- Dedicated function: unlike A.3's audit function it has no purge switch, so no session setting
-- (such as the audit-retention GUC) can delete a statement.
CREATE FUNCTION hookrelay_forbid_statement_delete() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'billing_statements rows cannot be deleted' USING ERRCODE = 'insufficient_privilege';
END
$$;
CREATE TRIGGER trg_statement_no_delete BEFORE DELETE ON billing_statements
    FOR EACH ROW EXECUTE FUNCTION hookrelay_forbid_statement_delete();

-- A payment links to a statement only in the statement's currency (composite foreign key; M7 of the
-- 2026-12-10 review); a currency-mismatch payment (B.5) is never linked, so the key never applies.
ALTER TABLE billing_payments
    ADD COLUMN statement_id UUID,
    ADD CONSTRAINT fk_payment_statement_currency FOREIGN KEY (statement_id, currency)
        REFERENCES billing_statements (id, currency),
    ADD CONSTRAINT ck_payment_mismatch_unlinked CHECK (NOT currency_mismatch OR statement_id IS NULL);
CREATE TABLE pending_refunds (
    refund_id VARCHAR(64) PRIMARY KEY,
    payment_id VARCHAR(64) NOT NULL,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency CHAR(3) NOT NULL CHECK (currency IN ('INR', 'USD')),
    occurred_at TIMESTAMPTZ NOT NULL,
    source_event_id VARCHAR(64) NOT NULL
);
CREATE INDEX idx_pending_refunds_payment ON pending_refunds (payment_id);
```
(Statements are never purged until Q-B05 decides retention; a future retention rule would replace this trigger in its own reviewed migration.)

#### F. API
| Operation | Permission | Success | Errors |
|---|---|---|---|
| `GET /v1/console/organizations/{organizationId}/billing/statements` | BILLING_READ; `limit` 1..24, `cursor` | 200 `{"statements": [Statement], "nextCursor"}` newest first | 400, 401, 403, 404 |
| `GET /v1/console/organizations/{organizationId}/billing/statements/{statementId}` | BILLING_READ | 200 `Statement {id, period "YYYY-MM", planCode, currency "INR"\|"USD" (of every amount below), includedEvents, acceptedEvents, trialConversionBaselineEvents, billableAcceptedEvents, overageEvents, overageBlocks, overageBlockSize, overageMinorPerBlock, spendCapMinor, capped, overageMinor, status, reissueStatus (IN_PROGRESS, FAILED or null), reissueFailedAt (date-time or null), invoiceUrl\|null, invoiceDueAt\|null, invoiceExpiresAt\|null, paidAt\|null, payments: [{id, kind, amountMinor, currency, occurredAt}]}` | 401, 403, 404 |

#### G. Configuration
`hookrelay.billing.overage-invoice.payment-terms` (15d, PROPOSED), `hookrelay.billing.overage-invoice.retry-quiet-period` (30s, **PROPOSED**: strictly greater than `razorpay.connect-timeout + razorpay.response-timeout` plus margin); `hookrelay.billing.dunning.grace` (B.6) also sets the Razorpay expiry.

#### H. Behaviour
**H.1 Statement computation** (`StatementCalculator`, pure, from the counter and the history rows effective during `[period_start, period_end)` in IST): billable intervals are those in ACTIVE, PAST_DUE or CANCELLING; with none, set `billable_accepted_events = 0` and the statement is `NO_CHARGE` (FREE or TRIALING all month: caps were hard) with `included_events` = the largest included of the plans held and `plan_code` = the plan at period end. Otherwise find the unique converting-period baseline in history (0 if absent), set `billable_accepted_events = accepted_events - trial_conversion_baseline_events`, keep raw `accepted_events` for reporting, and use only the paid epoch after conversion (whole paid allowance, no proration). The **billing plan of the period** (Section 7: the largest `included_events` among billable plans, ties → lower rate) gives `included_events`, rate and block size, and `plan_code` = that plan. `currency` = the account's `billing_currency`, which equals the currency of every billable plan of the period (B.1 trigger and currency-change rule; a difference throws and alerts instead of writing a statement; `trg_statement_currency` is the database backstop). Overage per Section 7 with **cap segments** (D-B13): the `SPEND_CAP_CHANGED` history rows of the period, each with its `accepted_events_at_change`, split the period into segments; the spend cap in force at period start (or immediately on conversion, skipping all earlier cap segments for a converting period) opens segment 1 (for `spend_cap_source = 'DEFAULT'` that is the default of the billing plan of the period, so a downgrade in the previous period never carries the larger default over; a `SPEND_CAP_CLEARED` row is not a segment); `A_0 = 0`, `A_i = min(O(N_i), max(c_i, A_(i−1)))` (no clamp when `c_i` is `NULL`), where `O` subtracts the trial baseline (Section 7) and `N_i` is the raw counter at the end of segment `i` (the next change's `accepted_events_at_change`, or the final counter for the last segment); `overage_minor = A_k`, so overage accrued before a cap change is always billed and a later, lower cap only bounds what came after. `spend_cap_minor` = the cap in force at period end (display); `capped = (overage_minor < overage_blocks × rate)`. The outstanding-balance block of D-B14 never clamps a statement (the default spend cap does, as a cap segment, like any spend cap). All arithmetic exact (`Math.*Exact`, no rounding mode).

**H.2 Period close and close fence** (`PeriodCloseJob`, housekeeping, per-job lease of B.2): when `now()` is at least 1 hour past the previous period's end in IST (the 1-hour close delay is an operational margin so normal boundary transactions finish beforehand, **not** the concurrency guarantee), it processes billing accounts without a statement for that period (`NOT EXISTS`) **accounts with a billable interval in the period first** (ACTIVE, PAST_DUE or CANCELLING at any time in the period, from `billing_account_history`), then all others, each group in `organization_id` order; within one run it keeps taking batches of 200 until none is left or a 4-minute run budget is used (the next housekeeping run continues), so paid accounts are closed within minutes of the start; one transaction per account with the lock order of Section 5.6 (organization row `FOR NO KEY UPDATE`, `billing_accounts FOR NO KEY UPDATE`, then the closing period's `usage_period_counters` row): insert the closing period's counter row with zero if absent (`ON CONFLICT DO NOTHING`) and lock it `SELECT accepted_events, closed_at … FOR UPDATE` — any in-flight ingestion transaction holding that counter lock (bounded end-to-end by B.2's `10 s` **PROPOSED** total ingestion transaction lifetime via PostgreSQL 18 `SET LOCAL transaction_timeout`, `SET LOCAL statement_timeout`, and `@Transactional(timeout)`) finishes or times out and rolls back first, and close then reads its committed increment; set `closed_at = COALESCE(closed_at, now())` on that counter row (`UPDATE usage_period_counters SET closed_at = COALESCE(closed_at, now()), updated_at = now() WHERE organization_id = ? AND period_start = ?`) and compute and `INSERT INTO billing_statements … ON CONFLICT (organization_id, period_start) DO NOTHING` in that same transaction. Once close commits, any ingestion transaction that subsequently acquires the counter lock and re-reads `closed_at` in its separate READ COMMITTED statement sees `closed_at IS NOT NULL`, skips the closed period, and counts the event in the current open period by `clock_timestamp()` under that period's caps instead (B.2 H.1, B.3 H.1); an event's billed period is always the period of the counter row it was counted in, so no accepted event can ever commit outside all statements. Positive overage → status `PENDING_INVOICE` and `INSERT INTO billing_commands (kind CREATE_OVERAGE_INVOICE, target_id statement ID) ON CONFLICT DO NOTHING`; spend-cap rollover: a FREE account still holding a closing-period cap source (including OWNER with a null amount) gets `spend_cap_minor` and `spend_cap_source := NULL` (history `SPEND_CAP_CLEARED`); a DEFAULT cap is rewritten to the default of the new period's billing plan (the current plan; no segment, because the new period opens with it, B.7 H.1); `recomputeCaps` (the account's `event_cap_period_start` moves to the current period); audit `BILLING_STATEMENT_CREATED`. A statement counts toward the outstanding balance of D-B14 only once its invoice is issued (H.3); until then, the previous period's overage is bounded by that period's spend cap and does not block, by design (the current or just-closed period's accrual never counts). Gauge `hookrelay.billing.period_close_pending_billable_accounts` (billable accounts still without a statement) feeds B.8's `HookRelayBillingPeriodCloseLate`, which also fires when that gauge is above 0 two hours after the period ends. The job records completion in `billing_job_runs` (`period-close`) when no account is left; the alert of B.8 fires if that has not happened by 06:00 IST on the 1st.

**H.3 Overage invoice** (`OverageInvoiceCommandHandler`, outside transactions):
1. **Customer lookup:** if `razorpay_customer_id` is null, fetch the account's subscription (`fetchSubscription`) and adopt its `customer_id` through the snapshot fields rule (a short transaction); still null → `FAILED` with `NO_CUSTOMER`, statement stays `PENDING_INVOICE`, alert.
2. **Pre-create idempotency and quiet-period fence:** do **not** treat lease expiry (`120 s`) alone as proof that an earlier `POST /v1/invoices` finished at Razorpay. **VERIFY AT IMPLEMENTATION** in Razorpay's API docs (https://razorpay.com/docs/api/payments/invoices/create-with-customer-id.md and https://razorpay.com/docs/api/) whether Razorpay offers a provider-enforced idempotency header or unique `receipt` constraint on `POST /v1/invoices` (on 2026-12-04 `receipt` is documented as a reference field and no invoice idempotency header is confirmed). **If** confirmed supported, send the statement issue's stable key (`<statement ID>-<reissue_count>`) on every attempt and rely on it alongside recovery lookup. **Otherwise (default):** evaluate any retry or lease-reclaimed attempt (`attempts > 1` or prior `last_attempt_started_at IS NOT NULL`, where claim in B.5 H.6 preserved the **previous attempt's** `last_attempt_started_at` without overwriting it) against `quietUntil = priorLastAttemptStartedAt + overage-invoice.retry-quiet-period` (**PROPOSED** `30 s`, strictly greater than `razorpay.connect-timeout` `3 s` + `razorpay.response-timeout` `10 s` = `13 s` plus `17 s` margin); if `clock_timestamp() < quietUntil`, defer via B.5 H.6's fenced reschedule to `available_at = quietUntil`, restoring `attempts` and preserving `last_attempt_started_at` unchanged so the quiet period is never reset and the retry budget is never consumed. Only once the quiet period has elapsed does `BillingCommandWorker` write the fenced `last_attempt_started_at = clock_timestamp()` update immediately before calling Razorpay: run `listInvoices` for the customer created since the statement (**VERIFY AT IMPLEMENTATION** the list filters at https://razorpay.com/docs/api/payments/invoices/fetch-all.md; if `customer_id` filtering is unsupported, page by creation time with `from`/`to` and filter locally) and adopt any non-`expired`/non-`cancelled` invoice whose `notes.statement_id` equals the statement ID and whose `notes.issue` equals the statement's current `reissue_count` (preferring `paid`/`partially_paid` over `issued`; an expired or cancelled invoice of an earlier issue is never adopted). Create only if none exists. *(Decision E3 policy trade-off: automatic retry after `retry-quiet-period` + `listInvoices` lookup + immediate post-create duplicate check + H.5 60-day duplicate scan is chosen over holding every timed-out statement for manual intervention, so transient HTTP timeouts do not stall overage billing or keep `liftable: false` blocks unresolved; any extreme delayed-visibility duplicate surfacing after both the retry lookup and immediate check is accepted as bounded residual risk remediated by H.5's daily duplicate cancellation / paid-duplicate alert and refund runbook.)*
3. **Create and immediate post-create duplicate check:** call `POST /v1/invoices` with `type: invoice`, `customer_id`, `line_items: [{name: "HookRelay overage <Month YYYY>", description: "<blocks> x <block size> accepted events above <included> included (<plan display name>)", amount: <rate in minor units>, currency: <statement currency>, quantity: <blocks>}]`, `expire_by` = epoch of `invoice_due_at + dunning.grace + 1 day` with `invoice_due_at = now() + payment-terms` (always far more than Razorpay's 15-minute minimum), `sms_notify: true`, `email_notify: true`, `partial_payment: false`, `notes: {statement_id, organization_id, issue: <reissue_count>}` (and `receipt: <statement ID>-<reissue_count>` if supported as a parameter). Immediately after **every** create (in the same handler run outside any transaction, not waiting for the daily H.5 job), run `listInvoices` for that `(notes.statement_id, notes.issue)` skipping `expired`/`cancelled`: if more than one invoice exists for that issue, keep the `paid`/`partially_paid` one (or the older one if both are unpaid), immediately cancel every newer unpaid duplicate via `RazorpayClient.cancelInvoice` (enqueuing `CANCEL_INVOICE` if the cancel call fails), increment `reconciliation_mismatches{check="invoice"}`, and raise the mismatch alert; if **both** duplicates were already paid, adopt/keep one on the statement, raise `reconciliation_mismatches{check="invoice"}` and a paid-duplicate alert, issue/enqueue a refund for one payment and follow the B.8 refund runbook (`docs/runbooks/billing-operations.md`). Success → transaction: unless already PAID, statement `INVOICED`, `razorpay_invoice_id`, URL (the invoice's `short_url`; **VERIFY AT IMPLEMENTATION** the field name in the invoice entity, https://razorpay.com/docs/api/payments/invoices/entity.md), `invoice_due_at`, `invoice_expires_at`, clear `reissue_failed_at`; `recomputeCaps`; queue immediate H.5 reconciliation of the stored invoice ID before overdue handling; notification `OVERAGE_INVOICE_ISSUED`. The invoice stays payable from issue until `invoice_expires_at`, that is through the whole dunning grace that starts at `invoice_due_at`. The line-item amount × quantity must equal `overage_minor` unless the spend cap clamped it; when clamped, the line item uses quantity 1 and amount `overage_minor` with the description "capped at your spend cap of <amount formatted in the statement currency, for example ₹X>". For a USD statement the invoice is a non-GST Razorpay invoice in USD without tax rates (Section 5.3; B.9).

**H.4 Invoice and refund webhooks** (`InvoiceSnapshotApplier`, entity fetched as in B.5, lock order of Section 5.6). **Matching rules**: an invoice event matches a statement through `billing_statements.razorpay_invoice_id = invoice.id`; an invoice with `subscription_id` set is a subscription invoice and matches the billing account through `razorpay_subscription_id` (or `pending_subscription_id`); a refund matches through `billing_payments.id = refund.payment_id` (the refunded payment's account); unmatched `refund.processed` → persist the validated refund in `pending_refunds` (see below); unmatched `invoice.paid` → retain its inbox row as `IGNORED`/`UNMATCHED` for H.5 recovery; anything else → `IGNORED` with `outcome_code = 'UNMATCHED'` and `webhook_processing{outcome="unmatched"}`. Effects: `invoice.paid` for a statement invoice whose payment currency differs from the statement's `currency` → no statement change; the payment is recorded as `INVOICE_PAYMENT` in its own currency with `currency_mismatch = true` and no statement link (`ck_payment_mismatch_unlinked`), so the ledger is complete; `PROCESSED`/`CURRENCY_MISMATCH`, `webhook_processing{outcome="currency_mismatch"}` and `reconciliation_mismatches{check="invoice"}` raise the alert, and the B.8 currency-mismatch procedure applies; otherwise `invoice.paid` for a statement invoice → statement `PAID`, payment row `INVOICE_PAYMENT` (from `payload.payment.entity`, `ON CONFLICT (id) DO NOTHING`) linked to the statement, `recomputeCaps` (lifts an outstanding-balance refusal once nothing else is overdue and the outstanding overage is within the ceiling); if the account is PAST_DUE and no other outstanding statement is UNPAID or has its overdue marker set and the subscription is `active` → T7. `invoice.paid` for a subscription invoice → no statement change (the charge is recorded by `subscription.charged`). `invoice.expired` for a statement invoice → statement `UNPAID`; if the account is in a paid state (ACTIVE, PAST_DUE, CANCELLING), the same transaction **reissues it automatically** through H.7's mechanism (new issue number), so a payable invoice exists and the `OUTSTANDING_BALANCE` refusal stays truthfully `liftable: true`; otherwise (FREE) the statement waits, and the activation transitions T3, T5 and T12 reissue every `UNPAID` statement of the organization in their own transaction. Normally the account's state does not change here, because `OverdueInvoiceJob` already applied T6/T6b/T15 at the due date. If it has not (marker null), apply H.6's overdue transition and marker under the same locks before reissue, including the notification and original due date; expiry cannot bypass the block. If an automatic reissue fails (its current-issue `REISSUE_OVERAGE_INVOICE` command ends `FAILED`), the fenced command finalization sets `reissue_failed_at = now()` on the matching statement in the same transaction; the 429 carries `liftable: false` with the "contact support" detail (B.3 F), `HookRelayBillingCommandsFailing` fires, and the operator procedure of H.7 applies. `refund.processed` with a matching original payment → payment row `REFUND` (`refunded_payment_id`, amount); no automatic statement change (operator decides `WAIVED` per runbook). A statement moved to `WAIVED` or `VOID` by the operator procedure also calls `recomputeCaps`. **VERIFY AT IMPLEMENTATION** the event names and payload paths at https://razorpay.com/docs/webhooks/invoices.md and https://razorpay.com/docs/webhooks/refunds.md.

**Refund-before-payment recovery.** Every refund receipt and original payment insertion (subscription charge or invoice payment) acquires the same transaction-scoped advisory lock derived from the provider payment ID, before organization/account locks (use a dedicated stable hash namespace; collisions only serialize). Re-read the original payment after acquiring the lock. If absent, insert the signed validated refund fact in `pending_refunds` by refund ID, with no tenant assigned; duplicate IDs must agree on payment, amount and currency; mark the inbox event processed with a pending-refund outcome. When the original payment is inserted, drain all matching pending rows into `billing_payments` as REFUND using its organization and `ON CONFLICT (id) DO NOTHING`, verify any conflicting fact matches, then delete the drained pending rows in that same transaction. B.5 charge handling invokes this drain from B.7 on. H.5 also drains pending rows with an existing payment, using the same lock order, bounded batches and alerting on aged unmatched facts; never discard an unresolved refund merely because of age. No external call inside these transactions.

**H.5 Reconciliation** (`BillingReconciliationJob`, daily via the per-job lease of `billing_job_runs`, round-robin cursor): (1) for each non-FREE account, and each FREE or TRIALING account with a checkout in `CLIENT_VERIFIED` or `AUTHENTICATED` (bounded by the number of paying customers; 50 per tick), fetch the subscription (the checkout's subscription for those FREE and TRIALING accounts) and apply the snapshot with the per-subscription provider-ordering rule (corrections are normal transitions and audited `BILLING_RECONCILED`); (2) for statements `INVOICED` older than 1 day and every invoice due for overdue handling, fetch the invoice (`GET /v1/invoices/{id}`) and, when paid, its payment (`GET /v1/payments/{id}`) outside any transaction; VERIFY AT IMPLEMENTATION invoice payment ID, notes, payment capture status, currency and amount fields at https://razorpay.com/docs/api/payments/invoices/fetch-with-id/ and https://razorpay.com/docs/api/payments/fetch-with-id/. Validate matching invoice, statement/issue, payment ID, the statement's currency and the expected amount (a payment in another currency is recorded flagged and unlinked, as in H.4). Under payment-ID advisory lock then organization/account/statement locks, recheck current invoice ID/issue, insert `INVOICE_PAYMENT` linked to the statement with `ON CONFLICT (id) DO NOTHING` (verify matching existing fact), drain pending refunds, mark PAID and recompute caps through H.4; source event ID is nullable for reconciliation. Also re-match retained `UNMATCHED` `invoice.paid` inbox events by the fetched invoice's `notes.statement_id` and issue once its ID is stored (never trust notes alone; require matching stored invoice ID and provider payment), and mark them processed with the same idempotent ledger transaction. H.3 queues immediate reconciliation after storing an invoice ID, including adopted paid invoices; do not overwrite PAID. Before H.6 can mark a due statement overdue, run this same provider-payment reconciliation for that invoice; if provider verification fails, defer and alert, never infer unpaid. A confirmed payment prevents overdue marking and dunning; under the statement lock H.6 rechecks the result/current issue and no PAID ledger fact. Drain pending refunds with known payments in bounded batches; (3) for each statement invoiced in the last 60 days, list the customer's invoices whose `notes.statement_id` equals the statement ID, skip those in `expired` or `cancelled`, and group the rest by `(notes.statement_id, notes.issue)`: a group with more than one invoice is a duplicate → the one recorded on the statement is kept, every other unpaid one gets `CANCEL_INVOICE` (target = invoice ID), and `reconciliation_mismatches{check="invoice"}` is raised; a paid duplicate is reported for an operator refund (runbook); invoices of earlier issues are expected and never flagged; (4) counter vs frozen rollups for a closed period only when `now() >= period_end + 48 h + housekeeping.interval` (B.2 H.3); (5) counts of `FAILED` inbox events and commands. Gauge: `hookrelay.billing.reconciliation_mismatches{check}` with `check` in a fixed set (`subscription`, `invoice`, `usage`, `inbox`, `commands`), the same name B.2 introduced for `usage`.

**H.6 Overdue overage invoices** (`OverdueInvoiceJob`, housekeeping, per-job lease): statements `INVOICED` with `invoice_due_at <= now()`, after H.5's mandatory provider reconciliation confirms the current issue unpaid, no payment and `overdue_applied_at IS NULL` (so each outstanding statement is applied once across all reissues; the job never re-selects it while its marker remains set), one transaction each with the lock order of Section 5.6 that sets `overdue_applied_at = now()`, calls `recomputeCaps` (the overdue invoice now blocks over-quota ingestion, D-B14) and applies: account ACTIVE → T6 (PAST_DUE; `past_due_since := now()`, so the grace starts at the due date while the invoice is still payable); PAST_DUE → T6b (`past_due_since` kept); CANCELLING → T15 (no state change); FREE → no change (the statement stays collectable and blocks over-quota ingestion if the account subscribes again). The notification's dedupe key is `overdue:<statement ID>:<issue>` for the original overdue application only; reissue never restarts grace. Paying the invoice during the grace leads to T7 (H.4); not paying leads to T8 at `past_due_since + grace`, and Razorpay expires the invoice one day after the grace ends.

**Reissue projection (B.1 F, B.7 F).** `reissueStatus` is FAILED and `reissueFailedAt` is the stored failure instant for an outstanding current issue whose reissue command terminally failed; IN_PROGRESS when that issue's command is pending/in-flight or retryable, and null otherwise. `hasFailedOverageReissue` is derived with an organization-scoped EXISTS over outstanding statements with failed current reissues (false before B.7). The statement projection and account flag are read from committed state, not ingestion errors. The fenced command worker marks the matching current issue failed atomically with the command; an operator retry resets the failure instant and moves it to IN_PROGRESS in the same transaction, and successful issuance, settlement or authorized waiver/void clears it. Stale commands cannot mark a newer or settled issue failed. Include these fields in OpenAPI, DTOs, contract and tenant-isolation tests.

**H.7 Reissue** (`StatementService.reissue`, called automatically by H.4 and the activation transitions, and by the operator procedure in `billing-operations.md`, B.8): for an `UNPAID` statement (expired invoice), `INSERT INTO billing_commands (kind REISSUE_OVERAGE_INVOICE, target_id '<statement ID>:<reissue_count + 1>') ON CONFLICT DO NOTHING` and set the statement to `PENDING_INVOICE` with `reissue_count + 1`, clear `reissue_failed_at`, and `overdue_applied_at = coalesce(overdue_applied_at, now())` in one transaction (a reissued statement keeps counting toward the outstanding overage while `PENDING_INVOICE`, because its invoice was already issued once; the original overdue marker stays set and its new due date never lifts the block); the handler runs H.3 (new `invoice_due_at` and expiry) and the statement returns to `INVOICED` with the new invoice ID; the previous invoice ID is kept in the audit details (`BILLING_INVOICE_REISSUED`, actor SYSTEM for automatic reissues, actor `OPERATOR` with `details.operatorReference` for the operator procedure). Both the reissue transaction and the handler's success transaction call `recomputeCaps`, to maintain the outstanding-balance inputs; the overdue block remains true through both transactions and is lifted only after payment if no other blocking balance remains. The unique `(kind, target_id)` therefore never blocks a reissue.

#### I. Security and abuse cases
Statements immutable (trigger); one statement per organization and period (unique); period close locks and fences counters (`closed_at`) so no event commits into a closed period after its statement exists; one payable invoice per statement issue (command uniqueness + provider idempotency or quiet-period recovery lookup + immediate post-create duplicate cancellation/refund); amounts derived only from the counter and the catalogue; invoices sent by Razorpay to the customer's Razorpay contact; no payment data beyond IDs, amounts and method stored; another organization's statements → 404.

#### J. Tests
Unit: `StatementCalculatorTest` — `@ParameterizedTest` with the statement rows of Section 7 (E2 to E7, E9 to E14, E17; E1, E8 and E10 as `NO_CHARGE`/zero rows) plus mixed months (`givenFreeThenStarterInOneMonth_whenComputed_thenStarterIncludedCoversWholeMonth`, `givenTrialingAllMonth_whenComputed_thenNoCharge`, `givenSpendCapLoweredBelowAccruedOverage_whenComputed_thenAccruedOverageStillBilled` (E7, E14), `givenSpendCapRaisedMidMonth_whenComputed_thenSegmentsSummedToHigherCap` (E11), `givenEnforcementOffAndCounterBeyondCap_whenComputed_thenSegmentClampAppliedAndCappedTrue`, `givenUnpaidStatementsAboveCeiling_whenComputed_thenCeilingNeverClampsTheBill`). Integration (`billing/application/PeriodCloseIntegrationTest`, `RazorpayStub`): *red first* `givenStarterWith312345Events_whenPeriodClosed_thenStatement252000MinorUnitsInrAndOneInvoice` (the customer ID comes from the stub's subscription through the webhook path, not from fixture SQL); `givenCustomerIdMissing_whenInvoiceCommandRuns_thenCustomerFetchedFromSubscription`; `givenJobRunTwice_whenClosed_thenOneStatementAndOneCommand`; *red first* `givenIngestionStartedBeforeMonthEnd_whenPeriodCloseRunsConcurrently_thenEventCountedOnceInStatementOrNextPeriod` (two connections/latches: first proves close waits on the old counter lock and includes the committed increment; reverse order proves close sets `closed_at` first so late ingestion re-reads `closed_at`, leaves the closed row unchanged, and counts the event in the current open period under `clock_timestamp()` and that period's caps, with no event outside all statements); `givenWorkerCrashedAfterInvoiceCreated_whenRetried_thenExistingInvoiceAdoptedNotDuplicated`; *red first* `givenInvoiceCreateTimedOutAtClientButSucceededAtRazorpay_whenReclaimedWithinQuietPeriodThenAfter_thenSinglePayableInvoiceAdoptedNotDuplicated` (stub delays create past client response timeout and persists invoice late; reclaim within `retry-quiet-period` reschedules back to `PENDING` without overwriting the prior `last_attempt_started_at` or consuming `attempts`, then after quiet period lookup adopts the single invoice); *red first* `givenOverageRetryClaimedWithinQuietPeriod_whenRescheduledThenLaterReclaimed_thenQuietPeriodNotResetAndAttemptExecutesAfterDelay` (seed/record `last_attempt_started_at = t0`, trigger repeated claims before `t0 + retry-quiet-period`, assert `last_attempt_started_at` remains `t0` and `attempts` stays preserved rather than shifting `quietUntil` forward on every claim, then assert the first claim after `t0 + retry-quiet-period` stamps a new `last_attempt_started_at` and executes recovery/create); *red first* `givenDuplicateInvoiceCreatedAfterTimedOutAttempt_whenPostCreateCheckRuns_thenNewerUnpaidDuplicateCancelledAndAlertRaised` (immediate post-create check cancels newer unpaid duplicate without waiting for daily reconciliation and increments `reconciliation_mismatches{check="invoice"}`); `givenBothDuplicateInvoicesPaid_whenPostCreateCheckRuns_thenMismatchAlertAndRefundRunbookTriggered`; `givenTwoInvoicesForOneStatement_whenReconciled_thenExtraInvoiceCancelledAndMismatchRaised`; `givenNoOverage_whenClosed_thenNoChargeAndNoInvoice`; `givenInvoicePaidWebhook_whenProcessed_thenStatementPaidPaymentRecordedAndCapRecomputed`; `givenInvoiceUnpaidAtDueDate_whenOverdueJobRuns_thenAccountPastDueAndInvoiceStillPayable`; `givenPastDueFromOverdueInvoice_whenInvoicePaidDuringGrace_thenActive` (T7); `givenCancellingWithOverdueInvoice_whenOverdueJobRuns_thenStillCancelling` (T15); `givenInvoiceExpired_whenProcessed_thenUnpaidAndStateUnchanged`; `givenUnpaidStatement_whenReissued_thenNewInvoiceWithoutUniqueViolation`; `givenExpiredInvoiceAndReissue_whenHandlerRuns_thenNewInvoiceCreatedAndOldNotAdoptedOrCancelled` (the stub's `listInvoices` returns the expired original); `givenCancellingAccount_whenInvoiceExpires_thenReissuedAutomatically`; `givenFreeAccountWithUnpaidStatement_whenReactivated_thenReissuedAutomatically`; `givenAutomaticReissueFails_whenOverQuotaEvent_thenLiftableFalseAndCommandAlert`; `givenOutstandingBalanceAcrossPeriodBoundary_whenRejected_thenNoRetryAfterAndBlockPersists`; `givenDowngradeToFree_whenPeriodCloses_thenCapClearedWithoutSegment`; `givenDefaultCapAfterDowngrade_whenPeriodCloses_thenNewPlanDefaultFromNextPeriod`; `givenOverdueStatement_whenJobRunsTwice_thenTransitionAndHistoryAppliedOnce`; `givenOverdueInvoice_whenJobRuns_thenOutstandingBalanceBlockSet`; `givenThousandsOfFreeAccounts_whenPeriodCloses_thenBillableAccountsClosedFirst`; `givenBillableAccountWithoutStatementAfterTwoHours_whenGaugeSampled_thenAlertCondition`; `givenRefundProcessed_whenProcessed_thenRefundRowAndStatementUnchanged`; *red first* `givenRefundBeforePayment_whenPaymentInserted_thenRefundRecordedExactlyOnce` (both payment kinds, concurrent receipt and reconciliation); `givenInvoicePaidBeforeIdStored_whenReconciled_thenPaymentLinkedAndNoDunning` (including unmatched inbox replay, paid recovery after crash and provider outage); `givenFailedReissue_whenBillingAndStatementsRead_thenFailureExposedUntilSuccessfulRetry`; `givenOwnerRemovedCapBeforeFree_whenPeriodCloses_thenUncappedClosingBillAndSourceCleared`; `givenUnmatchedInvoiceEvent_whenProcessed_thenIgnoredUnmatched`; `givenInvoicePaidInOtherCurrency_whenProcessed_thenFlaggedUnlinkedLedgerRowAndReconciliationMismatch`; `givenStatementCurrencyUpdatedInSql_thenRejected`; *red first* `givenPaymentLinkedToStatementInOtherCurrency_whenWrittenInSql_thenForeignKeyViolation`; `givenMismatchPaymentLinkedToStatement_whenWrittenInSql_thenCheckViolation`; `givenStatementInOtherCurrencyThanPlanOrAccount_whenInsertedInSql_thenTriggerRejects`; `givenFreeOnlyPeriod_whenNoChargeStatementInserted_thenAccepted`; `givenStatement_whenClosed_thenCurrencyIsAccountBillingCurrency`; `givenStatementAmounts_whenUpdatedInSql_thenRejected`; `givenStatementDeletedInSql_thenRejected`; `givenAuditPurgeSettingOn_whenStatementDeleted_thenStillRejected`; `givenSubscriptionCancelledInDashboard_whenReconciled_thenAccountFreeAndAudited`. HTTP: `givenAdmin_whenListStatements_then200`, `givenDeveloper_whenListStatements_then403`, `givenOtherOrganizationStatement_whenFetched_then404`. *red first* `givenOverdueInvoice_whenReissuedAndReplacementNotYetDue_thenOverQuotaStillRejectedUntilPaid` (check PENDING_INVOICE and replacement INVOICED, no new grace, then PAID and cap recompute); `givenExpiredInvoiceBeforeOverdueJob_whenProcessed_thenOverdueMarkerAndBlockSet`. *red first* `givenMillionTrialEventsAndStarterConversionWithNoFurtherUsage_whenClosed_thenZeroOverageAndRawCountPreserved`; `givenMillionTrialEventsAnd260000PaidEvents_whenClosed_then40000MinorUnitsInr` (E20); `givenTrialConversionAndLaterCapChange_whenClosed_thenOnlyPaidUsageAccrued`. Billing-currency change: the B.7 tests listed in B.1 J.

#### K. Documentation and ADR
`docs/billing.md` (statements, invoices, payment, what "UNPAID" means), runbook stubs filled in B.8. Append:

> **ADR-036: Period close, statements and the tax-invoice boundary**
>
> *Context.* Overage is billed after the period (ADR-034). Billing records must be exact, auditable and never computed twice; network calls must stay outside transactions; Razorpay states that invoices created through its API cannot carry GST details (tax rate, cess, HSN or SAC).
>
> *Decision.* One hour after each IST calendar month ends (operational margin), an idempotent job locks each account's closing counter row `FOR UPDATE`, sets `closed_at` on the counter and writes one immutable statement per organization from that counter and the billing-account history (bounded end-to-end by B.2's `10 s` PROPOSED total ingestion transaction lifetime via PostgreSQL 18 `SET LOCAL transaction_timeout`, `SET LOCAL statement_timeout`, and `@Transactional(timeout)`; any ingestion seeing `closed_at` set after locking the counter rolls to the current open period by `clock_timestamp()`, so no accepted event ever commits unbilled): the billing plan of the period (largest included allowance among the paid plans held, that plan's rate), and overage computed per spend-cap segment, so overage accrued before a cap change is always billed and a later, lower cap only bounds what came after (D-B13); the default spend cap is a cap segment like any other, and the outstanding-balance block never reduces a bill. Positive overage is invoiced through a Razorpay invoice created by the command outbox; unless Razorpay invoice idempotency/unique receipt is confirmed at implementation, retries evaluate `retry-quiet-period` against the preserved prior `last_attempt_started_at` (never overwriting it on claim or quiet-period reschedule, updating it only when starting a provider attempt) before recovery lookup by `notes.statement_id`/`notes.issue`, create only when absent, and run an immediate post-create duplicate check that cancels any newer unpaid duplicate (or alerts and triggers the refund runbook if both were paid). Each invoice has a due date (payment terms) and a later Razorpay expiry (due date + dunning grace + 1 day), so it stays payable through the grace; an invoice unpaid at its due date moves an ACTIVE account to PAST_DUE, and an expired one leaves the statement UNPAID for a reissue. Webhooks and provider reconciliation record payments and refunds in an append-only ledger; pending refunds drain atomically with payment insertion, and confirmed invoice payments are reconciled before overdue marking. A daily job reconciles subscriptions, invoices, usage and failed work with Razorpay. Razorpay invoices are payment requests, not tax invoices; the GST tax-invoice process is a maintainer and legal decision (`docs/BILLING_PLAN.md` Q-B03), and live-mode billing refuses to start until it is configured. Reissue retains the original overdue marker and never restores over-quota ingestion; an outstanding overdue statement must be paid. The converting period records the trial baseline and bills only the post-conversion usage against the whole allowance, retaining raw usage separately (D-B15).
>
> *Consequences.* Statements cannot be corrected in place: errors are handled by waiving or voiding (operator procedure) and reissuing an invoice through its own command. Overage collection depends on customers paying invoice links; unpaid amounts are tracked as `INVOICED`/`UNPAID` statements; issued unpaid invoices above the credit ceiling, or any overdue one, refuse over-quota ingestion until paid (ADR-033, D-B14). Without confirmed provider idempotency on `POST /v1/invoices`, allowing automatic retry after `retry-quiet-period` rather than holding timed-out statements manually keeps customer billing progressing while accepting the bounded residual risk that a severely delayed create surfacing after both pre-create lookup and immediate duplicate check is resolved asynchronously by H.5's 60-day duplicate scan (unpaid cancellation or paid-duplicate alert/refund runbook). Tax handling may require another component (invoicing software or a follow-up step).

ADR-034 amendment, appended as "Amendment (step B.7), <date>":

> The webhook inbox also processes `invoice.paid`, `invoice.expired` and `refund.processed`, matched through the statement's invoice ID, the subscription ID or the refunded payment ID (unmatched refunds are retained and drained on payment insertion or reconciliation; unmatched invoice.paid events are retained for recovery after the ID is stored; other unmatched events are ignored). The command outbox gains `CREATE_OVERAGE_INVOICE` (one per statement), `REISSUE_OVERAGE_INVOICE` (one per statement and reissue number) and `CANCEL_INVOICE`; invoice creation relies on verified Razorpay invoice idempotency or enforces a retry quiet period before lookup and runs an immediate post-create duplicate check (cancelling unpaid duplicates or refunding/alerting on paid duplicates), with daily reconciliation as a backstop.

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.billing.*'`; `clean check bootJar`. Evidence: red run; the statement produced for E2 in the integration test (JSON excerpt).

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit; refund-before-payment, invoice-before-ID, failed-reissue projection and uncapped closing-bill tests pass.
2. The statement rows of Section 7 (E1 to E14, E17) reproduce exactly in `StatementCalculatorTest`; a late or lowered cap never reduces the accrued overage (E7, E14).
3. Period close and invoice creation are idempotent under re-runs and worker crashes (tests).
4. Statement amounts cannot change and statements cannot be deleted (trigger tests); a statement is in its plan's and account's currency, and a payment links to a statement or a refund to a payment only in the same currency (trigger and foreign-key tests).
5. Overdue invoices move ACTIVE accounts to PAST_DUE while still payable; reissue and duplicate handling never violate command uniqueness (tests). A reissue in progress and a replacement invoice both keep the overdue block; payment alone lifts it when no other outstanding block remains (J).
6. ADR-036 and the ADR-034 amendment appended; `clean check bootJar` green.
7. E20 and conversion/expiry tests reproduce exact minor units (INR paise); immutable statements preserve raw and billable counts separately, and no trial usage is billed.
8. Period close locks and marks the closing counter `closed_at` under the `10 s` PROPOSED total ingestion transaction lifetime (enforced via PostgreSQL 18 `SET LOCAL transaction_timeout`, `SET LOCAL statement_timeout`, and `@Transactional(timeout)`); concurrent boundary ingestion is counted once in either the closing statement or the next open period, never omitted from all statements (J).
9. Unless Razorpay invoice-create idempotency or unique `receipt` is verified and enabled, reclaimed/retried invoice creates evaluate `retry-quiet-period` against the preserved prior `last_attempt_started_at` (overwritten only when a provider attempt starts, never on claim or quiet-period reschedule), run recovery lookup before create, and run an immediate post-create duplicate check cancelling newer unpaid duplicates (or triggering alert + refund runbook when both are paid) (J).

#### N. Risk, rollback, scope
Risk HIGH (money). Rollback: `BILLING_PERIOD_CLOSE_ENABLED=false` stops `PeriodCloseJob` (the switch is added in this step, default `true`); statements already written stay. Not here: tax invoices (Q-B03), credit notes, partial payments. Accepted residual risk (`R-B4`): if Razorpay invoice-create idempotency is not available at implementation, automatic retry proceeds after `retry-quiet-period` rather than pausing statements in manual hold (avoiding blocked customer payment unblocks on transient HTTP timeouts), with any delayed-visibility duplicate remediated by the immediate post-create duplicate check and H.5's 60-day scan / refund runbook.

---

### Step B.8 — Tax boundary, billing observability, runbooks, data retention, PCI scope, test-mode end-to-end run, Phase B gate

**Effort:** M · **Risk:** MEDIUM · **Independent review:** required (gate) · **ADR:** ADR-036 amendment

#### A. Objective
Make live billing impossible until the tax-invoice process is decided, add metrics, alerts, runbooks and retention for billing data, document the PCI scope, and prove the whole chain once in Razorpay test mode.

#### B. Preconditions
B.1 to B.7 merged. Q-B03 answered for live mode (test mode can proceed without it). A Razorpay test-mode account configured (B.5 B).

#### C. Existing implementation (verify on the branch before writing)
Billing metrics introduced in B.2 to B.7 (each named in its step); `deploy/alerts/hookrelay.rules.yml` and promtool tests; `docs/runbooks/README.md` canonical list (count it at implementation: 21 runbooks plus `README.md` on `remediation/phase8` at the time of writing, before the remaining Phase 8 and Phase A additions); `RetentionJob`, `RetentionProperties`, `RetentionTable` rules.

#### D. Files
Create: `docs/runbooks/billing-webhooks.md`, `docs/runbooks/billing-period-close.md`, `docs/runbooks/billing-operations.md` (refunds through the Razorpay Dashboard and how the ledger records them, waiving or voiding a statement with SQL plus `CANCEL_INVOICE` and `recomputeCaps`, reissuing an invoice for an `UNPAID` statement with `REISSUE_OVERAGE_INVOICE` (B.7 H.7), refunding a customer charged for a superseded or expired checkout's subscription (`SUPERSEDED_CHECKOUT_ACTIVE`, B.5 H.3), handling a paid duplicate invoice, a currency-mismatch payment (`billing_payments.currency_mismatch = true`, B.5 H.2, B.7 H.4: refund it through the Razorpay Dashboard, whose `refund.processed` is recorded in the same currency, or, when the customer and the CA agree that it settles an invoice, waive or void that statement through the waiver procedure with the payment ID in the audit details; the payment is never relinked, re-flagged or converted by SQL), resetting a `FAILED` command after diagnosis (the same-row `UPDATE` of B.5 H.6), manual plan correction through the state machine's operator entry point, switching metering on only at the fenced period start, no historical backfill, and checking uncertain cutovers as in B.2 H.5, secret rotation for Razorpay keys and webhook secret with the previous-secret overlap); `docs/verification/phase-b-billing.md`; `billing/domain/TaxMode` (enum, initially `NOT_CONFIGURED` only; values are added when Q-B03 is decided).
Change: `ProductionConfigurationGuard` rule `CFG-BILL-TAX` (`razorpay.mode=live` requires `tax.mode != NOT_CONFIGURED`), `deploy/alerts/hookrelay.rules.yml` (+ tests), `docs/runbooks/README.md` and `scripts/test_verify_observability.py` (+3 runbooks on the count at implementation), `RetentionProperties` (fields `billingWebhookAge`, `billingCommandAge`, `billingNotificationAge`, `billingCheckoutAge` with their minimums), `RetentionTable` (constants `RAZORPAY_WEBHOOK_EVENTS`, `BILLING_COMMANDS`, `BILLING_NOTIFICATIONS`, `BILLING_CHECKOUTS`), `RetentionStore`/`RetentionJob` (rules: `razorpay_webhook_events` older than `billing-webhook-age` (90 days); `billing_commands` `SUCCEEDED` older than `billing-command-age` (90 days); `billing_notifications` older than `billing-notification-age` (400 days); `billing_checkouts` in `FAILED`, `EXPIRED` or `SUPERSEDED` older than `billing-checkout-age` (90 days); statements, payments, history and the billing contact columns never by default, Q-B05), `docs/billing.md` (PCI scope, data retention, support), `docs/observability.md` (metric catalogue), `README.md` (status row), `docs/architecture.md` (ADR-036 amendment).

#### E. Database
None.

#### F. API
None.

#### G. Configuration
`hookrelay.billing.tax.mode` (`CFG-BILL-TAX`). Retention keys `hookrelay.retention.billing-webhook-age` (90d), `billing-command-age` (90d), `billing-notification-age` (400d), `billing-checkout-age` (90d), with the existing validation pattern (B.2 added `usage-daily-age`).

#### H. Behaviour
**Metrics catalogue** (bounded tags only; no organization, plan code or Razorpay IDs as tags; every meter was introduced and named in its own step, B.8 only catalogues them and adds the inbox age gauge): `hookrelay.billing.usage.cap_rejections{kind=usage_cap|spend_cap|outstanding_balance}` (B.3), `hookrelay.billing.usage.period_rollovers` (B.2, counter incremented when `closed_at` rolls a late boundary ingestion to `clock_timestamp()`'s open period), `hookrelay.billing.webhooks{outcome=accepted|duplicate|conflicting_duplicate|invalid_signature|stale|unsupported_type}` (B.5), `hookrelay.billing.webhook_processing{outcome=processed|ignored|unmatched|unknown_plan|currency_mismatch|superseded|failed|retried}` (B.5), `hookrelay.billing.subscription_anomalies{kind=paused|resumed|unrequested_cancel|superseded_checkout_active|non_card_foreign_currency}` (B.5; the last kind raised from B.9 on), `hookrelay.billing.period_close_pending_billable_accounts` (B.7), `hookrelay.billing.inbox.oldest_age_seconds`, `hookrelay.billing.commands{kind,outcome=succeeded|retried|failed}` (kind is the fixed enum), `hookrelay.billing.razorpay_requests{operation,outcome}` (operation from a fixed list), `hookrelay.billing.accounts{status}` (gauge sampled by housekeeping), `hookrelay.billing.reconciliation_mismatches{check}`, `hookrelay.billing.notifications{outcome}` (B.4), `hookrelay.billing.plan_verification_failed` (B.5), `hookrelay.billing.accounts_missing` (B.3).
**Alerts** (each with a runbook link and promtool tests): `HookRelayBillingWebhookSignatureFailures` (any in 15 min), `HookRelayBillingInboxStalled` (oldest age > 15 min), `HookRelayBillingCommandsFailing` (any `failed` in 1 h), `HookRelayBillingReconciliationMismatch` (> 0 for 1 h), `HookRelayBillingPeriodCloseLate` (no `period-close` completion by 06:00 IST on day 1, computed from a gauge of the last completion time, or `period_close_pending_billable_accounts > 0` at 02:00 IST on day 1), `HookRelayBillingPlanVerificationFailed`, `HookRelayBillingNotificationsFailing`.
**Tax boundary.** `docs/billing.md` states the facts (Razorpay API invoices are not GST-compliant; prices are stored as charged amounts; no tax rate is in the code) and the options for Q-B03: (a) GST tax invoices produced by accounting or invoicing software from an operator export of statements and payments (a read-only SQL export documented in `billing-operations.md`), (b) a follow-up step that renders tax invoices in-house from a template approved by the maintainer's tax advisor, (c) other means the advisor prefers. Live mode stays blocked by `CFG-BILL-TAX` until one is configured. The Phase B gate covers INR billing only: foreign charges belong to B.9, behind Q-B18 and `CFG-BILL-INTERNATIONAL`, and the `hookrelay.billing.international` keys do not exist before B.9 (an unknown key fails start-up, Section 8).
**PCI scope.** Card and UPI details are entered only in Razorpay Checkout (hosted by Razorpay); HookRelay stores Razorpay IDs, amounts, statuses and the payment method type. The resulting PCI DSS self-assessment type and obligations are confirmed with Razorpay and, if required, a QSA (**VERIFY AT IMPLEMENTATION** with Razorpay's documentation on PCI responsibilities); this plan makes no compliance claim.
**Test-mode run** (maintainer-executed; outward action): on the staging VM with `RAZORPAY_MODE=test`, an owner subscribes to Starter with a Razorpay test card (https://razorpay.com/docs/payments/payments/test-card-details.md), the account becomes ACTIVE through the real webhook, usage beyond included events is generated with `scripts/bench/ingest_load.py` (the B3 load script), the period-close job is triggered for a synthetic closed period through the operator procedure, an overage invoice is created and paid in test mode, a failed renewal is simulated with Razorpay's failure test card, the account goes PAST_DUE and recovers; every step's evidence (statuses, webhook rows, statement JSON) goes into `docs/verification/phase-b-billing.md`.

#### I. Security and abuse cases
Alerts on signature failures (webhook probing or secret mismatch); retention bounds personal data in webhook payloads (Razorpay payment entities can carry customer email and phone) to 90 days; logs never contain payloads (verified by the log-capture tests of B.5).

#### J. Tests
Promtool tests for all seven alerts (fire and not fire). `ProductionConfigurationGuardTest`: `givenLiveModeWithTaxNotConfigured_whenPostProcessEnvironment_thenFailsWithBillingTaxRule`. Retention: `givenWebhookEventOlderThan90Days_whenRetentionRuns_thenDeleted`, `givenTerminalCheckoutOlderThan90Days_whenRetentionRuns_thenDeleted`, `givenOpenCheckout_whenRetentionRuns_thenKept`, `givenStatement_whenRetentionRuns_thenKept`. `scripts/test_verify_observability.py` passes with the runbook count increased by 3.

#### K. Documentation and ADR
ADR-036 amendment, appended as "Amendment (step B.8), <date>": the chosen tax process once Q-B03 is answered, or "pending; live mode blocked by the billing tax rule of `ProductionConfigurationGuard`". `docs/verification/phase-b-billing.md` per `docs/VERIFICATION_POLICY.md`.

#### L. Verification and PR evidence
`./gradlew --no-daemon clean check bootJar`; promtool; `python3 scripts/verify-observability.py`; docs lint; the test-mode run log.

#### M. Acceptance criteria (Phase B gate)
1. All J tests pass; `clean check bootJar` green.
2. Live mode refuses to start without a tax mode (test).
3. All seven alerts have passing promtool tests and runbooks with the seven sections; the runbook index lists three more files than before this step.
4. The test-mode run completed every scenario of H with evidence (CONDITIONAL PASS while the maintainer has not run it; FAIL if any scenario fails).
5. An independent reviewer records APPROVE on `docs/verification/phase-b-billing.md`.
6. The gate is for INR billing: every live plan row is INR and no account has `billing_currency = 'USD'` (verification query recorded in `docs/verification/phase-b-billing.md`); foreign customers wait for B.9.

#### N. Risk, rollback, scope
Risk MEDIUM. Rollback: revert. Not here: tax-invoice generation (Q-B03 follow-up), revenue reporting dashboards beyond the metrics.

---

### Step B.9 — Foreign business customers: USD plans, operator enablement, export tax evidence

**Effort:** M · **Risk:** HIGH · **Independent review:** required (a second currency, foreign charges and export tax evidence) · **ADR:** ADR-033 amendment, ADR-036 amendment

This step is an outline: it is **detailed when Q-B18 and Q-B19 are answered** (the CA's answers decide the export evidence, invoice wording and GST registration timing; the maintainer's price list decides the USD rows). Most of its data model already exists: B.1 created the currency columns, `international_billing_enabled_at` and the currency triggers, so this step never alters `billing_accounts`; its migration creates `billing_tax_registrations`, seeds the USD plans and adds the dispute status to `billing_payments`.

#### A. Objective
Let an operator enable an individual foreign business organization for international billing (D-B19), offer it USD plans paid by card through the existing Razorpay checkout, invoice its overage in USD, keep the payment ledger and reconciliation per currency and keep the export evidence the CA requires — without changing any INR behaviour.

#### B. Preconditions
B.1 to B.8 merged and the Phase B gate passed (INR). Q-B18 answered in writing by the CA (all seven points; required for live mode, test mode may proceed without it) and Q-B03's tax process extended to exports (a `tax.mode` value that covers them). Q-B19 answered (USD price list and the D-B20 revenue share). Razorpay international payments activated on the live account: bank-partner approval, the website's Terms, Privacy, Refund and Shipping pages, and the purpose code chosen at enablement (one code for all international transactions, Section 5.3). The USD plans created in the Razorpay Dashboard (monthly, interval 1, amounts equal to the catalogue rows), and the Razorpay webhook also subscribed to the `payment.dispute.*` events (H.6). The two facts Section 5.3 marks as not verified (recurring support of international card networks, Razorpay's FX markup) and the B.9 items of Section 15 checked with Razorpay and recorded in the PR. If Razorpay refuses, withdraws or limits international activation, B.9 stops and the MoR review of D-B20 starts.

#### C. Existing implementation (verify on the branch before writing)
B.1: `billing_plans.currency`, `billing_accounts.billing_currency`, `international_billing_enabled_at`, `ck_billing_currency_international`, `trg_billing_accounts_currency`, `trg_billing_plans_immutable`, `BillingAccountService.changeBillingCurrency` (rule of B.1 H) and the plan-list filter by currency; B.5: the checkout currency check (409), the checkout's composite foreign key and `trg_billing_checkouts_currency`, `RazorpayPlanVerifier` comparing `item.currency`, the `CURRENCY_MISMATCH` handling of charges (`currency_mismatch` ledger rows), the refund currency foreign key; B.7: `billing_statements.currency`, `trg_statement_currency`, the composite statement link of `billing_payments`, currency checks on `invoice.paid` and in reconciliation; B.8: `CFG-BILL-TAX`, `TaxMode`, `docs/runbooks/billing-operations.md`.

#### D. Files (outline)
Create: `billing/application/InternationalBillingService` (`enable(organizationId, country, scheme, number, verifiedAt, operatorReference)` and `disable(organizationId, operatorReference)`), `billing/repository/TaxRegistrationRepository`, `billing/application/InternationalBillingConsistencyCheck` (G), the operator command that calls it through the same operator entry point as B.8's manual corrections (never a console or machine route), `billing/application/PaymentDisputeApplier` (H.6), migration `V<next>__billing_usd_plans_and_tax_registrations.sql`. Change: `RazorpayClient.fetchDispute`, `WebhookInboxService` and `WebhookProcessor` (the `payment.dispute.*` types, H.6), `deploy/alerts/hookrelay.rules.yml` (+ promtool tests: alert `HookRelayBillingPaymentDisputed`), `BillingProperties` (nested record `International`), `ProductionConfigurationGuard` rules `CFG-BILL-INTERNATIONAL` and `CFG-BILL-RAZORPAY` (plan IDs of other currencies only when international billing is enabled, Section 8), `RazorpayPlanVerifier` (same scope), `application.yml`, `deploy/.env.prod.example` (`BILLING_INTERNATIONAL_ENABLED`), `hookrelay.billing.razorpay.plan-ids.<USD plan code>` entries, `docs/openapi.yaml` (`BillingAccount.billingCountry`, `internationalBillingEnabledAt`), `OpenApiContractTest`, `docs/billing.md`, `docs/runbooks/billing-operations.md`, `docs/architecture.md` (ADR amendments).

#### E. Database
```sql
-- Tax registrations, USD plans and dispute status for foreign business customers (step B.9, D-B18,
-- D-B19). ILLUSTRATIVE plan values: the PR replaces them with the price list approved under Q-B19.
-- Locks taken: CREATE TABLE billing_tax_registrations; its foreign key takes SHARE ROW EXCLUSIVE on
-- billing_accounts until commit (blocks billing-account writes briefly, not ingestion's reads);
-- ROW EXCLUSIVE on billing_plans (inserts only); ADD COLUMN (nullable, no default) takes ACCESS
-- EXCLUSIVE on billing_payments for a catalog-only change (only the billing events loop writes it; no
-- request path reads it). billing_accounts is not altered.
-- Populated-table safety: one new empty table, three new rows, one nullable column. Rollback:
-- forward-only; a later migration sets active = FALSE (plan rows are referenced by history and
-- statements and are never deleted).
SET LOCAL lock_timeout = '5s';

-- One current tax location and registration per organization (D-B19; Q-B03 adds Indian GSTINs here
-- if it decides to collect them). Written only by the audited operator action of H.1 (or the Q-B03
-- step). A registration number can be personal data (a sole proprietor's number; a GSTIN embeds the
-- holder's PAN): never logged, returned by an API or written to audit details, and retained with the
-- statements and tax records it supports (Q-B05). The number is stored normalised (upper case, no
-- spaces or punctuation); billing_country is ISO 3166-1 alpha-2.
CREATE TABLE billing_tax_registrations (
    organization_id UUID PRIMARY KEY REFERENCES billing_accounts(organization_id),
    billing_country CHAR(2) NOT NULL CHECK (billing_country ~ '^[A-Z]{2}$'),
    scheme VARCHAR(16) NOT NULL
        CHECK (scheme IN ('IN_GSTIN', 'EU_VAT', 'GB_VAT', 'AU_ABN', 'SG_GST', 'OTHER')),
    registration_number VARCHAR(32) NOT NULL CHECK (registration_number ~ '^[A-Z0-9]{2,32}$'),
    verified_at TIMESTAMPTZ NOT NULL,
    -- The operator's reference to the verification evidence kept outside the database (K).
    verification_reference VARCHAR(64) NOT NULL
        CHECK (verification_reference ~ '^[A-Za-z0-9._:/-]{1,64}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- A GSTIN belongs to an Indian billing address, and an Indian address to a GSTIN.
    CONSTRAINT ck_tax_registration_country CHECK ((scheme = 'IN_GSTIN') = (billing_country = 'IN'))
);

INSERT INTO billing_plans (code, display_name, tier, currency, monthly_fee_minor, included_events,
                           overage_block_size, overage_minor_per_block, hard_cap, trial_days,
                           max_projects, max_endpoints_per_project, credit_ceiling_minor,
                           default_spend_cap_minor, active, sort_order)
VALUES ('starter-usd-v1', 'Starter', 'STARTER', 'USD', 2900, 250000, 1000, 80, FALSE, 14, 5, 25, 5800, 5800, TRUE, 21),
       ('growth-usd-v1', 'Growth', 'GROWTH', 'USD', 9900, 1500000, 1000, 50, FALSE, 14, 20, 100, 19800, 19800, TRUE, 31),
       ('scale-usd-v1', 'Scale', 'SCALE', 'USD', 29900, 6000000, 1000, 30, FALSE, 14, 50, 250, 59800, 59800, TRUE, 41);

-- Latest Razorpay dispute status of a payment (H.6): status only, never amounts; NULL = never disputed.
ALTER TABLE billing_payments ADD COLUMN dispute_status VARCHAR(24)
    CHECK (dispute_status IS NULL OR dispute_status ~ '^[a-z_]{2,24}$');
```

#### F. API
No new console route. `BillingAccount` gains `billingCountry` (from `billing_tax_registrations`: ISO 3166-1 alpha-2, or null without a row) and `internationalBillingEnabledAt` (date-time or null); neither the registration scheme nor the number is returned. `GET …/billing/plans` already lists only FREE and the plans in the account's `billingCurrency` (B.1 F), so an enabled account sees the USD plans and every other account sees none. `POST …/billing/checkouts`, `…/trial` and `…/plan-change` for a plan in another currency → 409 `billing-state-conflict` (B.5 H.4, B.6). Amounts of a USD account are cents (`…Minor`, B.1 F).

#### G. Configuration
`hookrelay.billing.international.enabled` (Section 8; default `false`; `CFG-BILL-INTERNATIONAL`). The key means "billing in a currency other than INR is in operation", and the guard is tied to the accounts that exist, not only to the key: with `true`, live mode needs a tax mode that covers exports (environment part); with `false`, the operator command refuses to enable an organization, plans in another currency are neither required to have a Razorpay plan ID nor verified (they stay in the catalogue, `active`, but no account is billed in their currency, so `GET …/billing/plans` offers them to nobody), and `InternationalBillingConsistencyCheck` fails start-up if any billing account has `billing_currency <> 'INR'` (database part), because Razorpay would keep renewing that account's subscription while the export tax configuration was no longer enforced. Switching international billing off is therefore an operator procedure (K, N): move every USD account back to INR first, then set the key to `false`.

#### H. Behaviour (outline)
**H.1 Operator enablement.** After checking the business tax registration (for example an EU VAT number in VIES, a UK VAT number, an Australian ABN, a Singapore GST number) and the billing country, the operator runs the command; `InternationalBillingService.enable` runs in one transaction with the lock order of Section 5.6 (organization row, billing account, then the organization's `billing_tax_registrations` row) and, under the account lock: refuses unless `international.enabled` is true; normalises and validates the country (not `IN`) and the registration (scheme from the closed list other than `IN_GSTIN`, number normalised to the CHECK's pattern); inserts or replaces the organization's `billing_tax_registrations` row (country, scheme, number, `verified_at`, `verification_reference`); sets `international_billing_enabled_at = now()`; and calls `changeBillingCurrency(…, USD)`, whose rule (B.1 H) refuses otherwise. That an enabled account has a verified foreign registration is enforced by this service under the account lock, not by the database: a CHECK cannot read another table and this step adds no trigger to `billing_accounts`. Audit `BILLING_INTERNATIONAL_ENABLED` (ADR-031; actor `OPERATOR`, the actor type the audit table already admits since V28 (`AuditActor.operator()`, shown as "Operator" by F.7), with `details.operatorReference`, the scheme and the country; never the registration number). `disable` moves the currency back to INR under the same rule (an organization that has paid in USD qualifies once its subscription has ended and its statements are settled, B.1 H conditions 4, 6 and 7) and clears `international_billing_enabled_at` in one transaction, audited `BILLING_INTERNATIONAL_DISABLED`; it keeps the `billing_tax_registrations` row, which supports the export tax invoices already issued and follows the retention of statements and tax records (Q-B05: kept until the tax advisor sets the period, then deleted with the last record it supports). A re-enablement replaces the row; the Q-B03 tax-invoice process records the registration in force on each tax invoice it issues.
**H.2 Plans and checkout.** USD plans are listed only to USD accounts (B.1 F) and F.8 shows them only when `billingCurrency` is `USD`; a checkout, trial or plan change for a plan in another currency is refused with 409 (B.5 H.4, B.6). USD subscriptions are paid by card only (UPI and eMandate are INR only, Section 5.3); a snapshot of a USD subscription with another payment method raises `subscription_anomalies{kind="non_card_foreign_currency"}` and an alert. The INR mandate-limit design note of Section 7 (fees at or below ₹15,000) is not applied to USD fees: Razorpay's Subscriptions FAQ states that "The RBI guidelines apply only to domestic cards and not international cards" (Section 5.3); that this also exempts international cards from the ₹15,000 AFA limit is an inference, verified with Razorpay before B.9 (Section 15).
**H.3 Overage invoices in USD.** Period close writes the statement in USD (B.7 H.1); `OverageInvoiceCommandHandler` creates a Razorpay non-GST invoice in USD without tax rates ("You cannot add tax rates for invoices created using international currencies", Section 5.3). HookRelay's own tax invoice for the export (its GST treatment, for example zero-rated under an LUT, subject to the CA's answer to Q-B18, and the reverse-charge wording of Q-B18 (5)) is produced by the Q-B03 process, never by Razorpay.
**H.4 Ledger and reconciliation per currency.** Payments are recorded in their charged currency (B.5 H.2, B.7 H.4); a payment whose currency differs from its statement or subscription is recorded in its own currency with `currency_mismatch = true`, never linked to a statement, and raised as a reconciliation mismatch (B.5 H.2, B.7 H.4). Reconciliation compares each statement with its invoice and payment in the statement's currency; the operator export of statements and payments (B.8) groups by currency, and the INR settlement amounts come from Razorpay's settlement reports and FIRS, not from HookRelay's ledger.
**H.5 Export evidence and the D-B20 triggers** (runbook, operator-run): FIRS certificates downloaded per settlement, the purpose code recorded, the EDF submitted as the CA confirms under Q-B18 (4) (Notification FEMA 23(R)/2026-RB: deemed submitted for a remittance of not more than ₹10 lakh, otherwise within 30 days from the end of the invoice month), the realisation of every USD invoice followed against the period the CA confirms under Q-B18 (7) and an unpaid foreign statement written off, waived or voided only as the CA confirms, the LUT renewed each financial year as the CA confirms, and a monthly check of the foreign revenue share against Q-B19's threshold and of any foreign tax-registration duty (D-B20).
**H.6 Payment disputes** (every currency; international cards raise the chargeback and fraud risk, and until this step `payment.dispute.*` events were stored as `IGNORED`/`UNSUPPORTED_TYPE`). The `payment.dispute.*` events join the supported set of B.5 H.1 (**VERIFY AT IMPLEMENTATION** the event names, the dispute entity, its statuses and the fetch endpoint in Razorpay's webhook and API documentation, https://razorpay.com/docs/webhooks/ and https://razorpay.com/docs/api/; the Razorpay webhook is also subscribed to them, B.9 B). Processing follows B.5 H.2: the dispute is fetched from Razorpay outside any transaction, matched through `billing_payments.id = dispute.payment_id`, and applied under the organization and account locks of Section 5.6 by `PaymentDisputeApplier`, which sets only `billing_payments.dispute_status` to the fetched status (no amount, no statement change, no state transition; a lost dispute is handled by the operator as a refund or a waiver, below) and audits `BILLING_PAYMENT_DISPUTED` (actor SYSTEM, `details {"paymentId", "status"}`). An unmatched dispute is retained as `IGNORED`/`UNMATCHED` and still raises the alert. Metric `hookrelay.billing.payment_disputes{event=created|under_review|action_required|won|lost|closed|other}` (bounded: the event-type suffix from a fixed list, anything else `other`; no payment or organization tags) and alert `HookRelayBillingPaymentDisputed` (any `created` or `action_required` in 1 h, runbook link to the dispute procedure of K).

#### I. Security and abuse cases
Enablement only through the audited operator command, never from a request (a customer cannot choose its own currency or claim to be foreign); the country and registration are checked by the operator and constrained by the CHECKs of `billing_tax_registrations`; registration numbers are treated as personal data (sole proprietors; a GSTIN embeds the holder's PAN): the number is stored only in that table and read only by the operator command and the B.8 operator export (the console API returns the country alone), retained with the tax records they support (Q-B05); one currency per account, enforced by the trigger and `Money`; no conversion between currencies anywhere; a mismatched payment is recorded in its own currency, flagged and never linked to a statement or counted in a balance; disputes are recorded and alerted (H.6); the full registration number is not exposed by the console API or written to logs or audit details; live foreign charges are impossible without the export tax configuration (`CFG-BILL-INTERNATIONAL`).

#### J. Tests (outline)
Unit: `EventCapCalculatorTest` and `StatementCalculatorTest` gain the USD worked example E21 (ILLUSTRATIVE `starter-usd-v1`: included 250,000, block 1,000, rate 80 cents, default cap 5,800 cents, so `S = 250,000 + floor(5,800/80) × 1,000 = 250,000 + 72 × 1,000 = 322,000`; 312,345 accepted → overage 62,345 → 63 blocks × 80 = 5,040 cents (USD 50.40); the fixed fee of 2,900 cents is charged by the subscription): `givenUsdStarterWith312345Events_whenComputed_then5040CentsUsd`. Integration: *red first* `givenOperator_whenInternationalBillingEnabled_thenRegistrationRecordedUsdSetAndAudited`; `givenInternationalDisabledInConfiguration_whenOperatorEnables_thenRefusedAndUnchanged`; `givenIndianCountryOrMissingRegistration_whenOperatorEnables_thenRefused`; `givenGstinAbroadOrForeignSchemeInIndia_whenRegistrationInsertedInSql_thenCheckViolation`; `givenMalformedRegistrationNumberOrReference_whenInsertedInSql_thenCheckViolation`; *red first* `givenUsdAccountThatPaidAndSubscriptionEnded_whenOperatorDisables_thenInrAndRegistrationKept`; `givenEnabledAccount_whenGetBilling_thenCountryReturnedAndNumberAbsent`; *red first* `givenUsdAccountAndInternationalDisabled_whenStarted_thenStartupFails`; `givenInternationalDisabledAndNoUsdPlanIds_whenRazorpayEnabled_thenGuardPassesAndVerifierSkipsUsdPlans`; `givenInternationalEnabledAndMissingUsdPlanId_whenPostProcessEnvironment_thenFailsWithBillingRazorpayRule`; `givenPaidOrOutstandingAccount_whenOperatorEnables_then409AndUnchanged`; `givenUsdAccount_whenInrPlanAssignedInSql_thenTriggerRejects`; `givenUsdPlanRowsMigrated_whenVerified_thenRazorpayPlansMatchCurrencyAndAmount`; `givenUsdAccount_whenGetPlans_thenOnlyFreeAndUsdPlans`; `givenInrAccount_whenCheckoutForUsdPlan_then409BillingStateConflict`; `givenUsdAccount_whenCheckoutForInrPlan_then409BillingStateConflict`; `givenUsdAccountSubscribed_whenChargedWebhookProcessed_thenPaymentRecordedInUsd`; `givenUsdChargeReportedInInr_whenProcessed_thenRecordedFlaggedUnlinkedAndReconciliationMismatch`; `givenUsdStarterWith312345Events_whenPeriodClosed_thenUsdStatementAndUsdInvoiceWithoutTaxRates` (E21, `RazorpayStub`); `givenUsdAndInrStatements_whenReconciled_thenEachComparedInItsOwnCurrency`; `givenEnablement_whenAuditRead_thenNoFullRegistrationNumber`; *red first* `givenDisputeCreatedWebhook_whenProcessed_thenDisputeStatusRecordedOnPaymentAndAlertMetricIncremented`; `givenDisputeForUnknownPayment_whenProcessed_thenRetainedUnmatchedAndCounted`; `givenDisputeStatusesOutOfOrder_whenProcessed_thenFetchedStatusRecorded`; promtool tests for `HookRelayBillingPaymentDisputed` (fire and not fire). `ProductionConfigurationGuardTest`: `givenLiveModeInternationalEnabledAndTaxNotConfiguredForExports_whenPostProcessEnvironment_thenFailsWithBillingInternationalRule`. Test mode (maintainer-run): a USD subscription with Razorpay's international test card, a USD overage invoice paid, FIRS availability checked.

#### K. Documentation and ADR
`docs/billing.md` (who can be billed in USD, card only, what the invoices are, the customer's reverse-charge responsibility as the CA words it); `docs/runbooks/billing-operations.md` (enable and disable procedure with the verification evidence kept outside the database and referenced by `verification_reference`, switching international billing off only after every USD account is back in INR (G), FIRS, purpose code, EDF, LUT, the D-B20 monthly check, and a payment-dispute procedure: answer the dispute in the Razorpay Dashboard before its deadline with the statement, the usage record and the accepted terms; on a lost dispute record the outcome and decide, as for a refund, whether the statement is waived; repeated disputes from one organization are escalated to the maintainer, who may cancel its subscription). ADR-033 amendment, appended as "Amendment (step B.9), <date>": USD plans for operator-enabled foreign businesses; one billing currency per account, enforced by a trigger; amounts never converted or combined across currencies. ADR-036 amendment, appended as "Amendment (step B.9), <date>": USD overage invoices are Razorpay non-GST payment requests; the export tax invoice and the export evidence follow the Q-B03 process and the CA's Q-B18 answers.

#### L. Verification and PR evidence
`./gradlew --no-daemon test --tests 'com.hookrelay.billing.*'`; `clean check bootJar`; the test-mode USD run recorded in `docs/verification/phase-b-billing.md`. Evidence: red run; the CA's written Q-B18 answers (referenced, not committed if confidential); the approved Q-B19 price list.

#### M. Acceptance criteria
1. All J tests pass; red-first failed on the parent commit; every B.1 to B.8 test still passes (no INR behaviour change).
2. The migration creates `billing_tax_registrations`, inserts plan rows and adds `billing_payments.dispute_status`; `billing_accounts` is not altered.
3. Live mode with `international.enabled=true` refuses to start unless the tax mode covers exports, and any mode refuses to start with `international.enabled=false` while an account is billed in another currency than INR; with it `false`, no plan ID of another currency is required or verified (tests); no foreign charge happens in live mode before Q-B18 is answered.
4. A USD account sees only USD paid plans, is charged and invoiced in USD and reconciles in USD; a cross-currency checkout, plan change, trial or plan assignment is refused, and a cross-currency payment is recorded flagged and unlinked (tests).
5. Payment disputes are stored, recorded on the payment as a status, metered with bounded labels and alerted (tests).
6. The test-mode USD run is recorded; ADR-033 and ADR-036 amendments appended.

#### N. Risk, rollback, scope
Risk HIGH (foreign charges, tax evidence). Rollback: new enablements stop at once because only the operator command enables an organization; each USD account is then cancelled at cycle end, its statements settled and `disable` run under the B.1 H rule; only when no USD account remains is `BILLING_INTERNATIONAL_ENABLED` set to `false` (start-up refuses it earlier, G); USD plans are deactivated by a forward migration. Known limitation: only the billing country is stored (`billing_tax_registrations`), not a US state, so US economic nexus is tracked by the operator's D-B20 check rather than by the system. Not here: consumers and unregistered businesses (D-B19), currencies other than USD, currency conversion, an MoR (D-B20).

---

## 10. Implementation order and parallelism

```
R9.3 release decision --> B.1 catalogue, accounts --> B.2 metering --> B.3 caps, spend cap, alerts
                                                                          |
                                                                          v
                                                              B.4 notifications --> B.5 Razorpay --> B.6 trial, lifecycle --> B.7 period close, invoices --> B.8 gate
                                                                                                                                                              |
                                                                                                                                                              v
                                                                                                                                 Q-B18 and Q-B19 answered --> B.9 foreign business customers (USD)
Frontend: F.8 (usage and billing pages) after B.7; its read-only usage panel may start after B.2.
```

- Serial by necessity: B.1 → B.2 → B.3 (same ingestion path and tables); B.5 → B.6 → B.7 (same state machine and worker).
- B.4 can be developed in parallel with B.3 (different files except `application.yml`); merge B.3 first.
- B.5 needs B.4 only for its notifications; if the email provider is not decided, B.4 merges with email disabled and B.5 proceeds.
- The beta stays free throughout: B.2 and B.3 are deployed with metering and enforcement switched off until the maintainer turns them on for launch.
- Each HIGH step (B.2, B.3, B.5, B.6, B.7, B.9) gets an independent review before merge.
- B.9 starts only after the Phase B gate (B.8) and the answers to Q-B18 (live mode) and Q-B19; it changes no table and no frontend code, because B.1 made the model and the API currency-aware.

---

## 11. ADRs written by this plan

| ADR | Title | Step |
|---|---|---|
| ADR-033 | Billing model — accepted-event metering, calendar-month periods, plan catalogue, caps that never drop accepted work | B.1 (amended by B.2, B.3, B.9) |
| ADR-034 | Razorpay integration — Subscriptions for the fixed fee, Invoices for overage, REST without the SDK, webhook inbox and command outbox | B.5 (amended by B.7) |
| ADR-035 | Trial and billing-account state machine | B.6 |
| ADR-036 | Period close, statements and the tax-invoice boundary | B.7 (amended by B.8, B.9) |

Full texts are in the steps; the cross-plan index is `docs/AUTH_PLAN.md` Section 11. The numbers are fixed: an ADR whose step has not landed is a gap, and ADRs may be appended out of numeric order. Each amendment is a dated "Amendment (step B.n)" subsection appended to its ADR.

---

## 12. Dependency admission notes (AGENTS.md section 4.1)

| Component | Decision | Identity and provenance | Maintainer health | Compatibility | Vulnerabilities | License | Footprint | Alternatives |
|---|---|---|---|---|---|---|---|---|
| Razorpay REST API | **use**, through `RestClient` over the existing HttpClient 5 | `https://api.razorpay.com/v1`, documented at https://razorpay.com/docs/api/ | vendor-operated | HTTPS JSON; no library | n/a (no code added); TLS to Razorpay with the JDK trust store | Razorpay terms of service (maintainer's agreement with Razorpay) | none new | SDK (below) |
| `com.razorpay:razorpay-java` (official SDK) | **do not add** (D-B09, PROPOSED) | Maven Central `com.razorpay:razorpay-java`; the Maven Central search API reported `latestVersion 1.4.8`, last published 2024-10-23 (checked 2026-12-04; more than two years without a release) | weak release cadence relative to the stack's update policy | Java version support and Jackson-free JSON handling: **VERIFY AT IMPLEMENTATION** at https://github.com/razorpay/razorpay-java if reconsidered | check OSV/GitHub advisories if reconsidered | MIT (**VERIFY AT IMPLEMENTATION** in the repository) | brings its own HTTP and JSON libraries (**VERIFY**: the POM could not be fetched through the build environment's proxy) that would duplicate HttpClient 5 and Jackson 3 (AGENTS.md section 4.2: avoid overlapping libraries) | REST via `RestClient` (chosen): about ten endpoints, signature checks are a few lines of `javax.crypto.Mac` |
| `spring-boot-starter-mail` (B.4, only if SMTP is chosen) | **conditional** | BOM-managed, Maven Central | Spring project; implementation Eclipse Angus Mail | Boot 4.1.2 BOM | dependency-check/OSV in CI | Jakarta Mail API and Angus Mail are dual-licensed (EPL-2.0 or GPL-2.0 with Classpath Exception; **VERIFY AT IMPLEMENTATION** with `dependencyInsight` and the artifacts' POMs) — flagged for the maintainer's licence review (AGENTS.md section 4.1 item 5) against the proprietary [LICENSE](../LICENSE) decided on 2026-12-05 (Q-B14) | two artifacts | provider HTTP API through `RestClient` (no dependency, vendor-specific) |
| Razorpay Checkout script (browser) | used by F.8 | `https://checkout.razorpay.com/v1/checkout.js` (verified in the Subscriptions integration guide) | vendor-operated | — | third-party script in the dashboard: loaded only on billing pages, CSP-restricted (`docs/FRONTEND_PLAN.md` F.8) | Razorpay terms | — | Subscription links (Razorpay-hosted page, no script in the dashboard; a fallback if CSP or SRI requirements cannot be met) |

---

## 13. Risks and open questions

| # | Question | Recommendation | Needed by |
|---|---|---|---|
| Q-B01 | Metering unit (D-B05). | Accepted events, with fan-out bounded by plan endpoint limits (Section 5.2). | B.1 |
| Q-B02 | Trial with card or mandate upfront (D-B08). | No card upfront; trial on a hard cap; revisit with the abuse metric of Section 5.5. | B.6 |
| Q-B03 | GST: registration, whether prices include GST, tax-invoice issuance (Razorpay API invoices cannot be GST-compliant), place of supply, invoice numbering, records, and whether a GSTIN is collected (if it is, it goes into `billing_tax_registrations` with scheme `IN_GSTIN`, a table created by whichever of B.9 or the Q-B03 step lands first; `billing_accounts` gets no column for it; a GSTIN embeds the holder's PAN, so it is treated as personal data like every registration number, B.9 I). | Flag for the maintainer and a tax advisor; this plan decides nothing legal. Live mode is blocked until a process is configured (`CFG-BILL-TAX`). | B.8 (live) |
| Q-B04 | Email provider for billing notifications (same decision as `docs/AUTH_PLAN.md` Q-A03). | One transactional provider for Keycloak and billing; HTTPS API or SMTP with STARTTLS. | B.4 |
| Q-B05 | Retention period for statements, payments and billing history. | Keep indefinitely until the tax advisor states the required period (commonly several years for tax records); no automatic deletion in Phase B. | B.8 |
| Q-B06 | Prices, included events, limits, and grandfathering when prices change. | Start from the ILLUSTRATIVE table; never edit a plan row's price; new codes for new prices; existing subscriptions keep their plan until migrated with notice. | B.1 |
| Q-B07 | Counter contention if B.2's benchmark misses its threshold. | Only then: sharded counters (N rows per organization and period, random shard per increment, sum on read; the cap check becomes approximate by at most N − 1 events) — a separate PR with its own review. | B.2 |
| Q-B08 | Immediate upgrades, proration, plan changes for UPI/eMandate subscriptions. | Defer; scheduled changes for card subscriptions only; measure requests. | B.6 |
| Q-B09 | Beta organizations at launch. | Move all beta organizations to FREE with a one-time trial available (their `trial_consumed` is false); announce the date; optionally a longer trial through an operator procedure (`trial.days` up to 60). | B.1 |
| Q-B10 | Overage collection: invoices (A) or token charges (B), Section 5.4. | A at launch; switch trigger: unpaid overage above 5 % of overage billed over two months. | B.7 |
| Q-B11 | Usage period: IST calendar month or the Razorpay subscription cycle. | IST calendar month (D-B06): one period for every organization, simple close job, predictable for customers. | B.2 |
| Q-B12 | Default spend cap for new paid accounts (D-B14 control 2, orchestrator round 2). | **PROPOSED: 2 × the plan's monthly fee** (`billing_plans.default_spend_cap_minor`: Starter 299,800, Growth 999,800, Scale 2,999,800 paise), applied at activation into a paid plan with `spend_cap_source = 'DEFAULT'`; an owner may raise or remove it explicitly (audited; that change is the customer's acceptance). With the default, Starter accepts at most 324,000 events per month (74 overage blocks, ₹2,960.00), Growth 1,899,000 and Scale 7,999,000. A DEFAULT cap follows the billing plan of the period (an upgrade at once, a downgrade from the next period); an OWNER cap is kept; a downgrade to FREE keeps the cap for the closing period's bill and period close clears it. Owners can reset to the default with `{"source": "DEFAULT"}`. The checkout page (F.8) shows the default and how to change it. | B.3 (mechanism), B.1 (values) The checkout may durably request an OWNER cap, including explicit removal; later owner changes win at activation (B.5). |
| Q-B13 | Razorpay merchant onboarding (business entity, KYC, settlement account, live-mode activation). | Prerequisite outside engineering; test mode suffices until B.8's gate. | B.8 (live) |
| Q-B14 | The project's own licence (open in R8.7) affects the review of dual-licensed mail libraries. | Decide the licence before B.4 adds a mail dependency; otherwise use an HTTPS provider API. **DECIDED 2026-12-05** (maintainer): HookRelay is proprietary, all rights reserved ([LICENSE](../LICENSE)); a dual-licensed or copyleft mail library still needs the maintainer's licence review before B.4 adds it ([dependency-review.md](dependency-review.md#hookrelays-own-licence--2026-12-05)). | B.4 |
| Q-B15 | Outstanding-overage credit ceiling per plan (D-B14 control 1, orchestrator round 2). | **PROPOSED: 2 × the plan's monthly fee** (`billing_plans.credit_ceiling_minor`: Starter 299,800, Growth 999,800, Scale 2,999,800 paise). Only issued, unpaid overage invoices of closed periods count; the current period's accrual never does. While they exceed the ceiling, or while any overage invoice is overdue, over-quota ingestion gets 429 `spend-cap-reached` with `reason: "OUTSTANDING_BALANCE"`, `liftable: true`, until the invoice is paid; included events and accepted events are unaffected. Consequence to confirm: a customer who raised the cap and had a large month (E18) is refused over-quota events next month between invoice issue and payment if that invoice exceeds the ceiling. Alternatives: another multiple; an operator-set per-account override column (would have to be added to B.1 because of the no-ALTER rule); `NULL` (no ceiling; an overdue invoice still blocks). | B.1 (values), B.3 (enforcement), B.7 (inputs) Reissuing an expired invoice never lifts this block, even if its replacement due date is in the future. |
| Q-B16 | Spend-cap change semantics (D-B13, PROPOSED by the orchestrator). | **PROPOSED**: a change applies only to usage after it; the cap is the whole period's maximum overage; accrued overage is always billed; a new cap below the accrued overage stops new over-quota events at once (E7, E11 to E14). Alternative considered: refusing such a cap with 409 (the review's option a); rejected because the owner's intent ("stop spending now") is then impossible to express. | B.3 |
| Q-B17 | Trial requested after an earlier paid interval in the same IST usage period. | PROPOSED: refuse trial start until the next period (409, no trial consumed), so the single-plan statement never loses earlier accrued paid charges when a trial conversion resets the paid allowance. | B.6 |
| Q-B18 | Export of services to foreign business customers (D-B19), for the maintainer's CA: (1) Does Razorpay PA-CB settlement in INR, with its FIRS/e-FIRA, satisfy IGST Act s.2(6)(iv) "convertible foreign exchange" and the Rule 89 BRC/FIRC evidence, or is a wire with a bank FIRC needed? (2) Is the webhook API "OIDAR" (IGST Act s.2(17)), and does it matter here (s.13(12) still places the supply at the recipient's location)? (3) When to register for GST and file the LUT (form RFD-11): exports count toward the ₹20 lakh aggregate turnover (CGST Act s.2(6)). (4) The export declaration under Notification FEMA 23(R)/2026-RB, the Foreign Exchange Management (Export and Import of Goods and Services) Regulations, 2026 (in force 1 October 2026; amended 22 September and 2 November 2026; verified 2026-12-10 at https://www.rbi.org.in/Scripts/BS_FemaNotifications.aspx?Id=13277 and in RBI's FAQ of 20 November 2026, https://www.rbi.org.in/Scripts/FAQView.aspx?Id=181): an exporter of services other than a resident individual is deemed to have submitted the EDF when the inward remittance is not more than ₹10 lakh (Regulation 3(2)(b); FAQ Q4: "where the value of each inward remittance exceeds ₹10 lakh"), and otherwise submits it within 30 days from the end of the month in which the invoice is raised (Regulation 3(2); for services other than software also on or before the date of receipt of payment, Regulation 3(2)(d) and FAQ Q7), one EDF may cover a month's exports (3(2)(c)) and the authorised dealer may extend the period (3(2)(e)). For the CA: whether HookRelay's service is "software" in the Regulations' definition (2(1)(e)), how card payments settled in INR through PA-CB count as inward remittances, and how instalments (one customer's monthly subscription charges and overage invoices) aggregate against the ₹10 lakh threshold, which neither the Regulations nor the FAQ resolve. (5) Invoice wording for EU and UK reverse charge. (6) The UK change from 1 April 2027 (Section 5.8). (7) An UNPAID USD overage statement is an unrealised export receivable: services must be realised within nine months from the invoice date (twelve months when invoiced or settled in INR; Regulation 5(1)(a) of the same Regulations, periods substituted by Notification FEMA 23(R)/(1)/2026-RB of 22 September 2026, previously fifteen and eighteen months; verified 2026-12-10 on the RBI page above, for the CA to confirm its application); a reduction or non-realisation needs the authorised dealer's permission, by the exporter's declaration for an invoice up to ₹10 lakh (Regulation 6), and proceeds unrealised beyond one year from the due date restrict further exports to full advance payment or a letter of credit (Regulation 13). For the CA: how a foreign statement is written off, waived or voided (B.7's `WAIVED` and `VOID`, the B.8 waiver procedure) consistently with these rules, and whether the Razorpay invoice (a payment request) or HookRelay's tax invoice starts the realisation period. | No foreign charge in live mode until all seven are answered: this is B.9's gate (B.9 B, `CFG-BILL-INTERNATIONAL`). The plan decides nothing legal (Section 5.8, as Q-B03). | B.9 (live) |
| Q-B19 | The USD price list (fee, included events, overage rate, default spend cap and credit ceiling per USD plan), and the share of revenue from foreign customers that triggers the MoR review of D-B20. | **Share decided** (maintainer, 2026-12-10): 20 % of total billed revenue over the last three calendar months, checked monthly in the H.5 review. **Price list open:** set when B.9 is detailed, after the CA answers Q-B18; B.9's migration seeds the USD plan rows from it. Until then B.9 uses ILLUSTRATIVE numbers (Starter USD 29, Growth USD 99, Scale USD 299) in tests only. | B.9 |

Risks: R-B1 a cap refuses events customers expected to be accepted (mitigation: alerts at 80 % and 100 %, typed 429 with `Retry-After`, dashboard banner, a default spend cap the owner can raise or remove, `liftable` and reason-specific details); R-B2 counter contention slows ingestion (B.2 benchmark gate, Q-B07); R-B3 missed or forged webhooks (signature, inbox, snapshot fetch, daily reconciliation, alerts); R-B4 duplicate invoices (policy choice: automatic retry after `retry-quiet-period` is kept rather than holding timed-out statements manually; command uniqueness, verified Razorpay idempotency/unique `receipt` if supported or quiet-period recovery lookup plus immediate post-create duplicate check cancelling unpaid duplicates and triggering paid-duplicate refund runbook, H.5 60-day daily backstop accepting residual delayed-visibility duplicates, tests); R-B5 unpaid overage (dunning with payable invoices through the grace, the default spend cap and the outstanding-balance block of D-B14, Q-B10 trigger); R-B6 tax non-compliance (live mode blocked until Q-B03); R-B7 Razorpay API change (stub tests plus the test-mode run on every Razorpay-related change); R-B8 a charge in the wrong currency or a foreign charge without export tax evidence (one billing currency per account enforced by a trigger and `Money`, currency checks on every payment, the Q-B18 gate and `CFG-BILL-INTERNATIONAL`, D-B20's MoR review triggers).

---

## 14. Step summary table

| ID | Title | Risk | Independent review | Depends on | Phase gate |
|---|---|---|---|---|---|
| B.1 | Plan catalogue, billing accounts, plan limits, billing read API | MEDIUM | no | R9.3 decision, A.3, A.5 | Phase B gate (B.8) |
| B.2 | Usage metering in the ingestion transaction, rollups, reconciliation, usage API | HIGH | required | B.1 | same |
| B.3 | Caps and spend caps on ingestion, overage calculation, spend alerts | HIGH | required | B.2 | same |
| B.4 | Billing notifications: in-app and email | MEDIUM | no | B.3, Q-B04 | same |
| B.5 | Razorpay REST client, checkout, signatures, webhook inbox, command outbox | HIGH | required | B.1 to B.4 | same |
| B.6 | Trial lifecycle and the state machine; cancellation, dunning, plan change, deactivation guard | HIGH | required | B.5 | same |
| B.7 | Period close, statements, overage invoices, payment ledger, reconciliation | HIGH | required | B.6 | same |
| B.8 | Tax boundary, observability, runbooks, retention, PCI scope, test-mode run, gate | MEDIUM | required (gate) | B.1 to B.7 | decides the Phase B gate |
| B.9 | Foreign business customers: USD plans, operator enablement, export tax evidence | HIGH | required | B.8, Q-B18 (live), Q-B19 | own acceptance criteria (B.9 M) after the Phase B gate |

---

## 15. External facts: verified and to verify

Verified on 2026-12-04 from official Razorpay documentation (pages fetched as Markdown from `razorpay.com/docs`):
- Subscriptions overview, payment methods (cards, UPI Autopay, eMandate), mandate limits (₹15,000 without AFA; UPI frictionless ₹15,000; eMandate ₹1,00,00,000) — https://razorpay.com/docs/payments/subscriptions/ , https://razorpay.com/docs/payments/subscriptions/supported-payment-methods.md
- Create Subscription parameters and statuses — https://razorpay.com/docs/api/payments/subscriptions/create-subscription/
- Subscription life cycle, authentication amounts by start date and upfront amount (₹5 auto-refunded for a future start), invoices per charge — https://razorpay.com/docs/payments/subscriptions/workflow.md
- Subscription states including `pending`, `halted`, `paused`, `expired`, `completed` — https://razorpay.com/docs/payments/subscriptions/states.md
- Trial period through a future start date — https://razorpay.com/docs/payments/subscriptions/create.md
- Add-ons deprecated; card-only subscription updates; card mandate limits — https://razorpay.com/docs/payments/subscriptions/faqs.md
- Retry model (T+1 to T+3, then `halted`); a card change in `pending` charges the last invoice; invoices created in `halted` are not charged, also after reactivation — https://razorpay.com/docs/payments/subscriptions/payment-retries.md (re-read 2026-12-04)
- Create Subscription: no `customer_id` request parameter, `customer_id` "populated automatically once the customer completes the authorisation transaction", `start_at` "cannot be lesser than the current time" — https://razorpay.com/docs/api/payments/subscriptions/create-subscription/ (re-read 2026-12-04)
- Invoices: `expire_by` "should be at least 15 minutes after current time"; `receipt` appears in the response only — https://razorpay.com/docs/api/payments/invoices/create-with-customer-id.md (re-read 2026-12-04)
- Subscription webhook events — https://razorpay.com/docs/payments/subscriptions/subscribe-to-webhooks.md
- `cancel_at_cycle_end` — https://razorpay.com/docs/api/payments/subscriptions/cancel-subscription.md
- Checkout signature formula and `checkout.razorpay.com/v1/checkout.js` — https://razorpay.com/docs/payments/subscriptions/integration-guide.md
- Webhook signature (`X-Razorpay-Signature`, HMAC-SHA256 of the raw body), `x-razorpay-event-id`, at-least-once delivery, 5-second timeout, 24-hour retries then disablement, no ordering guarantee, old secret for retried events — https://razorpay.com/docs/webhooks/validate-test.md , https://razorpay.com/docs/webhooks/best-practices.md , https://razorpay.com/docs/webhooks/faqs.md
- Invoices API parameters and "You cannot create GST compliant invoices using APIs" — https://razorpay.com/docs/api/payments/invoices/create-with-customer-id.md
- Recurring Payments (tokens, `max_amount`, `frequency` incl. `as_presented`, pre-debit notification lead time 36 h 5 min, no automatic retry with the notification object) — https://razorpay.com/docs/payments/recurring-payments.md , https://razorpay.com/docs/api/payments/recurring-payments/cards/create-authorization-transaction.md , https://razorpay.com/docs/api/payments/recurring-payments/cards/create-subsequent-payments.md
- Maven Central search API for `com.razorpay:razorpay-java`: latest 1.4.8, timestamp 2024-10-23 — https://search.maven.org/solrsearch/select?q=g:com.razorpay+AND+a:razorpay-java
- PostgreSQL 18 `transaction_timeout` terminates any session transaction exceeding the specified duration (unlike `statement_timeout`, it bounds the entire transaction including idle-in-transaction pauses after statements) — https://www.postgresql.org/docs/18/runtime-config-client.html#GUC-TRANSACTION-TIMEOUT (checked 2026-12-04)

Verified on 2026-12-10 (provider and market choice, D-B16 to D-B20): Razorpay international payments, activation, purpose codes, FIRS, RBI PA-CB register entry, subscriptions and invoices in other currencies, and pricing (Section 5.3 rows marked 2026-12-10); Stripe, Paddle, Dodo Payments, Lemon Squeezy and FastSpring facts and the tax-rule sources (Section 5.8). Re-read on 2026-12-10 for the review fixes: Notification FEMA 23(R)/2026-RB as amended up to 2 November 2026 (Regulations 2(1)(e), 3(2), 5(1), 6 and 13) at https://www.rbi.org.in/Scripts/BS_FemaNotifications.aspx?Id=13277 and RBI's FAQ of 20 November 2026 on it (Q3, Q4, Q7, Q12) at https://www.rbi.org.in/Scripts/FAQView.aspx?Id=181 (Q-B18 (4) and (7)). Not re-read: the Streamlined Sales Tax and HMRC pages behind the US and UK wording of Section 5.8 (reported by the independent review of 2026-12-10); New York's threshold was dropped from D-B20 rather than cited unread.

VERIFY AT IMPLEMENTATION (thing to check → where):
- Which card networks support recurring charges on international cards, and Razorpay's FX markup percentage (not verified on 2026-12-10) → Razorpay support and https://razorpay.com/docs/payments/international-payments/ (B.9)
- Razorpay's authorisation amount for a USD subscription with a future `start_at` (₹5, auto-refunded, for INR subscriptions, Section 5.3; the amount, currency and refund for a USD subscription, which a trial conversion through B.6 H.2 triggers) → https://razorpay.com/docs/payments/subscriptions/workflow.md and a test-mode international subscription (B.9)
- That international card subscriptions are not bound by the ₹15,000 AFA limit (an inference from the FAQ's "The RBI guidelines apply only to domestic cards and not international cards", B.9 H.2) → https://razorpay.com/docs/payments/subscriptions/faqs.md and Razorpay support (B.9)
- Payment dispute webhook event names, the dispute entity, its statuses and the fetch endpoint (B.9 H.6) → https://razorpay.com/docs/webhooks/ , https://razorpay.com/docs/api/ (B.9)
- For a USD subscription charge or invoice payment: that the payment entity's `amount` is in cents and `currency` is `USD`, and which fields (for example a base amount and base currency) carry the INR settlement value → https://razorpay.com/docs/api/payments/ and a test-mode international payment (B.9)
- That Razorpay plans and invoices created in USD take `amount` in cents (the currency's smallest sub-unit) → https://razorpay.com/docs/payments/subscriptions/create-plans.md , https://razorpay.com/docs/payments/invoices.md (B.9)
- API authentication scheme (HTTP Basic with key ID and secret) and the key-ID prefixes per mode → https://razorpay.com/docs/api/authentication/ (B.5)
- Webhook event-ID format and header capitalisation on a real delivery → https://razorpay.com/docs/webhooks/validate-test.md (B.5)
- Subscription entity fields (`customer_id`, `current_start`, `current_end`, `charge_at`, `notes`) → https://razorpay.com/docs/api/payments/subscriptions/entity.md (B.5)
- Whether a subscription in `created` state can be cancelled through the API (superseded checkouts) → https://razorpay.com/docs/api/payments/subscriptions/cancel-subscription.md (B.5)
- Update Subscription parameters (`plan_id`, `schedule_change_at`) and pending-update behaviour → https://razorpay.com/docs/api/payments/subscriptions/update-subscription.md , https://razorpay.com/docs/api/payments/subscriptions/fetch-pending-update-details.md (B.6)
- Invoice entity fields (`short_url`, `status`, `expire_by`) and list filters → https://razorpay.com/docs/api/payments/invoices/entity.md , https://razorpay.com/docs/api/payments/invoices/fetch-all.md (B.7)
- Whether Razorpay supports a provider-enforced idempotency header or unique `receipt` request parameter on `POST /v1/invoices` (checked 2026-12-04: `receipt` appears in the response only and no invoice idempotency header is confirmed; if supported, pass `<statement ID>-<reissue_count>`, otherwise rely on `retry-quiet-period` + lookup + immediate post-create duplicate check) → https://razorpay.com/docs/api/payments/invoices/create-with-customer-id.md , https://razorpay.com/docs/api/ (B.7)
- The "cancel an update" (scheduled changes) endpoint and the subscription entity's `has_scheduled_changes` → https://razorpay.com/docs/api/payments/subscriptions/cancel-scheduled-changes.md , https://razorpay.com/docs/api/payments/subscriptions/entity.md (B.6)
- Invoice and refund webhook event names and payload paths → https://razorpay.com/docs/webhooks/invoices.md , https://razorpay.com/docs/webhooks/refunds.md (B.7)
- Razorpay's statement of the merchant's PCI DSS responsibilities when using hosted Checkout → Razorpay documentation or support (B.8)
- Licence and dependency tree of Jakarta Mail/Angus Mail in the Boot 4.1.2 BOM → `./gradlew dependencyInsight --dependency angus-mail` and the artifacts' POMs (B.4)
- Test card numbers and failure cards → https://razorpay.com/docs/payments/payments/test-card-details.md (B.8)

---

## Appendix: Review disposition

Review of 2026-12-04 (`CHANGES_REQUIRED`; 2 blockers, 10 major, 24 minor, 4 nit). Every claim was checked against the code on `main` @ `db52615`, `remediation/phase8` (read through `git show`) or Razorpay's documentation before the change. All 40 findings are **FIXED**; none was judged NOT-A-DEFECT. Where the fix differs from the review's suggestion, the note says why.

| # | Severity | Disposition | Where / note |
|---|---|---|---|
| 1 | blocker | FIXED | D-B13 (orchestrator rule, PROPOSED, Q-B16): a cap change applies only to later usage; accrued overage always billed; a cap below it stops over-quota events now. Section 7 formulas (cap segments), E7 rewritten, E11 to E14 added; B.3 F/H.2/J/K (ADR-033 amendment), B.7 H.1/J and ADR-036. The review's option (a) (409) was not taken: the orchestrator chose to accept the cap and stop spending at once. |
| 2 | blocker | FIXED | Verified: Create Subscription has no `customer_id` parameter and fills it after authorisation. Snapshot fields rule (Section 5.6) sets `razorpay_customer_id`; B.5 H.3; billing contact stored at checkout (B.5 H.4, B.1 columns); B.7 H.3 fetches the subscription when the ID is missing; tests in B.5 J and B.7 J. |
| 3 | major | FIXED | Section 5.6: T13 to T16 and the PAST_DUE self-loop T6b; T15 is a deliberate CANCELLING self-loop (the review's alternative "CANCELLING ignores invoice expiry", chosen because a CANCELLING → PAST_DUE move would lose the cancellation intent); deactivated-organization rule; counts updated in ADR-035, B.6 J/M. |
| 4 | major | FIXED | `razorpay_snapshot_fetched_at` (B.1 DDL); fetch instant from the database clock; `SUPERSEDED_SNAPSHOT` (B.5 H.2, snapshot fields rule); test `givenTwoSnapshotsFetchedConcurrently_whenOlderAppliedLast_thenStateNotRegressed`. (superseded by Round 5: provider-data ordering replaces fetch timestamps.) |
| 5 | major | FIXED | `invoice_due_at` separate from `expire_by = due + grace + 1 d` (B.7 E/H.3, Section 8 `payment-terms`); job-driven T6 (`OverdueInvoiceJob`, B.7 H.6); `invoice.expired` → `UNPAID`; `REISSUE_OVERAGE_INVOICE` with target `<statement>:<n>` (B.7 H.7). |
| 6 | major | FIXED | Target keys, `ON CONFLICT DO NOTHING`, same-row reset (B.5 H.6); plan-change target `<subscription>:<epoch>` (B.6 H.5); tests in B.5 J. |
| 7 | major | FIXED | CHECK includes `SUPERSEDED`/`EXPIRED`; fenced finalization with cancel of a late subscription; `CheckoutExpiryJob` (B.5 H.8); request fingerprint and 409 for the same key with another body (B.5 E/F/H.4); tests. |
| 8 | major | FIXED | Snapshot fields rule in Section 5.6, referenced by T3, T5, T12. |
| 9 | major | FIXED | Lock order rule (organization `FOR UPDATE`, then `billing_accounts FOR NO KEY UPDATE`) in Section 5.6, applied in B.3 H.2, B.5 H.2/H.4, B.6, B.7 H.2/H.4; deadlock tests in B.3, B.5 and B.6. Verified against A.3's lock order in `docs/AUTH_PLAN.md`. |
| 10 | major | FIXED | Verified in `EventIngestionService.accept` (insert, `requireDeliverableBody`, outbox insert). The meter is the last statement before commit (Section 5.1, 5.7, B.2 D); tests `givenBodyTooLargeAfterInsert_whenAccepted_then413AndCounterUnchanged` and the statement-order spy. |
| 11 | major | FIXED | Verified: B2 is the claim-plan benchmark, B3 is HTTP ingest with one key. B.2 C/D/J/L/M3 now use the B3 procedure, `--keys-file` (with a script test), same-run baseline and the B3 floor. The suggestion to raise `PROJECT_REQUESTS_PER_WINDOW` was already true: `scripts/bench/compose.bench.yml` sets it to 1,000,000 by default (stated in B.2 C). |
| 12 | major | FIXED | D-B14 and Q-B15 (orchestrator rule, PROPOSED 2 × fee): per-plan `credit_ceiling_paise`, `K` in Section 7, enforcement in B.3 H.1, recomputation on statement changes (B.7), E15/E16, `BillingAccount.creditCeilingPaise`/`unpaidOveragePaise`. The ceiling applies always (not only until the first invoice is paid), as the orchestrator decided. |
| 13 | minor | FIXED | Verified (202 with `Idempotent-Replayed: true`, `openapi.yaml`). Test renamed `givenIdempotentRepeatAfterCap_whenPosted_then202ReplayedOriginalEvent` with the header assertion (B.3 J). |
| 14 | minor | FIXED | `pending_subscription_*` and `razorpay_snapshot_fetched_at` created in B.1; B.5's `ALTER TABLE billing_accounts` removed. |
| 15 | minor | FIXED | Regex with 2 to 4 segments; unsupported types stored as `IGNORED`/`UNSUPPORTED_TYPE` and answered 200 (B.5 E/H.1); test added. |
| 16 | minor | FIXED | At-least-once wording (B.4 H/M3); SMTP timeouts (Section 8); 5 items per tick, 120 s lease; `Message-ID` from the notification ID; tests. |
| 17 | minor | FIXED | Recovery lookup on every attempt, lease ≥ 3 × response timeout, daily duplicate check with `CANCEL_INVOICE` (B.7 H.3/H.5). `receipt`: Razorpay documents it only in the response (re-read 2026-12-04), so it is used only if a VERIFY step confirms it as a unique request parameter. (superseded by Round 6: E3/S3 replaces reliance on lease expiry alone with a verified Razorpay idempotency check or a retry quiet period > HTTP timeout plus margin before recovery lookup, and an immediate post-create duplicate check.) |
| 18 | minor | FIXED | Per-job lease on `billing_job_runs` (B.2 E/H.4), round-robin cursor (H.2), reconciliation only after 48 h + one interval (H.3, B.7 H.5). |
| 19 | minor | FIXED | Section 2 rewritten (no contradiction); metering switched on at a period start (Round 4 supersedes the earlier backfill option, B.2 H.5); start-up WARN; B.8 runbook. |
| 20 | minor | FIXED | One money model: `Paise` over `long` with `Math.*Exact`, no `RoundingMode` (Conventions, B.1 D, B.3 H.4). |
| 21 | minor | FIXED | Dedicated `hookrelay_forbid_statement_delete()` (B.7 E) and test with the audit purge setting on. |
| 22 | minor | FIXED | Integer comparisons, cap 0 → `SPEND_CAP_100` at included (B.3 H.3); test. |
| 23 | minor | FIXED | Billing plan of the period used by `EventCapCalculator` and `StatementCalculator` (Section 7, B.1, B.3 H.1 with current- and later-period caps); E17. |
| 24 | minor | FIXED | Verified (`start_at` cannot be in the past). `start_at` omitted within one hour of trial end (B.5 H.4); T4 waits for `CLIENT_VERIFIED`/`AUTHENTICATED` checkouts (Section 5.6, B.6 H.3). |
| 25 | minor | FIXED | Matching rules for invoice and refund events (B.7 H.4). |
| 26 | minor | FIXED | Verified CFG-13 is taken on `remediation/phase8`. Symbolic labels `CFG-BILL-*` with "next free number after the AUTH rules" (Conventions, Section 8, steps); one gauge name `reconciliation_mismatches{check}` from B.2; meters named in the step that introduces them (B.3, B.4, B.5). |
| 27 | minor | FIXED | D-B04 referenced consistently; ADR amendments aligned (ADR-034 amended by B.7, Section 2 and 11); `checkout-start` added to B.5; `pendingSubscription {status, startAt} \| null` in `BillingAccount` (B.1 F). `docs/AUTH_PLAN.md` is aligned in the same change set. |
| 28 | minor | FIXED | `ignoreUnknownFields = false` for `BillingProperties`/`RazorpayProperties` (Section 8) and reliance on `ConsoleProperties` (B.1 C/G); zone is the constant `BillingPeriods.ZONE` (D-B06, Section 8). |
| 29 | minor | FIXED | Verified `RetentionTable` is a closed enum. Keys `usage-daily-age` and `billing-checkout-age` with minimums, `RetentionProperties` fields and `RetentionTable` constants (Section 8, B.2 D, B.8 D/G). |
| 30 | minor | FIXED | `event.application.AcceptedEventMeter` declared in `event` with a no-op default; `CountingUsageMeter` in `billing` implements it (Section 5.1, B.2 D). |
| 31 | minor | FIXED | Verified on the payment-retries page; Section 5.3 row reworded with quotes. |
| 32 | minor | FIXED | Lock headers of B.1, B.2, B.3, B.4, B.5 and B.7 list the referenced tables and SHARE ROW EXCLUSIVE. |
| 33 | minor | FIXED | `Retry-After` documented as the latest automatic reset; `reason` and `liftable` extensions (Section 5.7, B.3 F). Deviation: `liftable` is `true` for FREE (subscribing lifts the cap immediately) and `false` only for TRIALING. (superseded by Round 5: period Retry-After applies only to period caps.) |
| 34 | minor | FIXED | `billing_name`/`billing_email` written by the checkout transaction (B.5 H.4), used by B.4 and F.8, retained with the account (B.8); `gstin` dropped until Q-B03. |
| 35 | minor | FIXED | Budgets: 5 webhooks, 5 commands, 5 emails per tick, 30 s tick budget, 120 s lease (Section 8, B.4 H, B.5 D/H.2/H.6). |
| 36 | minor | FIXED | Scheduled-change clearing rule on T6, T8, T9, T13, T14 with `CANCEL_SCHEDULED_CHANGE` (VERIFY endpoint) (Section 5.6, B.6 H.5). |
| 37 | nit | FIXED | Overage rows in `OverageCalculatorTest`; E1, E8, E15, E16 in `UsageCapIntegrationTest` (B.3 J/M4). |
| 38 | nit | FIXED | `UsageCapExceededException` is unchecked (Section 5.7, B.3 D). |
| 39 | nit | FIXED | One ADR-034 title ("… webhook inbox and command outbox") here and in `docs/AUTH_PLAN.md` Section 11. |
| 40 | nit | FIXED | Verified 21 runbooks plus `README.md` on `remediation/phase8`. B.8 says "+3 on the count at implementation". |

### Round 2

Re-review of 2026-12-04 (`CHANGES_REQUIRED`; 0 blockers, 3 major, 5 minor, 3 nit). Every claim was checked against the plan text and, where it depended on them, the code and Razorpay's documentation. All 11 findings are **FIXED**; none was judged NOT-A-DEFECT. Round 1 rows 4, 9, 12, 14 and 28 are superseded where this table says so (per-subscription snapshot guard, `FOR NO KEY UPDATE` on the organization row, the two D-B14 controls, no `razorpay_snapshot_fetched_at` column, one `BillingProperties` tree).

| # | Severity | Disposition | Where / note |
|---|---|---|---|
| N1 | major | FIXED | Confirmed: counting the current accrual capped every paid account at `credit_ceiling` of overage per month, and `liftable: true` was false when nothing was outstanding. Per the orchestrator's round-2 decision, D-B14 is now two PROPOSED controls: (1) an outstanding-balance block on issued, unpaid overage invoices of closed periods above the ceiling, or any overdue invoice (`reason: "OUTSTANDING_BALANCE"`, `liftable: true`; the current accrual never counts, so an invoice to pay always exists); (2) a default spend cap of 2 × the fee at activation (`spend_cap_source` DEFAULT/OWNER, `reason: "SPEND_CAP"`, `liftable: true`), a cap segment under D-B13. `CREDIT_CEILING` removed everywhere. Updated: D-B14, glossary, Sections 5.4, 5.6 (snapshot fields rule (8), spend-cap rule), 5.7, 7 (formulas, E2, E9, E15, E16 rewritten, E18 new), B.1 DDL and API (`spendCapSource`, `outstandingOveragePaise`, `hasOverdueOverageInvoice`, `defaultSpendCapPaise`), B.3 D/F/H/I/J/K (ADR-033 amendment), B.6 H.5/H.6, B.7, Q-B12, Q-B15, risks. The review's variants (a) and (b) are recorded as alternatives in Q-B15. |
| N2 | major | FIXED | Confirmed in B.7 H.3. `notes.issue` and `receipt` carry the issue number; the recovery lookup adopts only the current issue in `issued`/`partially_paid`/`paid`; the duplicate check groups by `(statement_id, issue)` and skips `expired`/`cancelled` (B.7 H.3, H.5); test `givenExpiredInvoiceAndReissue_whenHandlerRuns_thenNewInvoiceCreatedAndOldNotAdoptedOrCancelled`. |
| N3 | major | FIXED | Confirmed. Only `CREATING`/`READY` checkouts can be superseded; `CLIENT_VERIFIED` → 409 (B.5 H.4); superseded or expired checkouts never drive a transition, an active one is recorded as `SUPERSEDED_CHECKOUT_ACTIVE` with cancel, alert and a refund runbook (B.5 H.3, B.8); `CheckoutExpiryJob` resolves `CLIENT_VERIFIED` checkouts from a snapshot instead of expiring them blindly (B.5 H.8); tests in B.5 J. |
| N4 | minor | FIXED | Confirmed. Recency guard keyed per subscription in the new table `razorpay_subscription_snapshots` (B.5 E/H.2, snapshot fields rule (7)); the B.1 column `razorpay_snapshot_fetched_at` is removed; reconciliation also covers FREE and TRIALING accounts with `CLIENT_VERIFIED`/`AUTHENTICATED` checkouts (B.7 H.5); test `givenNewerSnapshotOfOtherSubscription_whenActivationApplied_thenActivationNotSuppressed`. (superseded by Round 5: provider-data ordering replaces fetch timestamps.) |
| N5 | minor | FIXED | Confirmed (batching arithmetic). Under the round-2 D-B14 a statement counts toward the outstanding balance only once its invoice is issued, so the gap is by design and bounded by the period's spend cap; period close now handles billable accounts first and loops within a run under a 4-minute budget; gauge `period_close_pending_billable_accounts` feeds `HookRelayBillingPeriodCloseLate` at 2 h (B.7 H.2, B.8). |
| N6 | minor | FIXED | Confirmed. `BillingProperties` owns the whole `hookrelay.billing` tree as nested records, Razorpay included (`BillingProperties.Razorpay`); each step adds its record; test that a fully configured `application-prod.yml` binds (Section 8, B.5 D/G). |
| N7 | minor | FIXED | Confirmed. `billing_statements.overdue_applied_at`; the job selects `IS NULL`, sets it in the transition transaction and recomputes caps; a reissue clears it (B.7 E/H.6/H.7); test `givenOverdueStatement_whenJobRunsTwice_thenTransitionAndHistoryAppliedOnce`. (superseded by Round 4/5: reissue preserves overdue marker until settlement.) |
| N8 | minor | FIXED | Confirmed. `created` → checkout `EXPIRED` with `CANCEL_SUBSCRIPTION_NOW`, then T4 (B.6 H.3); test added. |
| N9 | nit | FIXED | Expressions in E5 to E7, E9, E11, E13, E14, E17 and E18 now read `included + floor(a/rate) × block = included + n × block = cap`. |
| N10 | nit | FIXED | D-B13 headline and the glossary entry reworded: a change never reduces accrued overage and bounds the period's total overage from the change on; E13 states the 60,000 paise that remain after the change. |
| N11 | nit | FIXED | B.2's migration seeds its job rows; `BillingJobLease` inserts a missing row on first use (`ON CONFLICT DO NOTHING`); test `givenJobWithoutRow_whenLeaseRequested_thenRowInsertedAndJobRuns`. |

Cross-plan changes made in this round at the orchestrator's request: organization (and project) rows are locked `FOR NO KEY UPDATE`; the order is the A.8 action-limit row, then the user row, then the organization row; `checkout-start` is charge-on-attempt (B.5 H.4). (Round 3, R3-4, corrected the charging wording: all other billing actions are charged on success, inside the transaction.)

### Round 3

Re-review of 2026-12-04 (`APPROVE`; 5 minor, 4 nit). Each item was verified against the plan text and `docs/AUTH_PLAN.md` A.8 before the change. All 9 items are **FIXED** in this document; the F.8 sentence fragment of N-4 lives in `docs/FRONTEND_PLAN.md` and was handed to its owner. Round 2 row N1 and the round 2 cross-plan note are refined where this table says so.

| # | Severity | Disposition | Where / note |
|---|---|---|---|
| R3-1 | minor | FIXED | Confirmed (an `UNPAID` statement has no payable invoice). Orchestrator direction: an expired overage invoice of an account in a paid state is reissued automatically through the issue-number mechanism, and activation (T3, T5, T12) reissues every `UNPAID` statement (B.7 H.4, H.7); if a reissue fails, the 429 carries `liftable: false` with a "contact support" detail and `HookRelayBillingCommandsFailing` fires. `liftable` rules table in B.3 F; Section 5.7; tests in B.3 J and B.7 J. |
| R3-2 | minor | FIXED | Confirmed (a downgrade lowered the DEFAULT cap while the period still billed on the larger plan, contrary to D-B10). A DEFAULT cap is the default of the billing plan of the period; after a downgrade it stays until period close and the new plan's default applies from the next period; an upgrade applies at once (Section 5.6 spend-cap rule, Section 7, B.3 H.2, B.7 H.1/H.2, history rows record `spend_cap_source`); example E19. |
| R3-3 | minor | FIXED | Confirmed (a clear on the move to FREE created an uncapped segment that undid an owner clamp with enforcement off). The move to FREE writes no cap segment and keeps the cap in force for the closing period's bill; period close clears it with history reason `SPEND_CAP_CLEARED`, which `StatementCalculator` ignores (Section 5.6, Section 7, B.3 H.2, B.7 H.1/H.2); tests added. |
| R3-4 | minor | FIXED | Confirmed against `docs/AUTH_PLAN.md` A.8 "Charging rule". Only `invitation-accept` and `checkout-start` are charge-on-attempt (own statement before the transaction); `spend-cap-change`, `trial-start`, `subscription-cancel` and `plan-change` are charge-on-success, as the first statement inside the transaction (Section 2, Section 5.6 lock order rule, B.3 H.2/F, B.6 D, round 2 note); test `givenSpendCapChangeRolledBack_whenQuotaRead_thenNotCharged`. |
| R3-5 | minor | FIXED | Confirmed. `PUT …/billing/spend-cap` accepts exactly one of `{"spendCapPaise": integer\|null}` (OWNER, also when equal to the default; `null` removes) or `{"source": "DEFAULT"}` (reset to the period plan's default); both or neither → 400; audited with `details.form` (B.3 F/H.2); tests added. |
| N-1 | nit | FIXED | Placeholder snapshot row uses `status = 'unknown'` (B.5 H.2). |
| N-2 | nit | FIXED | `ck_plan_paid_shape` requires a non-null `default_spend_cap_paise` for paid plans (B.1 E), so activation always has a default. |
| N-3 | nit | FIXED | E16 now uses E18's single large invoice and notes that two not-yet-overdue invoices would need payment terms longer than a month. |
| N-4 | nit | FIXED (this document) | B.7 H.7 names `recomputeCaps` for both the reissue and the handler's success transaction. The F.8 H.3 fragment is in `docs/FRONTEND_PLAN.md`, outside this document's scope; reported to the orchestrator. |
| Coordinator cross-plan pass (round 3) | — | FIXED | B.1 F `spendCapSource`: null only while no paid plan has been held and after the period close that clears the cap following a move to FREE (consistent with R3-3 and `docs/FRONTEND_PLAN.md` F.8). |

### Round 4 (CodeRabbit PR #36)

| Finding | Severity | Disposition | Where |
|---|---|---|---|
| P10 | minor | FIXED | B.1 F response table |
| P11 | major | FIXED | B.2 H.5/J/M; B.8 runbook (no additive backfill) |
| P12 | major | FIXED | Section 2; B.2 H.5/J/M; B.8 (fenced period boundary only) |
| P13 | minor | FIXED | Sections 5.6/5.7; B.3 H.1/H.2/J/M, ADR-033 |
| P14 | minor | FIXED | D-B14, glossary, Section 7, B.7 E/H.4/H.6/H.7/J/M, Q-B15 |
| P15 | major | FIXED | B.5 H.2/J/M, ADR-034 (superseded by Round 5: provider-data ordering replaces fetch timestamps; charge recording stays independent.) |
| P17 | major | FIXED | B.1 E; B.3 H.2; B.5 E/F/H.4/J/M; activation rules |
| P20 | major | FIXED | D-B15, Section 5.6/7 E20; B.1 E, B.2 F, B.6 H/J, B.7 E/F/H.1/J/M; Q-B17 |

### Round 5 (CodeRabbit PR #36, second review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| R5 | major | FIXED | Section 5.6, B.5 E/H.2/J, B.6/B.7 jobs; provider ordering and bounded refetch. |
| R6 | major | FIXED | B.7 E/H.4/H.5/J/M; pending refunds. |
| R7 | major | FIXED | B.7 H.3/H.4/H.5/H.6/J/M; payment recovery before overdue. |
| R8 | minor | FIXED | Section 5.7, B.3 F/H/K, B.7 J: omit Retry-After for outstanding balance. (superseded by Round 7: B.1 ADR-033 line 630 aligned with the OUTSTANDING_BALANCE Retry-After omission.) |
| R9 | follow-up | FIXED | N7 supersession, B.7 H.7. |
| R10 | major | FIXED | B.1 F, B.7 E/F/H.3/H.4/H.7/J/M; F.8. |
| R11 | minor | FIXED | B.1 F and B.7 closing bill, F.8. |

### Round 6 (CodeRabbit PR #36, third review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| S2 | minor | FIXED | Decision E2: D-B06, §5.6/5.7, §6, §8 (`hookrelay.events.ingestion-transaction-timeout` = `10s` PROPOSED after checking `backend/src/main/java/com/hookrelay/event/**`), B.2 (`closed_at` column on `usage_period_counters`, lock + separate READ COMMITTED `closed_at` re-read + `clock_timestamp()` rollover + `period_rollovers`), B.3 H.1/H.2/J, B.7 H.2/J/K/M (PeriodCloseJob creates-if-absent, locks closing counter `FOR UPDATE`, sets `closed_at` in the statement transaction; 1 h delay noted as operational margin only), B.8 metrics. (superseded by Round 7: B.2/B.3/B.7 add PostgreSQL 18 `SET LOCAL transaction_timeout` plus the post-increment pause test so the 10 s bound covers the entire transaction.) |
| S3 | major | FIXED | Decision E3: §6, §8 (`hookrelay.billing.overage-invoice.retry-quiet-period` = `30s` PROPOSED), §13 R-B4, §15 VERIFY AT IMPLEMENTATION, B.5 E/H.6 (`last_attempt_started_at` on `billing_commands`), B.7 G/H.3/H.5/I/J/K/M (checked Razorpay Invoices API idempotency/unique `receipt` as VERIFY AT IMPLEMENTATION; fallback enforces `retry-quiet-period` > HTTP client timeout + margin before `listInvoices`, creates only if absent, runs immediate post-create duplicate check cancelling newer unpaid duplicates or triggering alert + refund runbook when both paid). (superseded by Round 7: B.5 H.6 / B.7 H.3 preserve prior `last_attempt_started_at` across claims and quiet-period reschedules, updating it only when a provider attempt starts.) |
| S7 | nit | FIXED | Appendix Round 3 table: split `FIXED — …` into two cells so row `Coordinator cross-plan pass (round 3)` matches the 4-column table, and escaped `integer\|null` in `R3-5`. |

### Round 7 (CodeRabbit PR #36, fourth review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| Preserve `last_attempt_started_at` across claims and quiet-period reschedules (`4797539961` + review body) | major | FIXED | B.5 H.6 (`BillingCommandWorker` claim no longer overwrites `last_attempt_started_at`; quiet-period deferral restores `attempts` and preserves `last_attempt_started_at`; new timestamp stamped via fenced update only when a provider attempt starts), B.5 J, B.7 H.3/J (`givenOverageRetryClaimedWithinQuietPeriod_whenRescheduledThenLaterReclaimed_thenQuietPeriodNotResetAndAttemptExecutesAfterDelay`)/K(ADR-036)/M.9. |
| `ADR-033` `Retry-After` contradiction (`4797562259` on `4796724656`) | minor | FIXED | B.1 ADR-033 line 630 aligned with §5.7/B.3/§9 to state `Retry-After` is emitted for `USAGE_CAP` and `SPEND_CAP` only and omitted for `OUTSTANDING_BALANCE`. |
| Hard 10 s transaction lifetime via PostgreSQL 18 `transaction_timeout` (`4797569496` on `4797053322`) | minor | FIXED | §8, B.2 D/H.1/J/K, B.3 H.1, B.7 H.2/K(ADR-036)/M.8, §15: added PostgreSQL 18 `SET LOCAL transaction_timeout` alongside `SET LOCAL statement_timeout` and Spring `@Transactional(timeout)` so the 10 s bound aborts Java-side post-statement pauses while holding counter locks; added `givenIngestionPausedAfterCounterIncrementBeyondTransactionTimeout_whenTimeoutExpires_thenTransactionRolledBackCounterLockReleasedAndPoolRecovers` in B.2 J. |

### Round 8 (CodeRabbit PR #36, fifth review)

| Finding | Severity | Disposition | Where or why |
|---|---|---|---|
| Razorpay fallback retry vs manual hold on delayed-visibility duplicates (Arch #2) | minor (review body) | FIXED | B.7 H.3, B.7 N, ADR-036 Consequences, §13 `R-B4`: explicitly recorded the Decision E3 policy choice to allow automatic retry after `retry-quiet-period` + `listInvoices` lookup + immediate post-create duplicate check (rather than blocking timed-out statements on manual intervention), accepting the bounded residual risk of delayed-visibility duplicates handled asynchronously by H.5's 60-day scan / paid-duplicate refund runbook. |

### Change of 2026-12-10 (maintainer decision, not a review round)

The maintainer's market decision D-B16 and D-B17 to D-B20 (proposed, then approved by the maintainer the same day) add foreign business customers in USD without a merchant of record. Changes: decision log, glossary (minor unit, billing currency, MoR, PA-CB), Section 1, Section 2, Section 5.3 (Razorpay international facts verified 2026-12-10), new Section 5.8 (provider comparison and tax facts), Section 6, Section 7 (per-currency math), Section 8 (`hookrelay.billing.international.enabled`, `CFG-BILL-INTERNATIONAL`), B.1 (currency-aware catalogue and accounts, tax-registration columns, currency trigger, billing-currency change rule, `Money` and `Currency` instead of `Paise`), B.3, B.5, B.6 and B.7 (currencies on checkouts, statements and payments, cross-currency refusals), B.8 (INR-only gate), new step B.9, Sections 10, 11, 13 (Q-B18, Q-B19, R-B8), 14 and 15; `docs/FRONTEND_PLAN.md` F.8 formats amounts in their currency. Every amount is renamed from paise to minor-unit naming; the review tables above keep the names they used at the time (`…Paise`, `*_paise`, `Paise`), whose current equivalents are `…Minor`, `*_minor` and `Money`.

Independent review of the same day (2 high, 7 medium, 9 low findings). Every finding is **FIXED**; where the fix differs from the suggestion, the item says why:
- H1, H2: the billing-currency change rule (B.1 H, now numbered) refuses only an `AUTHENTICATED` checkout whose subscription is pending or live, and also waits for every cancel command to succeed and for a terminal snapshot of the last subscription, under the Section 5.6 lock order; condition 4 also waits for the previous period's close. Tests listed in B.1 J, landing in B.5 and B.7.
- M1: currency-mismatch payments are recorded in their own currency with `currency_mismatch`, never linked to a statement (CHECK); B.8 runbook procedure.
- M2: plan IDs and plan verification for non-INR plans are required only when `international.enabled=true`; USD plans stay `active` in the catalogue.
- M3: B.9 H.6 stores `payment.dispute.*`, records `billing_payments.dispute_status` (added by B.9's migration), meters and alerts with bounded labels, dispute runbook.
- M4, M5, M6: D-B20 gains the Razorpay-activation trigger; Q-B18 (4) cites Notification FEMA 23(R)/2026-RB and RBI's FAQ (read 2026-12-10); new Q-B18 (7) on unrealised USD receivables and write-offs; B.9 H.5 defers to the CA.
- M7: `UNIQUE (id, currency)` on statements and payments; composite foreign keys for the statement link (B.7) and refunds (B.5). The statement-to-plan currency check is a trigger, not the suggested composite foreign key, because a FREE-only period's NO_CHARGE statement references the FREE plan, which has no currency.
- Low: D-B18, glossary and ADR-033 point to B.1 H; Section 6 lists B.9 and its DDL; checkout currency is checked by a trigger at insert (a foreign key to the account would block later currency changes); plan prices and currency are immutable (trigger); `international.enabled=false` fails start-up while a USD account exists; the tax-registration columns moved from `billing_accounts` to B.9's `billing_tax_registrations` (the enablement-requires-registration rule is now service-enforced, because a CHECK cannot read another table), with personal-data and retention rules and Q-B03's GSTIN routed there (F.8 references none of these fields); anomaly kind `non_card_foreign_currency`; Section 15 adds the USD trial authorisation, the AFA-limit inference and the dispute API; the EU, US (New York dropped), UK and zero-rating wording corrected.
- Verification: every DDL block (B.1, B.2, B.3, B.4, B.5, B.7, B.9) applied in order on PostgreSQL 18.7 with stub tables, and 47 rejection and acceptance cases for the new triggers, foreign keys and CHECKs behaved as specified; B.7 and B.9 also applied over existing payment rows.

Maintainer approvals of the same day: D-B17 to D-B20 approved as proposed; Q-B19's trigger share set to 20 % of total billed revenue over the last three calendar months, the USD price list left open until B.9 is detailed; operator actions of B.7 H.7 and B.9 H.1 audited with the existing actor type `OPERATOR` (V28) rather than SYSTEM.
