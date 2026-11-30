/*
 * Settings for the upstreams the widgets read, gathered into one value.
 *
 * These used to be top-level `private val x = System.getenv(…)` in each widget file. That reads
 * well, but it fixes the value when the class loads, so a test could not say "Steam is configured"
 * or "Uptime Kuma is not" — and the widgets took different branches on a laptop (keys present) and
 * in CI (keys absent). As a data class registered in plugins/Dependencies.kt, a test supplies its
 * own instance and production calls [fromEnv] once.
 */
package dev.michaellamb.tutorial.widgets

data class IntegrationConfig(
    val letterboxdUsername: String = "michaellamb",
    val steamApiKey: String? = null,
    val steamId: String? = null,
    val kumaBaseUrl: String = "https://status.michaellamb.dev",
    val kumaSlug: String? = null,
    val githubUser: String = "michaellambgelo",
    val githubToken: String? = null,
) {
    val steamConfigured: Boolean get() = steamApiKey != null && steamId != null

    companion object {
        fun fromEnv(env: (String) -> String? = System::getenv): IntegrationConfig {
            fun read(name: String): String? = env(name)?.takeIf { it.isNotBlank() }
            val defaults = IntegrationConfig()
            return IntegrationConfig(
                letterboxdUsername = read("LETTERBOXD_USERNAME") ?: defaults.letterboxdUsername,
                steamApiKey = read("STEAM_API_KEY"),
                steamId = read("STEAM_ID"),
                kumaBaseUrl = read("UPTIME_KUMA_BASE_URL") ?: defaults.kumaBaseUrl,
                kumaSlug = read("UPTIME_KUMA_STATUS_SLUG"),
                githubUser = read("GITHUB_USERNAME") ?: defaults.githubUser,
                githubToken = read("GITHUB_TOKEN"),
            )
        }
    }
}
