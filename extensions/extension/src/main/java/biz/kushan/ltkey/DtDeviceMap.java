package biz.kushan.ltkey;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.List;

/**
 * Resolves the OCF {@code di} of the device shown on the Edit screen from its SmartThings cloud
 * deviceId, so a harvested OwnerPSK can be matched to a device whose cloud deviceId differs from its
 * OCF di (e.g. TVs and soundbars — {@code sct:1} media devices).
 *
 * <p>SmartThings records both ids in the same row of its own connectivity store (the plain-SQLite
 * {@code devices} table carries {@code uuid} = OCF di and {@code cloudId} = cloud deviceId; other
 * tables co-locate them too). Rather than hard-code a table or column name (which shift between app
 * versions), this does a self-discovering read: it scans the app's plain SQLite databases for a row
 * containing the edited device's cloud deviceId, and returns a {@code di} we already hold a key for
 * that appears in that same row. Authoritative (it's the app's own mapping), version-proof (no
 * table/column names baked in), and safe — it only ever returns a di we have a key for and that the
 * app itself links to this exact cloud device, so it can never surface another device's key.
 *
 * <p>All reads are read-only and fully guarded; any failure yields no match and the caller keeps its
 * stock behaviour. No secrets are read or logged — only device UUIDs.
 */
final class DtDeviceMap {

    private DtDeviceMap() {}

    /**
     * @return the OCF di (one of {@code candidateDis}) that the app's databases co-locate with
     * {@code cloudDeviceId}, or null if there is no single unambiguous match.
     */
    static String resolveDi(Context ctx, String cloudDeviceId, List<String> candidateDis) {
        if (cloudDeviceId == null || cloudDeviceId.isEmpty() || candidateDis == null || candidateDis.isEmpty()) {
            return null;
        }
        try {
            File dbDir = ctx.getDatabasePath("x").getParentFile();   // /data/data/<pkg>/databases
            if (dbDir == null || !dbDir.isDirectory()) return null;

            File[] files = dbDir.listFiles();
            if (files == null) return null;

            String found = null;
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String n = f.getName();
                // Skip WAL/SHM/journal sidecars and obvious non-db files.
                if (n.endsWith("-wal") || n.endsWith("-shm") || n.endsWith("-journal") || n.endsWith(".lock")) continue;

                String hit = scanDb(f, cloudDeviceId, candidateDis);
                if (hit != null) {
                    if (found == null) {
                        found = hit;
                    } else if (!found.equals(hit)) {
                        return null;   // ambiguous across databases — refuse to guess
                    }
                }
            }
            return found;
        } catch (Throwable t) {
            DtLog.w("resolveDi", t);
            return null;
        }
    }

    /** Scan one database file for a row holding cloudDeviceId; return a co-located candidate di or null. */
    private static String scanDb(File dbFile, String cloudDeviceId, List<String> candidateDis) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getPath(), null, SQLiteDatabase.OPEN_READONLY);
            String found = null;
            Cursor tables = null;
            try {
                tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
                while (tables.moveToNext()) {
                    String table = tables.getString(0);
                    if (table == null || table.startsWith("sqlite_") || table.startsWith("android_")
                        || table.startsWith("room_")) continue;
                    String hit = scanTable(db, table, cloudDeviceId, candidateDis);
                    if (hit != null) {
                        if (found == null) found = hit;
                        else if (!found.equals(hit)) return null;   // ambiguous within this db
                    }
                }
            } finally {
                if (tables != null) tables.close();
            }
            return found;
        } catch (Throwable t) {
            return null;   // locked / not a db / unreadable — skip
        } finally {
            if (db != null) { try { db.close(); } catch (Throwable ignored) {} }
        }
    }

    /** In one table, find rows where any column equals cloudDeviceId; return a co-located candidate di. */
    private static String scanTable(SQLiteDatabase db, String table, String cloudDeviceId, List<String> candidateDis) {
        String[] cols;
        Cursor probe = null;
        try {
            probe = db.rawQuery("SELECT * FROM \"" + table + "\" LIMIT 0", null);
            cols = probe.getColumnNames();
        } catch (Throwable t) {
            return null;
        } finally {
            if (probe != null) probe.close();
        }
        if (cols == null || cols.length < 2) return null;   // need id + di in the same row

        // WHERE "c0"=? OR "c1"=? ... bound to cloudDeviceId, so only rows that mention it are read.
        StringBuilder where = new StringBuilder();
        String[] args = new String[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (i > 0) where.append(" OR ");
            where.append('"').append(cols[i]).append("\"=?");
            args[i] = cloudDeviceId;
        }

        Cursor rows = null;
        try {
            rows = db.rawQuery("SELECT * FROM \"" + table + "\" WHERE " + where + " LIMIT 50", args);
            int count = rows.getColumnCount();
            String found = null;
            while (rows.moveToNext()) {
                for (int i = 0; i < count; i++) {
                    String v;
                    try { v = rows.getString(i); } catch (Throwable t) { continue; }
                    if (v == null || v.equals(cloudDeviceId)) continue;
                    if (candidateDis.contains(v)) {
                        if (found == null) found = v;
                        else if (!found.equals(v)) return null;   // two different keys in one row — refuse
                    }
                }
            }
            return found;
        } catch (Throwable t) {
            return null;
        } finally {
            if (rows != null) rows.close();
        }
    }
}
