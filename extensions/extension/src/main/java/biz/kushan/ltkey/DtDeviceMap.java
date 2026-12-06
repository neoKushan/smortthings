package biz.kushan.ltkey;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves the OCF {@code di} of the device shown on the Edit screen from its SmartThings cloud
 * {@code deviceId}, so a harvested OwnerPSK can be matched to a device whose cloud {@code deviceId}
 * differs from its OCF {@code di} (e.g. {@code sct:1} TVs and soundbars).
 *
 * <p>SmartThings does not persist the local OCF {@code di} in any of its SQLite tables for these
 * devices — post-onboarding control goes via cloud REST / VD using the cloud {@code deviceId}.
 * Instead, this bridges the two authoritatively via the device itself on the local Wi-Fi LAN:
 * <ol>
 *   <li>Read the SmartThings device metadata ({@code DeviceDomain}, {@code DeviceItem},
 *       {@code NearbyDeviceItem}) for {@code cloudDeviceId} and sibling devices (for fleet
 *       uniqueness) from the app's own read-only SQLite databases.</li>
 *   <li>Send a plain UDP CoAP multicast {@code GET /oic/d} (plus unicast to {@code NearbyDeviceItem}
 *       IP if known), strictly filtering responders to {@code di}s we hold a harvested OwnerPSK
 *       for, then enrich each matched responder with {@code GET /oic/p} and (for TVs) Samsung's
 *       local {@code :8001/api/v2/} endpoint.</li>
 *   <li>Match via {@link DtDeviceMatcher} (Tier 1 unique ID/MAC/IP, or Tier 2 multi-attribute
 *       hardware/name match with a two-sided uniqueness guard). Never borrows another device's key.</li>
 * </ol>
 *
 * <p>Must ONLY be called from a background thread (performs UDP/TCP LAN I/O). All reads are
 * read-only and fully guarded; no secrets are read or logged.
 */
final class DtDeviceMap {

    private DtDeviceMap() {}

    /**
     * @return the OCF {@code di} (one of {@code candidateDis}, original stored form) authoritatively
     * linked to {@code cloudDeviceId}, or null if no unambiguous match is found.
     */
    static String resolveDi(Context ctx, String cloudDeviceId, List<String> candidateDis) {
        if (cloudDeviceId == null || cloudDeviceId.isEmpty()
                || candidateDis == null || candidateDis.isEmpty()) {
            return null;
        }
        try {
            Map<String, String> normToOriginalDi = new HashMap<>();
            for (String di : candidateDis) {
                String nd = DtDeviceMatcher.normUuid(di);
                if (nd != null) normToOriginalDi.put(nd, di);
            }
            if (normToOriginalDi.isEmpty()) return null;

            // 1. Assemble CloudProfiles for all devices in SmartThings's SQLite DBs.
            Map<String, DtDeviceMatcher.CloudProfile> profiles = readCloudProfiles(ctx);
            DtDeviceMatcher.CloudProfile target = findProfile(profiles, cloudDeviceId);
            if (target == null) {
                DtLog.i("resolveDi: no CloudProfile in DBs for " + cloudDeviceId);
                return null;
            }

            // 2. Probe the local LAN via CoAP /oic/d + /oic/p (+ :8001/api/v2/ for TVs),
            // strictly filtered to candidate dis we hold a harvested OwnerPSK for.
            List<DtCoap.OcfDeviceInfo> lanCandidates =
                    DtCoap.probeLan(normToOriginalDi.keySet(), target.deviceIp);
            if (lanCandidates.isEmpty()) {
                DtLog.i("resolveDi: 0 LAN OCF responders matched stored dis=" + candidateDis.size()
                        + " (deviceType=" + target.ocfDeviceType + ", model=" + target.modelNumber + ")");
                return null;
            }

            // 3. Authoritative two-tier match with two-sided uniqueness guard.
            List<DtDeviceMatcher.CloudProfile> allProfiles = new ArrayList<>(profiles.values());
            DtDeviceMatcher.MatchResult res = DtDeviceMatcher.match(target, allProfiles, lanCandidates);
            if (res.di == null) {
                DtLog.i("resolveDi: no match (" + res.reason + "); lanHits=" + lanCandidates.size()
                        + " cloudProfiles=" + allProfiles.size());
                return null;
            }

            String normMatched = DtDeviceMatcher.normUuid(res.di);
            String originalDi = normMatched != null ? normToOriginalDi.get(normMatched) : null;
            DtLog.i("resolveDi: MATCH " + cloudDeviceId + " -> " + originalDi
                    + " (" + res.reason + ", lanHits=" + lanCandidates.size() + ")");
            return originalDi;
        } catch (Throwable t) {
            DtLog.w("resolveDi", t);
            return null;
        }
    }

    private static DtDeviceMatcher.CloudProfile findProfile(
            Map<String, DtDeviceMatcher.CloudProfile> profiles, String cloudDeviceId) {
        DtDeviceMatcher.CloudProfile direct = profiles.get(cloudDeviceId);
        if (direct != null) return direct;
        String norm = DtDeviceMatcher.normUuid(cloudDeviceId);
        if (norm == null) return null;
        for (DtDeviceMatcher.CloudProfile p : profiles.values()) {
            if (norm.equals(DtDeviceMatcher.normUuid(p.cloudDeviceId))) return p;
        }
        return null;
    }

    /**
     * Scan SmartThings's {@code databases/} directory read-only and merge rows from
     * {@code DeviceDomain}, {@code DeviceItem}, and {@code NearbyDeviceItem} into
     * {@link DtDeviceMatcher.CloudProfile}s keyed by {@code cloudDeviceId}.
     */
    private static Map<String, DtDeviceMatcher.CloudProfile> readCloudProfiles(Context ctx) {
        Map<String, DtDeviceMatcher.CloudProfile> profiles = new LinkedHashMap<>();
        File dbDir = ctx.getDatabasePath("x").getParentFile();
        if (dbDir == null || !dbDir.isDirectory()) return profiles;
        File[] files = dbDir.listFiles();
        if (files == null) return profiles;

        for (File f : files) {
            if (f == null || !f.isFile() || isSidecar(f.getName())) continue;
            SQLiteDatabase db = null;
            try {
                db = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READONLY);
                if (hasTable(db, "DeviceDomain")) readDeviceDomain(db, profiles);
                if (hasTable(db, "DeviceItem")) readDeviceItem(db, profiles);
                if (hasTable(db, "NearbyDeviceItem")) readNearbyDeviceItem(db, profiles);
            } catch (Throwable ignored) {
                // locked / non-sqlite / unreadable — skip
            } finally {
                if (db != null) { try { db.close(); } catch (Throwable ignored) {} }
            }
        }
        return profiles;
    }

    private static boolean isSidecar(String n) {
        return n.endsWith("-wal") || n.endsWith("-shm") || n.endsWith("-journal") || n.endsWith(".lock");
    }

    private static boolean hasTable(SQLiteDatabase db, String table) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                    new String[]{ table });
            return c.moveToFirst();
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) c.close();
        }
    }

    private static DtDeviceMatcher.CloudProfile getOrCreate(
            Map<String, DtDeviceMatcher.CloudProfile> map, String id) {
        if (id == null || id.isEmpty()) return null;
        DtDeviceMatcher.CloudProfile p = map.get(id);
        if (p == null) {
            p = new DtDeviceMatcher.CloudProfile(id);
            map.put(id, p);
        }
        return p;
    }

    private static void readDeviceDomain(SQLiteDatabase db,
                                         Map<String, DtDeviceMatcher.CloudProfile> profiles) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM \"DeviceDomain\" LIMIT 500", null);
            int iId = c.getColumnIndex("deviceId");
            if (iId < 0) return;
            int iName = c.getColumnIndex("name");
            int iLabel = c.getColumnIndex("label");
            int iModel = c.getColumnIndex("deviceModel");
            int iOcfType = c.getColumnIndex("ocfDeviceType");
            int iInteg = c.getColumnIndex("integration");

            while (c.moveToNext()) {
                String id = safeStr(c, iId);
                DtDeviceMatcher.CloudProfile p = getOrCreate(profiles, id);
                if (p == null) continue;
                p.addName(safeStr(c, iName));
                p.addName(safeStr(c, iLabel));
                String model = safeStr(c, iModel);
                if (model != null && p.modelNumber == null) p.modelNumber = model;
                String ocfType = safeStr(c, iOcfType);
                if (ocfType != null && p.ocfDeviceType == null) p.ocfDeviceType = ocfType;
                DtDeviceMatcher.extractIntegrationFields(safeStr(c, iInteg), p);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
    }

    private static void readDeviceItem(SQLiteDatabase db,
                                       Map<String, DtDeviceMatcher.CloudProfile> profiles) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM \"DeviceItem\" LIMIT 500", null);
            int iId = c.getColumnIndex("cloudDeviceId");
            if (iId < 0) iId = c.getColumnIndex("id");
            if (iId < 0) return;
            int iName = c.getColumnIndex("name");
            int iDisp = c.getColumnIndex("displayName");
            int iVis = c.getColumnIndex("visibleName");
            int iType = c.getColumnIndex("deviceType");
            int iModel = c.getColumnIndex("modelCode");
            int iFw = c.getColumnIndex("firmwareVersion");
            int iVid = c.getColumnIndex("vendorId");
            int iWifiMac = c.getColumnIndex("wifiMac");

            while (c.moveToNext()) {
                String id = safeStr(c, iId);
                DtDeviceMatcher.CloudProfile p = getOrCreate(profiles, id);
                if (p == null) continue;
                p.addName(safeStr(c, iName));
                p.addName(safeStr(c, iDisp));
                p.addName(safeStr(c, iVis));
                String type = safeStr(c, iType);
                if (type != null && p.ocfDeviceType == null) p.ocfDeviceType = type;
                String model = safeStr(c, iModel);
                if (model != null && p.modelNumber == null) p.modelNumber = model;
                String fw = safeStr(c, iFw);
                if (fw != null && p.firmwareVersion == null) p.firmwareVersion = fw;
                String vid = safeStr(c, iVid);
                if (vid != null && p.vendorId == null) p.vendorId = vid;
                String mac = safeStr(c, iWifiMac);
                if (mac != null && p.wifiMac == null) p.wifiMac = mac;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
    }

    private static void readNearbyDeviceItem(SQLiteDatabase db,
                                             Map<String, DtDeviceMatcher.CloudProfile> profiles) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM \"NearbyDeviceItem\" LIMIT 500", null);
            int iCloudId = c.getColumnIndex("cloudDeviceId");
            if (iCloudId < 0) return;
            int iIp = c.getColumnIndex("deviceIP");
            int iWifiMac = c.getColumnIndex("wifiMac");
            int iEthMac = c.getColumnIndex("ethMac");
            int iUpnp = c.getColumnIndex("upnpUUID");
            int iName = c.getColumnIndex("name");

            while (c.moveToNext()) {
                String id = safeStr(c, iCloudId);
                DtDeviceMatcher.CloudProfile p = getOrCreate(profiles, id);
                if (p == null) continue;
                p.addName(safeStr(c, iName));
                String ip = safeStr(c, iIp);
                if (ip != null && p.deviceIp == null) p.deviceIp = ip;
                String wm = safeStr(c, iWifiMac);
                if (wm != null && p.wifiMac == null) p.wifiMac = wm;
                String em = safeStr(c, iEthMac);
                if (em != null && p.ethMac == null) p.ethMac = em;
                String upnp = safeStr(c, iUpnp);
                if (upnp != null && p.upnpUuid == null) p.upnpUuid = upnp;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
    }

    private static String safeStr(Cursor c, int col) {
        if (col < 0) return null;
        try {
            String v = c.getString(col);
            if (v == null) return null;
            String t = v.trim();
            return t.isEmpty() ? null : t;
        } catch (Throwable t) {
            return null;
        }
    }
}
