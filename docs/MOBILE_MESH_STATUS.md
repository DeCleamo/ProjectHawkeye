# Mobile mesh status

v0.7.1 adds passive developer diagnostics through Nearby Messages → Settings. Copy and export redact identifiers and sensitive content. The debug build and host suite passed. Physical validation of v0.1–v0.7.1 remains pending and belongs to the project owner.

| Source | Responsibility |
| --- | --- |
| `DiagnosticsActivity.java`, `MeshDiagnostics.java` | Runtime snapshots, bounded counters and events, redacted copy and export |
| `MeshService.java`, `SessionLifecycle.java`, `NearbyActivity.java`, `SosPanel.java` | Single service-owned session, settings, fingerprints, private notifications and SOS |
| `BleTransport.java`, `ScanSchedule.java`, `ContactSchedule.java`, `Fragments.java` | Duty cycling, one-link handoff and bounded v2 framing |
| `MeshSession.java`, `MeshStore.java`, `RelayStore.java` | Queue recovery, content migration, hop custody and verified recipient delivery |
| `MeshSecurity.java`, `MeshCrypto.java`, `MeshKeyStorage.java`, `Protocol.java` | Keystore identity, contact trust, sealed wire format and encrypted at-rest content |

## Verification

- `bash scripts/build.sh --offline` passed with the existing Windows JDK 21, SDK 36 and project-local Gradle cache. It ran `:app:testDebugUnitTest :app:assembleDebug`.
- All 72 host tests passed with zero skips or failures. All 66 existing tests remain. Six new cases exercise counters and reset, event retention, monotonic latency and its tracking bound, passive RSSI freshness, and allowlisted report generation.
- APK at `Android app/ProjectHawkeye/app/build/outputs/apk/debug/app-debug.apk`. APK Signature Scheme v2 verified. SHA-256 `E8787353E04EBBEF37DD89DF2F7547698F51AB7DDE0146C5835B51C829EB6259`.
- Physical multi-hop Bluetooth, locked-screen behavior, Android Keystore provider behavior, GPS, range and battery consumption remain unverified. Clean-clone and macOS verification remain pending.

## Rollback baseline

`artifacts/baseline-v0.7/` contains the preserved APK and source archive. Source extraction passed. APK SHA-256 `D9D6330483BF7FE864CB8BF18245CFE47153EF959A6EA59F4856BA2F2E6D8698`. Source SHA-256 `2D31F64E98342CFF9630B836556EBB91198AD1D1793F8131C48CFADFEA87A4F6`. The older baselines remain available. See [safe rollback](TESTING.md#rollback-snapshots).

## Limitations

Protected messaging requires two verified v0.7 endpoints. Older peers may be discovered but cannot exchange payloads. Relays can see routing metadata and can drop traffic. Static key agreement has no forward secrecy. An ACK confirms app receipt only. SOS has no emergency service integration. Android 10–11 background discovery, lock-screen behavior and vendor power management may restrict contacts. The security protocol has no independent audit. See [threat model](ARCHITECTURE.md#keys-and-threat-model).

Diagnostics are process-local and refresh on demand. RSSI and latency require usable observations. The report excludes device IDs and contains no distance or battery-consumption estimates. Clipboard and Android document-picker behavior remain pending on-device validation.

The workspace has no Git metadata. The source review used the extracted v0.7 snapshot. No remote changes were made.

Next is owner-run physical validation of pairing, locked-screen relaying, delayed ACKs and SOS, followed by independent security review. v0.8 requires separate authorization.
