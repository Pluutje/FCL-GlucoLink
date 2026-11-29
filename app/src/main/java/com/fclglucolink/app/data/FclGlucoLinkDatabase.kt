package com.fclglucolink.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.fclglucolink.app.calibration.CalibrationEntryDao
import com.fclglucolink.app.calibration.CalibrationEntryEntity

/**
 * 05/08/2026 (editor, RONDE 43) — versie 1 -> 2: nieuwe `calibration_entries`-
 * tabel voor de kalibratiefunctie (zie CalibrationEntryEntity's kdoc). Een
 * losse `Migration` i.p.v. `fallbackToDestructiveMigration()` — de bestaande
 * `glucose_readings`-tabel is weliswaar zelf "maar" een grafiek-cache (zie
 * GlucoseReadingEntity's kdoc), maar een gewone CREATE TABLE hier kost niets
 * extra en voorkomt zelfs die kleine, onnodige data-loss-verrassing bij een
 * update.
 */
private val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `calibration_entries` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`timestampMs` INTEGER NOT NULL, " +
                "`fingerstickMgdl` REAL NOT NULL, " +
                "`sensorMgdlAtPairing` REAL NOT NULL)"
        )
        // Nullable kolom, geen DEFAULT nodig — zie GlucoseReadingEntity.
        // rawSensorMgdl's kdoc voor waarom bestaande rijen bewust null
        // blijven i.p.v. een 0.0-default.
        db.execSQL("ALTER TABLE `glucose_readings` ADD COLUMN `rawSensorMgdl` REAL")
    }
}

/** 09/08/2026 (editor, RONDE 64) — versie 2 -> 3: nieuwe `sensor_switch_
 *  events`-tabel voor de sensor-wisselmarkers op de BG-grafiek, zie
 *  SensorSwitchEventEntity.kt's kdoc. Zelfde "gewoon een CREATE TABLE
 *  i.p.v. destructive migration"-redenering als MIGRATION_1_2 hierboven. */
private val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `sensor_switch_events` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`timestampMs` INTEGER NOT NULL, " +
                "`crossType` INTEGER NOT NULL)"
        )
    }
}

/** 10/08/2026 (editor, RONDE 79 — 2-sensoren-architectuur) — versie 3 -> 4:
 *  nieuwe nullable `sensorType`-kolom op `calibration_entries`, zie
 *  CalibrationEntryEntity's kdoc bij dat veld voor de cross-slot-vervuilings-
 *  /wegveeg-bug die dit voorkomt. Zelfde "gewoon ALTER TABLE i.p.v.
 *  destructive migration"-redenering als de eerdere migraties hierboven. */
private val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `calibration_entries` ADD COLUMN `sensorType` TEXT")
    }
}

/** 10/08/2026 (editor, RONDE 84 — BUGFIX na live-melding met screenshots)
 *  — versie 4 -> 5: nieuwe nullable `sensorType`-kolom op
 *  `sensor_switch_events`, zie SensorSwitchEventEntity.kt's kdoc bij dat
 *  veld voor de cross-slot-lek (een wisselmarker verscheen op ELK
 *  tabblad's grafiek) die dit oploste. Zelfde "ALTER TABLE i.p.v.
 *  destructive migration"-redenering als MIGRATION_3_4 hierboven. */
private val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `sensor_switch_events` ADD COLUMN `sensorType` TEXT")
    }
}

/** 11/08/2026 (editor, RONDE 90 — op verzoek: gedeelde vingerprik-database
 *  tussen beide slots) — versie 5 -> 6: vier nieuwe kolommen op
 *  `calibration_entries`, zie CalibrationEntryEntity.kt's kdoc bij die
 *  velden. `includedForOriginSensor`/`includedForOtherSensor` krijgen een
 *  expliciete SQL-DEFAULT (1/0) zodat bestaande rijen zich na de migratie
 *  precies gedragen als vóór deze ronde (aangevinkt voor hun herkomst-
 *  sensor, niet voor een ander sensortype — er was toen toch nog geen
 *  ander sensortype om aan te koppelen). Zelfde "ALTER TABLE i.p.v.
 *  destructive migration"-redenering als de eerdere migraties hierboven. */
private val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `calibration_entries` ADD COLUMN `otherSensorType` TEXT")
        db.execSQL("ALTER TABLE `calibration_entries` ADD COLUMN `otherSensorMgdlAtPairing` REAL")
        db.execSQL("ALTER TABLE `calibration_entries` ADD COLUMN `includedForOriginSensor` INTEGER NOT NULL DEFAULT 1")
        db.execSQL("ALTER TABLE `calibration_entries` ADD COLUMN `includedForOtherSensor` INTEGER NOT NULL DEFAULT 0")
    }
}

/** 21/08/2026 (editor, RONDE 119 — BUGFIX) — versie 6 -> 7: nieuwe nullable
 *  `calibratedMgdl`-kolom op `glucose_readings`, zie GlucoseReadingEntity.kt's
 *  kdoc bij dat veld voor de volledige aanleiding (het veld ontbrak
 *  volledig, waardoor StatusScreen.kt's pijplijn-rij "Calibrated" in
 *  werkelijkheid altijd gewoon Filtered nogmaals liet zien). Zelfde
 *  "ALTER TABLE i.p.v. destructive migration"-redenering als de eerdere
 *  migraties hierboven. */
private val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `glucose_readings` ADD COLUMN `calibratedMgdl` REAL")
    }
}

/** 28/08/2026 (editor, RONDE 153, CRITIEKE FIX) — versie 7 -> 8: nieuwe
 *  nullable `slot`-kolom op `glucose_readings`, zie GlucoseReadingEntity.kt's
 *  kdoc bij dat veld voor de volledige aanleiding (twee gelijktijdig
 *  gekoppelde sensoren van HETZELFDE type konden hun metingen niet meer uit
 *  elkaar houden, omdat `sensorType` de enige per-slot-filtersleutel was).
 *  Zelfde "ALTER TABLE i.p.v. destructive migration"-redenering als de
 *  eerdere migraties hierboven — bestaande rijen krijgen `NULL` (geen bekende
 *  slot) i.p.v. te worden gewist; ze vallen simpelweg buiten de nieuwe
 *  slot-gefilterde per-tab-queries totdat ze het 48u-venster uitgroeien. */
private val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `glucose_readings` ADD COLUMN `slot` TEXT")
    }
}

/** RONDE 264 — versie 8 -> 9: nieuwe `sentToAaps`-kolom op `glucose_readings`, zie
 *  GlucoseReadingEntity.kt's kdoc bij dat veld. Expliciete SQL-DEFAULT 0 (anders dan de
 *  nullable kolommen hierboven): "niet verzonden" is voor elke bestaande rij van vóór deze
 *  kolom gewoon feitelijk waar, geen betekenisverlies dus. */
private val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `glucose_readings` ADD COLUMN `sentToAaps` INTEGER NOT NULL DEFAULT 0")
    }
}

/** RONDE 264 (BUGFIX/hernoeming na feedback) — versie 9 -> 10: `sentToAaps` bleek een
 *  verwarrende naam zodra de 5-minuten-momentopname ook los van het AAPS-zenden zichtbaar
 *  moest zijn in de grafiek (ook voor een Libre3-slot die niet de AAPS-actieve slot is) — zie
 *  GlucoseReadingEntity.kt's kdoc bij `isFiveMinuteSample`. Bewust GEEN `RENAME COLUMN` (dat
 *  vereist SQLite 3.25+; dit project's minSdk 26 bundelt een oudere SQLite die dat nog niet
 *  kent).
 *
 *  28/11/2026 (editor, RONDE 264, CRASH-FIX na live-crashlog: "Migration didn't properly
 *  handle: glucose_readings ... Found: ... sentToAaps=...") — de eerste versie van deze
 *  migratie liet de oude `sentToAaps`-kolom gewoon ongebruikt in de tabel staan, in de
 *  veronderstelling dat Room een kolom die niet (meer) in de entity staat negeert. Dat is
 *  ONJUIST gebleken: Room's opstart-schemacontrole vergelijkt de ECHTE tabelkolommen met de
 *  kolommen die de entity nu verwacht in BEIDE richtingen — een overgebleven kolom die de
 *  entity niet meer kent is voor die controle even fataal als een ontbrekende, en gooit
 *  `IllegalStateException` meteen bij het eerste databasecontact (crash direct bij opstarten,
 *  precies zoals gemeld). SQLite (en dus deze minSdk-26-app) kan een kolom niet direct
 *  verwijderen (`DROP COLUMN` bestaat hier niet), dus de tabel moet herbouwd worden: een
 *  nieuwe tabel zonder `sentToAaps`, de data overkopiëren, de oude tabel weg, de nieuwe
 *  hernoemen — het standaardpatroon voor een kolom verwijderen in SQLite. */
private val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `glucose_readings` ADD COLUMN `isFiveMinuteSample` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE `glucose_readings` SET `isFiveMinuteSample` = `sentToAaps`")
        db.execSQL(
            "CREATE TABLE `glucose_readings_new` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`glucoseMgdl` REAL NOT NULL, " +
                "`trendMgdlPerMin` REAL NOT NULL, " +
                "`timestampMs` INTEGER NOT NULL, " +
                "`sensorStartedAtMs` INTEGER NOT NULL, " +
                "`sensorType` TEXT NOT NULL, " +
                "`rawSensorMgdl` REAL, " +
                "`calibratedMgdl` REAL, " +
                "`slot` TEXT, " +
                "`isFiveMinuteSample` INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "INSERT INTO `glucose_readings_new` " +
                "(id, glucoseMgdl, trendMgdlPerMin, timestampMs, sensorStartedAtMs, sensorType, " +
                "rawSensorMgdl, calibratedMgdl, slot, isFiveMinuteSample) " +
                "SELECT id, glucoseMgdl, trendMgdlPerMin, timestampMs, sensorStartedAtMs, sensorType, " +
                "rawSensorMgdl, calibratedMgdl, slot, isFiveMinuteSample FROM `glucose_readings`"
        )
        db.execSQL("DROP TABLE `glucose_readings`")
        db.execSQL("ALTER TABLE `glucose_readings_new` RENAME TO `glucose_readings`")
    }
}

@Database(
    entities = [GlucoseReadingEntity::class, CalibrationEntryEntity::class, SensorSwitchEventEntity::class],
    version = 10,
    exportSchema = false
)
abstract class FclGlucoLinkDatabase : RoomDatabase() {

    abstract fun glucoseReadingDao(): GlucoseReadingDao
    abstract fun calibrationEntryDao(): CalibrationEntryDao
    abstract fun sensorSwitchEventDao(): SensorSwitchEventDao

    companion object {
        @Volatile private var instance: FclGlucoLinkDatabase? = null

        fun getInstance(context: Context): FclGlucoLinkDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    FclGlucoLinkDatabase::class.java,
                    "fclglucolink.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).build().also { instance = it }
            }
    }
}
