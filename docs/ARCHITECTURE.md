# Android Nearby Messages

`MainActivity` opens `NearbyActivity` alongside the existing infrastructure messaging entry. An offline identity uses a random installation UUID persisted in Android's no-backup directory. The existing HAWKEYE label seeds the editable local display name. Nearby preferences and SQLite history are excluded from Android backup and transfer.

| Component | Interface and responsibility |
| --- | --- |
| `NearbyActivity`, `SosPanel`, `GpsFixRequest` | Foreground chats, explicit SOS confirmation, optional GPS acquisition and emergency status |
| `MeshService`, `SessionLifecycle`, `MeshSession` | Own the mesh outside the Activity, publish status and private notifications, and schedule queues |
| `BleTransport`, `ContactSchedule`, `ScanSchedule` | Schedule low-power scan windows and sequential GATT contacts |
| `Protocol`, `Packet`, `Fragments` | Validate and encode the logical packet. Frame and reassemble bounded ATT values |
| `MeshStore`, `RelayStore`, `DeliveryPolicy` | Persist private endpoint history, relay custody, attempts, deadlines and duplicate receipts in SQLite |
| `PeerDirectory`, `Routing` | Keep bounded peer metadata and validate and prioritize routes independently of BLE |
| `MeshSecurity`, `MeshCrypto`, `MeshKeyStorage` | Hold device keys and contact trust, seal endpoint traffic and protect stored content |

## BLE and framing

The connectable advertisement contains service UUID `b302ac80-fc7c-407e-9dc4-fb712460e2c0`. A random 64-bit session token in the scan response elects the lower-token phone as central. The central uses writes with response and the peripheral sends confirmed indications. The link becomes available after subscription. A separate GATT characteristic lets upgraded peers identify their contact tokens and negotiate draining both directions before a planned handoff. A bounded observation cache and a turn for inbound connections let either BLE role rotate toward alternatives. With alternatives present, idle rotation can start after 8 seconds and automatic rotation can start after 25 seconds. Reconnects use jittered backoff.

Each fragment contains a big-endian unsigned 16-bit transfer ID, 8-bit zero-based index, 8-bit count and data. The high count bit marks a v2 packet larger than the legacy 262-byte bound. Value capacity is `min(MTU - 3, 512)`. At MTU 23, the 355-byte maximum takes 23 fragments. Each link can stage four transfers and up to 32 fragments per transfer. A partial transfer expires after 15 seconds.

## Packet versions

All integer fields are big-endian. UUIDs use their 16 binary bytes in standard order.

| Offset | Size | Field |
| --- | ---: | --- |
| 0 | 1 | Version 1 or 2, required per type |
| 1 | 1 | v1 HELLO (1), CHAT (2), ACK (3), SOS (4), ROUTE (6), CUSTODY (7). v2 KEY (8), sealed CHAT (9), sealed SOS (10), sealed ACK (11) |
| 2 | 16 | Message UUID |
| 18 | 16 | Sender installation UUID |
| 34 | 16 | Recipient installation UUID |
| 50 | 8 | Expiry in Unix milliseconds |
| 58 | 1 | Remaining relay hops |
| 59 | 1 | Completed relay hops |
| 60 | 2 | Payload length in bytes |
| 62 | 0–293 | Type-specific payload bytes |

HELLO uses zero message and recipient UUIDs, expiry and hops, plus a nonblank display name of at most 24 UTF-8 bytes. Logical CHAT carries 1–200 UTF-8 bytes. CHAT and SOS use random event UUIDs. Logical ACK carries the same UUID and expiry, swaps endpoints and has empty content. These start with four remaining relay hops. Runtime accepts only the sealed forms for message transport. v0.6 peers can still appear in discovery. Upgrading both endpoints and any relays is required for delivery.

SOS plaintext carries marker 0 for an unavailable or unshared fix. Marker 1 carries latitude and longitude scaled by 10⁷, unsigned Unix seconds and whole-meter accuracy. Accuracy 65535 denotes unavailable accuracy. The sealed wire packet is 156 or 170 bytes. The foreground SOS panel waits up to seven seconds after permission is granted and attaches fixes at most two minutes old.

KEY is a 195-byte signed offer bound to the claimed installation UUID. It carries two uncompressed P-256 public points and a raw ECDSA signature. ROUTE is link-local and carries up to eight recently contacted destination UUIDs. CUSTODY is link-local with the original UUID and expiry. It carries the original type and endpoints. It is a relay-storage signal with no endpoint delivery authority.

## Delivery and routing

The endpoint outbox moves from Pending to Sending to Sent, or back to Pending on a transient failure. Matching custody from a relay changes the origin display to Forwarded. Only the intended recipient device's end-to-end ACK marks Delivered. A forwarded message can wait for that ACK through expiry. Restart recovers interrupted attempts and their counters. Defaults are six origin attempts and a 24-hour lifetime. The 128-item origin outbox caps ordinary CHAT at 112.

The relay database excludes ingress, origin and seen duplicates. Each intermediate egress consumes one hop. The scheduler uses direct destinations, reverse paths, route hints and opportunistic contacts. SOS precedes end-to-end ACK and CHAT. Each relay caps live entries at 128, reserves slots for SOS and ACKs, retains up to 2,048 duplicate receipts and tracks eight neighbors and four retries per neighbor. A relay can infer a return path from a sealed ACK header but cannot authenticate it. Secure relay data may remain until expiry.

Only intended endpoints decrypt and persist CHAT or SOS in visible history. The recipient commits data and its replay receipt before sending its sealed ACK. The origin persists its sealed wire packet before an attempt. Retries reuse that envelope. SOS targets a verified peer device and has no emergency service integration.

## Foreground background mode

Opening Nearby Messages binds to one service-owned session. Starting mesh requires an explicit action in the visible app. The Android `connectedDevice` foreground service keeps an ongoing notification with Stop and sends private, content-free chat and SOS alerts where notification permission allows. Bluetooth OFF releases radio resources. Stop closes discovery, advertising and GATT while keeping durable queues. Process termination, force-stop, reboot and vendor battery restrictions can interrupt operation. Legacy discovery on Android 10–11 may be limited when minimized. [Android foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types) · [Background start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [Bluetooth permissions](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)

Balanced mode uses 18-second low-power scan windows with nominal idle pauses from 8 to 60 seconds. Saver uses 14-second windows and 15–120-second pauses. Scan failures back off to 120 seconds plus jitter. The service keeps one low-power advertisement and one GATT contact. It acquires no wake lock and starts no background GPS request. These are scheduler parameters. Physical battery measurements are pending.

## Keys and threat model

Each installation uses separate P-256 signing and ECDH keys. Android Keystore owns the signing and AES storage keys. On Android 12 and later the app tries Keystore ECDH. When unavailable, a Keystore AES-GCM key wraps the software agreement key in app-private no-backup storage. A SHA-256 fingerprint binds the installation UUID and both public keys. Both endpoints compare fingerprints via a trusted independent channel. Signed offers are replayable and prove key control at issuance. Replacements are quarantined until explicit reset and re-verification. A message already sealed to an old key stays bound to that key. Missing Keystore keys fail closed and a fresh app installation needs re-verification. [Android Keystore key generation](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec)

An envelope uses JCA P-256 ECDH, HKDF-SHA-256 with ordered endpoint bundles and a hash of the immutable header, AES-256-GCM with a random 96-bit nonce and 128-bit tag, and a P-256 ECDSA/SHA-256 signature over the protected header and envelope. The immutable header binds version, type, message UUID, endpoints and expiry. Hop fields remain mutable. The wire payload adds 93 bytes. Per-packet key derivation and durable reuse reduce nonce reuse risk. The protocol composition has no independent security audit. [RFC 5869](https://www.rfc-editor.org/rfc/rfc5869.html) · [NIST SP 800-38D](https://csrc.nist.gov/pubs/sp/800/38/d/final)

| Threat | Mitigation and remaining exposure |
| --- | --- |
| Interception and malicious relays | Ciphertext protects content. IDs, names, type, expiry, route hints, size, timing and hops remain visible. Relays can drop or delay traffic. Static agreement has no forward secrecy. |
| Impersonation and key substitution | Out-of-band fingerprint verification pins both keys. KEY offers and hop-level signals do not authenticate a live BLE link. |
| Tampering, replays and forged delivery | Signatures and GCM bind immutable data. Endpoints reject stale packets and persist duplicate receipts. Only a valid sealed ACK from the verified intended peer can credit v0.7 delivery. |
| Local data access | Active endpoint content and trust records use Keystore-backed AES-GCM. Relay content is already sealed. App access, device compromise and previously created copies can still expose information. Routing metadata remains readable in SQLite. |
| Resource exhaustion | Fragments, key records, queue sizes, connections and retries are bounded. A hostile radio or relay can still deny service. |

Existing endpoint records and SOS coordinates migrate in-place to encrypted content columns. Pending v0.6 messages are preserved and can be sealed after verification while unexpired. Historical delivery labels distinguish legacy receipts. Legacy intermediate packets are encrypted into an inactive archive through their original expiry. The migration clears live plaintext columns and uses SQLite secure deletion. Previously copied databases, historical files and device snapshots are outside that migration.

## Developer diagnostics

Nearby Messages → Settings → Developer diagnostics reads the current in-process service and existing Bluetooth observations. It performs no radio operations. Queue gauges query counts only, using a read-only connection when the service has no session. An unavailable reading remains unavailable. Fresh scan RSSI uses Android's dBm reading without a distance estimate. Battery shows Android's reported charge level and status. [Android ScanResult](https://developer.android.com/reference/android/bluetooth/le/ScanResult#getRssi())

`MeshDiagnostics` holds process-local counters, up to 64 timestamped events and up to 128 monotonic message-attempt timestamps. Origin and forwarded transmission counts include successful repeat transmissions. Retry counts track claimed repeat queue attempts. Delivery counts track newly authenticated recipient receipts. The last latency measures the first tracked origin attempt to its authenticated ACK and can span retries or relay waits. Hop count reflects the mutable wire header. These counters provide no range or battery-consumption measurement.

Only the screen shows the local HAWKEYE ID. Copy and Export use the same allowlisted report of fixed labels, numeric readings and generic event categories. Reports omit identifiers, Bluetooth addresses, messages, key material, fingerprints and GPS coordinates. Export writes UTF-8 text to the user-selected Android document. Reset affects diagnostic memory only. [Android document picker](https://developer.android.com/reference/android/content/Intent#ACTION_CREATE_DOCUMENT)
