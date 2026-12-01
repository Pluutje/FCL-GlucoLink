package com.fclglucolink.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface GlucoseReadingDao {

    @Insert
    suspend fun insert(reading: GlucoseReadingEntity)

    /** Laatste 24 uur, oplopend in tijd — precies wat de grafiek nodig heeft. */
    @Query("SELECT * FROM glucose_readings WHERE timestampMs >= :sinceMs ORDER BY timestampMs ASC")
    fun recentReadings(sinceMs: Long): Flow<List<GlucoseReadingEntity>>

    /** RONDE 257 — voor de CSV-uitvoer: eenmalig, oplopend in tijd. `slot == null` = beide slots
     *  (inclusief oude rijen zonder slot); anders alleen die slot. */
    @Query("SELECT * FROM glucose_readings WHERE timestampMs >= :sinceMs AND (:slot IS NULL OR slot = :slot) ORDER BY timestampMs ASC, slot ASC")
    suspend fun readingsForExport(sinceMs: Long, slot: String?): List<GlucoseReadingEntity>

    @Query("SELECT * FROM glucose_readings ORDER BY timestampMs DESC LIMIT 1")
    fun latestReading(): Flow<GlucoseReadingEntity?>

    // 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur) — GEÏNTRODUCEERD
    // als type-gefilterde varianten voor de per-slot-tabs.
    //
    // 28/08/2026 (editor, RONDE 153, VERWIJDERD — CRITIEKE FIX na live-
    // melding dat twee gelijktijdig gekoppelde CareSens Air-sensoren weer
    // door elkaar liepen) — deze `sensorType`-gefilterde queries
    // (`recentReadingsForSensorType`/`latestReadingForSensorType`) waren de
    // eigenlijke OORZAAK van die bug: `sensorType` alleen is GEEN
    // betrouwbare slot-discriminator zodra beide slots hetzelfde sensortype
    // draaien (bv. CareSens Air + CareSens Air) — dan filteren deze queries
    // helemaal niets meer, en komen beide fysieke sensoren se metingen op
    // ELK tabblad terecht. Vervangen door [recentReadingsForSlot]/
    // [latestReadingForSlot] hieronder, die op de nieuwe [GlucoseReadingEntity.
    // slot]-kolom filteren — DIE is per definitie altijd uniek per fysieke
    // koppeling, ongeacht welk sensortype er toevallig in beide slots
    // draait. Zie GlucoseReadingEntity.kt's kdoc bij `slot` voor de
    // volledige analyse.
    @Query("SELECT * FROM glucose_readings WHERE timestampMs >= :sinceMs AND slot = :slot ORDER BY timestampMs ASC")
    fun recentReadingsForSlot(sinceMs: Long, slot: String): Flow<List<GlucoseReadingEntity>>

    @Query("SELECT * FROM glucose_readings WHERE slot = :slot ORDER BY timestampMs DESC LIMIT 1")
    fun latestReadingForSlot(slot: String): Flow<GlucoseReadingEntity?>

    /** RONDE 281 (Task A fase 3, LibreView-batchupload) — eenmalig (geen Flow), strikt NA
     *  [afterMs] zodat een cursor ("tot hier al verstuurd") nooit dezelfde rij twee keer
     *  oplevert, oplopend in tijd (LibreView moet de volgorde zien waarin de sensor ze maakte)
     *  en begrensd op [limit] zodat één upload-poging nooit een onbegrensd grote JSON-batch
     *  probeert te bouwen/versturen — zie Libre3LibreViewUploader.kt's klasse-kdoc. */
    @Query("SELECT * FROM glucose_readings WHERE slot = :slot AND timestampMs > :afterMs ORDER BY timestampMs ASC LIMIT :limit")
    suspend fun readingsForSlotAfter(slot: String, afterMs: Long, limit: Int): List<GlucoseReadingEntity>

    /** Huishouding — voorkomt dat de tabel onbeperkt blijft groeien.
     *  Aangeroepen bij elke insert vanuit GlucoseReadingStore. */
    @Query("DELETE FROM glucose_readings WHERE timestampMs < :beforeMs")
    suspend fun deleteOlderThan(beforeMs: Long)

    /** 02/08/2026 (editor, na live-test) — oude metingen van een vorige
     *  sensor (bv. simulator) bleven zichtbaar door elkaar met de nieuwe,
     *  echte historie, omdat metingen nergens naar sensor-type getagd
     *  opgeslagen werden.
     *
     *  02/08/2026 (editor, na controlevraag) — een eerdere versie van deze
     *  fix wiste bij ELKE sensorwissel meteen de VOLLEDIGE tabel (zie
     *  git-geschiedenis/README: `deleteAll()`), wat ook bij een gewone
     *  vervanging van dezelfde sensor (bv. oude CareSens Air -> nieuwe
     *  CareSens Air) de nog geldige recente historie van de oude sensor
     *  wegveegde en een lege grafiek gaf tot de nieuwe sensor zijn eerste
     *  meting aanleverde. Correct in plaats daarvan is pas wissen VANAF het
     *  moment van de eerste nieuwe meting (aangeroepen door
     *  BleConnectionService.kt zodra de eerste meting van een nieuw
     *  gestarte driver-sessie binnenkomt) — dat behoudt de oude,
     *  chronologisch eerdere historie (naadloze aansluiting in de
     *  grafiek), en ruimt alleen op wat overlapt met of ná de nieuwe
     *  sensor z'n eigen data-bereik valt (voorkomt het door-elkaar-lopen
     *  van twee sensoren in hetzelfde tijdvak). */
    @Query("DELETE FROM glucose_readings WHERE timestampMs >= :fromMs")
    suspend fun deleteFrom(fromMs: Long)

    /** 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur, latente bug
     *  gevonden tijdens de refactor) — [deleteFrom] hierboven veegt ALLE
     *  rijen vanaf [fromMs] weg, ongeacht sensorType. Met twee gelijktijdig
     *  actieve slots (bv. G6 in Slot A + CareSens Air in Slot B) zou een
     *  "eerste meting van een nieuwe sessie"-trim op de ÉÉN slot dus ook de
     *  nog geldige, lopende historie van de ANDERE slot wegvegen — een
     *  daadwerkelijk dataverlies-risico dat vóór de 2-sensoren-architectuur
     *  niet kon optreden (er was toch maar één actieve sensor tegelijk).
     *  BleConnectionService.kt roept vanaf nu deze type-gefilterde variant
     *  aan i.p.v. [deleteFrom].
     *
     *  28/08/2026 (editor, RONDE 153, VERWIJDERD) — zelfde reden als
     *  [recentReadingsForSlot]'s kdoc hierboven: `sensorType` alleen is geen
     *  betrouwbare slot-scoping zodra beide slots hetzelfde sensortype
     *  draaien (dan zou een nieuwe-sessie-trim op de ene slot ook de nog
     *  geldige historie van de ANDERE, gelijktijdig actieve slot van
     *  hetzelfde type wegvegen — exact de bugklasse die deze functie's
     *  eigen kdoc destijds probeerde te voorkomen, alleen onvolledig).
     *  Vervangen door [deleteFromForSlot]. */
    @Query("DELETE FROM glucose_readings WHERE timestampMs >= :fromMs AND slot = :slot")
    suspend fun deleteFromForSlot(fromMs: Long, slot: String)

    /** RONDE 264 — zet [GlucoseReadingEntity.isFiveMinuteSample] op de ene rij die de Libre3-
     *  5-minuten-poort (BleConnectionService.kt) als momentopname koos — ONGEACHT of die slot
     *  ook daadwerkelijk de AAPS-actieve slot is/was op dat moment (zie die functie's kdoc).
     *  `timestampMs + slot` is hier uniek genoeg: elke slot schrijft zijn eigen metingen met
     *  eigen timestamps weg (zie GlucoseReadingEntity.kt's kdoc bij `slot`), dus geen aparte id
     *  nodig. */
    @Query("UPDATE glucose_readings SET isFiveMinuteSample = 1 WHERE timestampMs = :timestampMs AND slot = :slot")
    suspend fun markFiveMinuteSample(timestampMs: Long, slot: String)
}
