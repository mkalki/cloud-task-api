# ADR 004: Handlers are an allowlist, and webhooks connect only to validated addresses

- **Status:** Accepted
- **Date:** 2026-11-24
- **Feature:** F3b-1 (http.webhook)

## Context

A job runs code on a worker, and the worker sits inside our network next to PostgreSQL, Redis and, on AWS, the instance metadata service at 169.254.169.254. Two questions follow:

1. Which code may a user make a worker run?
2. The `http.webhook` handler calls a URL chosen by the user. How do we stop it from being used to reach things the user cannot reach themselves (SSRF)?

## Decision

**1. Handlers are an allowlist.** A job names a `type` string. `JobHandlerRegistry` maps it to a Spring bean, and an unknown type is refused at submit (400). The registry is built from the `JobHandler` beans, so adding a type means writing and reviewing a class. A payload is data, never code, and each handler validates it at submit time and again when it runs.

**2. Webhook SSRF protection has four layers, and the one that matters is the DNS resolver.**

- **Resolver check (the real guard).** `WebhookClient` gives Apache HttpClient 5 a custom `DnsResolver` (`ValidatingDnsResolver`). Apache asks it for the addresses of every host before it connects and connects to exactly those addresses. So the address that was checked is the address that is used. There is no second lookup that a hostile DNS server could answer differently (DNS rebinding). If any address in an answer is refused, the whole answer is refused.
- **Address policy.** `AddressPolicy` allows public addresses only. It looks at the bytes, not at text. It blocks loopback, 10/8, 172.16/12, 192.168/16, link-local (including 169.254.169.254), carrier-grade NAT 100.64/10, multicast, reserved, documentation and benchmark ranges, 0.0.0.0, and for IPv6 everything outside 2000::/3 plus 6to4, Teredo and documentation. IPv4-mapped IPv6 (::ffff:10.0.0.1) is judged as the IPv4 address it carries.
- **Literal check before connecting.** An IP written into the URL is checked at once (`isBlockedLiteral`). Ambiguous forms such as `127.1`, `2130706433` and `010.0.0.1` count as blocked, because different tools read them differently.
- **Manual redirects.** Apache's redirect handling is switched off. `WebhookClient` follows at most 3 redirects itself and runs every target through the same checks from the start (scheme, credentials, literal, resolver). After a redirect to another origin, every header except Accept, User-Agent and Content-Type is dropped, so a token does not follow the redirect.

Other limits: only http and https, no credentials in the URL, a header allowlist (no Host, Cookie, X-Forwarded-*, Content-Length), connect, read and total timeouts, a response body cap (the connection is dropped at the cap), no proxy, no automatic retries, no system properties.

**3. Secure by default, one test switch.** `cloudtask.webhook.allow-loopback` defaults to false. When true it opens 127.0.0.0/8 and ::1 only, so a test can call a local server. Every other private range stays blocked. A test asserts the default.

**4. Status mapping.** 2xx succeeds. 408, 429 and 5xx throw an ordinary exception (a retry can help). Other statuses, a refused request and a bad payload throw `PermanentJobFailure`. A network failure is retryable. F4 acts on the difference. Until then every failure ends in DEAD.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| A (chosen): validate inside the DNS resolver that the client uses, follow redirects ourselves | The checked address is the connected address. Covers redirects and rebinding with one mechanism | Ties us to Apache HttpClient 5 (one new dependency) |
| B: resolve the host ourselves, check it, then call `HttpClient` with the host name | No new dependency | The client resolves again. A rebinding DNS server answers public the first time and private the second |
| C: resolve ourselves, then connect to the IP and set the Host header by hand | No second lookup | Breaks TLS name checking and SNI unless handled by hand. Easy to get wrong |
| D: block by host name (a deny list of names) | Simple | Names are not addresses. Any DNS name can point anywhere |
| E: egress firewall only | Strong, independent of code | Not available on the single EC2 box in this project. Worth adding later as a second layer |
| F: user-supplied code or scripts as handlers | Flexible | Needs a sandbox. Out of scope (AGENTS.md section 8) |

## Consequences

- One new dependency: `org.apache.httpcomponents.client5:httpclient5` (version managed by Spring Boot, 5.5.x).
- Hosts that only resolve to private addresses (an internal service) cannot be called. That is intended.
- The submit-time check can only judge IP literals. A name that points at a private address passes submit and is refused when the job runs, so the user sees it as a DEAD job and not as a 400.
- Java socket reads ignore `Thread.interrupt`. A cancelled call stops at the next read, bounded by the read timeout.
- Webhook delivery is at-least-once, so the receiver can see a call twice. Send an `X-Request-Id` header and ignore repeats.
- Payload, URL, headers and body are never logged and never appear in error messages.

## Addendum (F3b-2): a handler touches only the owner's data

The allowlist decides which code runs. The next question is whose data that code may read or delete. The rules for `tasks.daily-digest` and `maintenance.cleanup`:

- **The owner comes from the job row, never from the payload.** A handler gets `JobContext.ownerId()`, the user who submitted the job. Every query in the digest and the owner scope of the cleanup has `owner_id = :ownerId`. The payload has no field that names a user, a table or a column, and unknown fields are refused, so a payload cannot widen the scope.
- **A wider scope is an explicit, admin-only value.** `maintenance.cleanup` takes `scope: GLOBAL`. It is refused at submit with 403 unless the submitter has ROLE_ADMIN (new hook `JobHandler.validateSubmit(payload, SubmitContext)`). A bad payload is a 400 before it can be a 403, so a normal user learns nothing about admin rules from a malformed request.
- **The check is repeated when the job runs.** A job can wait in the queue, and a user can lose the role meanwhile. The handler reads the owner's current role and throws `PermanentJobFailure` if it is no longer ADMIN. Nothing is deleted.
- **Separate repository methods for the wide delete.** The global deletes (`hardDeleteAllSoftDeletedBefore`, `deleteOldAttempts`) are different methods from the owner-scoped ones, so reading the code shows which branch can reach other users.
- **No content in logs.** The digest logs ids only. The log-only `EmailSender` logs the owner id and the body length. Cleanup logs counts of deleted rows, which carry no user text.

Alternatives considered: one method with a nullable owner id (a null by mistake would delete everyone's data), and reading the owner from the payload (any user could name another user).
