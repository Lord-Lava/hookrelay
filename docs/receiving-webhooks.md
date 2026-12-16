# Receiving HookRelay webhooks

This document is the receiver-side contract for HookRelay webhook deliveries. It covers the
HTTP request your endpoint receives, the body envelope, the signing secret format, the
signature verification algorithm, replay protection and retry semantics. The signing scheme is
compatible with the [Standard Webhooks](https://www.standardwebhooks.com/) specification; see
section 10.

The algorithm is pinned by known-answer vectors (section 8). The same vectors are asserted by
`HmacSha256WebhookSignerTest` and by `ReceivingWebhooksDocumentationTest`, so this document and
the signer cannot drift apart silently. The design decision is recorded as ADR-015 in
[`architecture.md`](architecture.md). The same request is described in OpenAPI 3.1 form by
`webhooks.eventDelivered` in [`openapi.yaml`](openapi.yaml), whose header names and body members
`OpenApiContractTest` compares with the code.

## 1. Delivery request

- Method `POST`, header `Content-Type: application/json` (UTF-8).
- HTTPS only, on port 443. The endpoint URL must not carry credentials or a fragment, and its
  hostname must resolve to public internet addresses only; HookRelay re-checks every DNS answer
  at delivery time and refuses private, loopback, link-local and other reserved addresses.
- Your server certificate must chain to a publicly trusted CA and match the hostname.
- Redirects are never followed. A `3xx` response is a permanent failure for that delivery.
- Respond with a `2xx` status promptly. HookRelay waits at most 3 seconds for the TCP connect,
  3 seconds for the TLS handshake and 5 seconds for the response, so acknowledge first and process
  asynchronously. Only a final `2xx` (for example `200`, `202` or `204`) marks a delivery as
  delivered.
- HookRelay reads your response body within the attempt's deadlines but stores none of it: it
  holds at most the first 8 KiB in memory until the attempt ends and stops reading after 8 KiB,
  closing the connection without reading the rest, and no response body appears in the API or the
  dashboard. Do not return sensitive data in webhook responses.
- The request has no `Accept-Encoding` header, and HookRelay never decodes a response body.
  Neither the body nor its `Content-Encoding` changes the outcome of an attempt: the status does.
- Besides the three `webhook-*` headers of section 2, the request carries only `Host`,
  `Content-Type`, `Content-Length`, `Connection: close` (every attempt opens a new connection, and
  none is reused) and `User-Agent: HookRelay-Webhooks/1`. The User-Agent names no HTTP library or
  runtime version; its `1` is the major version of this request format. Do not authenticate a
  request by its User-Agent: verify the signature (section 5).
- HookRelay accepts a response head with at most 100 header fields and at most 8192 bytes in the
  status line and in each header line, not counting the CRLF that ends it. A response whose head is
  beyond these limits is refused: whatever its status, the attempt fails as `TRANSPORT_FAILURE` and
  is retried. The same limits apply to the chunk-size lines and trailer fields of a chunked body;
  a body beyond them fails as `RESPONSE_READ_FAILED`, and the status decides the outcome.

## 2. Headers

| Header | Value |
|---|---|
| `webhook-id` | The delivery UUID. It is stable across every attempt of the same delivery, including manual replays of that delivery. Use it as your deduplication key. |
| `webhook-timestamp` | Unix time in seconds at which this attempt was signed. |
| `webhook-signature` | A space-separated list of `<version>,<base64 signature>` items, for example `v1,16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc=`. |

HookRelay currently sends exactly one `v1` item. Receivers must nevertheless parse the header as a
list and accept the request if any `v1` item matches, so that dual signatures during a future
secret-rotation overlap need no format change. Ignore items with an unknown version.

Each endpoint that subscribes to an event receives its own delivery, so the same event reaches
two endpoints with two different `webhook-id` values. The `eventId` in the body identifies the
event itself.

## 3. Body envelope

```json
{
  "eventId": "0f8fad5b-d9cb-469f-a165-70867728950e",
  "eventType": "order.created",
  "createdAt": "2024-12-31T00:00:00Z",
  "data": { "amount": "10.00", "currency": "EUR" }
}
```

- `eventId`: UUID of the ingested event.
- `eventType`: the event type supplied at ingestion.
- `createdAt`: UTC ISO-8601 instant at which HookRelay accepted the event.
- `data`: the JSON object supplied at ingestion.

The body bytes are frozen when the event is fanned out and every attempt sends the same bytes.
**Verify the signature over the raw request body bytes before parsing JSON.** Re-serializing
parsed JSON changes whitespace, key order or number formatting and breaks verification.

## 4. Signing secret

Every endpoint has a signing secret, returned exactly once when the endpoint is created and when
its secret is rotated (`POST /v1/endpoints/{id}/rotate-secret`). HookRelay never returns it
again, so store it in your secret manager.

- Format: `whsec_` followed by the standard base64 encoding (RFC 4648 section 4, with `=`
  padding) of 32 random bytes, 50 characters in total. Example (test key K1, never use it):
  `whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=`.
- Every secret HookRelay issues, on endpoint creation and on rotation, is in this standard
  format.
- The HMAC key is the 32 decoded bytes: strip the `whsec_` prefix and decode the remainder with
  standard base64. Never use the printable `whsec_...` string itself as the key.
- Legacy secrets: secrets issued before HookRelay switched to the standard format use the
  URL-safe base64 alphabet (`-` and `_`) without padding. HookRelay still signs with them,
  because its signer accepts both alphabets. If a secret contains `-` or `_`, decode it with the
  URL-safe alphabet, or rotate the secret to obtain a standard one. Rotating is the recommended
  path before relying on a Standard Webhooks library.
- Rotation replaces the secret immediately. Attempts prepared after the rotation use the new
  secret; an attempt already being prepared when it happens may still be signed with the old one.

## 5. Verifying a signature

Given the `webhook-id`, `webhook-timestamp` and `webhook-signature` headers and the raw body:

1. Reject the request if the timestamp is outside the tolerance (section 6).
2. Build the signed content as bytes: `webhook-id + "." + webhook-timestamp + "." + rawBody`.
   The id and timestamp are the exact header strings; the body is the raw bytes received.
3. Compute `HMAC-SHA256(key, signedContent)` with the 32-byte key from section 4.
4. Encode the 32-byte MAC with standard base64 (with padding).
5. Split `webhook-signature` on spaces. For every item of the form `v1,<signature>`, compare
   `<signature>` with your computed value using a **constant-time** comparison. Accept the
   request if any `v1` item matches; otherwise reject it with `401` or `400` and do not process
   it.

## 6. Replay protection

- Reject a request when `|now - webhook-timestamp| > 300` seconds. Keep your clock synchronized
  with NTP.
- Record processed `webhook-id` values for at least the tolerance window (longer if you can) and
  ignore a repeated id that you already processed successfully.
- The timestamp is part of the signed content, so an attacker cannot refresh it without the
  secret.

## 7. Retries and duplicates

- Delivery is **at least once**, never exactly once. The same delivery can arrive again after you
  have processed it, for example when:
  - your `2xx` response is lost (the connection is reset or fails after you received the request)
    or arrives after HookRelay's timeout, so HookRelay records a retryable failure and retries;
  - a proxy or load balancer in front of your application answers `5xx`, `408` or `429` although
    your application processed the request;
  - HookRelay stopped or stalled after sending the request and before recording your response,
    and sends it again after recovery;
  - the sender's HookRelay project manually replays a dead-lettered delivery.

  Every one of these requests carries the same `webhook-id`. Deduplicate by `webhook-id`, and make
  your processing idempotent: record the `webhook-id` in the same transaction as the work it
  triggers, so that a repeat is recognised even when your previous response never reached
  HookRelay. Keep processed ids for at least 24 hours, the longest a delivery cycle's retries run
  by default (section 6's 300-second tolerance window is only the minimum for replay protection),
  and longer if you also want to recognise manual replays.
- Every retry of a delivery carries the same `webhook-id` and the same body bytes. Each attempt is
  re-signed with a fresh `webhook-timestamp`, so an older captured attempt fails the tolerance
  check while a genuine retry passes it.
- HookRelay waits at most 10 seconds for one attempt (its total deadline; operators can change
  it). Answer with a `2xx` status quickly and do slow work after responding. A `2xx` status line
  that arrives within the deadline counts as delivered, even when the rest of the response is
  cut off by the deadline. An attempt that gets no status line within the deadline is retried.
- Retried: connection errors and timeouts, `408`, `429` (a valid `Retry-After` is honoured within
  HookRelay's bounds) and `5xx`. Not retried: `3xx` and other `4xx` responses, TLS trust or
  hostname failures and SSRF-policy rejections.
- Retries follow an explicit schedule with jitter: by default 8 attempts per delivery cycle, the
  retries about 10 s, 1 min, 5 min, 30 min, 2 h, 5 h and 10 h apart (each within +/-50 %), the
  last one about 17.6 hours after the first and always within 24 hours of the cycle's start. The
  gap is from the start of one attempt to the start of the next; an attempt that takes longer than
  a second, or a backlog of earlier deliveries to the same endpoint, makes it longer. So do the
  dispatcher's per-project limits on attempts started per second and in flight: while the sending
  project's due deliveries exceed them, a retry can start later than its scheduled time. A
  `Retry-After` up to 1 hour is honoured, also when the response body after it cannot be read or is
  cut off by the deadline: the next attempt is not made before the time it asks for
  (delay-seconds count from when HookRelay received the response), unless the cycle's 24-hour
  limit comes first. Operators can change the schedule. The schedule,
  classification table and limits are documented in
  [`PHASE_3_DELIVERY_ENGINE.md`](PHASE_3_DELIVERY_ENGINE.md) (sections 3 and 4).
- Deliveries may arrive out of order. Use `createdAt` and your own state to order events.

## 8. Known-answer vectors

Use these vectors to test your verifier. They use test keys only.

Key K1 is the 32 bytes `0x01` to `0x20`:

- hex `0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20`
- secret `whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=`
- legacy URL-safe spelling of the same key `whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA`

Both vectors use `webhook-id` `aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa` and `webhook-timestamp`
`1735689600` (2025-01-01T00:00:00Z).

**Vector A.** Body (exact bytes, no trailing newline):

```text
{"eventType":"test.created","data":{}}
```

Expected `webhook-signature`: `v1,16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc=`

**Vector B.** The envelope example from section 3 in compact form (exact bytes, no trailing
newline):

```text
{"eventId":"0f8fad5b-d9cb-469f-a165-70867728950e","eventType":"order.created","createdAt":"2024-12-31T00:00:00Z","data":{"amount":"10.00","currency":"EUR"}}
```

Expected `webhook-signature`: `v1,2p98YlZF9tFBn6BvFh/QzxANxb+pXs80YrQfw+U01L0=`

**Legacy alphabet check.** Key K2 is the 32 bytes `0xe0` to `0xff`. Its standard secret
`whsec_4OHi4+Tl5ufo6err7O3u7/Dx8vP09fb3+Pn6+/z9/v8=` and its legacy URL-safe secret
`whsec_4OHi4-Tl5ufo6err7O3u7_Dx8vP09fb3-Pn6-_z9_v8` are the same key; with the vector A inputs
both give `v1,Gf6U1FvVzbMA7ckOwY1nL5R1N5kZG/MlPrbA1EM8YQE=`.

Reproduce vector A with OpenSSL. A 32-byte binary key cannot be passed to `-hmac`, so use the
MAC options with a hex key:

```sh
printf '%s' 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.1735689600.{"eventType":"test.created","data":{}}' \
  | openssl dgst -sha256 -mac HMAC \
      -macopt hexkey:0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20 \
      -binary \
  | openssl base64 -A
# 16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc=
```

The values above were computed with OpenSSL 3.6.2 and cross-checked with Python's `hmac` module.

## 9. Verification examples

The examples verify one request. They omit framework wiring; pass the raw body bytes, not parsed
JSON. Each returns `true` only for a valid signature with a fresh timestamp. The current time is a
parameter (`now`: an `Instant` in Java, Unix seconds in Node.js and Python, which default to the
system clock), so you can test a verifier offline with the vectors of section 8 by passing their
timestamp as `now`; in production pass the system clock. Only the ASCII digits 0 to 9 form a
timestamp: some parsers also accept signs, spaces or other scripts' digits, so the examples check
the header's form before they parse it.

Java (JDK only):

```java
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class WebhookVerifier {
  private static final long TOLERANCE_SECONDS = 300;

  static boolean verify(String secret, String id, String timestamp, byte[] body,
      String signatureHeader, Instant now) throws GeneralSecurityException {
    if (!timestamp.matches("[0-9]{1,18}")
        || Math.abs(now.getEpochSecond() - Long.parseLong(timestamp)) > TOLERANCE_SECONDS) {
      return false;
    }
    byte[] key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    mac.update((id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
    byte[] expected = Base64.getEncoder().encode(mac.doFinal(body));
    for (String item : signatureHeader.split(" ")) {
      if (item.startsWith("v1,")
          && MessageDigest.isEqual(
              expected, item.substring(3).getBytes(StandardCharsets.US_ASCII))) {
        return true;
      }
    }
    return false;
  }
}
```

Node.js (built-in `crypto`):

```js
const crypto = require("node:crypto");

function verify(secret, id, timestamp, rawBody, signatureHeader,
    now = Math.floor(Date.now() / 1000)) {
  if (!/^[0-9]+$/.test(timestamp) || Math.abs(now - Number(timestamp)) > 300) return false;
  const key = Buffer.from(secret.slice("whsec_".length), "base64");
  const expected = crypto
    .createHmac("sha256", key)
    .update(`${id}.${timestamp}.`)
    .update(rawBody) // a Buffer with the raw request body
    .digest();
  return signatureHeader.split(" ").some((item) => {
    if (!item.startsWith("v1,")) return false;
    const received = Buffer.from(item.slice(3), "base64");
    return received.length === expected.length && crypto.timingSafeEqual(received, expected);
  });
}
```

Python (standard library):

```python
import base64
import hashlib
import hmac
import time

def verify(secret: str, msg_id: str, timestamp: str, raw_body: bytes, signature_header: str,
           now: float | None = None) -> bool:
    now = time.time() if now is None else now
    if not (timestamp.isascii() and timestamp.isdigit()) or abs(now - int(timestamp)) > 300:
        return False
    key = base64.b64decode(secret.removeprefix("whsec_"))
    signed = msg_id.encode() + b"." + timestamp.encode() + b"." + raw_body
    expected = base64.b64encode(hmac.new(key, signed, hashlib.sha256).digest()).decode()
    return any(
        item.startswith("v1,") and hmac.compare_digest(item[3:], expected)
        for item in signature_header.split(" ")
    )
```

These examples decode the secret with the standard alphabet, as section 4 specifies. For a
legacy URL-safe secret, use `Base64.getUrlDecoder()` in Java or `base64.urlsafe_b64decode` (after
restoring `=` padding) in Python; Node's `"base64"` decoding accepts both alphabets.

## 10. Standard Webhooks compatibility

HookRelay follows the Standard Webhooks signature scheme:

- the same headers (`webhook-id`, `webhook-timestamp`, `webhook-signature`);
- the same signed content (`id.timestamp.body`) and `v1` HMAC-SHA256 signature with base64
  output, in a space-separated signature list;
- the same secret convention (`whsec_` plus standard base64 of the key).

A Standard Webhooks library can therefore verify HookRelay deliveries with the secrets HookRelay
issues, which are all in the standard format. Secrets in the legacy URL-safe format (section 4)
are not decoded correctly by such libraries: rotate them, or decode them with the URL-safe
alphabet in your own verifier. HookRelay does not use asymmetric (`v1a`) signatures. Its delivery semantics (at-least-once, retries, timeouts) are described in
sections 1 and 7 and are not defined by Standard Webhooks.
