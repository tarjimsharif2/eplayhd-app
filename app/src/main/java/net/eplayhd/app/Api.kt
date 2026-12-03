package net.eplayhd.app

/**
 * Base URL for the app's own API (device registration, update
 * checks). This lives on my.eplayhd.net, NOT on eplayhd.net: the
 * endpoints were deployed there and eplayhd.net must not be touched.
 * The WebView itself still loads https://eplayhd.net/.
 */
object Api {
    const val BASE_URL = "https://my.eplayhd.net/api/app/"

    /** Read-only home feed (banners, matches, events, previews). */
    const val FEED_URL = "https://my.eplayhd.net/api/feed/"
}
