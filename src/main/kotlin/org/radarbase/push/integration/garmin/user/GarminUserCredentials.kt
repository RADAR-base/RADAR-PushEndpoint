package org.radarbase.push.integration.garmin.user

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant

/** Access token of a Garmin user, as returned by the RADAR-Rest-Source-Auth `users/{id}/token` endpoint. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class GarminUserCredentials(
    @param:JsonProperty("accessToken") val accessToken: String,
    @param:JsonProperty("expiresAt") val expiresAt: Instant? = null,
)
