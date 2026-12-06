package biz.kushan.ltkey;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves the OCF {@code di} of the device shown on the Edit screen from its SmartThings cloud
 * deviceId, so a harvested OwnerPSK can be matched to a device whose cloud deviceId differs from its
 * OCF di (e.g. TVs and soundbars — {@code sct:1} media devices).
 *
 * <p>SmartThings doesn't expose the OCF di in its native device model, but it records a
 * {@code cloud deviceId -> OCF di} link in its own plain-SQLite data. This finds it by a
 * self-discovering read: scan the app's databases for a row containing the edited device's cloud id
 * and return a {@code di} we hold a key for that appears in that same row. No table/column names are
 * baked in (version-proof), and ids are compared **normalised** (lowercased, dashes stripped) so a
 * dashless OCF id stored by the OCF layer still matches our dashed one. Safe: it only ever returns a
 * di we have a key for that the app itself links to this exact cloud device, so it can never surface
 * another device's key.
 *
 * <p>All reads are read-only and fully guarded; any failure yields no match and the caller keeps its
 * stock behaviour. No secrets are read or logged — only device ids.
 */
final class DtDeviceMap {

    private DtDeviceMap() {}

    /**
     * @return the OCF di (one of {@code candidateDis}, original form) that the app's databases
     * co-locate with {@code cloudDeviceId}, or null if there is no single unambiguous match.
     */
    static String resolveDi(Context ctx, String cloudDeviceId, List<String> candidateDis) {
        if (cloudDeviceId == null || cloudDeviceId.isEmpty() || candidateDis == null || candidateDis.isEmpty()) {
            return null;
        }
        try {
            // Map each candidate di's normalised form back to its original (dashed) form.
            Map<String, String> normToDi = new HashMap<>();
            for (String di : candidateDis) {
                String nd = normId(di);
                if (nd != null) normToDi.put(nd, di);
            }
            if (normToDi.isEmpty()) return null;

            String cloudNorm = normId(cloudDeviceId);

            File dbDir = ctx.getDatabasePath("x").getParentFile();   // /data/data/<pkg>/databases
            if (dbDir == null || !dbDir.isDirectory()) { DtLog.i("resolveDi: no db dir"); return null; }
            File[] files = dbDir.listFiles();
            if (files == null) { DtLog.i("resolveDi: db dir unreadable"); return null; }

            int scanned = 0;
            String found = null;
            for (File f : files) {
                if (f == null || !f.isFile() || isSidecar(f.getName())) continue;
                scanned++;
                String hit = scanDb(f, cloudDeviceId, cloudNorm, normToDi);
                if (hit != null) {
                    if (found == null) found = hit;
                    else if (!found.equals(hit)) { DtLog.i("resolveDi: ambiguous, refusing"); return null; }
                }
            }
            DtLog.i("resolveDi: scannedDbs=" + scanned + " candidates=" + candidateDis.size()
                + " result=" + (found == null ? "none" : found));
            return found;
        } catch (Throwable t) {
            DtLog.w("resolveDi", t);
            return null;
        }
    }

    private static boolean isSidecar(String n) {
        return n.endsWith("-wal") || n.endsWith("-shm") || n.endsWith("-journal") || n.endsWith(".lock");
    }

    /** Scan one database for a row holding cloudDeviceId; return a co-located candidate di (original). */
    private static String scanDb(File dbFile, String cloudId, String cloudNorm, Map<String, String> normToDi) {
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
                    String hit = scanTable(db, dbFile.getName(), table, cloudId, cloudNorm, normToDi);
                    if (hit != null) {
                        if (found == null) found = hit;
                        else if (!found.equals(hit)) return null;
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

    /** In one table, find rows where any column holds cloudId (dashed or dashless); return a matched di. */
    private static String scanTable(SQLiteDatabase db, String dbName, String table,
                                    String cloudId, String cloudNorm, Map<String, String> normToDi) {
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
        if (cols == null || cols.length < 2) return null;

        // WHERE "c"=cloudId OR "c"=cloudDashless ... per column, so only rows that mention it are read.
        StringBuilder where = new StringBuilder();
        String[] args = new String[cols.length * 2];
        for (int i = 0; i < cols.length; i++) {
            if (i > 0) where.append(" OR ");
            where.append('"').append(cols[i]).append("\"=? OR \"").append(cols[i]).append("\"=?");
            args[i * 2] = cloudId;
            args[i * 2 + 1] = cloudNorm;
        }

        Cursor rows = null;
        try {
            rows = db.rawQuery("SELECT * FROM \"" + table + "\" WHERE " + where + " LIMIT 50", args);
            int count = rows.getColumnCount();
            String found = null;
            boolean logged = false;
            while (rows.moveToNext()) {
                StringBuilder ids = new StringBuilder();
                for (int i = 0; i < count; i++) {
                    String v;
                    try { v = rows.getString(i); } catch (Throwable t) { continue; }
                    if (v == null) continue;
                    String nv = normId(v);
                    if (nv == null || nv.equals(cloudNorm)) continue;
                    // Diagnostic: collect id-shaped siblings (dashed or dashless) once per table.
                    if (!logged) { if (ids.length() > 0) ids.append(','); ids.append(v); }
                    String di = normToDi.get(nv);
                    if (di != null) {
                        if (found == null) found = di;
                        else if (!found.equals(di)) { found = null; break; }
                    }
                }
                if (!logged && (ids.length() > 0 || found != null)) {
                    DtLog.i("resolveDi: cloudId @ " + dbName + "." + table + " idSiblings=[" + ids + "]"
                        + (found != null ? " MATCH=" + found : ""));
                    logged = true;
                }
                if (found != null) return found;
            }
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (rows != null) rows.close();
        }
    }

    /**
     * Normalise an id for comparison: strip a scheme prefix, lowercase, drop dashes. Returns the
     * 32-hex core when the value is a UUID in dashed or dashless form, else null (ignore non-ids).
     */
    private static String normId(String s) {
        if (s == null) return null;
        String t = s.trim();
        int c = t.indexOf(':');            // strip "uuid:" / "ocf:" style prefixes
        if (c >= 0 && c < 8) t = t.substring(c + 1);
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch == '-') continue;
            if (Character.digit(ch, 16) < 0) return null;   // not a hex id
            sb.append(Character.toLowerCase(ch));
            if (sb.length() > 32) return null;
        }
        return sb.length() == 32 ? sb.toString() : null;
    }
}
