package com.example.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import com.example.model.InstalledAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.min

sealed interface AppLaunchResult {
    data class Launched(val appName: String, val packageName: String, val message: String) : AppLaunchResult
    data class Ambiguous(val query: String, val candidates: List<InstalledAppInfo>) : AppLaunchResult
    data class NotFound(val query: String, val suggestions: List<InstalledAppInfo>) : AppLaunchResult
    data class Error(val message: String) : AppLaunchResult
}

class MobileAppLauncher(private val context: Context) {

    private val aliasPackageMap: Map<String, List<String>> = mapOf(
        "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "watsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "wa" to listOf("com.whatsapp"),
        "youtube" to listOf("com.google.android.youtube", "com.google.android.apps.youtube.music"),
        "yt" to listOf("com.google.android.youtube"),
        "yt music" to listOf("com.google.android.apps.youtube.music"),
        "instagram" to listOf("com.instagram.android"),
        "insta" to listOf("com.instagram.android"),
        "ig" to listOf("com.instagram.android"),
        "chrome" to listOf("com.android.chrome"),
        "browser" to listOf("com.android.chrome", "org.mozilla.firefox", "com.sec.android.app.sbrowser"),
        "camera" to listOf("com.android.camera", "com.android.camera2", "com.google.android.GoogleCamera", "com.sec.android.app.camera"),
        "cam" to listOf("com.android.camera", "com.android.camera2", "com.google.android.GoogleCamera"),
        "settings" to listOf("com.android.settings"),
        "setting" to listOf("com.android.settings"),
        "phone" to listOf("com.google.android.dialer", "com.android.dialer", "com.samsung.android.dialer"),
        "dialer" to listOf("com.google.android.dialer", "com.android.dialer"),
        "call" to listOf("com.google.android.dialer", "com.android.dialer"),
        "messages" to listOf("com.google.android.apps.messaging", "com.android.messaging", "com.samsung.android.messaging"),
        "message" to listOf("com.google.android.apps.messaging", "com.android.messaging"),
        "sms" to listOf("com.google.android.apps.messaging", "com.android.messaging"),
        "maps" to listOf("com.google.android.apps.maps"),
        "google maps" to listOf("com.google.android.apps.maps"),
        "map" to listOf("com.google.android.apps.maps"),
        "spotify" to listOf("com.spotify.music"),
        "gaana" to listOf("com.spotify.music", "com.gaana", "com.jio.media.jiobeats"),
        "music" to listOf("com.spotify.music", "com.google.android.apps.youtube.music"),
        "telegram" to listOf("org.telegram.messenger", "org.thunderdog.challegram"),
        "tg" to listOf("org.telegram.messenger"),
        "gmail" to listOf("com.google.android.gm"),
        "mail" to listOf("com.google.android.gm"),
        "email" to listOf("com.google.android.gm"),
        "photos" to listOf("com.google.android.apps.photos"),
        "gallery" to listOf("com.google.android.apps.photos", "com.sec.android.gallery3d", "com.miui.gallery"),
        "clock" to listOf("com.google.android.deskclock", "com.android.deskclock"),
        "alarm" to listOf("com.google.android.deskclock", "com.android.deskclock"),
        "calculator" to listOf("com.google.android.calculator", "com.android.calculator2"),
        "calc" to listOf("com.google.android.calculator", "com.android.calculator2"),
        "calendar" to listOf("com.google.android.calendar", "com.android.calendar"),
        "play store" to listOf("com.android.vending"),
        "playstore" to listOf("com.android.vending"),
        "store" to listOf("com.android.vending"),
        "facebook" to listOf("com.facebook.katana", "com.facebook.lite"),
        "fb" to listOf("com.facebook.katana", "com.facebook.lite"),
        "snapchat" to listOf("com.snapchat.android"),
        "paytm" to listOf("net.one97.paytm"),
        "phonepe" to listOf("com.phonepe.app"),
        "gpay" to listOf("com.google.android.apps.nbu.paisa.user"),
        "google pay" to listOf("com.google.android.apps.nbu.paisa.user"),
        "amazon" to listOf("in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping"),
        "flipkart" to listOf("com.flipkart.android"),
        "files" to listOf("com.google.android.apps.nbu.files", "com.android.documentsui"),
        "contacts" to listOf("com.google.android.contacts", "com.android.contacts")
    )

    private val hindiKeywordReplacements = mapOf(
        "तस्वीर" to "photos",
        "फोटो" to "photos",
        "कैमरा" to "camera",
        "सेटिंग" to "settings",
        "सेटिंग्स" to "settings",
        "फ़ोन" to "phone",
        "फोन" to "phone",
        "मैसेज" to "messages",
        "संदेश" to "messages",
        "मैप" to "maps",
        "नक्शा" to "maps",
        "गाना" to "music",
        "संगीत" to "music",
        "घड़ी" to "clock",
        "अलार्म" to "alarm",
        "कैलकुलेटर" to "calculator",
        "कैलेंडर" to "calendar",
        "ब्राउज़र" to "chrome",
        "व्हाट्सएप" to "whatsapp",
        "इंस्टाग्राम" to "instagram",
        "यूट्यूब" to "youtube"
    )

    suspend fun getInstalledLaunchableApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                launcherIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }

        resolveInfos
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                if (label.isBlank()) null else InstalledAppInfo(appName = label, packageName = pkg)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.appName.lowercase(Locale.ROOT) }
    }

    suspend fun openApp(rawQuery: String): AppLaunchResult {
        val cleanedQuery = normalizeQuery(rawQuery)
        if (cleanedQuery.isBlank()) {
            return AppLaunchResult.Error("App ka naam khaali hai. Kripya app ka naam batayein.")
        }

        val installed = getInstalledLaunchableApps()

        // 1. Direct package name match
        installed.firstOrNull { it.packageName.equals(cleanedQuery, ignoreCase = true) }?.let {
            return launchPackage(it.packageName, it.appName)
        }

        // 2. Exact case-insensitive app name match
        installed.firstOrNull { it.appName.equals(cleanedQuery, ignoreCase = true) }?.let {
            return launchPackage(it.packageName, it.appName)
        }

        // 3. Alias mapping match against installed apps
        val aliasPackages = aliasPackageMap[cleanedQuery].orEmpty()
        for (pkg in aliasPackages) {
            val found = installed.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }
            if (found != null) {
                return launchPackage(found.packageName, found.appName)
            }
        }

        // 4. Substring / prefix match across installed app names
        val substringMatches = installed.filter { app ->
            val nameLower = app.appName.lowercase(Locale.ROOT)
            val pkgLower = app.packageName.lowercase(Locale.ROOT)
            nameLower.contains(cleanedQuery) ||
                cleanedQuery.contains(nameLower) ||
                pkgLower.endsWith(".$cleanedQuery")
        }

        if (substringMatches.size == 1) {
            val match = substringMatches.first()
            return launchPackage(match.packageName, match.appName)
        } else if (substringMatches.size > 1) {
            val exactPrefix = substringMatches.firstOrNull {
                it.appName.lowercase(Locale.ROOT).startsWith(cleanedQuery)
            }
            if (exactPrefix != null && substringMatches.count {
                    it.appName.lowercase(Locale.ROOT).startsWith(cleanedQuery)
                } == 1
            ) {
                return launchPackage(exactPrefix.packageName, exactPrefix.appName)
            }
            return AppLaunchResult.Ambiguous(rawQuery, substringMatches.take(5))
        }

        // 5. Fuzzy Levenshtein distance match
        val fuzzyRanked = installed
            .map { app ->
                val target = app.appName.lowercase(Locale.ROOT)
                val dist = levenshtein(cleanedQuery, target)
                val maxLen = maxOf(cleanedQuery.length, target.length).coerceAtLeast(1)
                val score = 1.0 - (dist.toDouble() / maxLen)
                app to score
            }
            .filter { it.second >= 0.52 }
            .sortedByDescending { it.second }

        if (fuzzyRanked.isNotEmpty()) {
            val top = fuzzyRanked.first()
            if (top.second >= 0.72) {
                return launchPackage(top.first.packageName, top.first.appName)
            }
            return AppLaunchResult.Ambiguous(rawQuery, fuzzyRanked.take(4).map { it.first })
        }

        // 6. System Intent fallback for Settings / Camera / Phone Dialer
        val systemFallback = trySystemIntentFallback(cleanedQuery)
        if (systemFallback != null) {
            return systemFallback
        }

        return AppLaunchResult.NotFound(rawQuery, installed.take(8))
    }

    fun launchPackage(packageName: String, displayName: String): AppLaunchResult {
        return try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                AppLaunchResult.Launched(
                    appName = displayName,
                    packageName = packageName,
                    message = "$displayName ($packageName) khol diya gaya hai."
                )
            } else {
                AppLaunchResult.Error("$displayName launch intent nahi mila.")
            }
        } catch (e: Exception) {
            AppLaunchResult.Error("$displayName kholne mein samasya aayi: ${e.localizedMessage}")
        }
    }

    private fun trySystemIntentFallback(query: String): AppLaunchResult? {
        val (action, label) = when (query) {
            "settings", "setting" -> Settings.ACTION_SETTINGS to "Settings"
            "camera", "cam" -> MediaStore.ACTION_IMAGE_CAPTURE to "Camera"
            "phone", "dialer", "call" -> Intent.ACTION_DIAL to "Phone Dialer"
            else -> return null
        }
        return try {
            val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                AppLaunchResult.Launched(label, action, "$label khol diya gaya hai.")
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeQuery(raw: String): String {
        var text = raw.trim().lowercase(Locale.ROOT)
        hindiKeywordReplacements.forEach { (hi, en) ->
            if (text.contains(hi)) {
                text = text.replace(hi, en)
            }
        }
        val noiseWords = listOf(
            "app", "application", "kholo", "khol", "do", "chalu", "karo", "chalao",
            "open", "launch", "start", "please", "mere", "phone", "mein", "me", "the"
        )
        val tokens = text.split(Regex("\\s+")).filter { token ->
            token.isNotBlank() && (token !in noiseWords || text.trim() == "phone")
        }
        return if (tokens.isEmpty()) text else tokens.joinToString(" ")
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j
        for (i in 1..m) {
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[i][j] = min(
                    min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                    dp[i - 1][j - 1] + cost
                )
            }
        }
        return dp[m][n]
    }
}
