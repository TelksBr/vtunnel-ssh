# Validacao de `TCP_NOTSENT_LOWAT` em `mobile-jitter` e Android 15

## Resumo

Experimento controlado AB/BA com `vtunnel-ssh 2.28.7-vpn.6` (`SessionWriter` ativo, `aes128-gcm@openssh.com`) no perfil `mobile-jitter` (`12/3 Mb/s`, `60 +/- 25 ms`, perda `0,3%`, fila de `128` pacotes), com **4 canais de upload saturados + ecos concorrentes de 32 bytes** durante 8 segundos, em 3 sementes (`1600`, `1601`, `1602`) e ordem alternada.

No aparelho **Samsung SM-G781B (Android 15)**, a verificacao direta via `Os.setsockoptInt` confirmou suporte nativo do kernel para ambas as opcoes:
- `TCP_NOTSENT_LOWAT` (`opt=25`, `32768`): `OK`
- `TCP_USER_TIMEOUT` (`opt=18`, `20000`): `OK`

## Medicoes em `mobile-jitter` (medianas em 3 sementes)

| `TCP_NOTSENT_LOWAT` | Vazao upload (Mb/s) | % do baseline | Ecos 32 B concluidos (mediana) | RTT p50 (ms) | RTT p95 (ms) |
|---:|---:|---:|---:|---:|---:|
| `0` (padrao kernel) | `3,996` | `100,0%` | `1,0` | `2745,3` | `2881,1` |
| `16384` (16 KiB) | `3,455` | `86,5%` | `2,0` | `2194,6` | `2548,3` |
| **`32768` (32 KiB)** | **`3,897`** | **`97,5%`** | **`2,0`** | **`2646,6`** | **`2967,9`** |
| `65536` (64 KiB) | `3,995` | `100,0%` | `1,0` | `2979,8` | `3196,9` |

## Decisao

- `16 KiB` reduziu a vazao para `86,5%` (abaixo do criterio minimo de `95%`), descartado.
- `64 KiB` nao trouxe ganho sobre o padrao do kernel.
- **`32 KiB` (`32768`)** manteve **`97,5%`** da vazao (sem a queda de `-32,3%` observada anteriormente com `SO_SNDBUF=32K`) e dobrou a mediana de ecos concluidos sob 4 uploads saturados (`1 -> 2`), sendo mantido como padrao em `AndroidSocketTuning.DEFAULT_NOTSENT_LOWAT_BYTES`.
