# Libre 3 overname in FCLGlucoLink — voorbereiding (24-11-2026)

Aanvulling op `Libre3_bouwplan.md`. Alles komt uit de broncode van JugglucoNG. Niets gebouwd of getest.

## 1. Wat een overname nodig heeft

Per sensor bewaart JugglucoNG (native, via `sensorptr`):

| Gegeven | Bron in JugglucoNG |
|---|---|
| Sensor-ID (serienummer) + starttijd | `getLibre3Sensorptr(sensorid, starttime)` |
| Bluetooth-adres | `getDeviceAddress` / `getLibre3SensorptrPD(..., address)` |
| PIN (4 bytes) | `getpin(sensorptr)` |
| `kAuth` (sleutel uit de ECDH-handshake) | `getLibre3kAuth(sensorptr)` |
| Laatst ontvangen `lifeCount` (voor backfill) | `getlastLifeCountReceived`, `getlastHistoricLifeCountReceived` |

Met deze vijf kan een andere app de sensor "stored-key" verbinden zonder NFC. `Libre3GattCallback` doet dit al zelf
(`isPreAuthorized`). Bij foute sleutel wist JugglucoNG `kAuth` en doet de handshake opnieuw (geen NFC nodig).

## 2. Wat GlucoLink zelf moet kunnen (de echte omvang)

| Onderdeel | Omvang | Open of Abbott | Plan |
|---|---|---|---|
| GATT-stroom (services, notificaties, volgorde) | `Libre3GattCallback.java`, 1233 regels, Java | open (GPL) | herschrijven in Kotlin als `sensor/libre3/Libre3Driver.kt` |
| Beveiligingsstappen `processint` / `processbar` | `libre3/loadlibs.cpp`, 445 regels, laadt Abbott-libs (`libcrl_dp.so`, `libinit.so`) via een nagemaakte JNIEnv | **Abbott** | JNI-laag + libs meenemen (alleen eigen builds, nooit in de openbare repo) |
| Certificaten en app-sleutels | `ECDHCrypto.java` | **Abbott** | alleen in eigen build; niet in documentatie of repo kopiëren |
| Ontsleutelen `intDecrypt` / `initcrypt` | `bcrypt/bcrypt.cpp`, 174 regels, AES-CCM | open | naar Kotlin (javax.crypto kan AES-CCM) of cpp meenemen |
| Pakketten lezen (`saveLibre3fastData`, `saveLibre3MinuteL`, history) | `libre3/bluetooth.cpp`, 531 regels, vast aan JugglucoNG-opslag | open | pakketindeling uit de cpp halen en in Kotlin parsen |
| NFC-activatie (`startTimeIDsum`, `interpret3NFC2`) | `nfc.cpp` 271 regels + `NFC.java` | deels Abbott | later (fase 3b) |

Conclusie: de Java/Kotlin-kant is goed te doen. Het zware deel is de Abbott-beveiligingslaag (JNI). Die moet mee in een eigen
module `:libre3native` met CMake/NDK. Dat is nieuw voor dit project.

## 3. Voorgestelde volgorde

1. **Export uit eigen JugglucoNG-fork** (klein, laag risico): een actie die sensor-ID, starttijd, adres, PIN, `kAuth` en
   lifeCounts als JSON deelt met GlucoLink. Eerste echte test: de lopende sensor (verloopt ±5 dec).
2. **Pakketformaat vastleggen**: `bluetooth.cpp` (fastData, minuutdata, history) omzetten naar een korte beschrijving + Kotlin-parser,
   getest tegen opgenomen pakketten (JugglucoNG-log of HCI-snoop).
3. **`:libre3native`**: `loadlibs.cpp` + libs in eigen module, met een kleine Kotlin-API (`init(kAuth)`, `step(n, in)`).
4. **`Libre3Driver.kt`**: verbinden, stored-key handshake, notificaties, ontsleutelen, 1-minuutwaarden naar het bestaande
   `JUGGLUCO_LIBRE3`-slot (zelfde `Libre3Filter` en CSV als nu). Eén app tegelijk met de sensor: JugglucoNG dan stoppen.
5. **Backfill** (history/clinical) en pas daarna NFC-activatie voor sensor 2.

## 4. Niet doen / risico's

- Sensor niet door twee apps tegelijk laten gebruiken; eerst JugglucoNG-verbinding uitzetten.
- Bij de eerste test **niet** `kAuth` van de lopende sensor wissen of overschrijven zonder kopie (eerst exporteren, dan bewaren).
- Abbott-sleutels en -libs blijven buiten de openbare repo en buiten README/NOTICE-tekst.
- Firmware- of sleutelwijziging door Abbott kan de overname breken.

## 5. Open punten

- AIMI-link (`MTR93600/OpenApsAIMI`, tak `kmp-aimi-migration-study`): niet te lezen (GitHub blokkeert de tool). Als jij de relevante
  bestanden of de README van de FSL3-koppeling plakt, kijk ik hoe zij het oplossen (zelfde Abbott-libs of een andere weg).
- Welke JugglucoNG-versie draait er op de testtelefoon (fork van `D:\_AAPS-AS\JugglucoNG`)?
