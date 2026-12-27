# VTunnel SSH `2.28.7-vpn.7` — Native JCE / Android Conscrypt `ChaCha20Poly1305` Validation

- **Date:** 2026-12-27
- **Device:** Samsung Galaxy S20 FE 5G (`SM-G781B`, Android 15, Conscrypt `AndroidOpenSSL` provider)
- **Implementation:** `com.jcraft.jsch.jce.ChaCha20Poly1305` + `com.jcraft.jsch.jce.Poly1305`
  - Startup self-test validates OpenSSH DJB ChaCha20 block-0 keystream (`0123b9e11afa89a6`) against:
    1. `IvParameterSpec(nonce12)` — matches Android Conscrypt (`AndroidOpenSSL`, counter=0, zero reflection).
    2. `ChaCha20ParameterSpec(nonce12, 0)` — matches OpenJDK 11–25 (`SunJCE`).
    3. Automatic fallback to `com.jcraft.jsch.bc.ChaCha20Poly1305` on Java 8 / Android API 25–27.

## 1. On-Device Verification & 64 MiB Crypto Microbenchmark (`SM-G781B`)

- `ChaCha20Poly1305.isNativeJceAvailable()`: **`true`** (`provider=AndroidOpenSSL`)
- Byte-for-byte cross-compatibility (`jce` <-> `bc` encrypt & decrypt across positive/negative/wrap sequence numbers): **`PASS`**
- 64 MiB (2048 × 32 KiB packets) pure crypto throughput:
  - `com.jcraft.jsch.bc.ChaCha20Poly1305`: **`1230.6 Mbps`**
  - `com.jcraft.jsch.jce.ChaCha20Poly1305`: **`3701.3 Mbps`** (**`3.01×` faster**)

## 2. End-to-End OpenSSH 4-Channel AB/BA Benchmark (`SM-G781B`, 3 repetitions, medians)

| Cipher / Implementation | 4-ch Download | DL CPU (ms/MiB) | 4-ch Upload | UL CPU (ms/MiB) |
| --- | ---: | ---: | ---: | ---: |
| `chacha20-poly1305@openssh.com` (`bc`) | 300.2 Mbps | 24.8 | 282.0 Mbps | 33.8 |
| **`chacha20-poly1305@openssh.com` (`jce` / Conscrypt)** | **318.8 Mbps (+6.2%)** | **20.9 (-15.7%)** | **294.5 Mbps (+4.4%)** | **28.8 (-14.8%)** |
| `aes128-gcm@openssh.com` (reference) | 303.1 Mbps | 18.7 | 307.0 Mbps | 29.4 |

## 3. Decision

Keep `com.jcraft.jsch.jce.ChaCha20Poly1305` as the default `chacha20-poly1305@openssh.com` cipher in `JSch`: it delivers **3.01×** faster raw crypto, **-15% end-to-end CPU** and **+4.4% to +6.2% throughput** over BouncyCastle on Android 15, passes full cross-compatibility, and falls back cleanly to BC on older runtimes.
