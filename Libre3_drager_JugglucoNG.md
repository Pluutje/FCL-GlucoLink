# JugglucoNG als onzichtbare drager (RONDE 263)

Dit maakt de JugglucoNG-fork onschadelijk: hij kan nooit meer zelf met een sensor verbinden, en
niemand kan hem per ongeluk openen. Het enige dat overblijft is de beveiligingsstap die
FCLGlucoLink via `Libre3SecurityProvider` aanroept (zie `Libre3_overname_voorbereiding.md`).

## Wat er is veranderd

- **`CarrierMode.java`** (nieuw): één schakelaar, `ENABLED = true`.
- **`SuperGattCallback.connectDevice(...)`**: geeft meteen `false` terug als `CarrierMode.ENABLED`.
  Dit is de ENE plek waar alle sensortypes (Libre 2/3, Dexcom, CareSens Air, SiBionics, AiDex, ...)
  doorheen moeten om een echte Bluetooth-verbinding te maken. Welke trigger er ook aan vooraf gaat
  (boot, alarm, geopend scherm, achtergronddienst) — deze ene plek blokkeert het.
- **`SensorBluetooth.scanStarter(...)`**: zelfde blokkade voor het zoeken naar een apparaat.
- **Manifest:**
  - `MainActivity` heeft geen LAUNCHER/DEFAULT-categorie meer: geen icoon, niet te openen met een tik.
  - De NFC-activity-alias (`.glucodata`) staat uit: geen NFC-sensoractivatie meer vanuit deze app.
  - `NumAlarm` (de boot-ontvanger) staat uit: geen automatisch opstarten bij een herstart van de telefoon.

## Wat dit niet verandert

- Installeren en bijwerken blijft gewoon werken (via de APK of adb), ook zonder icoon.
- De `Libre3SecurityProvider` blijft bereikbaar: Android start het proces vanzelf aan wanneer
  FCLGlucoLink de provider aanroept, ook als de app nooit geopend is of nooit bij een herstart is
  meegestart.
- Niets van de beveiligingsstap zelf is aangeraakt.

## Wat de gebruiker moet weten

- De app verschijnt niet meer in de app-lijst (geen icoon).
- De app doet niets meer uit zichzelf: geen sensorverbinding, geen scan, geen NFC-activatie.
- Verwijderen van deze app betekent ook de beveiligingsstap kwijtraken totdat optie B (eigen
  module in FCLGlucoLink) klaar is — zie hieronder.

## Belangrijk: dit is niet optie B

Dit maakt JugglucoNG veilig als tussenstap, maar de Abbott-beveiligingsbibliotheek
(`liblibre3extension.so`) staat nog steeds in deze fork, niet in FCLGlucoLink. Optie B — die
bibliotheek (legaal, zonder de beveiliging te omzeilen) in FCLGlucoLink zelf laden — is apart
onderzocht en is niet mogelijk zonder de app-identiteitscontrole van de bibliotheek te omzeilen.
Zie het gesprek van 24-11-2026: ik heb geweigerd die controle te patchen, omdat dat neerkomt op het
omzeilen van een technische beveiliging op andermans gesloten software. Deze drager-aanpak is dus
het praktische alternatief, niet een tussenstap naar iets dat alsnog gebouwd wordt.

## Nog te doen

- Testen op de telefoon: installeren, en controleren dat de app geen icoon toont en nergens
  vanzelf aan het scannen slaat (log zoeken op "CarrierMode.ENABLED").
- Zodra dit getest is: v263 (directe Libre 3-verbinding in FCLGlucoLink) opnieuw proberen met deze
  drager-versie van JugglucoNG.
