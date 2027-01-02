package biz.kushan.ltkey.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import biz.kushan.ltkey.patches.shared.Constants.COMPATIBILITY_SMARTTHINGS

/**
 * Opt-in fix for signing in to the patched app on Samsung phones. Takes two bytecode nudges, both
 * on un-ambiguous targets that fail closed on other builds:
 *
 * 1. The "is this a Samsung device" gate (`mm.e.g()` in ≤1.8.54.23, `om.e.g()` in 1.8.55.6 — the
 *    obfuscated slot moves between builds) → false. SmartThings picks its login flow from this:
 *    true routes to the on-device Samsung Account (which validates the APK signing certificate and so
 *    rejects a Morphe-resigned app), false routes to the "Ged" web flow at account.samsung.com that
 *    authenticates the *user*, not the signature. Forcing false makes a Samsung phone take the web
 *    path — the exact flow Pixel users already use to sign in, onboard, and read the key.
 *
 * 2. `com.osp.app.signin.sasdk.common.Util.isStandAloneSaAppInstalled(Context)` → false. Within that
 *    web flow, the bundled Samsung Account SDK still hands off to the Samsung Account app's
 *    `WebSdkActivity` when it is installed (every Galaxy) — and that activity signature-checks the
 *    caller and finishes ("Calling package has not available signature"). Forcing this false makes
 *    the SDK open the browser Custom Tab instead, the same branch non-Samsung devices use, which
 *    authenticates the user and completes.
 *
 * 3. `connectionsupport.util.a.e(Context)` → false. Once signed in, opening a device loads the web
 *    plugin, which reads a "high contrast keyboard" flag from Samsung Keyboard's provider — guarded
 *    by a signature permission a re-signed app can't hold, so the query throws `SecurityException`
 *    and crashes the plugin process. Forcing this false skips that read (the flag only toggles a
 *    cosmetic), so devices open normally.
 *
 * On by default, alongside "Allow install on Samsung phones". On non-Samsung phones all three nudges
 * are no-ops (the Samsung gate is already false, there is no Samsung Account app to hand off to, and
 * the skipped read is cosmetic), so it is harmless there. Confirmed working on Galaxy S23 / S25+ and
 * on LineageOS.
 */
@Suppress("unused")
val samsungLoginPatch = patch(
    name = "Use web login on Samsung phones",
    description = "Lets the re-signed app sign in and open devices on a Samsung phone: forces the " +
        "non-Samsung web Samsung Account login and skips Samsung signature-protected calls the " +
        "re-signed app can't make. On by default, together with \"Allow install on Samsung phones\"; " +
        "a no-op on non-Samsung phones.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_SMARTTHINGS)

    execute {
        // (1) "is this a Samsung device" gate → false, so sign-in takes the Ged web path instead of native.
        // The obfuscated slot holding it moves between builds; try each known slot in order and
        // fail closed if none match.
        val isSamsungGate = IsSamsungDeviceFingerprintMm.methodOrNull
            ?: IsSamsungDeviceFingerprintOm.methodOrNull
            ?: throw IsSamsungDeviceFingerprintOm.patchException()
        isSamsungGate.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return v0
            """,
        )
        // (2) isStandAloneSaAppInstalled() → false, so the Samsung Account SDK opens the browser
        // Custom Tab instead of the Samsung Account app's signature-checking WebSdkActivity.
        SaSdkStandAloneAppFingerprint.method.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return v0
            """,
        )
        // (3) connectionsupport.util.a.e() → false, skipping the Samsung Keyboard provider query that
        // throws SecurityException and crashes the device web plugin on open.
        KeyboardSettingsQueryFingerprint.method.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return v0
            """,
        )
    }
}
