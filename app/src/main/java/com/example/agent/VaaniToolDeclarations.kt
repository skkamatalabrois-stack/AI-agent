package com.example.agent

import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.Tool

object VaaniToolDeclarations {

    val openAppDeclaration = FunctionDeclaration(
        name = "open_any_mobile_app",
        description = "Find and open any installed Android app on the user's phone by app name, Hindi/Hinglish alias, or package name (e.g. WhatsApp, YouTube, Instagram, Chrome, Camera, Settings, Maps, Spotify).",
        parameters = mapOf(
            "app_name" to Schema.string(
                description = "The app name or alias mentioned by the user (e.g. 'whatsapp', 'youtube', 'instagram', 'settings', 'camera')."
            )
        )
    )

    val listAppsDeclaration = FunctionDeclaration(
        name = "list_installed_apps",
        description = "List installed launchable apps on the user's Android device, optionally filtered by a search keyword.",
        parameters = mapOf(
            "filter" to Schema.string(
                description = "Optional keyword to filter app names.",
                nullable = true
            )
        ),
        optionalParameters = listOf("filter")
    )

    val commentInstagramDeclaration = FunctionDeclaration(
        name = "comment_on_instagram_video",
        description = "Prepare to open an Instagram video/reel (yours, a friend's, or brother's) and post a comment. Always requires explicit user confirmation in the UI before executing.",
        parameters = mapOf(
            "target_relation" to Schema.string(
                description = "Whose video it is, e.g. 'Mera video', 'Dost ka video', 'Bhai ka video'."
            ),
            "target_username" to Schema.string(
                description = "Instagram username/handle if provided by the user or known from Yaad Shakti memory, otherwise empty string.",
                nullable = true
            ),
            "video_identifier" to Schema.string(
                description = "Video URL or description/keyword to identify the video, otherwise empty string.",
                nullable = true
            ),
            "comment_text" to Schema.string(
                description = "The exact comment text to post on the Instagram video."
            )
        ),
        optionalParameters = listOf("target_username", "video_identifier")
    )

    val saveMemoryDeclaration = FunctionDeclaration(
        name = "save_memory",
        description = "Save an important fact, user preference, contact/Instagram handle, or reminder into the user's persistent Yaad Shakti cloud memory.",
        parameters = mapOf(
            "content" to Schema.string(
                description = "Concise fact or reminder to remember (e.g. 'User name is Rahul', 'Brother Instagram handle is @rohit_k')."
            ),
            "category" to Schema.enumeration(
                values = listOf("FACT", "PREFERENCE", "CONTACT", "REMINDER"),
                description = "Memory category."
            )
        )
    )

    val recallMemoriesDeclaration = FunctionDeclaration(
        name = "recall_memories",
        description = "Retrieve saved Yaad Shakti memories for the user, optionally filtered by keyword.",
        parameters = mapOf(
            "query" to Schema.string(
                description = "Optional search keyword to filter memories.",
                nullable = true
            )
        ),
        optionalParameters = listOf("query")
    )

    val forgetMemoryDeclaration = FunctionDeclaration(
        name = "forget_memory",
        description = "Delete/forget saved memories from Yaad Shakti matching a keyword when the user asks to forget something.",
        parameters = mapOf(
            "keyword" to Schema.string(
                description = "Keyword matching the memory to delete."
            )
        )
    )

    val allTools: List<Tool> = listOf(
        Tool.functionDeclarations(
            listOf(
                openAppDeclaration,
                listAppsDeclaration,
                commentInstagramDeclaration,
                saveMemoryDeclaration,
                recallMemoriesDeclaration,
                forgetMemoryDeclaration
            )
        )
    )
}
