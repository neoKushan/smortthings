package biz.kushan.ltkey.patches

import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import biz.kushan.ltkey.patches.shared.Constants.COMPATIBILITY_SMARTTHINGS
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Opt-in fix for installing the patched app on Samsung phones.
 *
 * SmartThings' manifest *declares* several custom permissions that are already owned by Samsung's
 * own pre-installed apps — e.g. `com.sec.android.permission.PERSONAL_MEDIA`
 * (`com.samsung.android.allshare.service.mediashare`) and
 * `com.android.systemui.qs.permission.ST_QUICK_CONTROL` (SystemUI). Android refuses to install a
 * differently-signed APK that re-declares a permission another package already owns
 * (`INSTALL_FAILED_DUPLICATE_PERMISSION`), so the patched build will not install on a Samsung phone.
 * Non-Samsung phones do not ship those apps, so they install fine without this patch.
 *
 * This removes the foreign `<permission>` *declarations* (every one whose name is not in the app's
 * own `com.samsung.android.oneconnect` namespace). The app can still `<uses-permission>` them — using
 * a permission another package defines is allowed; only re-defining one is not. The app's own
 * permissions are left untouched, since redeclaring the same package's permissions never conflicts.
 *
 * On by default: Samsung phones cannot install the patched app without it, and on non-Samsung phones
 * it only strips foreign-namespace permission *declarations* the app cannot use there anyway, so it
 * is a harmless no-op. This matches the default-on "Fix device discovery on Samsung phones" fix.
 */
@Suppress("unused")
val samsungInstallPatch = patch(
    name = "Allow install on Samsung phones",
    description = "Removes duplicate permission declarations that block installing the patched app " +
        "on Samsung phones (INSTALL_FAILED_DUPLICATE_PERMISSION). On by default; on non-Samsung " +
        "phones it only strips foreign-namespace declarations the app can't use anyway, so it is a " +
        "harmless no-op.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_SMARTTHINGS)

    execute {
        document("AndroidManifest.xml").use { document ->
            val permissions = document.getElementsByTagName("permission")

            // Collect first: the NodeList is live, so removing during iteration would shift it.
            val foreign = ArrayList<Node>()
            for (i in 0 until permissions.length) {
                val element = permissions.item(i) as? Element ?: continue
                val name = element.getAttribute("android:name")
                if (name.isNotEmpty() && !name.startsWith("com.samsung.android.oneconnect")) {
                    foreign.add(element)
                }
            }

            foreign.forEach { it.parentNode?.removeChild(it) }
        }
    }
}
