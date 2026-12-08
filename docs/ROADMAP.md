# Roadmap

| Milestone | Acceptance criterion | Status |
| --- | --- | --- |
| v0.1 Direct offline messaging | Two phones discover each other and exchange chats and ACKs offline | Implemented and build-verified. Physical validation pending |
| v0.2 Communication reliability | Reconnect, retry, suppress duplicates and recover durable chat and outbox state | Implemented. Host persistence and retry tests passed. Physical validation pending |
| v0.3 Common protocol and routing design | Binary packets, hop bounds and simulated relay selection | Implemented. Host protocol and routing tests passed |
| v0.4 Automatic Bluetooth relaying | Forward through an intermediate phone | Implemented and build-verified. Simulated routing passed. Physical validation pending |
| v0.5 Store-and-forward | Deliver through contacts made at different times | Implemented. Host persistence and recovery tests passed. Physical validation pending |
| v0.6 Offline SOS and GPS sharing | Exchange peer-addressed SOS with optional GPS | Implemented. Host SOS and unavailable-GPS tests passed. Physical validation pending |
| v0.7 Background operation, encryption and authentication | Maintain opt-in background delivery and protect verified-contact messages and identity | Implemented and build-verified. Host security and lifecycle tests passed. Hardware and independent security review pending |
| v0.7.1 Diagnostics and stabilization | Inspect runtime state and export redacted measurements for physical testing | Implemented and build-verified. Host diagnostics tests passed. Physical validation pending |
| v0.8 ESP32 integration | Interoperate with an ESP32 communication node | Future |
| v0.9 LoRa infrastructure | Interoperate with LoRa towers and repeaters | Future |
| v1.0 Integrated prototype | Validate communication across the supported endpoints | Future |

AI and blockchain may be evaluated after core communication is reliable.
