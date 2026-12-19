package dev.orev7s.pillarbox.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

data class AppEntry(
    val pkg: String,
    val label: String,
    val icon: ImageBitmap?,
    val system: Boolean
)

object AppInventory {

    private const val ICON_PX = 112

    fun load(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()
        val result = ArrayList<AppEntry>(resolved.size)

        for (info in resolved) {
            val activity = info.activityInfo ?: continue
            val app = activity.applicationInfo ?: continue
            val pkg = activity.packageName ?: continue
            if (pkg == context.packageName || !Config.validRule(pkg, Ratios.DEFAULT) || !seen.add(pkg)) continue
            // An app may be removed mid-query, or publish a broken icon resource.
            val label = packageResource { pm.getApplicationLabel(app).toString() }
                ?.takeUnless { it.isBlank() } ?: pkg
            val icon = packageResource { pm.getApplicationIcon(app).render(ICON_PX) }
            val system = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            result.add(AppEntry(pkg, label, icon, system))
        }

        return result.sortedWith(compareBy<AppEntry> { it.system }.thenBy { it.label.lowercase() }.thenBy { it.pkg })
    }

    private inline fun <T> packageResource(load: () -> T): T? = try {
        load()
    } catch (_: RuntimeException) {
        null
    }

    private fun Drawable.render(size: Int): ImageBitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val previous = Rect(bounds)
        try {
            setBounds(0, 0, size, size)
            draw(canvas)
        } finally {
            bounds = previous
        }
        return bitmap.asImageBitmap()
    }
}
