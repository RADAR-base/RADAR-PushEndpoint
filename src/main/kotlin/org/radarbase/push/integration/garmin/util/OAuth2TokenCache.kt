package org.radarbase.push.integration.garmin.util

import org.radarbase.push.integration.garmin.user.OAuth2UserCredentials
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Caches the OAuth2 access tokens that RADAR-Rest-Source-Auth hands out for Garmin users.
 *
 * A token is reused until [expiryMargin] before it expires, and for at most [maxCacheDuration].
 * The limit matters for users who connected with OAuth1: RADAR-Rest-Source-Auth stores their token
 * with an expiry about 68 years ahead, and replaces it when it exchanges it for an OAuth2 token.
 */
class OAuth2TokenCache(
    private val expiryMargin: Duration = Duration.ofMinutes(2),
    private val maxCacheDuration: Duration = Duration.ofHours(1),
) {
    private val map = ConcurrentHashMap<String, CachedToken>()

    /** Returns the cached token of the user, or calls [fetch] and caches its result. */
    fun getOrFetchToken(key: String, fetch: () -> OAuth2UserCredentials): String {
        map[key]?.takeIf { Instant.now().isBefore(it.validUntil) }?.let { return it.accessToken }

        // Fetched outside the map, so a slow request never blocks the entries of other users.
        val credentials = fetch()
        val now = Instant.now()
        val validUntil = credentials.expiresAt
            ?.minus(expiryMargin)
            ?.coerceAtMost(now.plus(maxCacheDuration))
            ?: now
        map[key] = CachedToken(credentials.accessToken, validUntil)
        return credentials.accessToken
    }

    private data class CachedToken(val accessToken: String, val validUntil: Instant)
}
