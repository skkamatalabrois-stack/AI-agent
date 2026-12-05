package com.example.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

data class InstagramActionResult(
    val success: Boolean,
    val openedInApp: Boolean,
    val message: String
)

class InstagramAssistant(private val context: Context) {

    companion object {
        private const val INSTAGRAM_PACKAGE = "com.instagram.android"
    }

    fun executeCommentPreparation(
        targetRelation: String,
        targetUsername: String,
        videoIdentifier: String,
        commentText: String
    ): InstagramActionResult {
        if (commentText.isBlank()) {
            return InstagramActionResult(
                success = false,
                openedInApp = false,
                message = "Comment text khaali hai. Kripya comment likhne ke liye sandesh dein."
            )
        }

        // Copy comment text to clipboard for safe 1-tap paste inside Instagram
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Vaani Instagram Comment", commentText))

        val cleanHandle = targetUsername.trim().removePrefix("@").replace(" ", "")
        val targetUri = resolveInstagramUri(cleanHandle, videoIdentifier.trim())

        val isInstaInstalled = isPackageInstalled(INSTAGRAM_PACKAGE)

        return try {
            val viewIntent = Intent(Intent.ACTION_VIEW, targetUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (isInstaInstalled) {
                    setPackage(INSTAGRAM_PACKAGE)
                }
            }

            if (viewIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(viewIntent)
                buildSuccessResult(
                    openedInApp = isInstaInstalled,
                    targetRelation = targetRelation,
                    cleanHandle = cleanHandle,
                    commentText = commentText
                )
            } else if (isInstaInstalled) {
                val fallbackLaunch = context.packageManager.getLaunchIntentForPackage(INSTAGRAM_PACKAGE)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (fallbackLaunch != null) {
                    context.startActivity(fallbackLaunch)
                    buildSuccessResult(
                        openedInApp = true,
                        targetRelation = targetRelation,
                        cleanHandle = cleanHandle,
                        commentText = commentText
                    )
                } else {
                    openInBrowser(targetUri, targetRelation, cleanHandle, commentText)
                }
            } else {
                openInBrowser(targetUri, targetRelation, cleanHandle, commentText)
            }
        } catch (e: Exception) {
            InstagramActionResult(
                success = false,
                openedInApp = false,
                message = "Instagram kholne mein samasya aayi (${e.localizedMessage}). Comment clipboard par copy ho chuka hai."
            )
        }
    }

    private fun openInBrowser(
        uri: Uri,
        targetRelation: String,
        cleanHandle: String,
        commentText: String
    ): InstagramActionResult {
        return try {
            val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (browserIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(browserIntent)
                buildSuccessResult(
                    openedInApp = false,
                    targetRelation = targetRelation,
                    cleanHandle = cleanHandle,
                    commentText = commentText
                )
            } else {
                InstagramActionResult(
                    success = false,
                    openedInApp = false,
                    message = "Device par Instagram app ya web browser uplabdh nahi hai. Comment clipboard par copy kar diya gaya hai."
                )
            }
        } catch (e: Exception) {
            InstagramActionResult(
                success = false,
                openedInApp = false,
                message = "Browser se Instagram nahi khul saka: ${e.localizedMessage}"
            )
        }
    }

    private fun buildSuccessResult(
        openedInApp: Boolean,
        targetRelation: String,
        cleanHandle: String,
        commentText: String
    ): InstagramActionResult {
        val where = if (openedInApp) "Instagram app" else "Instagram web browser"
        val targetLabel = buildString {
            if (targetRelation.isNotBlank()) append(targetRelation)
            if (cleanHandle.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append("(@$cleanHandle)")
            }
            if (isEmpty()) append("target video")
        }
        return InstagramActionResult(
            success = true,
            openedInApp = openedInApp,
            message = "$where $targetLabel ke liye khol diya gaya hai aur aapka comment \"$commentText\" clipboard par copy ho gaya hai. Android security niyamon ke kaaran background auto-posting allowed nahi hai—bas video ke comment box mein Paste karke Post dabayein."
        )
    }

    private fun resolveInstagramUri(cleanHandle: String, videoIdentifier: String): Uri {
        if (videoIdentifier.startsWith("http://", ignoreCase = true) ||
            videoIdentifier.startsWith("https://", ignoreCase = true)
        ) {
            return Uri.parse(videoIdentifier)
        }
        if (cleanHandle.isNotBlank()) {
            return Uri.parse("https://www.instagram.com/$cleanHandle/")
        }
        return Uri.parse("https://www.instagram.com/reels/")
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(pkg, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
