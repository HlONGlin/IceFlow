package com.iceflow.data.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.iceflow.data.NodeProbeMetric
import com.iceflow.data.model.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate

internal fun ServerProfile.cold() = copy(
    latencyMs = null, udpLatencyMs = null, lastLatencyKind = "", speedMbps = null, exitIpInfo = null,
    uploadBytes = 0, downloadBytes = 0, todayUploadBytes = 0, todayDownloadBytes = 0,
)

private fun ServerProfile.metrics() = NodeProbeMetric(latencyMs, udpLatencyMs, lastLatencyKind, speedMbps, exitIpInfo)

internal class InvalidLegacyStore : IllegalStateException("No valid legacy server database")

internal fun decodeLegacy(text: String): ServerStore {
    val json = Json { ignoreUnknownKeys = true }
    require("servers" in json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject)
    val store = json.decodeFromString<ServerStore>(text)
    val ids = store.servers.map { it.id }
    val groups = store.localGroups.map { it.id } + store.subscriptions.map { it.id }
    require(ids.distinct().size == ids.size && groups.distinct().size == groups.size)
    require((ids + groups).none { it.isBlank() })
    require(store.selectedId == null || store.selectedId in ids)
    store.servers.forEach {
        require(it.port in 1..65535 && it.uploadBytes >= it.todayUploadBytes && it.todayUploadBytes >= 0)
        require(it.downloadBytes >= it.todayDownloadBytes && it.todayDownloadBytes >= 0)
    }
    return store
}

/** A single repository owns the snapshot cache. Hot counter deltas never rewrite documents. */
class IceFlowSqliteStore(context: Context, name: String = "iceflow.db") :
    SQLiteOpenHelper(context.applicationContext, name, null, 1) {
    companion object {
        @Volatile private var instance: IceFlowSqliteStore? = null
        fun shared(context: Context): IceFlowSqliteStore = instance ?: synchronized(this) {
            instance ?: IceFlowSqliteStore(context).also { instance = it }
        }
    }

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private var previous = ServerStore()

    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.execSQL("PRAGMA synchronous=NORMAL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (table in listOf("nodes", "subscriptions", "local_groups", "routing_profiles", "app_locks")) {
            db.execSQL("CREATE TABLE $table(id TEXT PRIMARY KEY, position INTEGER NOT NULL, document TEXT NOT NULL)")
        }
        db.execSQL("CREATE TABLE kv_settings(key TEXT PRIMARY KEY, document TEXT NOT NULL)")
        val fk = "REFERENCES nodes(id) ON DELETE CASCADE"
        db.execSQL("""CREATE TABLE node_traffic_daily(node_id TEXT NOT NULL $fk, day TEXT NOT NULL,
            upload_bytes INTEGER NOT NULL, download_bytes INTEGER NOT NULL, PRIMARY KEY(node_id,day))""")
        db.execSQL("""CREATE TABLE node_probe_metrics(node_id TEXT PRIMARY KEY $fk, latency_ms INTEGER,
            udp_latency_ms INTEGER, last_latency_kind TEXT, speed_mbps REAL, exit_ip_info TEXT, updated_at INTEGER)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Unsupported DB upgrade $oldVersion -> $newVersion")

    private fun transaction(work: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            work(db)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun SQLiteDatabase.value(key: String) =
        rawQuery("SELECT document FROM kv_settings WHERE key=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun SQLiteDatabase.put(key: String, value: String) =
        execSQL("INSERT OR REPLACE INTO kv_settings VALUES(?,?)", arrayOf(key, value))

    @Synchronized fun migrateFromLegacyJsonIfNeeded(jsonFile: File, backupFile: File): Boolean {
        var restoredStore: ServerStore? = null
        var migrated = false
        transaction { db ->
            if (db.value("legacy_done") != null) return@transaction
            val files = listOf(jsonFile, backupFile).filter { it.exists() }
            val store = files.firstNotNullOfOrNull { runCatching { decodeLegacy(it.readText()) }.getOrNull() }
                ?: if (files.isEmpty()) ServerStore() else throw InvalidLegacyStore()
            write(db, ServerStore(), store, true)
            val restored = read(db)
            check(restored.servers.size == store.servers.size)
            check(restored.servers.sumOf { it.uploadBytes } == store.servers.sumOf { it.uploadBytes })
            check(restored.servers.sumOf { it.downloadBytes } == store.servers.sumOf { it.downloadBytes })
            check(restored.servers.zip(store.servers).all { (saved, original) ->
                saved.id == original.id && saved.uploadBytes == original.uploadBytes &&
                    saved.downloadBytes == original.downloadBytes
            })
            restoredStore = restored
            db.put("legacy_done", "1")
            migrated = files.isNotEmpty()
        }
        restoredStore?.let { previous = it }
        return migrated
    }

    private inline fun <reified T> SQLiteDatabase.rows(table: String): List<T> =
        rawQuery("SELECT document FROM $table ORDER BY position", null).use { c ->
            buildList { while (c.moveToNext()) add(json.decodeFromString<T>(c.getString(0))) }
        }

    @Synchronized fun loadSettings(): AppSettings? {
        val db = writableDatabase
        val settings = db.value("settings")?.let { json.decodeFromString<AppSettings>(it) } ?: return null
        return settings.copy(
            routingProfiles = db.rows("routing_profiles"),
            appLock = settings.appLock.copy(rules = db.rows("app_locks")),
        )
    }

    @Synchronized fun saveSettings(settings: AppSettings) = transaction { db ->
        val profiles = db.rows<RoutingProfile>("routing_profiles")
        val rules = db.rows<AppLockRule>("app_locks")
        sync(db, "routing_profiles", profiles, settings.routingProfiles) { it.id }
        sync(db, "app_locks", rules, settings.appLock.rules) { it.id }
        val base = settings.copy(routingProfiles = emptyList(), appLock = settings.appLock.copy(rules = emptyList()))
        db.put("settings", json.encodeToString(base))
    }

    private fun read(db: SQLiteDatabase): ServerStore {
        val meta = db.value("store")?.let { json.decodeFromString<ServerStore>(it) } ?: ServerStore()
        val today = LocalDate.now().toString()
        val nodes = db.rows<ServerProfile>("nodes").associateByTo(linkedMapOf()) { it.id }
        db.rawQuery("""SELECT node_id,SUM(upload_bytes),SUM(download_bytes),
            SUM(CASE WHEN day=? THEN upload_bytes ELSE 0 END),
            SUM(CASE WHEN day=? THEN download_bytes ELSE 0 END)
            FROM node_traffic_daily GROUP BY node_id""", arrayOf(today, today)).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                nodes[id] = nodes.getValue(id).copy(uploadBytes = c.getLong(1), downloadBytes = c.getLong(2),
                    todayUploadBytes = c.getLong(3), todayDownloadBytes = c.getLong(4))
            }
        }
        db.rawQuery("SELECT * FROM node_probe_metrics", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                nodes[id] = nodes.getValue(id).copy(latencyMs = if (c.isNull(1)) null else c.getInt(1),
                    udpLatencyMs = if (c.isNull(2)) null else c.getInt(2), lastLatencyKind = c.getString(3),
                    speedMbps = if (c.isNull(4)) null else c.getDouble(4), exitIpInfo = c.getString(5))
            }
        }
        return meta.copy(servers = nodes.values.toList(), subscriptions = db.rows("subscriptions"),
            localGroups = db.rows("local_groups"))
    }

    @Synchronized fun load(): ServerStore = read(writableDatabase).also { previous = it }

    @Synchronized fun save(store: ServerStore, replace: Boolean = false) {
        transaction {
            write(it, previous, store, replace)
            if (replace) it.put("legacy_done", "1")
        }
        previous = store
    }

    private inline fun <reified T> sync(db: SQLiteDatabase, table: String, old: List<T>, next: List<T>, id: (T) -> String) {
        val positions = old.indices.associateBy { id(old[it]) }
        val retained = HashSet<String>()
        next.forEachIndexed { index, row ->
            val key = id(row)
            check(retained.add(key))
            val before = positions[key]
            if (before == null) {
                db.execSQL("INSERT INTO $table VALUES(?,?,?)", arrayOf<Any?>(key, index, json.encodeToString(row)))
            } else if (before != index || old[before] != row) {
                db.execSQL("UPDATE $table SET position=?,document=? WHERE id=?", arrayOf<Any?>(index, json.encodeToString(row), key))
            }
        }
        for (key in positions.keys - retained) db.delete(table, "id=?", arrayOf(key))
    }

    private fun write(db: SQLiteDatabase, before: ServerStore, store: ServerStore, replace: Boolean) {
        if (replace) {
            for (table in listOf("nodes", "subscriptions", "local_groups")) db.delete(table, null, null)
        }
        val old = if (replace) ServerStore() else before
        if (old.servers !== store.servers) {
            val oldRows = old.servers.map { it.cold() }
            val newRows = store.servers.mapIndexed { i, server ->
                if (old.servers.getOrNull(i) === server) oldRows[i] else server.cold()
            }
            if (oldRows != newRows) sync(db, "nodes", oldRows, newRows) { it.id }
        }
        sync(db, "subscriptions", old.subscriptions, store.subscriptions) { it.id }
        sync(db, "local_groups", old.localGroups, store.localGroups) { it.id }
        val prior = old.servers.associateBy { it.id }
        store.servers.forEach { node ->
            val prev = prior[node.id]
            if (prev === node) return@forEach
            if (prev == null) {
                // History before migration has no known day. Keep it out of today's bucket.
                val u = node.todayUploadBytes
                val d = node.todayDownloadBytes
                require(u in 0..node.uploadBytes && d in 0..node.downloadBytes)
                if (u != 0L || d != 0L) db.increment(TrafficDelta(node.id, LocalDate.now(), u, d))
                if (node.uploadBytes != u || node.downloadBytes != d) db.increment(
                    TrafficDelta(node.id, LocalDate.MIN, node.uploadBytes - u, node.downloadBytes - d))
            }
            if (prev?.metrics() != node.metrics()) db.execSQL(
                "INSERT OR REPLACE INTO node_probe_metrics VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any?>(node.id, node.latencyMs, node.udpLatencyMs, node.lastLatencyKind,
                    node.speedMbps, node.exitIpInfo, System.currentTimeMillis()))
        }
        val meta = store.copy(servers = emptyList(), subscriptions = emptyList(), localGroups = emptyList())
        if (replace || meta != old.copy(servers = emptyList(), subscriptions = emptyList(), localGroups = emptyList()))
            db.put("store", json.encodeToString(meta))
    }

    private fun SQLiteDatabase.increment(d: TrafficDelta) {
        val day = d.date.toString()
        execSQL("INSERT OR IGNORE INTO node_traffic_daily VALUES(?,?,0,0)", arrayOf(d.nodeId, day))
        execSQL("""UPDATE node_traffic_daily SET upload_bytes=upload_bytes+?, download_bytes=download_bytes+?
            WHERE node_id=? AND day=?""", arrayOf<Any?>(d.upload, d.download, d.nodeId, day))
    }

    @Synchronized fun recordTraffic(deltas: List<TrafficDelta>) = transaction { db ->
        deltas.forEach { db.increment(it) }
    }
}
