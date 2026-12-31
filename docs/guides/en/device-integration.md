# Device Integration Guide

This document is for device vendors and on-site integrators. It describes the complete process a device goes through, from provisioning and connecting to reliable data reporting and receiving platform commands, together with the conventions to follow during integration. It covers data reporting, platform commands, the device shadow, bulk import, online secret rotation and retirement, OTA firmware upgrades, and gateways and sub-devices. For third-party business systems that connect through the REST API, see "System access" ([API key integration guide](open-api.md)).

In this document, `<platform-address>` is the access address of the platform (provided by the platform admin). To create or move devices through the management API, the operator must have the `device.manage` permission at the target site. We recommend passing `siteCode` explicitly (and optionally `assetCode`); if no site is passed, the call succeeds only when the operator has the permission at the default site. Latest values, history, secret reset, and sending / querying commands all first check that the device is within the operator's data scope, and return 404 if it is not. MQTT authentication and device reporting are handled under the device's own identity and have nothing to do with the data scope of the logged-in user.

## 1. Overall process

Device integration has two stages: provisioning and authentication first, and only then data reporting.

1. An administrator creates the device on the platform (in the UI or through the API) and obtains the deviceKey and the device secret, which is shown only once.
2. The device sends a CONNECT to the platform's MQTT endpoint: clientId = username = deviceKey, password = device secret.
3. The platform verifies the secret and allows or rejects the connection; the device receives a CONNACK.

Once connected, every message flows along the path shown below. The MQTT PUBACK only confirms that the endpoint (broker) has received the message; the device must keep its local copy until it receives the platform acknowledgment. The platform sends that acknowledgment after durably writing the message to its internal message queue. It means "durably received by the platform"; it does not mean that the properties have passed validation or been written to the time-series database.

![End-to-end reliable reporting path](../../images/reliable-uplink.svg)

Devices do not need to report going online or offline themselves: the platform updates the online status automatically from MQTT connect and disconnect events.

Platform commands travel in the opposite direction: the platform sends the command to the device over MQTT, and the device's execution reply returns to the platform on an uplink topic; see section 6. The device shadow (desired properties) uses the same downlink path; while a device is offline the platform stores the desired values and sends them once it comes online; see section 7. Online secret rotation likewise delivers the encrypted new secret to the device over the downlink path; see section 8. For an OTA firmware upgrade, the platform sends an upgrade notification over the downlink path and the device then downloads the firmware over HTTP from the platform's web entry point; see section 9. Devices that cannot connect to MQTT themselves can be attached to a gateway, which reports in batches on their behalf and forwards commands and shadows; see section 10. Devices that only need to report data and cannot keep a connection open can use HTTP or CoAP, see 4.4 and 4.5.

## 2. Preparation: products and devices

Every device must belong to a product. You can work in the web UI (create a product on the "Products" page and a device on the "Devices" page) or call the REST API directly:

```bash
API=http://<platform-address>   # Platform web address; third-party systems can also use an API key instead of a login token, see "System access"

TOKEN=$(curl -s -X POST "$API/api/v1/auth/login" -H 'Content-Type: application/json' \
  -d '{"username":"<admin-username>","password":"<admin-password>"}' | jq -r .accessToken)

# Create a product and note the returned productKey (optional "codec":"flat-json"; the default is standard-json)
curl -s -X POST "$API/api/v1/products" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"name":"Three-phase meter"}'

# Create a device and note the returned device.deviceKey and deviceSecret
curl -s -X POST "$API/api/v1/devices" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"productKey":"<productKey>","name":"Meter 1"}'
```

> The deviceSecret is returned only once, when the device is created or imported or its secret is reset; the platform stores only its hash. If it is lost, the only option is to click "Reset secret" on the "Credentials" tab of the device details, after which the old secret becomes invalid immediately. To change the secret without sending someone on site, use online rotation (section 8).

**Bulk import**: use "Bulk import" on the "Devices" page to upload a CSV file (UTF-8, BOM allowed; at most 1 MiB, 1 to 1000 rows). The file is first validated and previewed, then all devices are created together (if any row has an error, no device is created). On success the browser automatically downloads `device-secrets-<product-name>-<time>.csv` (this is the only time the plaintext secrets appear). You can also call the API directly:

```bash
# Preview (dryRun defaults to true, nothing is created); to submit, add -F dryRun=false; the 201 response carries the deviceSecret of each device
curl -s -X POST "$API/api/v1/device-imports" -H "Authorization: Bearer $TOKEN"   -F productKey=<productKey> -F file=@devices.csv
```

The first line of the CSV is the header (case-insensitive): `name` (required, at most 128 characters), `siteCode` (empty = default site), `assetCode` (may be empty; must belong to that site), `deviceKey` (empty = generated by the platform), and `gatewayKey` (may be empty; if it holds the deviceKey of a gateway, the device is bound to that gateway as a sub-device on import, see 10.1). If an undeclared column appears, the whole file is rejected (`UNKNOWN_COLUMN`); row errors carry the line number in the file (the header is line 1) and the column name. A template with examples can be downloaded from the bulk import dialog.

**API error responses**: when the HTTP endpoints above (and the OTA firmware download, for its 404) fail, they return `application/problem+json;charset=UTF-8`, and **every error carries a stable `code`** (such as `DEVICE_KEY_CONFLICT`, `IMPORT_INVALID` or `INVALID_REQUEST`). Programs should branch on `code`; `detail` is a human-readable description whose language follows the `Accept-Language` request header (English when English is the first preference, Chinese otherwise or when the header is absent), and its wording may change. The `message` of import row errors follows the same header. For the full description, see section 8 of [`open-api.md`](open-api.md).

**Custom deviceKey** (for example, a factory serial number): 4 to 32 characters, starting with a letter or digit and containing only letters, digits, `_`, `.` and `-`. It cannot start with `conduit` (case-insensitive; reserved for the platform's internal connections), must be unique across the whole platform, and cannot be a key used by a retired device that has been deleted (the key of a retired device is never reused).

## 3. Connection parameters

| Parameter | Value |
|---|---|
| Address | Platform address (provided by the platform admin) |
| Port | Use the port provided by the platform admin. The default is 8883 with encryption (TLS 1.2 or later) and 1883 without. If the platform offers the encrypted port, use it; otherwise the device secret crosses the network in plain text |
| Protocol | MQTT 3.1.1 or 5 |
| clientId | deviceKey |
| Username | deviceKey (must be identical to the clientId) |
| Password | deviceSecret |
| Recommended keepalive | 60 seconds |

"Connection parameters" on the device details page shows the same information and can be copied as is. When you use the encrypted port, the device must trust the authority that issued the platform certificate and check that the address in the certificate matches the one it connects to.

When a device is disabled, retired, deleted or has its secret reset, the platform closes its connection immediately and refuses later connections.

**Permissions**: a device can publish only to its own uplink topics `conduit/+/{deviceKey}/up/#` and subscribe only to its own downlink topics `conduit/+/{deviceKey}/down/#`. Publishing to another device's topics is rejected.

## 4. Reporting format

**Topic**: `conduit/{productKey}/{deviceKey}/up/property`, with QoS 1.

**Payload** (UTF-8 JSON):

```json
{
  "id": "dev01-000123",
  "ts": 1760400000000,
  "params": { "Ua": 220.1, "Ia": 5.2, "EPimp": 12345.6, "mode": "auto", "alarm": false }
}
```

| Field | Rules |
|---|---|
| `id` | Optional string of 1 to 128 characters, unique within the device. Including it enables reliable reporting; "device identifier + monotonic sequence number" is recommended |
| `ts` | Sampling time as a **millisecond** timestamp. Required for reliable reporting, and must stay unchanged on resend; may be omitted for ordinary reporting. Must be within `[current time − 30 days, current time + 5 minutes]` |
| `params` | Non-empty object. Values can only be numbers, strings or booleans, not null, arrays or nested objects |
| Property name | Cannot be empty and cannot start with `__` (reserved by the platform) |
| Numbers | If the product has no thing model, always stored as floating point (`220` and `220.0` are equivalent); with a thing model, stored according to the property type, see section 5 |
| Type consistency | Once a property has been written as a number, it can no longer be reported as a string, and vice versa |

Reporting again for the same device and the same `ts` overwrites the data with the same values, so it is safe for a device to resend. Older data sent later is written to the history but does not overwrite the latest values shown in the UI.

### 4.1 Flat JSON

When the product's codec is "Flat JSON" (`flat-json`), the properties are placed directly at the top level:

```json
{ "id": "optional", "ts": 1760400000000, "Ua": 220.1, "Ia": 5.2 }
```

The rules for the top-level `ts` and `id` are the same as for standard JSON. All other keys are properties, and there must be at least one. The codec is selected under "Product Details → Basic info", and a change takes effect immediately.

### 4.2 Platform acknowledgment

After connecting, a device that uses reliable reporting should subscribe to `conduit/{productKey}/{deviceKey}/down/ack`. For every property report with a valid `id`, the platform sends one QoS 0 acknowledgment:

```json
{ "id": "dev01-000123", "ts": 1760400000123 }
```

Here `ts` is the time at which the platform received the uplink message. The device deletes its local unacknowledged copy by `id`. If no acknowledgment arrives before the timeout, it must resend with exactly the same `id`, `ts` and property values. A QoS 0 acknowledgment may be lost; this is normal, and the resend is absorbed by storage being idempotent for the same device and timestamp.

The device's queue of unacknowledged messages must be persisted to local storage and have a capacity limit. When the queue is full, the device should pause collecting new reports; it must not delete the oldest messages.

### 4.3 Reconnecting and backfilling after a network outage

When a site recovers from a power or network outage, often thousands of devices reconnect and backfill their backlog at the same time, producing a traffic peak. In a test where 25,000 devices recovered simultaneously after a 5-minute network outage and each backfilled 5 messages per second, the platform lost no data, but during the peak the p99 PUBACK latency rose to about 1.7 seconds and the access layer raised overload alarms. Devices must therefore follow these rules:

- **Add a random delay to reconnection**: after the network recovers, wait for a random time between 0 and 60 seconds before connecting. If the connection fails, retry with exponential backoff (for example 2, 4, 8… seconds, up to 5 minutes), again with random jitter.
- **Control the backfill rate**: backfill the backlog in chronological order at no more than 1 message per second per device. Backfilled and newly collected data share the same queue of unacknowledged messages, with new data placed after the backlog.
- **Use reliable reporting for the backlog**: every backfilled message carries an `id` and keeps its original `ts`; the local copy is deleted only after the platform acknowledgment arrives. If the platform fails to accept a message the first time during the peak, the device resends it because no acknowledgment arrives; messages without an `id` may be lost silently under overload.
- **Do not use PUBACK to decide that backfilling is complete**: a PUBACK only shows that the endpoint has received the message. Rely on the platform acknowledgment.

### 4.4 Reporting over HTTP

Devices, collectors or existing systems that cannot keep an MQTT connection open can report with an HTTP request. Once received, the data is processed exactly like data reported over MQTT. **HTTP only reports data; it cannot receive commands, shadows, new secrets or firmware upgrades.** Use MQTT for devices that need those features.

```bash
curl -u '<deviceKey>:<device-secret>' "$API/api/v1/device-data" \
  -H 'Content-Type: application/json' \
  -d '{"id":"a-1001","ts":1760400000000,"params":{"temp":23.5,"humidity":61}}'
```

| Request | Body |
|---|---|
| `POST /api/v1/device-data` | One report (in the format at the start of this section, or flat JSON if the product uses it), or an array of up to 200 reports |
| `POST /api/v1/device-data/sub-devices` | A gateway reporting for its sub-devices, using the gateway's own key and secret; the body is the batch property report of 10.4, with up to 200 entries |

Authentication is HTTP Basic: the username is the deviceKey and the password is the device secret. The body may not exceed 256 KB. `Content-Encoding: gzip` is supported, and the decompressed body may not exceed 256 KB either.

| Status | Meaning | What the device should do |
|---|---|---|
| 200 | Durably received by the platform (same meaning as the acknowledgment in 4.2). `received` is the number of reports accepted; `rejected` lists the unusable ones (index starting at 0, and the reason) | Delete the local copy; resending the reports in `rejected` would not succeed |
| 400 | The whole body is unusable | Do not resend; fix the format |
| 401 | The key or secret is wrong, or the device is disabled or retired | Stop reporting and check the configuration |
| 413 | The body is too large | Split it into smaller requests |
| 429 | Too fast: requests beyond 10 per second from the same device may be refused | Wait as told by `Retry-After`, then send again |
| 503 or timeout | The platform cannot accept data at the moment | Wait as told by `Retry-After`, then resend unchanged |

- Keep the local copy until a 200 arrives, and send it together with new data as one array next time. Keep `ts` unchanged when resending; only one copy is stored for the same time.
- Include the device's own `ts` in every report. This matters most when backfilling: without it, the time at which the platform received the data is used.
- Content problems such as undefined properties or mismatched types still return 200, and the invalid properties are recorded as rejected data, as with MQTT.
- The online status depends on how long the device has not reported: it goes offline after the time set as "Offline after" on the product (10 minutes by default, 1 to 1440 minutes), which should be more than twice the reporting interval. If the same device also connects over MQTT, the connection takes precedence.
- The device secret is sent with every request, so use an `https` address. After a secret reset, the old secret may still be accepted for up to about 1 minute.

### 4.5 Reporting over CoAP

Battery-powered devices connected through NB-IoT often use CoAP, which runs over UDP and has small messages. The rules are the same as for HTTP reporting in 4.4: **it only reports data and cannot receive commands**. Every request carries the device key and secret, no login is needed, and a device can send as soon as it wakes up. CoAP has to be enabled when the platform is deployed; the address and port are shown under "Connection parameters" on the device page.

```bash
coap-client -m post -t application/json \
  -e '{"ts":1760400000000,"params":{"temp":23.5,"humidity":61}}' \
  "coap://<platform-address>:5683/device-data?key=<deviceKey>&secret=<device-secret>"
```

The body is the same as for `POST /api/v1/device-data`: one report, or an array of up to 200. Bodies larger than one message use the standard block-wise transfer (Block1), up to 256 KB in total.

| Reply | Meaning | What the device should do |
|---|---|---|
| 2.04 | Durably received by the platform. Normally there is no body; when some reports are unusable, `rejected` in the body lists their index and the reason | Delete the local copy |
| 4.00 | The whole body is unusable | Do not resend; fix the format |
| 4.01 | The key or secret is wrong, or the device is disabled or retired | Stop reporting and check the configuration |
| 4.13 | The body is too large | Split it into smaller requests |
| 4.29 | Too fast: requests beyond 10 per second from the same device may be refused | Wait as told by `Max-Age`, then send again |
| 5.03 or no reply | The platform cannot accept data at the moment, or a message was lost | Resend unchanged after a while |

- Use CON (confirmable) messages, so that the CoAP library retransmits lost ones. Using a new local port for each report is safer: when one instance of the platform stops, a new port is moved to another instance right away.
- Keep `ts` unchanged when resending; only one copy is stored for the same time. The offline rule is the same as in 4.4.
- **Encryption**: when encrypted access is enabled on the platform, use `coaps://<platform-address>:5684` (DTLS 1.2; the device has to trust the platform's certificate and needs none of its own). Without encryption the secret is sent in plain text. The first handshake message (ClientHello) must not be split over several UDP packets; when testing with openssl, add `-mtu 1400`.

## 5. Thing model

Define the product's properties under "Product Details → Thing model". You can also import / export JSON (the import format is the same as the file exported from the UI). Each product can have at most 200 properties.

| Type | Accepted values | Storage |
|---|---|---|
| Float `DOUBLE` | Finite numbers | float |
| Integer `INT` | Integers (`220.0` also counts) within the range of long | integer |
| Boolean `BOOL` | `true` / `false` | boolean |
| Text `TEXT` | Strings of at most 1024 characters | string |
| Enum `ENUM` | Defined integer enum values | integer |

- If the product has **no** properties at all, no validation is performed and all numbers are accepted as floating point.
- With a thing model, each property is validated individually. Valid properties are stored as usual; invalid ones are removed and a `FIELD_REJECTED` dead letter record is written, whose `rejected` field lists each removed property, its original value (at most 64 characters) and the reason: `UNDEFINED` (not defined), `TYPE_MISMATCH` (wrong type), `OUT_OF_RANGE` (out of range), `TOO_LONG` (text too long), `ENUM_VALUE` (not a defined enum value) or `COMPUTED` (the platform computes this property, so the reported value is not used). If all properties are removed, the entire message goes to the dead letters.
- The data type cannot be changed once defined. For properties that have already been written as floating point, keep "Float": defining them as integer / enum conflicts with the type of the historical data (`FIELD_TYPE_CONFLICT`). The properties of all products on the platform are stored in one time-series table, so a property with the same name should also use the same type across different products.
- A thing model can contain "computed" properties: the platform calculates them with a formula from other properties in the same report, so the device does not report them. All properties used by the formula must be in the same message; if one is missing, there is no result.
- Changes to the thing model take effect immediately (with a delay of up to 60 seconds in multi-instance deployments).

## 6. Receiving platform commands

The platform can call the "services" defined in the product's thing model on an **online** device (defined under "Product Details → Thing model → Services", with at most 16 input parameters and a timeout of 5 to 60 seconds). If the device is offline or disabled, the platform refuses to send the command straight away; commands are not queued.

### 6.1 Subscription and downlink format

After connecting, the device subscribes to `conduit/{productKey}/{deviceKey}/down/service` with QoS 1. The platform publishes with QoS 1 and sets the MQTT 5 message expiry interval (equal to the remaining validity). If a device that uses a persistent session (`cleanStart=false` / `clean_session=false`) has just gone offline, the command is discarded in the MQTT session when it expires, rather than being delivered when the device comes online much later. A device that does not keep its session receives no commands while it is offline.

```json
{ "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "service": "setValve", "params": { "open": false }, "ts": 1764000000000, "expiresAt": 1764000010000 }
```

| Field | Meaning |
|---|---|
| `id` | Command ID, `c-` followed by a 26-character ULID, globally unique |
| `service` | Service identifier |
| `params` | Input parameters; the platform has already validated the type, required parameters, limits, decimals and enum values against the service definition |
| `ts` | Time at which the platform sent the command (milliseconds) |
| `expiresAt` | Expiry time (milliseconds), equal to `ts` plus the service timeout |

The device must follow these rules:

- **Deduplicate by `id`**: the same `id` may be received more than once (it is resent after a platform access node fails over). Do not execute an `id` that has already been executed; simply resend the previous reply. Cache the `id` and reply for at least 60 seconds (the maximum timeout), preferably longer: if the device clock is off, the first receipt may already be later than `expiresAt`.
- **Do not execute expired commands**: a command received after its `expiresAt` is not executed; reply with `code = -1`. If the device clock is far off, synchronize it first.

### 6.2 Reply

After execution, publish the reply to `conduit/{productKey}/{deviceKey}/up/reply` with QoS 1:

```json
{ "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "code": 0, "message": "ok", "data": { "valve": "closed" } }
```

| Field | Rules |
|---|---|
| `id` | Required; return the received `id` unchanged (1 to 64 characters) |
| `code` | Required integer: 0 for success, non-zero for failure; `-1` means the device determined that the command had expired and did not execute it |
| `message` | Optional string of at most 256 characters |
| `data` | Optional JSON object, at most 4 KiB when serialized; the platform stores and displays it as is, without validation |

`id`, `message` and `data` must not contain the NUL character (U+0000). An invalid reply goes to the dead letters as `INVALID_REPLY`; a reply with no matching command (the `id` does not belong to this device or is past the retention period) goes to the dead letters as `UNKNOWN_COMMAND`. Neither changes the command status. Replies do not trigger a `down/ack` platform acknowledgment; it is normal not to receive one, and the device does not need to resend the reply because of it.

### 6.3 Status on the platform

| Status | UI text | Meaning |
|---|---|---|
| `PENDING` / `SENT` | Pending / Sent | Accepted by the platform / the MQTT endpoint has confirmed receipt of the publish |
| `SUCCEEDED` / `FAILED` | Succeeded / Failed | Device reply with `code = 0` / non-zero (including `-1`) |
| `NOT_SENT` | Not sent | Definitely not sent: it expired before sending (`EXPIRED_BEFORE_SEND`), or the device was not subscribed to the downlink topic on the first publish (`NO_SUBSCRIBER`). If a report that it was sent or a device reply arrives later, the status still changes to Sent or Succeeded / Failed |
| `TIMED_OUT` | Result unknown | No reply was received before expiry; the device may or may not have executed the command. A reply that arrives later still changes the status to Succeeded or Failed, with the note "Reply after timeout" in the reply column |

"Result unknown" therefore does not mean "not executed". Before retrying, check the state of the device, or rely on the device deduplicating by `id`. Command history is kept for 90 days and can be viewed on the "Control" tab of the device details.

### 6.4 Example (paho-mqtt 2.x)

```python
import json, time
from collections import OrderedDict
import paho.mqtt.client as mqtt

HOST, PORT = "<platform-address>", 1883
PRODUCT_KEY, DEVICE_KEY, SECRET = "<productKey>", "<deviceKey>", "<deviceSecret>"
DOWN = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/down/service"
REPLY = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/up/reply"
handled = OrderedDict()                  # id -> reply, latest 1000 entries

def execute(service, params):
    if service == "setValve":
        set_valve(params["open"])        # the device's own execution logic
        return 0, "ok", {"valve": "open" if params["open"] else "closed"}
    return 1, f"Unsupported service {service}", None

def on_message(client, userdata, message):
    cmd = json.loads(message.payload)
    reply = handled.get(cmd["id"])
    if reply is None:                    # execute only on first receipt
        if int(time.time() * 1000) >= cmd["expiresAt"]:
            code, msg, data = -1, "Command expired, not executed", None
        else:
            code, msg, data = execute(cmd["service"], cmd.get("params", {}))
        reply = {"id": cmd["id"], "code": code, "message": msg}
        if data is not None:
            reply["data"] = data
        handled[cmd["id"]] = reply
        if len(handled) > 1000:
            handled.popitem(last=False)
    client.publish(REPLY, json.dumps(reply), qos=1)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=DEVICE_KEY)
client.username_pw_set(DEVICE_KEY, SECRET)
def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:
        client.subscribe(DOWN, qos=1)    # subscribe after every (re)connection: without a kept session, reconnecting loses subscriptions

client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_forever()
```

`on_message` runs in the network thread. Move time-consuming actions to a worker thread and send the reply when they finish.

### 6.5 Demo

The products in the demo environment come with predefined services: `setValve` (opens / closes the valve; after closing, the reported instantaneous flow is 0) and `selfTest` for the smart water meter; `setPowerLimit` (0 to 100 %; afterwards power is capped at rated power × percentage) and `diagnose` for the PV inverter; and `selfTest` for the two three-phase meter demo products. In the demo device simulator, `selfTest` always replies with a failure (`code = 2`) and `diagnose` never replies, so that you can observe "Failed" and "Result unknown".

## 7. Device shadow (desired properties)

A command means "do something now" and can be sent only to an online device. The device shadow describes "the state this device should be in", for example that the valve should be closed or the active power limit should be 60 %. The platform keeps one document of desired values per device: it is sent immediately if the device is online, or stored while the device is offline and sent automatically once it comes online. The platform also compares the desired values with the latest values reported by the device and shows whether they are in sync.

Only properties marked "Writable" in the thing model can have desired values (the "Writable" switch under "Product Details → Thing model → Properties").

### 7.1 Subscription and downlink format

After every (re)connection, the device subscribes to `conduit/{productKey}/{deviceKey}/down/shadow` with QoS 1. The platform always sends the **complete document**, not an increment:

```json
{ "version": 7, "desired": { "valve": 0, "powerLimit": 60 }, "ts": 1764800000000 }
```

| Field | Meaning |
|---|---|
| `version` | Version number of this device's desired value document, incremented by 1 on every change; 0 if desired values have never been set |
| `desired` | All current desired values (property identifier → value); the values have already been validated against the thing model for type, range, decimals and enum items |
| `ts` | Time at which the platform sent the document (milliseconds) |

The platform sends the document when: desired values are changed while the device is online; the device comes online and has not yet acknowledged the current version; a `get` is received from the device; or the device is online but keeps not acknowledging, in which case the document is resent periodically (for the same version, the interval starts at 30 seconds and doubles, up to 10 minutes). Once the device has rejected the current version, the platform no longer resends it automatically and waits for a user to change a value or for the device to send `get`. The MQTT message carries an expiry interval of 60 seconds.

The device must follow these rules:

- **Apply only documents with a higher version**: apply a document only if its `version` is greater than the version already processed. If it is equal or lower, do not apply it again; simply resend the previous response (acknowledgment or rejection) to that version. This rule absorbs both duplicate and out-of-order delivery, so an old document never overwrites newer settings.
- **Apply the whole document atomically**: either everything takes effect and is acknowledged, or nothing is changed and the document is rejected.
- **A property that is not in the document is no longer managed by the platform**: the device keeps the current value and **must not** restore the default. Clearing a desired value should not trigger any device action.
- **Persist the processed version number and response**: store them in non-volatile storage by deviceKey. If this is not possible, starting from 0 after a restart is also safe; the current document is merely applied once more. If the version stored on the device is higher than the platform's (for example, because the platform data was restored from a backup), all documents from the platform are treated as old versions and the device's acknowledgments go to the dead letters as `INVALID_SHADOW`. The protocol has no special handling for this; clearing the version stored on the device (factory reset / deleting the state file) resolves it.
- **Report as usual after applying**: report the actual values of these properties through `up/property`. The platform shows "Synced" only when "the device has acknowledged this version" and "the latest reported value equals the desired value"; if the device only acknowledges and never reports, "Pending sync" is shown indefinitely.

### 7.2 Acknowledgment, rejection and request

All are published to `conduit/{productKey}/{deviceKey}/up/shadow` with QoS 1:

```json
{ "method": "ack", "version": 7, "code": 0, "message": "ok" }
{ "method": "ack", "version": 7, "code": 3, "message": "Below the device minimum limit", "property": "powerLimit" }
{ "method": "get" }
```

| Field | Rules |
|---|---|
| `method` | Required, `ack` or `get` (case-sensitive) |
| `version` | Required for `ack`; non-negative integer, returning the version of the processed document unchanged |
| `code` | Required integer for `ack`: 0 means applied, non-zero means rejected (for example, beyond the device's capability) |
| `message` | Optional string of at most 256 characters; shown in the UI on rejection |
| `property` | Optional; identifier of the property that caused the rejection. It must follow the property identifier rules (starts with a letter; letters, digits and underscores; at most 64 characters; otherwise the whole message goes to `INVALID_SHADOW`). The UI shows the reason on the row of that property, and other properties newly changed in the same document show "Rejected by the device with the same batch of changes" |

- `get`: on receipt, the platform sends the current document whether or not it has been acknowledged. If there are no desired values, it sends a document whose `desired` is an empty object (with `version` 0 if they have never been set; nothing is sent if the product has no writable properties). If the same version has been sent to the device within the last 5 seconds, the platform does not respond to `get` again (this prevents repeated requests from amplifying traffic; the device will receive that send or a later resend), so do not poll with `get`. **The device should send one `get` first after every connection**, rather than relying on the platform detecting that it is online (sending on coming online is a fallback on the platform side).
- Strings must not contain the NUL character (U+0000). An invalid message (not a JSON object, unknown `method`, missing or wrongly typed `version` or `code`, or too long) goes to the dead letters as `INVALID_SHADOW` and does not affect the shadow status. An acknowledgment whose `version` is greater than the platform's current version also goes to `INVALID_SHADOW`.
- The platform does not send a `down/ack` platform acknowledgment for `up/shadow`. If the device's response is lost, the platform resends the same version as described in 7.1, and the device simply resends its previous response.
- The acknowledged version only ever increases: an acknowledgment or rejection of an older version does not move the status backwards, and once a higher version is acknowledged, the old rejection is cleared.

### 7.3 Status on the platform

The "Shadow" tab of the device details shows the status of the device as a whole and of each desired property:

| Status | Meaning |
|---|---|
| Synced | The device has acknowledged a version that contains this change, and the latest reported value equals the desired value (floats are compared using the decimals in the thing model; time is not compared) |
| Pending sync | The device is offline (sent automatically when it comes online), the platform is waiting for the device to acknowledge, or the device has acknowledged but the reported value differs from the desired one (including not reported yet) |
| Rejected by device | This change is in a document that the device rejected, and has not yet been superseded by the acknowledgment of a higher version |
| Property no longer writable | The property has been deleted from the thing model or changed to read-only; it is no longer sent and can be cleared |

If the actual value is changed again after the device acknowledges (for example, by calling a service), the platform does not correct it automatically and shows "Pending sync: Reported value differs from desired". Click "Resend" in the UI (the version increases by 1 and the content stays the same) to make the device apply it again.

### 7.4 Example (paho-mqtt 2.x)

```python
import json, os
import paho.mqtt.client as mqtt

HOST, PORT = "<platform-address>", 1883
PRODUCT_KEY, DEVICE_KEY, SECRET = "<productKey>", "<deviceKey>", "<deviceSecret>"
BASE = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}"
STATE_FILE = "shadow-state.json"         # on a real device, use non-volatile storage

def load_state():
    if os.path.exists(STATE_FILE):
        with open(STATE_FILE) as f:
            return json.load(f)
    return {"version": 0, "response": None}

state = load_state()

def save_state():
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(state, f)
    os.replace(tmp, STATE_FILE)          # atomic replace, no partial file after a power loss

def apply_all(desired):
    """Validate everything first, then apply everything; returns (code, message, property)."""
    limit = desired.get("powerLimit")
    if limit is not None and limit < 10:
        return 3, "Below the device minimum limit", "powerLimit"
    if "valve" in desired:
        set_valve(desired["valve"])      # the device's own execution logic
    if limit is not None:
        set_power_limit(limit)
    return 0, "ok", None                 # properties not in desired keep their values

def on_message(client, userdata, message):
    doc = json.loads(message.payload)
    version = doc["version"]
    if version > state["version"]:       # apply only newer versions
        code, msg, prop = apply_all(doc.get("desired", {}))
        resp = {"method": "ack", "version": version, "code": code, "message": msg}
        if prop:
            resp["property"] = prop
        state["version"], state["response"] = version, resp
        save_state()
    else:                                # duplicate or older: only resend the previous response
        resp = state["response"]
        if resp is None:                 # never processed any (such as the empty document of version 0): no response needed
            return
    client.publish(f"{BASE}/up/shadow", json.dumps(resp), qos=1)
    report_properties(client)            # report the actual values through up/property as usual

def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:
        client.subscribe(f"{BASE}/down/shadow", qos=1)
        client.publish(f"{BASE}/up/shadow", json.dumps({"method": "get"}), qos=1)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=DEVICE_KEY)
client.username_pw_set(DEVICE_KEY, SECRET)
client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_forever()
```

If you subscribe to both commands and the shadow, dispatch in `on_message` by the ending of `message.topic` (`down/service` / `down/shadow`). If the version received after the device sends `get` has already been processed, the example likewise resends the previous response; the platform handles it idempotently by version, so this is harmless.

### 7.5 Demo

The demo environment comes with predefined writable properties and desired values: `valve` (closed / open) for the smart water meter, `powerLimit` "Active power limit" (0 to 100 %; the demo device rejects values below 10) for the PV inverter, and `alarmThreshold` "Over-temperature threshold" (60 to 120 °C; the demo device reports `overTemp` based on it) for the transformer temperature controller. In each product, the last device by device key is an "intermittently online" device that goes offline for 2 minutes in every 10, to demonstrate changing settings offline and sending them when the device comes online.

## 8. Online secret rotation

A device secret can be changed without sending anyone on site: the platform generates a new secret, encrypts it with a symmetric key derived from the **current secret**, and sends it over MQTT; the device saves the new secret, acknowledges it, and reconnects with it. The first time the platform sees the new secret match during authentication, it promotes the new secret to current, and the old one becomes invalid. Until then the old and new secrets are both valid, and a device that cannot connect with the new secret falls back to the old one, so it never locks itself out.

For a single device, click "Rotate online" on the "Credentials" tab of the device details, or call `POST /api/v1/devices/{deviceKey}/credential-rotations` (requires `device.secret.rotate`; online devices only). For a group of devices, use a batch job of type "Rotate secrets", which supports a canary batch and rate limiting.

> **Online rotation cannot be used for a leaked secret**: anyone who has the old secret can also decrypt the new one, connect with it first, and lock out the real device. If you suspect a leak, you can only use "Reset secret": the old secret becomes invalid immediately, and the new secret is written to the device offline. Devices that do not support this protocol can also only use a secret reset.

### 8.1 Subscription and downlink format

After every (re)connection, the device subscribes to `conduit/{productKey}/{deviceKey}/down/credential` with QoS 1. The MQTT message carries an expiry interval of 60 seconds:

```json
{"id":"r-01JEXAMPLE0000000000000000","alg":"A256GCM-SHA256-v1","salt":"<salt of the current secret>","nonce":"<Base64>","ciphertext":"<Base64>","ts":1764800000000,"expiresAt":1764886400000}
```

| Field | Meaning |
|---|---|
| `id` | Rotation ID (`r-` + ULID); the device deduplicates by it and returns it unchanged in the acknowledgment |
| `alg` | Algorithm identifier, currently only `A256GCM-SHA256-v1`; reject if not recognized (send a non-zero acknowledgment) |
| `salt` | Salt that the platform stores for the **current secret** (hexadecimal string); used as is in the derivation |
| `nonce` | 12 random bytes in standard Base64 (with padding), different for every message |
| `ciphertext` | Ciphertext of the new secret in standard Base64, ending with the 16-byte GCM authentication tag |
| `ts` | Time at which the platform sent the message (milliseconds) |
| `expiresAt` | Deadline of this rotation (milliseconds); after it, the new secret is void |

Decryption steps (all strings are encoded as UTF-8):

1. `h = hex(SHA-256(salt + current secret))`: lowercase hexadecimal, with `salt` and the current secret concatenated directly as strings. This is exactly the secret hash stored by the platform.
2. `key = SHA-256("conduit-credential-v1:" + h)`, which yields 32 bytes.
3. AES-256-GCM decryption: the nonce is the 12 bytes obtained by Base64-decoding, the additional authenticated data is `aad = deviceKey + "|" + id`, and the last 16 bytes of the Base64-decoded `ciphertext` are the authentication tag. The resulting plaintext is the new secret (a 32-character string).

If the authentication tag does not match, the wrong secret was used or the message is not for this device; treat it as a decryption failure and send a rejecting acknowledgment. The platform always encrypts with the current secret on the platform side (the secret the device used in its most recent successful authentication), so the device should first decrypt with the secret used by its current connection. Only if it also holds another secret (for example, a new secret from the previous rotation that has not been confirmed as effective) and the first decryption fails should it retry with the other one.

### 8.2 Acknowledgment

Publish to `conduit/{productKey}/{deviceKey}/up/credential` with QoS 1:

```json
{"id":"r-01JEXAMPLE0000000000000000","code":0,"message":"ok"}
{"id":"r-01JEXAMPLE0000000000000000","code":1,"message":"Decryption failed"}
```

| Field | Rules |
|---|---|
| `id` | Required; string of 1 to 64 characters, returning the `id` of the received message unchanged |
| `code` | Required integer: 0 means the new secret has been durably saved; non-zero means rejected, with values defined by the device (for example, 1 for decryption failure and 2 for storage failure) |
| `message` | Optional string of at most 256 characters, shown in the rotation history on the platform |

- Strings must not contain the NUL character. An invalid acknowledgment (not a JSON object, missing `id`, `code` not an integer, or too long) goes to the dead letters as `INVALID_CREDENTIAL_ACK`; if no rotation is found by tenant, device and `id`, it goes to `UNKNOWN_ROTATION`.
- The platform processes only rotations in "Awaiting acknowledgment": 0 → Saved, awaiting reconnect; non-zero → Rejected by device (the new secret is void). Duplicate or late acknowledgments of a rotation that is already acknowledged or finished change nothing. The platform does not send a `down/ack` platform acknowledgment for `up/credential`.

### 8.3 Device requirements

1. After receiving and decrypting the message, **durably save the new secret first (without deleting the old one)**, then send the acknowledgment, and then disconnect and reconnect with the new secret (the clientId and username are still the deviceKey; the password is the new secret).
2. If authentication with the new secret fails (CONNACK not authorized), reconnect with the old secret. Delete the old secret only after connecting successfully with the new one.
3. Deduplicate by `id`: if the same `id` is received again, only resend the previous acknowledgment; do not decrypt or switch secrets again.
4. Do not process messages past their `expiresAt` (the platform has voided them by then).
5. After the new secret is rejected and the device has fallen back to the old one, retry the new secret at most once every 60 seconds until `expiresAt`, and then discard the new secret. If the old secret is rejected too (for example, because the platform has promoted the new secret but the response allowing the connection was lost), keep retrying with the new secret, regardless of `expiresAt`.
6. Store both the old and new secrets in non-volatile storage by deviceKey; never write secrets to logs.

Time limits on the platform side: if no acknowledgment is received within 2 minutes after sending, the rotation is recorded as Expired (reason "Device did not acknowledge") and the new secret is void. If, after acknowledging, the device has still not connected with the new secret by `expiresAt` (24 hours by default for a single device; in a batch, no later than the end of job tracking), the rotation also expires (reason "Device did not reconnect with the new secret"). After expiry, the device simply continues to use the old secret.

### 8.4 Status on the platform

The "Credentials" tab of the device details shows when the current secret took effect, the rotation in progress, and the rotation history:

| Status | Meaning |
|---|---|
| Awaiting acknowledgment | Sent; waiting for the device to acknowledge |
| Saved, awaiting reconnect | The device has acknowledged; waiting for it to connect with the new secret |
| Completed | The device has connected with the new secret; the old secret is invalid |
| Rejected by device | The device sent a non-zero acknowledgment; the new secret is void and the old one remains valid |
| Expired | The acknowledgment timed out, or the device did not connect with the new secret within the validity period; the old secret remains valid |
| Cancelled | Cancelled manually, or ended because the secret was reset or the device was retired or disabled |
| Superseded | A newer rotation was started |

Each device can have at most one rotation in progress; starting a new one supersedes the old one (whose new secret is voided immediately). The platform does not store the new secret in plaintext, so it does not resend automatically: if sending fails, the API returns 503 `CREDENTIAL_DISPATCH_FAILED` and the rotation is void; simply start a new one.

### 8.5 Example (Python, `cryptography` library)

```python
import base64, hashlib, json

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

def decrypt_new_secret(msg: dict, device_key: str, current_secret: str) -> str:
    if msg["alg"] != "A256GCM-SHA256-v1":
        raise ValueError("unsupported alg")
    h = hashlib.sha256((msg["salt"] + current_secret).encode("utf-8")).hexdigest()
    key = hashlib.sha256(("conduit-credential-v1:" + h).encode("utf-8")).digest()
    aad = f"{device_key}|{msg['id']}".encode("utf-8")
    plain = AESGCM(key).decrypt(base64.b64decode(msg["nonce"]), base64.b64decode(msg["ciphertext"]), aad)
    return plain.decode("utf-8")

def on_credential(client, msg: dict):
    if msg["id"] in replied:                       # same id: only resend the previous acknowledgment
        client.publish(ACK_TOPIC, json.dumps(replied[msg["id"]]), qos=1)
        return
    if now_millis() > msg["expiresAt"]:            # already void, do not process
        return
    reply = {"id": msg["id"], "code": 0, "message": "ok"}
    try:
        new_secret = try_decrypt(msg)              # decrypt with the secret of the current connection first; on failure try the other saved secret
        store.save(pending_secret=new_secret, pending_until=msg["expiresAt"])  # persist first, keep the old secret
    except Exception:
        reply = {"id": msg["id"], "code": 1, "message": "Decryption failed"}
    replied[msg["id"]] = reply
    client.publish(ACK_TOPIC, json.dumps(reply), qos=1)
    if reply["code"] == 0:
        reconnect_with(store.pending_secret)       # if CONNACK is not authorized, fall back to the old secret and retry the new one after 60 seconds
```

### 8.6 Demo

(Names in the demo data are shown in Chinese on the platform; this guide translates them.) The demo device simulator subscribes to `down/credential`, decrypts and acknowledges as described in this section (with a random delay of 200 to 800 milliseconds), reconnects with the new secret, and falls back to the old one on failure. The first device of the PV inverter product by device key always replies `code = 1` "Online rotation is not supported by the device", to demonstrate rejection by the device. The demo tenant Northwest New Energy comes with a completed batch job, "Quarterly inverter secret rotation".

## 9. OTA firmware upgrade

Once devices are installed on site, defects are fixed and features added through remote upgrades. An administrator first uploads a firmware package on the "Firmware" tab of the product details (version number + file, at most 64 MiB; the platform calculates the SHA-256, and a vendor signature can be attached). The administrator then starts an upgrade for one online device (on the "Firmware" tab of the device details or with `POST /api/v1/devices/{deviceKey}/ota-upgrades`, which requires `device.command`), or uses a batch job of type "Upgrade firmware" to upgrade in batches with a canary batch.

The platform sends an **upgrade notification** over MQTT. The device downloads the firmware from the platform over **HTTP** (resumable), verifies it and installs it, reporting progress step by step. After restarting, it connects with the new firmware and reports its version. **The platform considers the upgrade successful when the reported version equals the target version** (reporting only "installation complete" without a version change does not count as success).

1. Platform → device: `down/ota` upgrade notification (id, url, one-time token, size, sha256).
2. Device → platform: HTTP GET url (`Authorization: Bearer token`, optionally with Range).
3. Device → platform: `up/ota` progress `DOWNLOADING` / `VERIFYING` / `INSTALLING`.
4. Device: verify SHA-256 (and the signature) → install → restart.
5. Device → platform: after reconnecting, `up/ota` inform (new version).
6. Platform: version = target version → success.

### 9.1 Reporting the current version (inform)

**After every connection** (including after an upgrade restart), the device publishes once to `conduit/{productKey}/{deviceKey}/up/ota` with QoS 1:

```json
{"method":"inform","version":"1.0.0"}
```

- The rules for `version` are the same as for firmware packages: it starts with a letter or digit, contains only letters, digits and `. _ + -`, and has at most 32 characters.
- The platform stores the version and shows it in the "Firmware version" column of the device list and in the device details; a repeated report with an unchanged version is not written to the database. The platform **does not compare which version is higher**: downgrades are allowed, but an upgrade is not started for a device that has already reported the target version (409 `ALREADY_AT_VERSION` for a single device; skipped in a batch).
- There is no platform acknowledgment. A device that has never reported a version can also be upgraded; the platform just cannot tell whether it is "already this version".

### 9.2 Upgrade notification and download

After every (re)connection, the device subscribes to `conduit/{productKey}/{deviceKey}/down/ota` with QoS 1. The notification carries an MQTT message expiry interval of 60 seconds:

```json
{"id":"u-01JEXAMPLE0000000000000000","version":"1.1.0","url":"http://<platform-web-entry>/api/v1/ota/download/u-01JEXAMPLE0000000000000000","token":"<one-time token>","size":262144,"sha256":"<lowercase hexadecimal>","sign":null,"signAlg":null,"ts":1764800000000,"expiresAt":1764803600000}
```

| Field | Meaning |
|---|---|
| `id` | Upgrade ID (`u-` + ULID); the device deduplicates by it and returns it unchanged in progress reports |
| `version` | Target version |
| `url` | Download URL, built from the download entry point configured by the platform admin; the device must be able to reach it |
| `token` | One-time download token (Base64URL); put it only in the request header and **never write it to logs or URLs** |
| `size` | File size in bytes |
| `sha256` | SHA-256 of the file (lowercase hexadecimal) |
| `sign` / `signAlg` | Vendor signature and algorithm, forwarded as is; null if there is none. The platform does not verify the signature; the device verifies it with its own vendor public key |
| `ts` | Time at which the platform sent the notification (milliseconds) |
| `expiresAt` | Deadline of this upgrade (milliseconds); after it, downloads return 404 and the platform records the result as unknown |

Download: `GET url` with the request header `Authorization: Bearer <token>`.

- Without `Range`, 200 and the full file are returned. A single range `Range: bytes=a-b` / `bytes=a-` is supported and returns 206 with `Content-Range`, for resuming downloads. Multiple ranges are treated as unsupported and return 200 with the full file; an unsatisfiable range returns 416.
- `Content-Type: application/octet-stream`; `ETag` is `"<sha256>"`.
- If the token is invalid, the upgrade has ended (succeeded, failed, cancelled, superseded or result unknown), `expiresAt` has passed, the device is disabled / retired, or its tenant is disabled, the response is always 404, without distinguishing the reason. When an upgrade is cancelled, the token becomes invalid immediately.
- If the server fails during a download, the connection is simply dropped (a truncated file is never returned as "successful"); the device resumes the download or reports a failure.

Example of resuming a download (the network dropped after `n` bytes were downloaded; after recovery, continue from byte `n`):

```bash
curl -H "Authorization: Bearer $TOKEN" -H "Range: bytes=${n}-" -o part2.bin "$URL"   # 206, Content-Range: bytes n-(size-1)/size
cat part1.bin part2.bin > firmware.bin && sha256sum firmware.bin                      # compare with the sha256 in the notification
```

### 9.3 Progress reporting (progress)

Publish to `up/ota` with QoS 1:

```json
{"method":"progress","id":"u-01JEXAMPLE0000000000000000","step":"DOWNLOADING","percent":50}
{"method":"progress","id":"u-01JEXAMPLE0000000000000000","step":"FAILED","code":3,"message":"Not enough storage space"}
```

| Field | Rules |
|---|---|
| `id` | Required, 1 to 64 characters; return the `id` of the notification unchanged |
| `step` | Required: `DOWNLOADING`, `VERIFYING`, `INSTALLING` or `FAILED` |
| `percent` | Optional integer from 0 to 100; the percentage shown on the platform never goes backwards |
| `code` | Required and non-zero for `FAILED`; values are defined by the device (for reference: 1 for download failure, 2 for verification failure, 3 for not enough storage space) |
| `message` | Optional, at most 256 characters, shown in the upgrade history on the platform |

- Strings must not contain NUL. An invalid message (not a JSON object, unknown `method`, missing field, `code` of 0 with `FAILED`, or too long) goes to the dead letters as `INVALID_OTA`; if no upgrade is found by tenant, device and `id`, it goes to `UNKNOWN_UPGRADE`. There is no platform acknowledgment.
- The platform processes only upgrades in progress: late progress reports for an upgrade that has ended change nothing.
- If the download fails or the SHA-256 or signature verification does not pass, report `FAILED` and **do not install**. Rollback on the device side (such as A/B partitions) is implemented by the device itself: after a failure, it sends `inform` with the old version as usual.

### 9.4 Device requirements

1. **After every connection, subscribe to `down/ota` and send one `inform`**. After the upgrade restart, connect with the new firmware and send `inform` with the new version; the platform uses this to determine success.
2. Deduplicate by `id`: if the same `id` is received again, do not download or install again.
3. If the received `version` equals the current version, do not install; just send one `inform` (the platform records the upgrade as successful).
4. Do not process notifications past their `expiresAt`.
5. Download to temporary storage first and verify the SHA-256 (and the signature, if there is one); install only if everything passes. If the network drops midway, resume with `Range`.
6. **`DOWNLOADING` must be reported before the download starts**: if there is neither progress nor an `inform` within 2 minutes after the notification, the platform records the result as unknown (reason "Device did not respond"; counted as failed in a batch job) and the token immediately becomes invalid: resumed downloads return 404 and later progress is ignored. Only a device that had already downloaded the complete file before that point is still recorded as successful (a late result) when it sends `inform` with the new version after installing.
7. Never write the token or the complete request headers of the download URL to logs.

### 9.5 Status on the platform

The "Firmware" tab of the device details shows the current version, the upgrade in progress (Waiting for device / Downloading / Verifying / Installing, with the percentage and remaining validity) and the upgrade history:

| Status | Meaning |
|---|---|
| Notified | The notification has been sent; waiting for the device to respond |
| Upgrading | Progress has been received (Downloading / Verifying / Installing) |
| Succeeded | The version reported by the device equals the target version |
| Failed | The device reported `FAILED`; the history shows the device reply `code message` |
| Result unknown | No response within 2 minutes, or no result within the validity period (60 minutes by default for a single device; 5 to 1440 can be selected). Reporting the target version later changes the status to Succeeded (only for the latest upgrade of the device) |
| Cancelled | Cancelled manually, superseded by a newer upgrade, the device was retired / disabled, or the notification could not be sent |

Each device can have at most one upgrade in progress; starting a new one supersedes the old one (whose token becomes invalid immediately). **Cancelling does not undo an installation already started on the device**: if the device has finished downloading, it may still install the firmware and report the new version. An upgrade whose result is unknown is changed to Succeeded by a later report of the target version only if it is still the latest upgrade of the device. The platform stores only the hash of the token and does not resend the notification automatically: if sending fails, 503 `OTA_DISPATCH_FAILED` is returned and the upgrade is void; simply start a new one. If the platform has no download address configured, both single-device upgrades and batch upgrades return 503 `OTA_NOT_CONFIGURED`.

### 9.6 Example (Python, paho-mqtt 2.x + requests)

```python
import hashlib, json, requests

def on_connect(client, userdata, flags, reason_code, properties):
    if reason_code.is_failure:
        return
    client.subscribe(f"conduit/{PK}/{DK}/down/ota", qos=1)
    client.publish(OTA_UP, json.dumps({"method": "inform", "version": store.version}), qos=1)

def progress(uid, step, percent=None, code=0, message=None):
    body = {"method": "progress", "id": uid, "step": step}
    if percent is not None: body["percent"] = percent
    if step == "FAILED": body.update(code=code, message=message)
    client.publish(OTA_UP, json.dumps(body), qos=1)

def on_ota(msg: dict):                              # run in a separate thread so the MQTT callback is not blocked
    if msg["id"] in handled or now_millis() > msg["expiresAt"]:
        return
    handled.add(msg["id"])
    if msg["version"] == store.version:
        client.publish(OTA_UP, json.dumps({"method": "inform", "version": store.version}), qos=1)
        return
    data = bytearray()
    while len(data) < msg["size"]:                  # after a network drop, resume from the downloaded position with Range
        headers = {"Authorization": f"Bearer {msg['token']}"}
        if data: headers["Range"] = f"bytes={len(data)}-"
        try:
            r = requests.get(msg["url"], headers=headers, timeout=30)
        except requests.RequestException:
            continue                                # a real device should back off and limit the number of retries
        if r.status_code not in (200, 206):
            return progress(msg["id"], "FAILED", code=1, message="Firmware download failed")
        data = bytearray(r.content) if r.status_code == 200 else data + r.content
        progress(msg["id"], "DOWNLOADING", percent=min(100, len(data) * 100 // msg["size"]))
    progress(msg["id"], "VERIFYING")
    if hashlib.sha256(data).hexdigest() != msg["sha256"]:
        return progress(msg["id"], "FAILED", code=2, message="Firmware verification failed")
    progress(msg["id"], "INSTALLING")
    install_and_reboot(data, msg["version"])        # after the restart, on_connect sends inform with the new version
```

### 9.7 Demo

(Names in the demo data are shown in Chinese on the platform; this guide translates them.) In the demo environment, the smart water meter and the PV inverter each have two firmware packages, `1.0.0` and `1.1.0` (about 256 KiB of demo content), and Northwest New Energy comes with a completed batch job, "Inverter firmware upgrade 1.1.0" (5 devices: 4 succeeded, 1 reported a failure). The demo device simulator sends `inform` after every connection (initially `1.0.0`). When it receives a notification, it really downloads and verifies the firmware, reports Downloading → Verifying → Installing in turn, disconnects after 2 seconds, and reconnects with the new version 3 seconds later. The second device of the PV inverter by device key reports `code = 3` "Not enough storage space" during installation.

## 10. Gateways and sub-devices

When on-site devices cannot connect to MQTT themselves (for example, because they are attached to a gateway over Modbus or RS-485), one **gateway** connects to the platform for all of them, reporting in batches and receiving commands and shadows on behalf of its **sub-devices**. On the platform, a sub-device that connects through a gateway is exactly the same as a directly connected device: the same device details, history charts, latest values, online status, rules, commands and shadow.

**Gateway or direct connection**: use a direct connection (sections 3 and 4) if the device can run an MQTT client, store a secret and implement reliable reporting by itself. Attach devices that cannot (Modbus meters, serial devices, battery-powered wireless nodes) to a gateway. A device can switch between the two, and its data and history remain continuous (see 10.7).

### 10.1 Provisioning and binding

1. Create a **gateway product**: set the "Node type" of the product to "Gateway" (`"nodeType":"GATEWAY"` in the API, `DIRECT` by default; it cannot be changed once the product has devices). A gateway device has a secret and connects as described in section 3 as usual; the gateway's own properties (such as signal strength) are sent to `up/property` in the same way as for a direct connection.
2. Create the sub-devices as usual under any **direct** product (a meter product does not need separate variants for direct devices and sub-devices); data is parsed with the thing model and codec of the sub-device's product.
3. An administrator **binds** the sub-devices to the gateway: use "Bind sub-devices" on the "Sub-devices" tab of the gateway details, or call the API. A bulk import CSV can fill in the optional `gatewayKey` column.

```bash
curl -s -X POST "$API/api/v1/devices/<gateway deviceKey>/sub-devices" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"deviceKeys":["meter-001","meter-002"]}'
# Unbind: POST /api/v1/devices/<gateway deviceKey>/sub-devices/unbind with the same request body
```

- Bindings are managed by the platform. **A gateway cannot register or claim sub-devices itself**; it can speak only for the sub-devices bound to it. Binding requires `device.manage`; when fine-grained authorization is enabled, both the gateway and the sub-devices must be within the caller's data scope.
- Each gateway can have at most 200 sub-devices (400 `TOO_MANY_SUB_DEVICES` if exceeded). A sub-device can have at most one gateway (409 `ALREADY_BOUND` if it is already bound to another gateway; unbind it first). A gateway cannot be a sub-device (multi-level gateways are not supported).
- A sub-device **does not need a secret** to connect through a gateway: the platform trusts the gateway and authorizes by binding. The sub-device's own secret is kept as usual, for direct connections.
- Bindings take effect immediately. After unbinding, the old gateway immediately loses the right to act for the sub-device (the platform re-checks the current binding for every message), and the platform writes an "offline via the old gateway" event for that sub-device.
- When a gateway is disabled or retired, its bindings are kept but it loses the right to act for its sub-devices: the sub-devices online through it go offline, and the platform no longer sends commands or shadows through it. The sub-devices can instead connect directly with their own secrets.

### 10.2 Topic overview

All topics are under the productKey / deviceKey of the **gateway itself**. The MQTT permissions of a gateway are the same as those of a directly connected device (it can publish only to its own `up/#` and subscribe only to its own `down/#`).

| Direction | topic | Purpose |
|---|---|---|
| Uplink | `conduit/{gwPk}/{gwDk}/up/sub/login` | Sub-devices go online |
| Uplink | `conduit/{gwPk}/{gwDk}/up/sub/logout` | Sub-devices go offline |
| Uplink | `conduit/{gwPk}/{gwDk}/up/sub/property` | Batch property reporting |
| Uplink | `conduit/{gwPk}/{gwDk}/up/sub/reply` | Sub-device command replies |
| Uplink | `conduit/{gwPk}/{gwDk}/up/sub/shadow` | Sub-device shadow acknowledgment / rejection / get |
| Downlink | `conduit/{gwPk}/{gwDk}/down/sub/service` | Sub-device commands |
| Downlink | `conduit/{gwPk}/{gwDk}/down/sub/shadow` | Sub-device shadow documents |
| Downlink | `conduit/{gwPk}/{gwDk}/down/sub/ack` | Acknowledgment for reliable batch reporting |

All uplink messages use QoS 1. After connecting, the gateway subscribes to `conduit/{gwPk}/{gwDk}/down/#` (QoS 1).

**Message limits** (all `up/sub/*`): the `devices` array has 1 to 200 entries, and the whole message is at most 256 KiB. If the limits are exceeded, the message is not a JSON object, `devices` is missing or empty, an entry has the wrong shape, or an entry lacks `deviceKey` or has an invalid key, the **whole message** goes to the dead letters as `INVALID_GATEWAY_BATCH`; the platform still sends the PUBACK (so that the gateway does not resend a bad message forever), and none of the entries is processed. Invalid content in an entry (properties, `ts`) does not affect the other entries in the batch; each entry is handled individually under the rules for direct connections (see the dead letter table in section 13).

### 10.3 Sub-devices going online and offline (login / logout)

```json
{ "devices": ["meter-001", "meter-002", "meter-003"] }
```

- Publishing to `up/sub/login` means that these sub-devices go online through this gateway; publishing to `up/sub/logout` means that they go offline. The message is split in order into one online / offline event per device, using the time at which the platform received it.
- **After every (re)connection, the gateway must send one `login` for the sub-devices that are currently online**: the platform does not remember the online status that sub-devices had before the gateway reconnected. After the gateway reconnects, sub-devices stay offline until a `login` arrives (or until the next batch of data brings them back, under the same "revived by data" rule as for direct connections).
- **`login` first, then report data**: before the gateway starts reporting properties for a sub-device, it must send a `login` for it. Data cannot replace `login`: if the sub-device is currently online with the source "Direct" (for example, it has just moved from a direct connection to the gateway and the platform has not yet received its direct disconnect), data through the gateway only refreshes the last report time and does not change the source. If the gateway then goes offline, the cascaded offline event that the platform writes for the sub-device is ignored because the source differs; the sub-device keeps being shown as online with the source "Direct", and offline alarm rules do not start timing either. Only `login` changes the source to this gateway.
- `logout` means "this sub-device is no longer online through this gateway" (on-site communication was interrupted, the device was removed, and so on). It withdraws only the online status **through this gateway**: if the sub-device has since gone online directly, the gateway's `logout` does not affect it.
- **Gateway offline = all of its sub-devices offline**: when the platform handles the gateway's disconnect event, it writes an offline event through that gateway for each sub-device bound to it. The gateway does not need to (and has no time to) send `logout` first. Only sub-devices online through that gateway are affected.
- If a sub-device is not bound to this gateway, `login` goes to the dead letters as `SUB_DEVICE_NOT_BOUND`. The binding is not checked for `logout` (it can withdraw only the online status through this gateway, so there is no risk of exceeding its rights).
- **Do not send login / logout repeatedly for the same sub-device within about 1 second**: the time of login and logout is the time at which the platform receives them. When the platform has several access instances, two messages sent very close together may be received by different instances, so their order is not guaranteed and the final status may be the opposite of the order in which the gateway sent them. If a sub-device's status is flapping, the gateway should debounce it locally first and then report the stable result.

### 10.4 Batch property reporting and reliable reporting

Publish to `up/sub/property`:

```json
{
  "id": "gw01-000123",
  "devices": [
    { "deviceKey": "meter-001", "ts": 1760400000000, "params": { "Ua": 220.1, "Ia": 5.2 } },
    { "deviceKey": "meter-002", "ts": 1760400000000, "params": { "Ua": 219.8, "Ia": 4.9 } },
    { "deviceKey": "meter-001", "ts": 1760400060000, "params": { "Ua": 220.3, "Ia": 5.1 } }
  ]
}
```

- Each entry without its `deviceKey` is exactly a direct `up/property` message (section 4). The rules for `ts` / `params` are identical, and the entry is parsed with the codec of the **sub-device's product**: `standard-json` uses `params`, while for `flat-json` products the properties are placed flat in the entry (`{"deviceKey":"meter-009","ts":…,"Ua":220.1}`). The same sub-device can appear several times in a batch (with different `ts`). Entries do not need their own `id`.
- **Reliable reporting**: enabled by including a top-level `id` (a string of 1 to 128 characters, unique within the gateway). After durably writing **all** N entries of the batch, the platform sends one QoS 0 acknowledgment to the gateway on `down/sub/ack`:

```json
{ "id": "gw01-000123", "ts": 1760400000123 }
```

- The meaning is the same as for the platform acknowledgment of a direct connection (section 4.2): "durably received by the platform", not "stored in the database". Sub-device entries are not acknowledged individually. The gateway keeps unacknowledged copies by batch; if no acknowledgment arrives before the timeout, it resends the whole batch with **exactly the same** `id`, entries, `ts` and property values. The platform overwrites idempotently by "sub-device + `ts`", so a resend never produces extra data. Every entry must therefore carry a `ts` that stays unchanged on resend.
- A batch without an `id` has only the hop-by-hop QoS 1 guarantee and may be lost if the MQTT access layer restarts or a queue overflows (as with a direct connection). The gateway's queue of unacknowledged messages should be persisted and have a limit; for reconnecting and the backfill rate after a network outage, see section 4.3.
- Entries for sub-devices that are not bound to this gateway (including those unbound or bound to another gateway, and when the gateway is disabled / retired) go to the dead letters as `SUB_DEVICE_NOT_BOUND`; if the sub-device itself is disabled or retired, they go to `DEVICE_DISABLED`. These entries affect neither the other entries in the batch nor `down/sub/ack` (the acknowledgment only means that the platform has accepted the whole batch).

### 10.5 Commands and replies

When a sub-device is online through a gateway, the platform sends commands to the gateway's `down/sub/service`. The message is the direct `down/service` message (section 6.1) plus `deviceKey`:

```json
{ "deviceKey": "meter-001", "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "service": "selfTest", "params": {}, "ts": 1764000000000, "expiresAt": 1764000010000 }
```

The gateway is responsible for converting it to the on-site protocol (such as writing a Modbus register). After execution it publishes the reply to `up/sub/reply`; the message is the direct `up/reply` entry (section 6.2) plus `deviceKey`, placed in the `devices` array (replies for several devices can be sent at once):

```json
{ "devices": [ { "deviceKey": "meter-001", "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "code": 0, "message": "ok" } ] }
```

Deduplication by `id`, not executing expired commands (`code = -1`) and the rules for reply fields are exactly the same as for a direct connection. The platform chooses the route by how the sub-device is currently connected: if it is online through a gateway, the command goes to the gateway's `down/sub/service`; if it is online directly, it goes to the sub-device's own `down/service`. The route is fixed when the command is sent; if the sub-device switches its connection while the command is in transit, the result is handled as "device disconnected after sending" (Not sent or Result unknown). If the gateway is not subscribed to `down/sub/service`, the command is recorded as Not sent (`NO_SUBSCRIBER`).

### 10.6 Device shadow

The shadow document of a sub-device is sent to the gateway's `down/sub/shadow`. The message is the direct `down/shadow` message (section 7.1) plus `deviceKey`:

```json
{ "deviceKey": "meter-001", "version": 7, "desired": { "relay": 1 }, "ts": 1764800000000 }
```

Acknowledgments, rejections and `get` are published to `up/sub/shadow`. The message is the direct `up/shadow` entry (section 7.2) plus `deviceKey`:

```json
{ "devices": [
  { "deviceKey": "meter-001", "method": "ack", "version": 7, "code": 0, "message": "ok" },
  { "deviceKey": "meter-002", "method": "get" }
] }
```

The version rules, atomic application of the whole document, persisting the processed version and the other requirements apply to each sub-device separately (section 7). The response to a `get` sent through a gateway is received by that gateway, regardless of the sub-device's current online source. When a sub-device goes online through a gateway (`login`), the platform also sends any shadow that has not been acknowledged. After each `login` of sub-devices, the gateway should preferably send one `get` for each of them.

### 10.7 Switching between direct and gateway connections

- After being bound to a gateway, a device can still connect directly with its own secret. Data from both sources is accepted and goes to the same device and the same history chart.
- A switch takes effect at **the next `login` or direct connection**: the online status records "which path the device is online through" (directly or through a particular gateway), and an online event changes it to its own source.
- An offline event withdraws only the online status of the same source: a direct disconnect does not take a device that is online through a gateway offline, and a gateway going offline or a `logout` does not take a directly connected device offline.
- After unbinding or binding to another gateway, the old gateway immediately loses the right to act for the sub-device, and the platform writes an offline event through the old gateway for it. A device moved to a new gateway goes online once the new gateway sends `login`.

### 10.8 Unsupported features

- While a sub-device is online through a gateway, **online secret rotation and OTA upgrades are not supported**: starting one for a single device returns 409 `SUB_DEVICE_VIA_GATEWAY`, and batch jobs record such devices as skipped (for the same reason). Both are available as usual while the sub-device is online directly.
- Automatic registration of sub-devices by a gateway, multi-level gateways, reporting sub-device events (`up/event`) through a gateway, and Sparkplug B are not supported.

### 10.9 Example (paho-mqtt 2.x)

```python
import json, time
import paho.mqtt.client as mqtt

HOST, PORT = "<platform-address>", 1883
GW_PK, GW_DK, SECRET = "<gateway productKey>", "<gateway deviceKey>", "<gateway deviceSecret>"
CHILDREN = ["meter-001", "meter-002"]     # sub-devices already bound to this gateway on the platform
PREFIX = f"conduit/{GW_PK}/{GW_DK}/"
pending = load_pending_from_local_storage()   # batch id -> whole batch message

def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:
        client.subscribe(PREFIX + "down/#", qos=1)
        # login online sub-devices after every (re)connection; the platform does not remember the status before reconnecting
        client.publish(PREFIX + "up/sub/login", json.dumps({"devices": online_children()}), qos=1)

def on_message(client, userdata, message):
    body = json.loads(message.payload)
    if message.topic.endswith("/down/sub/ack"):
        if pending.pop(body["id"], None) is not None:
            persist_pending(pending)
    elif message.topic.endswith("/down/sub/service"):
        reply = execute_via_modbus(body["deviceKey"], body)   # deduplicate by id, reply -1 if expired, same as section 6.4
        client.publish(PREFIX + "up/sub/reply",
                       json.dumps({"devices": [dict(reply, deviceKey=body["deviceKey"])]}), qos=1)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=GW_DK)
client.username_pw_set(GW_DK, SECRET)
client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_start()

while True:
    batch_id = next_monotonic_id()
    now = int(time.time() * 1000)
    entries = [{"deviceKey": dk, "ts": now, "params": read_meter(dk)} for dk in online_children()]
    payload = {"id": batch_id, "devices": entries}           # 1 to 200 entries, at most 256 KiB
    pending[batch_id] = payload
    persist_pending(pending)                                 # persist first, then send
    client.publish(PREFIX + "up/sub/property", json.dumps(payload), qos=1)
    resend_expired_pending_unchanged()                       # resend batches unchanged if not acknowledged before the timeout
    time.sleep(60)
```

### 10.10 Demo

The demo tenant East China Power has the gateway product "Distribution room gateway" and 2 gateways, each with several three-phase meters bound to it. The demo device simulator runs the gateways using the protocol in this section, and one of them goes offline for 2 minutes in every 10: during that time all of its meters are offline, and they come back online after the gateway reconnects and sends `login`. View the bindings and online status on the "Sub-devices" tab of the gateway details, view the "Via gateway" label and the continuous charts in the meter details, and send `selfTest` to a meter connected through a gateway to see the gateway reply.

### 10.11 Reading Modbus devices with the platform's collector

When meters or PLCs only speak Modbus, you do not have to write your own gateway: run the collector provided by the platform on site. It connects to the platform as a gateway, reads the devices at regular intervals and reports the data.

1. Create a gateway product and a gateway device, and bind the devices to be collected as its sub-devices (10.1).
2. In the "Point table" of the product the devices belong to, enter the register area, address (starting at 0; holding register 0 is 40001 in most manuals), data type, byte order and scale of each property, or import them from a CSV file.
3. On the "Collection" tab of the gateway details, enter the IP, port, unit ID and reading interval of each device.
4. Run the collector on site as described under "Installation" on the same page. Once "Collector online" appears, click "Test read" and compare the raw bytes with the converted values.

- Changes to the point table or addresses take effect within about 1 minute, without a site visit.
- Modbus TCP and RTU passed through a serial device server are supported. The collector only reads; it does not write registers.
- While the platform is unreachable, the data is stored on site, up to 7 days or 1 GB, and sent afterwards.
- A device counts as offline only after 3 failed reads in a row. A property that cannot be read has no data; it is never reported as 0.
- Run only one collector per gateway, with at most 200 devices.

### 10.12 Reading OPC UA servers with the platform's collector

When a PLC, SCADA system or gateway software has an OPC UA server, the same collector reads it. There is no need to look up register addresses: you can browse the variables and pick them. Modbus and OPC UA devices can be mixed under one gateway.

1. Enable the OPC UA server on the PLC or SCADA system (some models need an extra license), and create a separate **read-only account** for the collector, or allow anonymous access.
2. On the "Collection" tab of the gateway details, choose "Add connection", enter `opc.tcp://address:4840` and click "Test connection". The first time, the server certificate is shown; check it and click "Trust this certificate".
3. If the page says that the server does not trust the certificate of the collector yet, trust it on the PLC (the certificate file is `opcua/collector.der` in the data directory of the collector), test again, and save once it succeeds.
4. For password login, enter only the account name (such as `plc1`) on the page. The password goes into `collector.properties` of the collector; restart the collector after changing it:

   ```properties
   COLLECTOR_OPCUA_PLC1_USERNAME=reader
   COLLECTOR_OPCUA_PLC1_PASSWORD=<password>
   ```

5. In the "Point table" of the product, choose "OPC UA" and then "Browse", select variables and map them to properties. Replace the device name in the nodes (such as `Pump01`) with `{id}`, so that devices of the same model share the table.
6. On the "Collection" tab, choose the connection of each device, enter its device identifier (what replaces `{id}`) and the reading interval, run a "Test read", and save.

- Values are read at a fixed interval, so brief changes between two reads are not seen. The data time is the moment of reading; the time a variable last changed is shown only in the test read.
- Values that the server marks as "bad" or "uncertain" count as no data. They are not reported as 0 and the old value is not reused; the page shows the reason.
- Numbers, switches and text are supported. For arrays and structures, select the individual members. The collector only reads; it does not write values or call methods.
- The default is "Sign and encrypt". Password login is not possible without encryption.
- If the server certificate changes, reading stops until you confirm that it is the same device and trust it again.
- A product uses only one collection method; a gateway can have at most 20 connections.
- For older systems that only have OPC DA (Classic), convert to OPC UA with gateway software first.

## 11. Integration examples

**Command line (mosquitto_pub)**

```bash
mosquitto_pub -h <platform-address> -p 1883 -q 1 \
  -i <deviceKey> -u <deviceKey> -P <deviceSecret> \
  -t conduit/<productKey>/<deviceKey>/up/property \
  -m "{\"ts\":$(date +%s%3N),\"params\":{\"Ua\":220.1,\"Ia\":5.2}}"
```

**Python (paho-mqtt 2.x)**

```python
import json, time
import paho.mqtt.client as mqtt

HOST, PORT = "<platform-address>", 1883
PRODUCT_KEY, DEVICE_KEY, SECRET = "<productKey>", "<deviceKey>", "<deviceSecret>"
TOPIC = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/up/property"

pending = load_pending_from_local_storage()

def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:       # subscribe after every (re)connection: without a kept session, reconnecting loses subscriptions
        client.subscribe(f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/down/ack", qos=0)

def on_message(client, userdata, message):
    ack_id = json.loads(message.payload)["id"]
    if ack_id in pending:
        del pending[ack_id]
        persist_pending(pending)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=DEVICE_KEY)
client.username_pw_set(DEVICE_KEY, SECRET)
client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_start()

while True:
    message_id = next_monotonic_id()
    payload = {"id": message_id, "ts": int(time.time() * 1000),
               "params": {"Ua": 220.1, "Ia": 5.2}}
    pending[message_id] = payload
    persist_pending(pending)         # persist first, then send
    client.publish(TOPIC, json.dumps(payload), qos=1)
    resend_expired_pending_unchanged()
    time.sleep(10)
```

## 12. Checking the results

- **Web**: the "Devices" page shows the device as "Online" and its "Last report" time keeps updating. In the device details, the latest values table refreshes every 5 seconds.
- **API**: `GET /api/v1/devices/{deviceKey}/latest` returns `{deviceKey, values}`, where each item of `values` is one property: `identifier` (property identifier), `name` (name in the thing model), `value`, `ts` (sampling time), `unit`, `decimals` and `enumLabel` (name corresponding to the enum value). If the property is not defined in the thing model, `name`, `unit`, `decimals` and `enumLabel` are null. Note that the property identifier is in the `identifier` field (early versions put it in the `name` field).

## 13. FAQ

**Connection rejected (CONNACK returns not authorized)**

- The clientId and username differ, or neither is the deviceKey.
- The secret is wrong or has been reset.
- The device has been disabled or retired on the platform (retirement is irreversible; authentication reason `device_retired`).
- The connection with the new secret is rejected after an online rotation: the rotation has been cancelled, superseded or has expired, and the device should fall back to the old secret (section 8.3).
- The authentication configuration on the platform side is faulty: ask the platform admin to investigate (check the internal authentication configuration between the endpoint and the platform service).

**The device can connect, but no data appears in the UI**

If a message fails validation after reaching the platform, it goes to the dead letter queue and is not retried. After logging in to the platform, the "Dead letters (last hour)" card on "Home" shows the total number of dead letters and the counts grouped by reason; use it with the table below to locate the problem. To see the actual message and time of a particular dead letter, ask the platform operations staff to look it up by device and time range.

| Dead letter reason | Common causes |
|---|---|
| `MALFORMED_JSON` | The payload is not a valid JSON object, or has duplicate keys |
| `INVALID_PARAMS` | `params` is empty (for flat JSON, there are no properties), a value type is not supported, a property name is invalid, or a number overflows (when there is no thing model) |
| `TS_OUT_OF_RANGE` | A timestamp in seconds was used, `ts` is not an integer, or the device clock is too far off |
| `PRODUCT_MISMATCH` | The productKey in the topic does not match the product the device belongs to |
| `UNKNOWN_DEVICE` / `DEVICE_DISABLED` | The device has been deleted, disabled or retired (neither disabling nor retiring drops an existing connection) |
| `TENANT_DISABLED` | The tenant of the device is disabled (for devices connected before it was disabled, later reports go to this dead letter reason and the next connection is rejected) |
| `FIELD_TYPE_CONFLICT` | The same property was reported with different types |
| `FIELD_REJECTED` | A property does not conform to the thing model (when only some are removed, the valid properties of the original message have been stored; see `rejected` in the record) |
| `UNKNOWN_CODEC` | The codec configured for the product does not exist (for example, after a deployment rollback); the whole message was not processed |
| `UNSUPPORTED_TYPE` | The message was sent to `up/event`; events are not supported yet |
| `INVALID_REPLY` | Invalid command reply: not a JSON object, missing `id`, `code` not an integer, too long, or contains the NUL character; see 6.2 |
| `UNKNOWN_COMMAND` | No command belonging to this device was found for the `id` of the command reply |
| `INVALID_CREDENTIAL_ACK` | Invalid `up/credential` acknowledgment: not a JSON object, missing `id`, `code` not an integer, too long, or contains NUL; see 8.2 |
| `UNKNOWN_ROTATION` | No rotation belonging to this device was found for the `id` of the rotation acknowledgment |
| `INVALID_OTA` | Invalid `up/ota` message: not a JSON object, unknown `method`, invalid version number, unknown `step`, `code` of 0 with `FAILED`, too long, or contains NUL; see 9.1 and 9.3 |
| `UNKNOWN_UPGRADE` | No upgrade belonging to this device was found for the `id` of the upgrade progress |
| `INVALID_SHADOW` | Invalid `up/shadow` message: not a JSON object, unknown `method`, missing or wrongly typed `version` / `code`, too long, contains NUL, or the acknowledged `version` is greater than the platform's current version; see 7.2 |
| `INVALID_GATEWAY_BATCH` | A whole gateway `up/sub/*` message is invalid: larger than 256 KiB, not a JSON object, `devices` missing / empty / more than 200 entries, an entry with the wrong shape, or a missing `deviceKey` or invalid key; see 10.2 |
| `SUB_DEVICE_NOT_BOUND` | A gateway reported or sent login for a sub-device that is not bound to it (not bound, bound to another gateway, in another tenant, or the gateway is disabled or retired); see 10.1 |
| `MALFORMED_ENVELOPE` | An internal platform message lacks required fields (an internal platform problem, unrelated to the device payload) |
| `PROCESSING_ERROR` | An internal processing error on the platform, affecting only this message |
| `MAX_DELIVERY_EXCEEDED` | The same message was delivered more than 5 times and still not processed successfully |

**PUBACK received, but no platform acknowledgment**

> Reports without an `id` have only the hop-by-hop QoS 1 guarantee. If the MQTT access layer (broker) restarts or crashes, messages that have received a PUBACK but have not yet been delivered to the platform are lost; if the incoming rate stays above the platform's delivery capacity, messages beyond the broker's queue capacity are dropped (the broker counts them as dropped). Devices that need end-to-end delivery without loss must include an `id`, implement a locally persisted queue of unacknowledged messages, and delete a message only after receiving the platform acknowledgment.

A PUBACK does not prove that the message has durably entered the platform. The device keeps its local copy and resends it unchanged after its own acknowledgment timeout. The same handling applies when an internal platform component is temporarily unavailable; the copy may be deleted only after the platform acknowledgment is received.

## 14. Current limitations

- The uplink supports only property reports (`up/property`), command replies (`up/reply`), shadow acknowledgments / requests (`up/shadow`), rotation acknowledgments (`up/credential`), firmware version / upgrade progress (`up/ota`) and the gateway's `up/sub/*` (section 10). Event reporting is not supported yet.
- Gateways: sub-devices must be bound on the platform (automatic registration is not supported), and multi-level gateways are not supported. Sub-devices online through a gateway do not support online secret rotation or OTA. The online / offline time of a sub-device is the time at which the platform received the event, and after a gateway reconnects, its sub-devices come back online only once the gateway sends `login`. If writing the offline event fails when a gateway is unbound or deleted (the platform's internal storage is temporarily unavailable), the sub-device may stay "online via the old gateway" until its next online / offline event or data.
- Commands are sent only to online devices; they are not queued and cannot be cancelled. For settings that must reach offline devices, use the device shadow (section 7). To send to a group of devices, use "Batch Jobs" (with canary and rate limiting support).
- The device shadow has one version number for the whole device; versions per property and merging of edits by several people are not supported (concurrent changes are rejected with a version conflict). Changes to desired values are only written to the log; there is no change history page.
- Whether encryption is enabled is decided by whoever deploys the platform. Without it, credentials travel in plaintext, which is suitable only for internal networks and demo environments; when it is enabled, use the encrypted port and an `https` address.
- After a device is disabled or retired, or its secret is reset, the platform drops its existing MQTT connection, usually within 1 second. Data still reported around that moment is not stored, and the next connection is rejected.
- Online rotation cannot be used for a leaked secret (section 8); only "Reset secret" can. After a reset or rotation completes, in rare concurrent cases (another request refills the identity cache at the very moment the cache is cleared) the old secret can still be used to connect for up to about 5 minutes; be aware of this window when revoking a leaked secret.
- Bulk import supports only CSV (not Excel), with at most 1000 rows per import on an all-or-nothing basis, and desired values cannot be preset during import. Dynamic registration, claiming of factory identities and X.509 certificate authentication are not supported.
- OTA supports only full-package upgrades (no delta packages) and one upgradable firmware per device (no separate firmware for individual modules). The platform does not verify signatures or manage signing keys. Selecting devices by firmware version, maintenance windows and scheduled upgrades are not supported. A lost notification is not resent automatically (the result is recorded as unknown after 2 minutes, and the upgrade can be started again). A single package is limited to 64 MiB, and scenarios in which very large numbers of devices download large files at the same time are not suitable for now (to be improved in later versions).
- OTA downloads go through the platform's web entry point, and the device must be able to reach the download address configured on the platform. The token only prevents unauthorized downloads and is no substitute for transport encryption; firmware integrity relies on the device verifying the SHA-256 and the signature.
- MQTT (directly or through a gateway) and HTTP and CoAP reporting (4.4 and 4.5, reporting only) are supported; devices that only speak Modbus and OPC UA servers are read by the on-site collector (10.11 and 10.12, read-only). LwM2M and other protocols are planned for later versions.
