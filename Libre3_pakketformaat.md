# Libre 3 — pakketformaat (24-11-2026)

Bron: JugglucoNG (`Libre3GattCallback.java`, `bluetooth.cpp`, `bcrypt.cpp`). Nog niet op een echte sensor getest.
Kotlin: `sensor/libre3/Libre3Crypto.kt` en `Libre3Packets.kt`.

## Versleuteling (open, geen native code nodig)
- AES-128-CCM (RFC 3610), nonce 13 bytes, tag 4 bytes, geen extra data.
- Pakket op de lucht: `ciphertext | tag(4) | volgnummer(2, little endian)`.
- Nonce: `volgnummer(2) | soort(3) | ivEnc(8)`.
- Soorten (3 bytes): 1 `00 00 0F` patch control, 2 `00 00 F0` patch status, 3 `00 0F 00` minuutwaarde, 4 `00 F0 00` historie,
  5 `0F 00 00` fast/clinical data, 6 `F0 00 00` event log, 7 `44 00 00` factory data.
- Sleutel `kEnc` (16 bytes) en `ivEnc` (8 bytes) komen uit de handshake. **Dit is het enige deel dat de Abbott-bibliotheek nodig heeft.**
- Getest: de Python-nabootsing van de code geeft dezelfde uitkomst als de standaard AES-CCM-bibliotheek (8 lengtes, 1–100 bytes).

## Pakketten (little endian)
| Pakket | Kanaal (UUID) | Versleuteld | Platte lengte | Inhoud |
|---|---|---|---|---|
| Minuutwaarde | `0898177a-…` (3 notificaties samen) | 35 | 29 | lifeCount u16, glucose u16, rateOfChange s16 (÷100, −32768 = onbekend), esa u16, projected u16, historicLifeCount u16, historicGlucose u16, trend u8 (lage 3 bits), uncappedNu u16, uncappedHist u16, temperatuur u16, 8 bytes rest |
| Fast data | `08981ab8-…` | 20 | 14 | lifeCount u16, 8 bytes ruw, glucose u16, historisch u16 |
| Historie | `0898195a-…` | wisselt | 2 + 2n | startLifeCount u16, daarna n × mg/dL u16 (elke 5 minuten) |
| Patch status | `08981482-…` | 18 | 12 | lifeCount s16, error s16, event s16, index s8, patchState s8, currentLifeCount s16, stackReason s8, appReason s8 |

Geldige glucose: 39–501 mg/dL.

## Commando's naar de sensor (7 bytes, daarna versleutelen met soort 1... zoals JugglucoNG)
- Historie vanaf: `01 00 01 | from(4)`; klinisch vanaf: `01 01 01 | from(4)`; event log: `04 | n(4) | 00 00`.
- Na een patch status met `currentLifeCount`: historie vanaf `((currentLifeCount − 16) / 5) × 5`, klinisch vanaf de laatst ontvangen lifeCount.

## Nog open
- Welke karakteristiek de versleutelde commando's ontvangt (JugglucoNG `qsendcommand`) en met welke soort ze versleuteld worden: nog uitlezen.
- De handshake (`processint` / `processbar`): vraagt de Abbott-bibliotheek (fase `:libre3native`).
