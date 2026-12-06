package biz.kushan.ltkey;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Authoritative, collision-safe matcher linking a SmartThings cloud device ({@link CloudProfile},
 * read from SmartThings's own SQLite tables) to a LAN-discovered OCF responder
 * ({@link DtCoap.OcfDeviceInfo}, pre-filtered to {@code di}s we hold a harvested OwnerPSK for).
 *
 * <p>Matching tiers (strictly fail-closed — NEVER guesses or borrows another device's key):
 * <ol>
 *   <li><b>Tier 1 (Per-device unique ID):</b> exact match on Samsung TV {@code :8001/api/v2/}
 *       {@code id}/{@code duid} (against {@code cloudDeviceId} or {@code upnpUuid}), Wi-Fi/Eth MAC
 *       address, or LAN IP from {@code NearbyDeviceItem}, with no device-type contradiction.</li>
 *   <li><b>Tier 2 (Multi-attribute OCF hardware/name match + Two-Sided Uniqueness Guard):</b>
 *       requires zero contradictions on {@code ocfDeviceType}/{@code modelNumber}/{@code vendorId},
 *       at least one strong positive match ({@code modelNumber}, {@code firmwareVersion},
 *       {@code name + deviceType/vendorId}, or {@code vendorId + deviceType}), AND uniqueness on
 *       BOTH sides: exactly one LAN responder matches the target cloud device, AND zero other cloud
 *       devices in the user's account match that LAN responder (protects against two identical TVs
 *       where one is powered off).</li>
 * </ol>
 *
 * <p>Android-free so every tier and guard path unit-tests directly on a plain JDK.
 */
final class DtDeviceMatcher {

    private DtDeviceMatcher() {}

    /** Metadata for one SmartThings cloud device, assembled from DeviceDomain/DeviceItem/NearbyDeviceItem. */
    static final class CloudProfile {
        final String cloudDeviceId;
        String ocfDeviceType;
        String modelNumber;
        String firmwareVersion;
        String vendorId;
        final Set<String> names = new LinkedHashSet<>();
        String deviceIp;
        String wifiMac;
        String ethMac;
        String upnpUuid;

        CloudProfile(String cloudDeviceId) {
            this.cloudDeviceId = cloudDeviceId;
        }

        void addName(String n) {
            if (n == null) return;
            String t = n.trim();
            if (!t.isEmpty()) names.add(t);
        }
    }

    /** Result of a match attempt, carrying both the matched {@code di} and a diagnostic reason. */
    static final class MatchResult {
        final String di;        // null if no authoritative match
        final String reason;    // secret-free diagnostic string

        MatchResult(String di, String reason) {
            this.di = di;
            this.reason = reason;
        }
    }

    /**
     * Populate OCF fields on {@code out} from the {@code DeviceDomain.integration} JSON string
     * (Gson-serialized {@code Integration$Ocf}).
     */
    static void extractIntegrationFields(String integrationJson, CloudProfile out) {
        if (integrationJson == null || integrationJson.isEmpty() || out == null) return;
        String ocfType = DtCoap.jsonString(integrationJson, "ocfDeviceType");
        if (nonEmpty(ocfType) != null && out.ocfDeviceType == null) out.ocfDeviceType = ocfType.trim();

        String model = DtCoap.jsonString(integrationJson, "modelNumber");
        if (nonEmpty(model) != null && out.modelNumber == null) out.modelNumber = model.trim();

        String fw = DtCoap.jsonString(integrationJson, "firmwareVersion");
        if (nonEmpty(fw) != null && out.firmwareVersion == null) out.firmwareVersion = fw.trim();

        String vid = DtCoap.jsonString(integrationJson, "vendorId");
        if (nonEmpty(vid) != null && out.vendorId == null) out.vendorId = vid.trim();

        String name = DtCoap.jsonString(integrationJson, "name");
        if (nonEmpty(name) != null) out.addName(name);
    }

    /**
     * Authoritatively match {@code target} against {@code lanCandidates}.
     *
     * @param target          the SmartThings cloud device currently being edited
     * @param allCloudDevices all SmartThings cloud devices in the account (for fleet-uniqueness guard)
     * @param lanCandidates   LAN OCF responders whose {@code di} we hold a harvested OwnerPSK for
     */
    static MatchResult match(CloudProfile target,
                             List<CloudProfile> allCloudDevices,
                             List<DtCoap.OcfDeviceInfo> lanCandidates) {
        if (target == null || target.cloudDeviceId == null || lanCandidates == null || lanCandidates.isEmpty()) {
            return new MatchResult(null, "no-candidates");
        }

        // --- Tier 1: Per-device unique identifier (UUID / MAC / IP) ---
        List<DtCoap.OcfDeviceInfo> tier1 = new ArrayList<>();
        String tier1Via = null;
        for (DtCoap.OcfDeviceInfo ocf : lanCandidates) {
            if (hasTypeContradiction(target, ocf)) continue;
            String via = tier1MatchReason(target, ocf);
            if (via != null) {
                tier1.add(ocf);
                tier1Via = via;
            }
        }
        if (tier1.size() == 1) {
            return new MatchResult(tier1.get(0).di, "tier1:" + tier1Via);
        }
        if (tier1.size() > 1) {
            return new MatchResult(null, "tier1-ambiguous(" + tier1.size() + ")");
        }

        // --- Tier 2: Multi-attribute OCF match + Two-Sided Uniqueness Guard ---
        List<DtCoap.OcfDeviceInfo> tier2 = new ArrayList<>();
        String tier2Via = null;
        for (DtCoap.OcfDeviceInfo ocf : lanCandidates) {
            String via = tier2MatchReason(target, ocf);
            if (via != null) {
                tier2.add(ocf);
                tier2Via = via;
            }
        }
        if (tier2.isEmpty()) {
            return new MatchResult(null, "tier2-none");
        }
        if (tier2.size() > 1) {
            return new MatchResult(null, "tier2-lan-ambiguous(" + tier2.size() + ")");
        }

        DtCoap.OcfDeviceInfo winner = tier2.get(0);

        // Cloud-fleet uniqueness guard: ensure no OTHER cloud device in the user's account
        // also matches this exact LAN responder (e.g. two identical TVs where one is powered off).
        if (allCloudDevices != null) {
            String targetNormId = normUuid(target.cloudDeviceId);
            int otherMatches = 0;
            for (CloudProfile other : allCloudDevices) {
                if (other == null || other.cloudDeviceId == null) continue;
                String otherNormId = normUuid(other.cloudDeviceId);
                if (targetNormId != null && targetNormId.equals(otherNormId)) continue;
                if (target.cloudDeviceId.equalsIgnoreCase(other.cloudDeviceId)) continue;
                if (tier2MatchReason(other, winner) != null) {
                    otherMatches++;
                }
            }
            if (otherMatches > 0) {
                return new MatchResult(null, "tier2-fleet-ambiguous(" + (otherMatches + 1) + ")");
            }
        }

        return new MatchResult(winner.di, "tier2:" + tier2Via);
    }

    private static String tier1MatchReason(CloudProfile c, DtCoap.OcfDeviceInfo o) {
        // 1a. Samsung TV :8001/api/v2/ UUID matches cloudDeviceId or upnpUuid.
        String cNorm = normUuid(c.cloudDeviceId);
        String uNorm = normUuid(c.upnpUuid);
        String tvId = normUuid(o.tvRestId);
        String tvDuid = normUuid(o.tvRestDuid);
        if (cNorm != null && (cNorm.equals(tvId) || cNorm.equals(tvDuid))) return "tvRest-cloudId";
        if (uNorm != null && (uNorm.equals(tvId) || uNorm.equals(tvDuid))) return "tvRest-upnpUuid";

        // 1b. MAC address match (Samsung TV :8001/api/v2/ wifiMac vs NearbyDeviceItem wifiMac/ethMac).
        String oMac = normMac(o.tvRestWifiMac);
        if (oMac != null) {
            if (oMac.equals(normMac(c.wifiMac))) return "tvRest-wifiMac";
            if (oMac.equals(normMac(c.ethMac))) return "tvRest-ethMac";
        }

        // 1c. Exact LAN IP match from NearbyDeviceItem.
        if (nonEmpty(c.deviceIp) != null && nonEmpty(o.ip) != null
                && c.deviceIp.trim().equals(o.ip.trim())) {
            return "nearby-ip";
        }
        return null;
    }

    private static String tier2MatchReason(CloudProfile c, DtCoap.OcfDeviceInfo o) {
        // Hard contradiction checks: any disagreement disqualifies immediately.
        if (hasTypeContradiction(c, o)) return null;

        String ocfModel = nonEmpty(o.modelNumber) != null ? o.modelNumber : nonEmpty(o.tvRestModelName);
        boolean modelKnownBoth = nonEmpty(c.modelNumber) != null && ocfModel != null;
        boolean modelMatches = modelKnownBoth && modelsMatch(c.modelNumber, ocfModel);
        if (modelKnownBoth && !modelMatches) return null;

        boolean vidKnownBoth = nonEmpty(c.vendorId) != null && nonEmpty(o.vendorId) != null;
        boolean vidMatches = vidKnownBoth && c.vendorId.trim().equalsIgnoreCase(o.vendorId.trim());
        if (vidKnownBoth && !vidMatches) return null;

        boolean fwMatches = nonEmpty(c.firmwareVersion) != null && nonEmpty(o.firmwareVersion) != null
                && c.firmwareVersion.trim().equalsIgnoreCase(o.firmwareVersion.trim());

        boolean typeMatches = nonEmpty(c.ocfDeviceType) != null && nonEmpty(o.deviceType()) != null
                && c.ocfDeviceType.trim().equalsIgnoreCase(o.deviceType().trim());

        boolean nameMatches = namesMatch(c.names, o.name) || namesMatch(c.names, o.tvRestName);

        // Positive evidence requirement: must prove identity, not merely lack contradictions.
        if (modelMatches && fwMatches) return "model+fw";
        if (modelMatches && nameMatches) return "model+name";
        if (modelMatches) return "model";
        if (fwMatches) return "fw";
        if (nameMatches && (typeMatches || vidMatches)) return "name+type";
        if (vidMatches && typeMatches) return "vid+type";
        return null;
    }

    private static boolean hasTypeContradiction(CloudProfile c, DtCoap.OcfDeviceInfo o) {
        String ct = nonEmpty(c.ocfDeviceType);
        String ot = nonEmpty(o.deviceType());
        return ct != null && ot != null && !ct.equalsIgnoreCase(ot);
    }

    /**
     * Samsung sometimes stores a region/variant suffix on one side (e.g. {@code QE55Q80RATXXU} vs
     * {@code QE55Q80R}, or {@code HW-Q950AWWB} vs {@code HW-Q950A}). Accept exact match or a
     * prefix match where the shorter string is at least 5 alphanumeric chars.
     */
    static boolean modelsMatch(String a, String b) {
        String na = normModel(a);
        String nb = normModel(b);
        if (na == null || nb == null) return false;
        if (na.equals(nb)) return true;
        String shorter = na.length() <= nb.length() ? na : nb;
        String longer = na.length() <= nb.length() ? nb : na;
        return shorter.length() >= 5 && longer.startsWith(shorter);
    }

    private static String normModel(String s) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch)) sb.append(Character.toUpperCase(ch));
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static boolean namesMatch(Set<String> cloudNames, String ocfName) {
        if (cloudNames == null || cloudNames.isEmpty() || ocfName == null) return false;
        String no = normName(ocfName);
        if (no == null) return false;
        for (String cn : cloudNames) {
            String nc = normName(cn);
            if (nc != null && nc.equals(no)) return true;
        }
        return false;
    }

    /** Lowercase, strip leading {@code [TV]}/{@code [AV]} bracket tags, collapse whitespace. */
    static String normName(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.startsWith("[")) {
            int close = t.indexOf(']');
            if (close > 0 && close < 8) t = t.substring(close + 1).trim();
        }
        StringBuilder sb = new StringBuilder();
        boolean prevSpace = false;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (Character.isWhitespace(ch)) {
                if (!prevSpace && sb.length() > 0) { sb.append(' '); prevSpace = true; }
            } else {
                sb.append(Character.toLowerCase(ch));
                prevSpace = false;
            }
        }
        String res = sb.toString().trim();
        return res.isEmpty() ? null : res;
    }

    /** Normalise a UUID (dashed or dashless, optional short scheme prefix like {@code uuid:}) to 32 lowercase hex. */
    static String normUuid(String s) {
        if (s == null) return null;
        String t = s.trim();
        int c = t.indexOf(':');
        if (c >= 0 && c < 8) t = t.substring(c + 1);
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch == '-') continue;
            if (Character.digit(ch, 16) < 0) return null;
            sb.append(Character.toLowerCase(ch));
            if (sb.length() > 32) return null;
        }
        return sb.length() == 32 ? sb.toString() : null;
    }

    /** Normalise a MAC address to 12 lowercase hex digits, or null if not a MAC. */
    static String normMac(String s) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder(12);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ':' || ch == '-' || ch == '.') continue;
            if (Character.digit(ch, 16) < 0) return null;
            sb.append(Character.toLowerCase(ch));
            if (sb.length() > 12) return null;
        }
        return sb.length() == 12 ? sb.toString() : null;
    }

    private static String nonEmpty(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
