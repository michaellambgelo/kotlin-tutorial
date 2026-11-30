package dev.michaellamb.tutorial

import java.util.Properties

object BuildInfo {
    /**
     * Different every time the process starts. `version` is the same string across deploys, so it
     * cannot tell a page whether the server behind it has been replaced; this can. Used by
     * /signage to reload itself once after a deploy (signage/SignageRoutes.kt).
     */
    val startId: String = java.util.UUID.randomUUID().toString().take(8)

    val version: String by lazy {
        BuildInfo::class.java.classLoader
            .getResourceAsStream("version.properties")
            ?.use { stream ->
                Properties().apply { load(stream) }.getProperty("version")
            } ?: "unknown"
    }
}
