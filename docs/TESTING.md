# Build and verification

Use JDK 21, Android SDK Platform 36 and Build Tools 36.0.0 with Bash and the checked-in Gradle 9.5.0 Wrapper. Android builds need no Python environment. Set `JAVA_HOME` or use JDK 21 on the path. Set `ANDROID_HOME` when the SDK is outside the usual OS location. The wrapper and Maven artifacts may require network access on the first build.

```sh
bash scripts/setup.sh
bash scripts/build.sh
bash scripts/cleanup.sh --dry-run
```

`build.sh` runs `:app:testDebugUnitTest :app:assembleDebug`. With cached dependencies, pass `--offline`. The host suite covers legacy regression, v2 framing, encryption and tampering, fingerprint changes, forged ACKs, secure relay simulation, SOS, replay rejection, service lifecycle and scan pacing. Robolectric exercises on-disk queue recovery and database migration. Host tests exercise Java providers and lifecycle logic. They do not exercise the phone's Android Keystore, radio or lock-screen scheduling. See [current results](MOBILE_MESH_STATUS.md).

The debug APK is generated at `Android app/ProjectHawkeye/app/build/outputs/apk/debug/app-debug.apk`. The project owner performs physical testing independently. Physical BLE behavior, range and stability remain pending. Filter Bluetooth diagnostic logs by `HawkeyeMesh` when reporting observations.

Owner acceptance covers out-of-band fingerprint comparison, key replacement, chat and SOS through a v0.7 relay, no plaintext downgrade to v0.6, and explicit Start and Stop while minimized or locked. Check queue recovery, Android notification permission and Keystore behavior on the physical phones. Physical contact scheduling, GPS acquisition and end-to-end Bluetooth behavior remain pending.

### Developer diagnostics

Open **Nearby Messages → Settings → Developer diagnostics**. Refresh after each test scenario, then use **Copy report** or **Export report** to capture the redacted snapshot. **Reset counters** clears process-local measurements and recent events for a fresh run while preserving mesh queues and settings. A process restart also resets the counters. The device ID stays on screen. Values marked unavailable lack a current observation, a readable queue or an in-process ACK match. Simulated readings are excluded.

Reports show advertising RSSI in dBm and battery charge state. Delivery latency includes retries and relay waits within the tracked process. The queue snapshot and counter totals can have different scopes.

The scripts keep Gradle dependencies, Android user state and temporary files in `.gradle-home/` and `.tmp/`, with build outputs beneath the Android project. Cleanup targets only designated generated paths and requires confirmation. The shared SDK and JDK, IDE configuration and Codex state can live outside the workspace. Nearby chat and identity live on each phone. Backend databases, signing material, environment files and host SDK/JDK installations must be recovered separately. Preserve `.gradle-home/android-user/debug.keystore` if future APKs need to update existing debug installations.

After the intended branch has been published and verified, recover source with `git clone https://github.com/DeCleamo/ProjectHawkeye.git`, `cd ProjectHawkeye`, and `git switch feature/mobile-mesh`. Then run the setup and build commands above.

## Rollback snapshots

The preserved v0.7 source archive and signed APK are in `artifacts/baseline-v0.7/`. The v0.6 and v0.3 baselines remain. Extract into a new directory to preserve current changes.

```sh
rollback_dir="$(mktemp -d artifacts/rollback-v0.7.XXXXXX)"
tar -xzf artifacts/baseline-v0.7/source.tar.gz -C "$rollback_dir"
```

v0.7.1 preserves the v0.7 database schema. For rollback to v0.6 or earlier, use a separate Android profile or an installation with a compatible pre-upgrade database. The source archives exclude generated output, caches, keys and local device or backend data. Cleanup can remove the `artifacts/` folder after confirmation.
