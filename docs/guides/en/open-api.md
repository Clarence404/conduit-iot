# Open API integration guide

External systems (MES, operations platforms, data platforms and so on) call the Conduit IoT business APIs directly with an **API key**, without exchanging a username and password for a token. In this guide, `<platform-address>` is the address of the platform (provided by the platform admin; the same address you open in the browser). For devices connecting over MQTT, see "Device access" ([device integration guide](device-integration.md)).

## 1. Create a key

1. Sign in to the console as a tenant user and go to "Integrations → API Keys" → "Create key". Platform admins, including platform admins who have entered a tenant, cannot create keys (the menu is hidden and the API returns 403 `API_KEY_NOT_ALLOWED`).
2. Fill in:
   - Name: 1-64 characters, no control characters, unique among your own unrevoked keys;
   - Access level: "Same as user" (`FULL`) or "Read-only" (`READ_ONLY`), see section 4;
   - Rate limit: requests per second, 20 by default; the maximum is the smaller of 1000 and the tenant-wide limit (configured by the platform admin, 200 by default);
   - Expiry: 30 days / 90 days / 1 year (default) / 2 years / never.
3. The full key looks like `cdk_<keyId>_<secret>` and is **shown only once, right after it is created**. Once you close the dialog the platform cannot recover it (it stores only the keyId and the SHA-256 hash of the secret), so save it in a safe place immediately. If you lose it, revoke it and create a new one.
4. Limits: 10 unrevoked keys per user (including keys that have expired but were not revoked) and 200 per tenant; beyond that you get 409 `TOO_MANY_API_KEYS`.

You can also create a key through the API (only with the JWT obtained by signing in, not with a key):

```bash
curl -X POST https://<platform-address>/api/v1/me/api-keys \
  -H "Authorization: Bearer <JWT>" -H "Content-Type: application/json" \
  -d '{"name":"MES integration","access":"READ_ONLY","rateLimit":20,"expiresInDays":365}'
```

`expiresInDays` is 30 / 90 / 365 / 730; omitting it means 365, and an explicit `null` means the key never expires. The request body is read strictly: unknown fields return 400 `UNKNOWN_FIELD`, and invalid values return 400 `INVALID_REQUEST` (with the offending field in `path`). The response is 201 `{key: <view>, token: "cdk_…"}`; `token` appears only this once.

### Use a dedicated integration account

A key belongs to the user who created it, and its permissions are always that user's **current** permissions: when the person is disabled, loses permissions or is deleted, the key stops working or is deleted with them. For an integration that must not depend on staff changes:

- An admin creates a dedicated **integration account** on the "Users" page with a recognizable name (for example `mes-integration`, display name "MES integration") and **leaves the email empty** (the integration account appears in user lists such as alarm assignee candidates and report recipient candidates; without an email it receives no alarm or report emails);
- Bind roles and project / site scopes as needed, granting only the minimum permissions the integration requires;
- A new account must sign in once and change its password before its keys work: for an account that is required to change its password (newly created, or password reset by an admin), every call with a key returns 403 `PASSWORD_CHANGE_REQUIRED`;
- Sign in with the integration account and create the key.

## 2. Make a call

```bash
curl -H "Authorization: Bearer cdk_<keyId>_<secret>" https://<platform-address>/api/v1/devices
```

- `Authorization: Bearer cdk_…` is the only supported way to pass the key; query parameters and cookies are not supported. Send requests to the platform address (the same entry point as the console), which passes the header through unchanged.
- **When the platform is exposed to the public internet, TLS (HTTPS) must be configured at the entry point**: the key is sent in plain text in a request header, and the platform does not use request signatures. The platform serves HTTP by default, so the platform admin has to terminate TLS in front of it (load balancer, reverse proxy and so on).
- Calls made with a key run as the user who owns it: the "operator" in business logs is that username. To tell whether something was done with a key, check the call log (section 6).
- Revocation, expiry, disabling the user, disabling the tenant and removing permissions all take effect on the **next request** (every request is checked again; nothing is cached).

## 3. Open APIs

A key can access only the following prefixes (after `/api/v1/`, the path equals the prefix or starts with "prefix + `/`"):

| Prefix | Content |
|---|---|
| `products` | Products, thing models, service definitions, firmware packages |
| `codecs` | Codec list |
| `devices` | Devices, latest values, history, commands, shadow, credential rotation, OTA upgrades, gateway sub-devices, batch reassignment |
| `device-imports` | Device batch import |
| `device-stats` | Device statistics |
| `device-exports` | Device CSV export |
| `telemetry` | Latest values of multiple devices, history CSV export |
| `alarms` | Query, acknowledge, assign, comment on, close, reopen and export alarms |
| `alarm-rules` | Alarm rules |
| `batch-jobs` | Batch jobs |
| `organization` | Organization tree |
| `customers`, `projects`, `sites`, `assets` | Customers, projects, sites, assets |
| `dashboards` | Dashboards |
| `report-schedules`, `report-runs` | Report schedules, runs and file downloads |
| `config-export`, `config-import` | Configuration export and import (section 13), without roles |
| `overview` | Home overview |

Within the list, project member management `/api/v1/projects/{code}/members` and everything below it is **excluded**.

**Not open** (anything outside the list returns 403 `API_KEY_PATH_NOT_ALLOWED`): `auth`, `me` (including `/me/api-keys`), `api-keys`, `platform`, `users`, `roles`, `authorization`, `invitations` and so on, as well as any path not listed above. The reason is that a key must not manage identities, permissions or keys, so that a leaked key cannot extend its own permissions or lifetime.

Further rules:

- The OpenAPI document `/api/v1/openapi.json` is not in the list, but any authenticated key can download it (section 7).
- Firmware download `/api/v1/ota/download/**` is called by devices with an upgrade token, and key authentication does not process it at all; paths outside `/api/v1/`, such as `/actuator/**`, do not recognize keys either and treat the request as unauthenticated.
- Requests with a manipulated path (`..`, encoded `.` `/` `\`, semicolons and so on) are rejected with 400 before authentication.

## 4. Access levels

**Permissions of a key = current permissions of its user ∩ access level ∩ open API list.**

- `FULL` (Same as user): the key can do every business operation the user can do in the console (a `FULL` key of a read-only member is effectively read-only). The platform's authorization mode (compatible mode `shadow`, fine-grained authorization `enforce`, read-only mode `read-only`) and the project / site data scope are exactly the same as when that user signs in to the console.
- `READ_ONLY` (Read-only): every write request returns 403 `API_KEY_READ_ONLY`, regardless of the authorization mode. How reads and writes are told apart:
  - `GET` and `HEAD` are reads, with two GET exceptions treated as writes: alarm assignee candidates `GET /api/v1/alarms/{id}/assignees` and report recipient candidates `GET /api/v1/report-schedules/recipients`;
  - `POST /api/v1/telemetry/latest/batch` (latest values of multiple devices) is a read;
  - a read-only key can also call `POST /api/v1/batch-jobs/preview` (batch job preview, which only counts matching devices and creates no job) and `POST /api/v1/config-import/preview` (configuration import preview, which leaves no changes);
  - **the device import preview `POST /api/v1/device-imports` is treated as a write even with `dryRun=true`** (telling them apart would require parsing the multipart form), so a read-only key cannot preview an import;
  - all other methods (`POST`, `PUT`, `PATCH`, `DELETE`, and `OPTIONS`) are writes. An `OPTIONS` request with a read-only key gets 403; browser CORS preflight requests carry no `Authorization` header and are not affected.

## 5. Rate limiting

- Each key can make at most `rateLimit` requests per second; all keys of one tenant together can make at most the tenant-wide limit per second (configured by the platform admin, 200 by default). Tenants do not affect each other. Requests are counted in fixed windows of one **calendar second**, shared across all platform instances.
- Normal responses carry the headers `X-RateLimit-Limit` (this key's limit per second) and `X-RateLimit-Remaining` (what is left in this second, never below 0).
- Exceeding either limit returns 429 `RATE_LIMITED` "Too many requests" with `Retry-After: 1`, `X-RateLimit-Limit` and `X-RateLimit-Remaining: 0`. Rejected requests still count towards the key's own counter, so hammering the API gains nothing; requests beyond the key's own limit **do not count towards the tenant total**, so one runaway key does not use up the quota of the tenant's other keys. After a 429, wait at least 1 second before retrying.
- A 403 caused by the open API list or by a read-only key happens before rate limiting and does not consume quota.
- If the rate-limit counter service fails, requests are let through (without rate-limit headers).
- Rate limiting happens after authentication: it protects the business APIs, but does not shield the database from the authentication queries caused by a flood of requests with keys, including invalid ones (see section 10).
- With fixed windows, up to 2 times the limit can briefly pass around a second boundary; an export counts as one request, just like an ordinary list.

## 6. Call log

- Every call that passes key authentication (including 403, 429 and business errors) is recorded asynchronously: method, path (without the query string, at most 256 characters), HTTP status, duration, source IP and time of the call. **Query strings, request bodies, response bodies and request headers are never recorded.** Calls that fail authentication with 401 or 503 have no trusted identity and are not recorded.
- To view it: "Call log" on each row of the "API Keys" page (can be filtered by 2xx / 4xx / 5xx); API `GET /api/v1/me/api-keys/{id}/calls` (your own keys), or `GET /api/v1/api-keys/{id}/calls` for tenant admins. Newest first, 20 per page by default.
- The key list also shows when and from which IP each key was last used: this is updated only after the request has passed the open API list, the access level and rate limiting, and not again within 60 seconds of the previous update (the previous time is already read during authentication, so no extra update statement is sent).
- Records are kept for 30 days. The log is best effort: a process crash loses at most one batch (about 1 second), and new records are dropped when the queue is full.
- The source IP is the connection address: behind a reverse proxy or load balancer at the platform's entry point it is the proxy's address (forwarding headers can be forged and are not parsed for now).

## 7. OpenAPI document

- Address: `GET /api/v1/openapi.json` (OpenAPI 3). It can be downloaded with the JWT of a signed-in user or any valid key; unauthenticated requests get 401. "Download OpenAPI document" at the top right of the "API Keys" page saves it as `conduit-openapi.json`.
- Online documentation: the "API docs" tab under "Integrations → Access Center" (also reachable through "API docs" at the top right of the "API Keys" page) renders the same document with swagger-ui, grouped by resource. Platform admins, tenant users and platform admins who have entered a tenant can all see it after signing in.
  - Try it out runs as the **currently signed-in identity** (requests automatically carry the sign-in token, with the same permissions as in the console); after you enter a full `cdk_…` key under "Authorize", the key is used instead, so you can check its access level and the open API list.
  - A platform admin has no tenant, so trying a tenant API returns 401 / 403: enter a tenant first, or use a key of a tenant user.
  - Try-it-out requests do not go through the console's automatic session renewal: once the sign-in expires (15 minutes) they return 401; refresh the page to continue. The page stores neither the token nor the key you entered; both are gone when you leave the page.
- The same content as YAML, `GET /api/v1/openapi.json.yaml` (again only the APIs in the open list), is available only to the JWT of tenant users: it is not in the open API list, so **requests with a key get 403 `API_KEY_PATH_NOT_ALLOWED`**; platform admins get 403; when the platform uses fine-grained authorization (enforce), everyone gets 403 `FORBIDDEN`. Integrations should use the JSON address.
- The document contains only the APIs in the open list of section 3, the same list used for authentication; the security scheme is HTTP Bearer (`cdk_…`), and `servers` is always `/`, so change the server address to your actual address after importing.
- The title, introduction and group names follow the `Accept-Language` request header, like error messages (section 8); paths, parameters and data structures do not depend on the language.
- Import into Postman: Import → choose the file → `conduit-openapi.json` → generate the collection; under the collection's Authorization choose Bearer Token and enter the full key. Import into Apifox: project settings → import data → OpenAPI / Swagger → choose the file; set the base URL and Bearer authentication in the environment.
- Known gaps in the document:
  - operation summaries and descriptions are still incomplete, though every API in the open list is covered, grouped by resource;
  - request bodies the server reads **strictly** (APIs that return 400 `UNKNOWN_FIELD` for unknown fields: alarm handling, alarm rules, batch jobs, batch reassignment of devices, latest values of multiple devices, dashboards, report schedules and so on) appear as empty structures without fields; field descriptions are still to be added, so ask the platform admin for them when needed.

## 8. Error codes

Error responses are `application/problem+json;charset=UTF-8` and **every error carries a `code`**; use it to tell errors apart. `detail` is a description for people and may change, so do not rely on it.

- The language of `detail` follows the `Accept-Language` request header: it is English when the preferred language is English (`en`, `en-US`, `en-GB` and so on in first place), and Chinese otherwise, including when the header is absent. For example, `curl -H "Accept-Language: en" …` gets an English `detail`; codes do not change with the language. System texts such as alarm messages and recovery reasons, as well as the column names and statuses in CSV exports, follow the same header and are Chinese without it; programs that parse CSV should always send the same value.
- Invalid request parameters or bodies (missing fields, wrong types, unparseable JSON, values out of range) return 400 `INVALID_REQUEST` with the offending field in `path`; a body containing undeclared fields (on APIs that read strictly) returns 400 `UNKNOWN_FIELD`.
- Generic errors without a dedicated code use a generic code per status: `BAD_REQUEST`, `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `METHOD_NOT_ALLOWED`, `CONFLICT`, `UNSUPPORTED_MEDIA_TYPE`, `PAYLOAD_TOO_LARGE`, `TOO_MANY_REQUESTS`, `INTERNAL_ERROR`, `SERVICE_UNAVAILABLE` and so on.

| Status | `code` | Meaning |
|---|---|---|
| 401 | `API_KEY_INVALID` | The API key is invalid, revoked or expired: wrong format, not found, revoked, expired, its user or tenant is disabled, or the secret does not match. All cases share one code and the reason is not disclosed |
| 503 | `API_KEY_AUTH_UNAVAILABLE` | The authentication service is temporarily unavailable: the platform's internal storage could not be reached while checking the key. Try again later; the call is not recorded in the call log |
| 403 | `API_KEY_PATH_NOT_ALLOWED` | The API is not in the open list |
| 403 | `API_KEY_READ_ONLY` | A read-only key attempted a write |
| 403 | `PASSWORD_CHANGE_REQUIRED` | The key's user must first sign in and change the password (newly created account or reset password) |
| 403 | `FORBIDDEN` | No permission: the key's user lacks the permission the API requires (collection APIs and actions), or an access control rule rejected the request |
| 404 | `NOT_FOUND` | Resource not found: it does not exist or is outside the user's scope (the two are not distinguished). Where an API has its own code, that code applies |
| 401 | `UNAUTHENTICATED` | Not authenticated or session expired: the request carries no recognizable credentials at all (no `Authorization`, or one that is neither `Bearer cdk_…` nor a valid sign-in token) |
| 429 | `RATE_LIMITED` | Too many requests: the per-second limit of the key or tenant was exceeded; carries `Retry-After: 1` |
| 400 | — | The path contains `..`, encoded separators, semicolons or similar manipulation and was rejected by the firewall before authentication |
| Other | Codes of the individual APIs | Same as for a signed-in user (409 state conflicts, 400 parameter errors and so on) |

When managing keys (`/api/v1/me/api-keys` and `/api/v1/api-keys`, with a JWT only) there are also:

| Status | `code` | Meaning |
|---|---|---|
| 403 | `API_KEY_NOT_ALLOWED` | Platform admins cannot create API keys, including while inside a tenant: returned for any API under `/me/api-keys` (including the list and the call log) |
| 409 | `TOO_MANY_API_KEYS` | More than 10 unrevoked keys per user or 200 per tenant |
| 409 | `API_KEY_NAME_EXISTS` | You already have an unrevoked key with this name |
| 409 | `API_KEY_REVOKED` | The key has already been revoked |
| 400 | `INVALID_REQUEST` / `UNKNOWN_FIELD` | Invalid value (with `path`) / unknown field in the request body |

## 9. Managing and revoking keys

- Your own keys: view, revoke and check the call log under "API Keys → My keys"; APIs `GET /api/v1/me/api-keys`, `POST /api/v1/me/api-keys/{id}/revoke`, `GET /api/v1/me/api-keys/{id}/calls`. Keys that are not yours return 404.
- Tenant admins (permission `apikey.manage` held at tenant level; built-in roles TENANT_OWNER and TENANT_ADMIN): "API Keys → All keys" shows the keys of everyone in the tenant and lets you revoke them, but you cannot create keys for others; APIs `GET /api/v1/api-keys` (`keyword` matches the name or keyId, `status` = `ACTIVE` / `REVOKED`, `username`), `POST /api/v1/api-keys/{id}/revoke`, `GET /api/v1/api-keys/{id}/calls`. A platform admin who has entered the tenant can also call these three APIs to revoke a leaked key (the console does not show the page to them).
- Revocation takes effect immediately and cannot be undone. If a key leaks, revoke it and create a new one immediately; if the password of an integration account leaks, resetting the password suspends all of its keys (see section 1), and they work again after the password has been changed.
- When a user is deleted, their keys and call logs are deleted with them; while a user is disabled, key authentication fails, and it works again once the user is re-enabled.

## 10. Known limitations

- There are only two access levels and no per-API scopes; there are no request signatures (HMAC), idempotency keys (`Idempotency-Key`) or OAuth2 (planned for later versions).
- Rate limiting uses fixed windows and can briefly let through 2 times the limit around a second boundary; the tenant-wide limit does not distinguish heavy from light APIs (an export and a list each count once).
- The call log is best effort: a process crash loses at most one batch, and records are dropped when the queue is full.
- Behind a proxy, the source IP is the proxy's address; there is no per-key IP allowlist (planned for later versions).
- Every call with a key costs one database authentication query (comparable to checking a sign-in session), and the last-used time adds at most one update per key every 60 seconds. The database load of high-frequency integrations has not been load tested.
- Rate limiting comes after authentication and cannot stop a flood of requests with keys (including invalid or revoked ones) from hitting the database authentication query; if you need protection, the platform admin should limit the rate per source at the entry point (reverse proxy / load balancer).
- Operation summaries in the OpenAPI document are incomplete, and strictly read request bodies appear as empty structures (the same applies to the online documentation); the online documentation has a light style only, so its area stays white in the dark theme.
- Integration accounts appear in user lists such as assignee candidates and report recipient candidates (an integration account is simply a user).

## 11. Receive event pushes

Instead of polling, you can let the platform push: when an alarm or a device status change occurs, the platform sends an HTTP `POST` to your address. A tenant admin configures this under "Integrations → Data Push → Event push"; it cannot be managed with an API key.

### 11.1 Configure

1. Prepare an address that accepts `POST`. A public address must use `https` with a valid certificate; an internal address may use `http`, but must first be allowed by whoever deployed the platform.
2. Create a push: choose the events (alarm opened and recovered, alarm handling, device online and offline), the alarm severities and the scope; fill in `Authorization` if your address requires authentication.
3. After you save, the **signing secret** (`whsec_…`) is shown once. Save it immediately and use it to verify messages.
4. Click "Test": the platform sends a `test` event right away and shows the result.

### 11.2 Message

```http
POST /hook HTTP/1.1
Content-Type: application/json; charset=UTF-8
X-Conduit-Event: alarm.opened
X-Conduit-Delivery: 5b0c3c1e-6a5e-4f0e-9d57-0a3f1f6f2b11
X-Conduit-Timestamp: 1798106065
X-Conduit-Signature: v1=5f2c…
```

```json
{
  "id": "5b0c3c1e-6a5e-4f0e-9d57-0a3f1f6f2b11",
  "event": "alarm.opened",
  "occurredAt": "2026-12-24T09:41:05.120Z",
  "tenant": "acme",
  "device": {"key": "tr-01", "name": "T1", "productKey": "p1", "siteCode": "default", "projectCode": "default"},
  "alarm": {
    "id": 1006, "ruleId": 1, "ruleName": "R1", "ruleType": "THRESHOLD", "severity": "CRITICAL", "state": "ACTIVE",
    "openedAt": "2026-12-24T09:41:05.120Z", "recoveredAt": null, "closedAt": null,
    "value": "94.3", "message": "94.3 > 90", "operator": null, "note": null
  }
}
```

| `event` | Meaning |
|---|---|
| `alarm.opened`, `alarm.recovered` | An alarm opened or recovered. Automatic recovery, for example because the rule was disabled or the device was retired, is pushed as well |
| `alarm.acknowledged`, `alarm.closed`, `alarm.reopened` | An alarm was acknowledged, closed or reopened; `operator` is who did it and `note` is the remark |
| `device.online`, `device.offline` | A device came online or went offline; there is no `alarm` |
| `test` | A test, with only the first four fields |

- `state` is the state at the moment the message was generated: `ACTIVE`, `UNACKED` (recovered, not yet acknowledged) or `CLOSED`. Use `event` to tell what happened.
- `message` is a description for people, in the interface language of whoever created the push, and may change; programs should use the other fields.
- All times are in UTC. Fields may be added later, so ignore fields you do not recognize.

### 11.3 Verify the signature

The signature is the hexadecimal form of `HMAC-SHA256(signing secret, timestamp + "." + raw request body)`. Verify before parsing, and reject requests whose timestamp differs from the current time by more than 5 minutes. The header may contain several comma-separated signatures; one match is enough.

```python
import hashlib, hmac, time

def verify(secret: str, headers, body: bytes) -> bool:
    timestamp = headers["X-Conduit-Timestamp"]
    if abs(time.time() - int(timestamp)) > 300:
        return False
    expected = "v1=" + hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()
    return any(hmac.compare_digest(expected, s.strip()) for s in headers["X-Conduit-Signature"].split(","))
```

```java
static boolean verify(String secret, String timestamp, String signatures, byte[] body) throws Exception {
    if (Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(timestamp)) > 300) {
        return false;
    }
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
    byte[] expected = ("v1=" + HexFormat.of().formatHex(mac.doFinal(body))).getBytes(StandardCharsets.UTF_8);
    return Arrays.stream(signatures.split(","))
            .anyMatch(s -> MessageDigest.isEqual(expected, s.strip().getBytes(StandardCharsets.UTF_8)));
}
```

For 24 hours after the secret is regenerated, every message carries both the old and the new signature; switch to the new secret within that time.

### 11.4 Responses, retries and deduplication

- Return a `2xx` within 10 seconds to accept a message, and do time-consuming work afterwards. Any other status code (including redirects), a timeout or a connection failure counts as a failure.
- After a failure, the platform retries after 10 seconds, 30 seconds, 1 minute, 5 minutes, 15 minutes and 30 minutes, then every hour until 72 hours after the event. If the address works and only one particular message keeps being rejected, that message is marked as failed after 10 attempts.
- **The same message may arrive more than once.** Retries and resends keep the same `id` and body, so deduplicate by `id`.
- Events of the same alarm (or the same device) arrive in order; the order between different alarms is not guaranteed. A message resent manually arrives after later events, so use `occurredAt` to tell which is newer.
- After 10 consecutive failures the push is shown as "Abnormal": the platform only tries one message every 1 to 30 minutes, and sends everything that is waiting once your address recovers.
- "Deliveries" shows the result of every push and keeps it for 30 days; failed ones can be resent. At most 10,000 messages wait per push; beyond that the oldest are dropped.

## 12. Receive device data

The platform can also continuously send the data that devices report, so that you can store it in your own database or analyze it. A tenant admin configures this under "Integrations → Data Push → Data forwarding"; it cannot be managed with an API key. Data is sent about 5 to 10 seconds after it reaches the platform.

### 12.1 Choose a type

| Type | Suitable for | What you need |
|---|---|---|
| HTTP | Low volume; the simplest to integrate | An address that accepts `POST` |
| Kafka | Many devices and high volume | Server addresses and a topic; an account if a login is required (PLAIN, SCRAM-SHA-256 or SCRAM-SHA-512) |
| MQTT | You already have an MQTT broker | A server address and a topic, protocol version 3.1.1; `{deviceKey}` and `{productKey}` in the topic are replaced with the values of each record |

- Public addresses must be encrypted with a valid certificate; internal addresses may be unencrypted, but must first be allowed by whoever deployed the platform. The addresses that Kafka servers advertise must meet the same rule.
- You can forward only one product, only some of its properties, or only the devices of a project or site.

### 12.2 Data format

Each record:

```json
{"deviceKey": "inv-01", "deviceName": "INV 1", "productKey": "p1", "ts": 1798106065120, "values": {"pac": 42.5, "eday": 120.3}}
```

- `ts` is the time reported by the device (UTC milliseconds). Older data that a device uploads after a network outage is sent as well.
- `values` contains only the properties in that report. **Properties that were not reported do not appear**; do not treat them as 0.
- Data sent by "Test" carries `"test": true`; ignore it. Fields may be added later, so ignore fields you do not recognize.

An HTTP request carries at most 500 records. Headers and signature verification are the same as in section 11, and `X-Conduit-Event` is `telemetry` (`test` for a test):

```json
{"id": "5b0c3c1e-6a5e-4f0e-9d57-0a3f1f6f2b11", "event": "telemetry", "tenant": "acme", "records": [{"deviceKey": "inv-01", "ts": 1798106065120, "values": {"pac": 42.5}}]}
```

Kafka and MQTT carry one message per record. The Kafka message key is `deviceKey`, and the message headers carry `id` (the batch id), `event` and `tenant`.

### 12.3 Duplicates, order and gaps

- **Data may arrive more than once**: deduplicate by `deviceKey` and `ts`, or simply overwrite.
- **Data may arrive out of order**: use `ts` to tell which is newer.
- Retry intervals and the time limit are the same as in section 11.4: at most 72 hours, and waiting data is sent once you recover. HTTP must return a `2xx` within 10 seconds.
- Waiting data has a size limit set by whoever deployed the platform; beyond it the oldest data is dropped, so with many devices less than 72 hours can be caught up.
- Under "Batches", failed batches are kept for 30 days and can be resent while their data is available; for data that has been removed, use the historical data endpoints, which cover the last 30 days.

## 13. Move configuration

Export products, thing models, alarm rules, dashboards, report schedules and the organization of a tenant to a JSON file, then import it into another tenant or environment, for example from test to production. In the console, go to "System > Config Migration". You need the tenant-level permission `config.transfer`, plus read permissions (export) or manage permissions (import) for the selected content.

The file contains no devices, users, keys, alarm email addresses or report recipients. **Keys cannot export or import custom roles**; use the console for those.

### 13.1 Export

```bash
curl -H "Authorization: Bearer $KEY" "$BASE/api/v1/config-export?sections=PRODUCTS,ALARM_RULES" -o config.json
```

- `sections` is optional: `ORGANIZATION`, `PRODUCTS`, `ALARM_RULES`, `DASHBOARDS`, `REPORT_SCHEDULES`, separated by commas. The default is everything.
- `products` is optional: product keys separated by commas. Only these products and their rules are included.

### 13.2 Preview and import

Preview first, then import with the `digest` returned by the preview:

```bash
jq -n --slurpfile f config.json '{file: $f[0], mode: "KEEP"}' > request.json
DIGEST=$(curl -s -X POST -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" -d @request.json "$BASE/api/v1/config-import/preview" | jq -r .digest)
jq --arg d "$DIGEST" '. + {digest: $d}' request.json > apply.json
curl -X POST -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" -d @apply.json "$BASE/api/v1/config-import"
```

- `mode`: `KEEP` keeps existing items (default), `OVERWRITE` overwrites them from the file. Neither deletes anything.
- `enableRules`: `false` by default, so new alarm rules are always disabled; with `true` they follow the state at the source.
- The `action` of each item is `CREATE`, `UPDATE`, `UNCHANGED`, `SKIP` (existing item kept) or `PROBLEM` (not imported, see `problems`). **Items with problems do not block the others**, so scripts should check `counts.PROBLEM`.
- `notes` lists things to watch. If a product key is already in use on the platform, a new one is generated and devices must be updated; when importing into another environment the key can usually be kept.
- A dashboard that refers to missing devices is still imported, and its widgets recover once devices with the same keys exist. **Devices in a telemetry report must exist first**; otherwise that report is a `PROBLEM`.

| Status | `code` | Meaning |
|---|---|---|
| 409 | `CONFIG_PREVIEW_STALE` | The configuration has changed since the preview; preview again |
| 400 | `CONFIG_FILE_INVALID` | Not a file exported by the platform, empty, or more than 3,000 items |
| 400 | `CONFIG_VERSION_UNSUPPORTED` | The file was exported by a newer platform; upgrade first |
| 409 | `CONFIG_CONCURRENT_CHANGE` | Someone else is changing the configuration and nothing was imported; try again |
| 429 | `CONFIG_IMPORT_BUSY` | Other previews or imports are in progress; try again later |
| 403 | `CONFIG_SECTION_FORBIDDEN` | Missing permissions for the selected content |
