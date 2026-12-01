/*
 * Copyright 2026 King's College London
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.radarbase.push.integration.google.service

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jakarta.inject.Named
import jakarta.ws.rs.core.Context
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.apache.avro.generic.IndexedRecord
import org.radarbase.gateway.Config
import org.radarbase.gateway.kafka.ProducerPool
import org.radarbase.push.integration.common.auth.DelegatedAuthValidator.Companion.GOOGLE_HEALTH_QUALIFIER
import org.radarbase.googlehealth.user.User
import org.radarbase.googlehealth.converter.GoogleHealthActivityLevelAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthDailyRestingHeartRateAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthDailySleepTemperatureDerivationsAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthElectrocardiogramAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthExerciseAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthFloorsAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthHeartRateAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthHeartRateVariabilityAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthIrregularRhythmNotificationAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthOxygenSaturationAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthRespiratoryRateSleepSummaryAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthSedentaryPeriodAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthSleepClassicAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthSleepStageAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthStepsAvroConverter
import org.radarbase.googlehealth.converter.GoogleHealthTotalCaloriesAvroConverter
import org.radarbase.push.integration.garmin.util.RedisHolder
import org.radarbase.push.integration.garmin.util.RedisRemoteLockManager
import org.radarbase.push.integration.garmin.util.offset.OffsetRedisPersistence
import org.radarbase.push.integration.garmin.util.offset.UserRoute
import org.radarbase.push.integration.garmin.util.offset.UserRouteOffset
import org.radarbase.googlehealth.exception.TransientGoogleHealthException
import org.radarbase.googlehealth.exception.UserNotAuthorizedException
import org.radarbase.googlehealth.model.GoogleHealthPing
import org.radarbase.googlehealth.model.PingInterval
import org.radarbase.googlehealth.user.GoogleHealthUserRepository
import org.radarbase.push.integration.google.util.GoogleHealthCivilFilter
import org.radarbase.push.integration.google.util.GoogleHealthPingDedup
import org.radarbase.push.integration.google.tcx.TcxAvroConverter
import org.radarbase.push.integration.google.tcx.TcxParser
import org.radarbase.push.integration.google.user.GoogleHealthServiceUserRepository
import org.slf4j.LoggerFactory
import redis.clients.jedis.params.SetParams
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

class GoogleHealthApiService(
    @param:Named(GOOGLE_HEALTH_QUALIFIER) @param:Context private val userRepository: GoogleHealthUserRepository,
    @param:Context private val producerPool: ProducerPool,
    @param:Context private val httpClient: OkHttpClient,
    @param:Context private val config: Config,
    @param:Context private val offsets: OffsetRedisPersistence,
    @param:Context private val redisHolder: RedisHolder,
) {
    private val googleConfig = config.pushIntegration.googlehealth
    private val objectMapper: ObjectMapper = jacksonObjectMapper().registerModule(JavaTimeModule())
    private val executor: ExecutorService = Executors.newFixedThreadPool(
        (Runtime.getRuntime().availableProcessors() * 2).coerceAtLeast(2),
    )
    private val dedup = GoogleHealthPingDedup(ttl = DEDUP_TTL)
    private val userSemaphores = ConcurrentHashMap<String, Semaphore>()
    private val catchUpLocks = RedisRemoteLockManager(
        redisHolder, googleConfig.backfill.redis.lockPrefix, CATCH_UP_LOCK_TTL,
    )
    private val pendingPings = ConcurrentHashMap<String, MutableList<GoogleHealthPing>>()
    private val userZones = ConcurrentHashMap<String, CachedZone>()
    private val apiBaseUrl: HttpUrl = normalizedBaseUrl(googleConfig.apiBaseUrl)

    private val converters: Map<String, List<GoogleHealthAvroConverter>> = buildConverters()

    private val nonSubscribedTypes: List<String> = googleConfig.effectiveEnabledDataTypes.filter {
        it !in googleConfig.triggerDataTypes && it !in NON_CHUNKED_TYPES
    }

    /**
     * Queues the new intervals of a push per user. A push holds up to 99 notifications (Google's
     * batch limit), possibly all of one user, and Google splits one sync into several pushes. Each
     * user has at most one task in the shared pool, which works through that user's queue, so one
     * user's sync cannot fill the pool while other users wait. The task resolves the user and runs
     * catch-up once per round instead of once per notification.
     */
    fun handlePings(pings: List<GoogleHealthPing>) {
        freshPings(pings).groupBy { it.healthUserId }.forEach { (healthUserId, userPings) ->
            var startTask = false
            pendingPings.compute(healthUserId) { _, pending ->
                (pending ?: mutableListOf<GoogleHealthPing>().also { startTask = true })
                    .apply { addAll(userPings) }
            }
            if (startTask) executor.submit { drainPings(healthUserId) }
        }
    }

    /**
     * Processes the user's queued PINGs until the queue is empty, then removes it, so the next push
     * starts a new task. The queue stays in the map while the task runs, which tells [handlePings]
     * to only add to it.
     */
    private fun drainPings(healthUserId: String) {
        while (true) {
            var round: List<GoogleHealthPing> = emptyList()
            pendingPings.compute(healthUserId) { _, pending ->
                round = pending.orEmpty().toList()
                if (round.isEmpty()) null else mutableListOf()
            }
            if (round.isEmpty()) return
            try {
                fetchAllForUser(healthUserId, round)
            } catch (ex: Throwable) {
                logger.error("Unhandled error while processing PING for user {}", healthUserId, ex)
            }
        }
    }

    /**
     * The PINGs with only the intervals not seen within [DEDUP_TTL], without PINGs left empty.
     * Deletions are dropped: fetching would only miss the deleted data, and they are not forwarded.
     */
    private fun freshPings(pings: List<GoogleHealthPing>): List<GoogleHealthPing> {
        pings.filter { it.intervals.isEmpty() }.forEach {
            logger.info("Ignoring PING with no intervals for user {}", it.healthUserId)
        }
        val (deletions, upserts) = pings.partition { it.operation == DELETE_OPERATION }
        deletions.forEach {
            logger.info(
                "Ignoring DELETE notification for user {} dataType={}",
                it.healthUserId, it.dataType,
            )
        }
        val keyed = upserts.map { ping ->
            ping to ping.intervals.map { dedupKeyFor(ping.healthUserId, ping.dataType, it) }
        }
        val claimed = claimDedupKeys(keyed.flatMap { it.second }).iterator()
        return keyed.mapNotNull { (ping, keys) ->
            val freshIntervals = ping.intervals.zip(keys).filter { (_, key) ->
                claimed.next().also { isNew ->
                    if (!isNew) logger.info(
                        "Skipping duplicate PING interval {} for user {}", key, ping.healthUserId
                    )
                }
            }.map { it.first }
            if (freshIntervals.isEmpty()) null else ping.copy(intervals = freshIntervals)
        }
    }

    /**
     * Claims the keys in Redis, so a repeat that Google delivers to another replica is dropped too.
     * Without Redis it falls back to this instance's memory: a repeated fetch only sends records
     * twice, while dropping a notification would lose data.
     */
    private fun claimDedupKeys(keys: List<String>): List<Boolean> {
        if (keys.isEmpty()) return emptyList()
        return try {
            redisHolder.execute { redis ->
                redis.pipelined().use { pipeline ->
                    val replies = keys.map {
                        pipeline.set(DEDUP_KEY_PREFIX + it, "1", DEDUP_SET_PARAMS)
                    }
                    pipeline.sync()
                    replies.map { it.get() != null }
                }
            }
        } catch (ex: IOException) {
            logger.warn(
                "Redis unavailable for Google Health dedup, using local memory: {}", ex.toString(),
            )
            keys.map { dedup.claim(it) }
        }
    }

    private fun fetchAllForUser(healthUserId: String, pings: List<GoogleHealthPing>) {
        val user = resolveUser(healthUserId) ?: return
        if (!user.isAuthorized) {
            logger.info("Skipping PING for unauthorized user {}", user.id)
            return
        }

        for (ping in pings) {
            for (interval in ping.intervals) {
                logger.info(
                    "Google Health ping for user {} dataType={} physical=[{}, {}) civil=[{}, {})",
                    user.id,
                    ping.dataType,
                    interval.physicalStartTime,
                    interval.physicalEndTime,
                    interval.civilStartTime,
                    interval.civilEndTime,
                )
            }
            if (ping.dataType !in googleConfig.effectiveEnabledDataTypes) continue
            for (interval in ping.intervals) {
                val window = widenInterval(interval)
                val civil = civilIntervalFor(ping.dataType, interval)
                if (window == null && civil == null) {
                    logger.info("Skipping Google Health interval without physicalTimeInterval: {}", interval)
                    continue
                }
                try {
                    fetchAndPublishBlocking(user, ping.dataType, window, civil)
                } catch (ex: UserNotAuthorizedException) {
                    logger.info("User {} is no longer authorized, skipping notifications", user.id)
                    return
                } catch (ex: Exception) {
                    logger.error(
                        "Failed to fetch {} for user {} interval=[{},{})",
                        ping.dataType,
                        user.userId,
                        civil?.first ?: window?.first,
                        civil?.second ?: window?.second,
                        ex,
                    )
                }
            }
        }

        if (nonSubscribedTypes.isEmpty()) return
        // Daily summaries carry a fake physical window at UTC midnight of their date, which lies
        // in the future for users east of UTC. A target in the future would store the live offset
        // there and skip the data recorded until then, so leave daily types out and stop at now.
        val target = pings.filter { timeAxisFor(it.dataType) != TimeAxis.DAILY }
            .flatMap { it.intervals }
            .mapNotNull { widenInterval(it)?.second }
            .maxOrNull()
            ?.let { minOf(it, Instant.now()) }
            ?: return
        // One catch-up at a time per user, also across replicas. Each reads the stored offset only
        // once it holds the lock, so pushes that arrive together do not fetch and publish the same
        // window twice. If another replica holds it, that one catches up and a later push goes on.
        val ran = catchUpLocks.tryRunLocked("catch-up-${user.versionedId}") {
            for (dataType in nonSubscribedTypes) {
                try {
                    catchUpFetch(user, dataType, target)
                } catch (ex: UserNotAuthorizedException) {
                    logger.info("User {} is no longer authorized, skipping catch-up", user.id)
                    break
                } catch (ex: Exception) {
                    logger.error(
                        "Catch-up fetch failed for {} user={} target={}",
                        dataType, user.versionedId, target, ex,
                    )
                }
            }
        }
        if (ran == null) logger.info("Catch-up for user={} is running elsewhere", user.versionedId)
    }

    /**
     * Advance a non-subscribed type's stored offset forward to [target], one day per iteration.
     * Advances the Redis offset after each chunk returns a 200, also an empty one, as far as
     * [offsetAfter] allows. Stops on [TransientGoogleHealthException] without advancing so
     * the next PING retries the same chunk.
     */
    private fun catchUpFetch(user: User, dataType: String, target: Instant) {
        val path = Path.of(user.versionedId)
        val route = liveRouteFor(dataType)
        val cutoff = ensureHistoricalCutoff(user)
        val storedOffset = offsets.read(user.versionedId)?.offsetsMap?.get(UserRoute(user.versionedId, route))
        // Live cursor never reaches into the historical range owned by backfill, if there's no
        // stored live offset yet (new user, or first PING on this type), start exactly at cutoff.
        val from = storedOffset?.coerceAtLeast(cutoff) ?: cutoff
        var cursor = from
        var newest: Instant? = null
        if (!cursor.isBefore(target)) return
        while (cursor.isBefore(target)) {
            val chunkEnd = minOf(cursor.plus(CATCHUP_CHUNK), target)
            try {
                val fetched = fetchAndPublishBlocking(user, dataType, cursor to chunkEnd)
                newest = listOfNotNull(newest, fetched).maxOrNull()
            } catch (ex: TransientGoogleHealthException) {
                logger.warn(
                    "Catch-up transient failure user={} type={} chunk=[{},{}). Next PING will retry.",
                    user.versionedId, dataType, cursor, chunkEnd, ex,
                )
                return
            }
            val next = offsetAfter(dataType, from, newest, chunkEnd)
            offsets.add(path, UserRouteOffset(user.versionedId, route, next))
            cursor = chunkEnd
        }
    }

    /**
     * Read or establish the user's historical-cutoff timestamp. This is the boundary between the
     * backfill service (owns `[user.startDate, cutoff]`) and the PING path (owns `[cutoff, now]`).
     * Captured lazily on first access by whichever path runs first. It is set to now, not earlier:
     * Google sends no webhook for data uploaded before the subscription existed, so only backfill
     * fetches that data, and a cutoff in the past would leave it out.
     */
    fun ensureHistoricalCutoff(user: User): Instant {
        val path = Path.of(user.versionedId)
        offsets.read(user.versionedId)?.offsetsMap?.get(UserRoute(user.versionedId, CUTOFF_ROUTE))
            ?.let { return it }
        // Backfill and catch-up can see a new user at the same moment. Claim the cutoff with
        // SET NX first, so both use the same value instead of each writing its own.
        val cutoff = redisHolder.execute { redis ->
            val key = CUTOFF_KEY_PREFIX + user.versionedId
            redis.set(key, Instant.now().toString(), CUTOFF_SET_PARAMS)
            Instant.parse(redis.get(key))
        }
        offsets.add(path, UserRouteOffset(user.versionedId, CUTOFF_ROUTE, cutoff))
        return cutoff
    }

    /**
     * The local days a backfill window of a daily-summary type covers, as midnights, or null for
     * other types. A day belongs to the window its local midnight falls in, so consecutive windows
     * never fetch the same date twice. The first is equal to the second when no midnight falls in
     * the window.
     */
    fun dailyBackfillDays(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>,
    ): Pair<LocalDateTime, LocalDateTime>? {
        if (timeAxisFor(dataType) != TimeAxis.DAILY) return null
        val zone = userZoneId(user)
        fun firstMidnightFrom(at: Instant): LocalDateTime {
            val date = at.atZone(zone).toLocalDate()
            val startsBefore = date.atStartOfDay(zone).toInstant().isBefore(at)
            val day = if (startsBefore) date.plusDays(1) else date
            return day.atStartOfDay()
        }
        return firstMidnightFrom(window.first) to firstMidnightFrom(window.second)
    }

    /**
     * A PING carries exactly one data type, and one push delivers a PING per changed type. The same
     * user and interval therefore arrive legitimately once per data type, so the type belongs in the
     * key -- without it the first type claims the interval and the rest are dropped as duplicates.
     */
    private fun dedupKeyFor(healthUserId: String, dataType: String, interval: PingInterval): String =
        "$healthUserId:$dataType:${interval.physicalStartTime}:${interval.physicalEndTime}:" +
            "${interval.civilStartTime}:${interval.civilEndTime}"

    private fun liveRouteFor(dataType: String): String = "$LIVE_ROUTE_PREFIX$dataType"

    /**
     * Fetch and publish data for a single user, data type, and time window, blocking until all
     * pages are exhausted.
     * Per-user concurrency is bounded by [MAX_CONCURRENT_PER_USER] so simultaneous PING and backfill
     * traffic for the same user cannot exceed it.
     * [civil] is only used by webhooks for daily summaries and exercise, which are then filtered by those
     * local clock times instead of [window].
     */
    fun fetchAndPublishBlocking(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>?,
        civil: Pair<LocalDateTime, LocalDateTime>? = null,
    ): Instant? {
        val perType = converters[dataType]
        if (perType.isNullOrEmpty()) {
            logger.debug("No converter registered for dataType={}", dataType)
            return null
        }
        if (civil == null && window != null && hasNoCivilRange(user, dataType, window)) {
            logger.info(
                "Skipping {} window=[{},{}) for user={}: local end is not after local start",
                dataType, window.first, window.second, user.versionedId,
            )
            return null
        }
        val sem = userSemaphores.computeIfAbsent(user.id) { Semaphore(MAX_CONCURRENT_PER_USER) }
        sem.acquire()
        try {
            var newest: Instant? = null
            var pageToken: String? = null
            val seenPageTokens = HashSet<String>()
            do {
                val response = fetchDataPoints(user, dataType, window, civil, pageToken)
                newest = listOfNotNull(newest, newestPointTime(dataType, response)).maxOrNull()
                perType.forEach { conv ->
                    val records = conv.convert(response, user)
                    if (records.isNotEmpty()) {
                        producerPool.produce(conv.topic, records)
                        logger.debug(
                            "Sent records user={} dataType={} topic={} count={}",
                            user.id, dataType, conv.topic, records.size,
                        )
                    }
                }
                if (dataType == "exercise" && googleConfig.exerciseTcxEnabled) {
                    publishExerciseTcx(user, response)
                }
                pageToken = response["nextPageToken"]?.asText()?.takeIf { it.isNotEmpty() }
                if (pageToken != null && !seenPageTokens.add(pageToken)) {
                    throw IOException("Google Health repeated a page token for user=${user.id}")
                }
            } while (pageToken != null)
            return newest
        } finally {
            sem.release()
        }
    }

    /**
     * The offset to store after fetching the window from [from] to [end].
     *
     * Most types continue at [end]. The [LATE_TYPES] have no webhook, and their data can reach
     * Google after we asked for it: SpO2 is computed after sleep, an ECG or IRN comes with the
     * next sync. They continue just after the newest point we received, so the next fetch asks
     * again for anything that arrived late. They never stay more than [MAX_LATE] behind [end],
     * so a user without such data does not read a longer and longer window.
     */
    fun offsetAfter(dataType: String, from: Instant, newest: Instant?, end: Instant): Instant {
        if (dataType !in LATE_TYPES) return end
        val justAfterNewest = newest?.plusMillis(1) ?: from
        return maxOf(justAfterNewest, from, end.minus(MAX_LATE)).coerceAtMost(end)
    }

    /** The newest time in [response], read from the same field that the filter uses. */
    private fun newestPointTime(dataType: String, response: JsonNode): Instant? {
        val field = LATE_TYPES[dataType] ?: return null
        val points = response["dataPoints"] ?: return null
        return points.mapNotNull { point ->
            // SpO2 has a sample time, ECG and IRN have an interval.
            val data = point[field]
            val time = data?.get("sampleTime")?.get("physicalTime")
                ?: data?.get("interval")?.get("startTime")
            time?.asText()?.let { runCatching { Instant.parse(it) }.getOrNull() }
        }.maxOrNull()
    }

    /**
     * Exercise is filtered by local time, and Google answers 400 when the end is not after the
     * start. A short window can do that when the clocks go back, or when it is under a second, as
     * the filter uses whole seconds. Retrying gives the same 400, and the offset would never move.
     */
    private fun hasNoCivilRange(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>,
    ): Boolean {
        if (timeAxisFor(dataType) != TimeAxis.CIVIL_INTERVAL) return false
        val civilFmt = CIVIL_DT_FMT.withZone(userZoneId(user))
        return civilFmt.format(window.second) <= civilFmt.format(window.first)
    }

    private fun fetchDataPoints(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>?,
        civil: Pair<LocalDateTime, LocalDateTime>?,
        pageToken: String?,
    ): JsonNode {
        return when (dataType) {
            "total-calories" -> rollUpDataPoints(user, dataType, requireNotNull(window), pageToken)
            "exercise", "electrocardiogram", "irregular-rhythm-notification" ->
                listDataPoints(user, dataType, window, civil, pageToken)
            else -> reconcileDataPoints(user, dataType, window, civil, pageToken)
        }
    }

    private fun listDataPoints(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>?,
        civil: Pair<LocalDateTime, LocalDateTime>?,
        pageToken: String?,
    ): JsonNode {
        val filter = buildFilterExpression(user, dataType, window, civil)
        val urlBuilder = apiBaseUrl.newBuilder().addPathSegments("users/me/dataTypes/$dataType/dataPoints")
            .addQueryParameter("filter", filter).addQueryParameter("pageSize", LIST_PAGE_SIZE.toString())
        if (!pageToken.isNullOrEmpty()) urlBuilder.addQueryParameter("pageToken", pageToken)

        val requestBuilder = { token: String ->
            Request.Builder().url(urlBuilder.build()).header("Authorization", "Bearer $token")
                .header("Accept", "application/json").get().build()
        }
        return executeWithRetry(user, requestBuilder)
    }

    /**
     * Download one exercise session's TCX track via `:exportExerciseTcx?alt=media`
     * `partialData=true` keeps trackpoints (e.g. heart rate, cadence) even when GPS is missing
     * those rows carry null latitude/longitude.
     */
    private fun publishExerciseTcx(user: User, response: JsonNode) {
        val points = response["dataPoints"]?.takeIf { it.isArray } ?: return
        val records = mutableListOf<Pair<IndexedRecord, IndexedRecord>>()
        for (point in points) {
            val idSegment = (point["name"] ?: point["dataPointName"])?.asText()
                ?.substringAfterLast('/')
            // The id is numeric in all real data so far, but Google does not document its format.
            // Skip only this session if it is not. Throwing would stop paging, and backfill would
            // retry the same window forever. The converter skips the same point. If this warning
            // ever shows up, switch to a string id field in the exercise and TCX schemas.
            val exerciseId = idSegment?.toLongOrNull()
            if (exerciseId == null) {
                logger.warn(
                    "Skipping TCX export for user={}: exercise id '{}' is missing or not numeric",
                    user.versionedId, idSegment,
                )
                continue
            }
            val xml = exportExerciseTcx(user, exerciseId) ?: continue
            // Skip only this session. Throwing would keep the offset, and every retry would send
            // the exercises of this window to Kafka again without ever getting past this answer.
            val trackpoints = try {
                TcxParser.parse(xml)
            } catch (ex: JsonProcessingException) {
                logger.warn(
                    "Skipping TCX of exercise {} for user={}: not readable as TCX: {}",
                    exerciseId, user.versionedId, ex.originalMessage,
                )
                continue
            }
            records += TcxAvroConverter.convert(trackpoints, exerciseId, user.observationKey)
        }
        if (records.isNotEmpty()) producerPool.produce(googleConfig.exerciseTcxTopicName, records)
    }

    private fun exportExerciseTcx(user: User, exerciseId: Long): ByteArray? {
        val url = apiBaseUrl.newBuilder()
            .addPathSegments("users/me/dataTypes/exercise/dataPoints/$exerciseId:exportExerciseTcx")
            .addQueryParameter("alt", "media")
            .addQueryParameter("partialData", "true")
            .build()
        val requestBuilder = { token: String ->
            Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        }
        return executeWithRetry(user, requestBuilder, { it.body?.bytes() }, { null })
    }

    private fun reconcileDataPoints(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>?,
        civil: Pair<LocalDateTime, LocalDateTime>?,
        pageToken: String?,
    ): JsonNode {
        val filter = buildFilterExpression(user, dataType, window, civil)
        val urlBuilder = apiBaseUrl.newBuilder().addPathSegments("users/me/dataTypes/$dataType/dataPoints:reconcile")
            .addQueryParameter("dataSourceFamily", "users/me/dataSourceFamilies/google-wearables")
            .addQueryParameter("filter", filter).addQueryParameter("pageSize", PAGE_SIZE.toString())
        if (!pageToken.isNullOrEmpty()) urlBuilder.addQueryParameter("pageToken", pageToken)

        val requestBuilder = { token: String ->
            Request.Builder().url(urlBuilder.build()).header("Authorization", "Bearer $token")
                .header("Accept", "application/json").get().build()
        }
        return executeWithRetry(user, requestBuilder)
    }

    private fun rollUpDataPoints(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>,
        pageToken: String?,
    ): JsonNode {
        val url = apiBaseUrl.newBuilder().addPathSegments("users/me/dataTypes/$dataType/dataPoints:rollUp").build()

        /**
         * NOTE: For `chunkSizeDays` + `total-calories`: Google's rollUp endpoint enforces
         * pageSize >= ceil(range_seconds / windowSize_seconds). With windowSize=60s a
         * 7-day chunk requires 10080 buckets.
         */
        // Count in nanoseconds: 20h00m00.5s needs 1201 buckets, whole seconds would give 1200.
        val rangeNanos = Duration.between(window.first, window.second).toNanos()
        val bucketNanos = Duration.ofSeconds(60).toNanos()
        val minBuckets = ((rangeNanos + bucketNanos - 1) / bucketNanos).toInt() // ceil(range / 60s)
        val effectivePageSize = maxOf(PAGE_SIZE, minBuckets)
        val bodyNode = objectMapper.createObjectNode().apply {
            putObject("range").apply {
                put("startTime", ISO_FMT.format(window.first))
                put("endTime", ISO_FMT.format(window.second))
            }
            put("windowSize", "60s")
            put("pageSize", effectivePageSize)
            if (!pageToken.isNullOrEmpty()) put("pageToken", pageToken)
        }
        val body = objectMapper.writeValueAsString(bodyNode).toRequestBody(JSON_MEDIA_TYPE)
        val requestBuilder = { token: String ->
            Request.Builder().url(url).header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json").post(body).build()
        }
        return executeWithRetry(user, requestBuilder)
    }

    private fun <T> executeWithRetry(
        user: User,
        buildRequest: (String) -> Request,
        onSuccess: (Response) -> T,
        onSkip: (Int) -> T,
    ): T {
        var token = userRepository.getOAuth2AccessToken(user)
        var tokenRefreshed = false
        var rateLimitAttempts = 0
        var rateLimitBackoff = RATE_LIMIT_INITIAL_BACKOFF
        var serverErrorAttempts = 0
        var serverErrorBackoff = SERVER_ERROR_INITIAL_BACKOFF
        while (true) {
            val request = buildRequest(token)
            val response = httpClient.newCall(request).execute()
            response.use { resp ->
                when {
                    resp.isSuccessful -> return onSuccess(resp)
                    resp.code == 401 && !tokenRefreshed -> {
                        logger.info("401 from Google Health — refreshing token for {}", user.id)
                        // A plain token request returns the same cached token until it expires,
                        // so ask RADAR-Rest-Source-Auth to refresh it at Google.
                        token = (userRepository as? GoogleHealthServiceUserRepository)
                            ?.refreshOAuth2AccessToken(user)
                            ?: userRepository.getOAuth2AccessToken(user)
                        tokenRefreshed = true
                    }

                    resp.code == 403 -> {
                        logger.info("403 from Google Health for user={}", user.id)
                        return onSkip(resp.code)
                    }

                    resp.code == 404 -> return onSkip(resp.code)
                    resp.code == 400 -> {
                        // Surface filter-shape mismatches loudly — silent empty responses
                        // hide bugs like "Member 'X' is not supported for filtering".
                        logger.error(
                            "400 from Google Health for user={} url={} body={}",
                            user.id,
                            request.url,
                            resp.peekBody(MAX_ERROR_BODY_BYTES).string(),
                        )
                        return onSkip(resp.code)
                    }

                    resp.code == 429 -> {
                        // Throw on exhaustion so the backfill loop does NOT advance its cursor past a
                        // chunk that never completed. The next scheduled iteration will re-fetch.
                        if (rateLimitAttempts >= MAX_RATE_LIMIT_RETRIES) {
                            throw TransientGoogleHealthException(
                                "429 retries exhausted for user=${user.id}",
                            )
                        }
                        sleepWithJitter(rateLimitBackoff)
                        rateLimitBackoff = rateLimitBackoff.multipliedBy(2)
                            .let { if (it > RATE_LIMIT_MAX_BACKOFF) RATE_LIMIT_MAX_BACKOFF else it }
                        rateLimitAttempts++
                    }

                    resp.code in 500..599 -> {
                        if (serverErrorAttempts >= MAX_5XX_RETRIES) {
                            throw TransientGoogleHealthException(
                                "5xx retries exhausted for user=${user.id} code=${resp.code}",
                            )
                        }
                        sleepWithJitter(serverErrorBackoff)
                        serverErrorBackoff = serverErrorBackoff.multipliedBy(2)
                            .let { if (it > SERVER_ERROR_MAX_BACKOFF) SERVER_ERROR_MAX_BACKOFF else it }
                        serverErrorAttempts++
                    }

                    else -> {
                        logger.warn(
                            "Unexpected {} from Google Health for user={}",
                            resp.code,
                            user.id,
                        )
                        return onSkip(resp.code)
                    }
                }
            }
        }
    }

    /**
     * Any error that is not retried throws instead of returning an empty response. An empty
     * response means "no data", so backfill and catch-up would store their offset past data that
     * was never fetched.
     */
    private fun executeWithRetry(user: User, buildRequest: (String) -> Request): JsonNode =
        executeWithRetry(user, buildRequest, { parseBody(it.body?.string()) }) { code ->
            throw IOException("Google Health request failed with HTTP $code for user=${user.id}")
        }

    private fun buildFilterExpression(
        user: User,
        dataType: String,
        window: Pair<Instant, Instant>?,
        civil: Pair<LocalDateTime, LocalDateTime>?,
    ): String {
        // Only daily summaries and exercise use the webhook's local times. Every other type stays on physical time.
        val axis = timeAxisFor(dataType)
        if (civil != null && axis == TimeAxis.DAILY) {
            return GoogleHealthCivilFilter.dailyDate(dataType, civil.first, civil.second)
        }
        if (civil != null && axis == TimeAxis.CIVIL_INTERVAL) {
            return GoogleHealthCivilFilter.civilStartTime(dataType, civil.first, civil.second, OVERLAP)
        }
        requireNotNull(window) { "No time window to filter $dataType by" }
        val stem = dataType.replace('-', '_')
        val startText = ISO_FMT.format(window.first)
        val endText = ISO_FMT.format(window.second)

        // Reference: https://developers.google.com/health/reference/rest/v4/users.dataTypes.dataPoints/list
        return when (timeAxisFor(dataType)) {
            TimeAxis.INTERVAL -> "$stem.interval.start_time >= \"$startText\" AND $stem.interval.start_time < \"$endText\""
            TimeAxis.SLEEP_INTERVAL -> "$stem.interval.end_time >= \"$startText\" AND $stem.interval.end_time < \"$endText\""
            TimeAxis.SAMPLE -> "$stem.sample_time.physical_time >= \"$startText\" AND $stem.sample_time.physical_time < \"$endText\""
            TimeAxis.ECG_START -> "$stem.interval.start_time >= \"$startText\""

            TimeAxis.CIVIL_INTERVAL -> {
                val civilFmt = CIVIL_DT_FMT.withZone(userZoneId(user))
                val civilStart = civilFmt.format(window.first)
                val civilEnd = civilFmt.format(window.second)
                "$stem.interval.civil_start_time >= \"$civilStart\" AND $stem.interval.civil_start_time < \"$civilEnd\""
            }

            TimeAxis.DAILY -> {
                /**
                 * Daily-summary types are filtered by `.date`, which Google stores as the calendar
                 * date in the user's own timezone (civil date), not UTC. Derive the date in the
                 * user's zone so a sync near local midnight maps to the right day.
                 */
                val zone = userZoneId(user)
                val startDate = window.first.atZone(zone).toLocalDate()
                val endDate = window.second.atZone(zone).toLocalDate().plusDays(1)
                "$stem.date >= \"$startDate\" AND $stem.date < \"$endDate\""
            }
        }
    }

    private fun timeAxisFor(dataType: String): TimeAxis = when (dataType) {
        "steps", "altitude", "distance", "floors", "total-calories", "sedentary-period",
        "activity-level", "irregular-rhythm-notification" -> TimeAxis.INTERVAL
        "exercise" -> TimeAxis.CIVIL_INTERVAL
        "electrocardiogram" -> TimeAxis.ECG_START
        "sleep" -> TimeAxis.SLEEP_INTERVAL
        "heart-rate", "heart-rate-variability", "oxygen-saturation", "respiratory-rate-sleep-summary", "weight", "body-fat" -> TimeAxis.SAMPLE
        "daily-resting-heart-rate", "daily-sleep-temperature-derivations" -> TimeAxis.DAILY
        else -> TimeAxis.INTERVAL
    }

    /**
     * The user's time zone, read once from `users/me/settings` and cached. Needed to convert
     * physical (UTC) instants into the civil local-clock bounds that exercise's `civil_start_time`
     * filter expects. A ZoneId (not the settings' fixed `utcOffset`) resolves the correct offset
     * for each instant, keeping historical backfill correct.
     *
     * A failed settings call throws, so backfill keeps its offset and retries. One chunk in UTC
     * between chunks in the real zone would skip the data at their boundary. Only a 403 (the user
     * did not grant that scope) or a zone that Google does not send uses UTC, which then stays the
     * same for all of this user's chunks.
     */
    private fun userZoneId(user: User): ZoneId {
        userZones[user.id]?.let { if (!it.isExpired()) return it.zone }
        val zone = fetchUserZone(user)
        if (zone == null) {
            logger.warn("No Google Health time zone for user={}, using UTC", user.versionedId)
            return ZoneOffset.UTC
        }
        userZones[user.id] = CachedZone(zone, Instant.now().plus(SETTINGS_CACHE_TTL))
        return zone
    }

    private fun fetchUserZone(user: User): ZoneId? {
        val url = apiBaseUrl.newBuilder().addPathSegments("users/me/settings").build()
        val buildRequest = { token: String ->
            Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
        }
        val settings = executeWithRetry<JsonNode?>(
            user,
            buildRequest,
            { parseBody(it.body?.string()) },
        ) { code ->
            if (code != 403) {
                throw IOException("Google Health settings: HTTP $code for user=${user.id}")
            }
            null
        } ?: return null
        return parseUserZone(settings)
    }

    private fun parseUserZone(settings: JsonNode): ZoneId? {
        settings["timeZone"]?.asText()?.takeIf { it.isNotBlank() }?.let { tz ->
            runCatching { ZoneId.of(tz) }.getOrNull()?.let { return it }
        }
        settings["utcOffset"]?.asText()?.takeIf { it.isNotBlank() }?.let { raw ->
            raw.trim().removeSuffix("s").toLongOrNull()?.let { secs ->
                runCatching { ZoneOffset.ofTotalSeconds(secs.toInt()) }.getOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun resolveUser(healthUserId: String): User? {
        return try {
            userRepository.findByExternalId(healthUserId)
        } catch (_: NoSuchElementException) {
            try {
                userRepository.applyPendingUpdates()
                userRepository.findByExternalId(healthUserId)
            } catch (_: NoSuchElementException) {
                logger.info("No GoogleHealth user matches healthUserId={}", healthUserId)
                null
            }
        }
    }

    private fun parseBody(body: String?): JsonNode {
        if (body.isNullOrEmpty()) return emptyResponse()
        return objectMapper.readTree(body)
    }

    private fun emptyResponse(): JsonNode = objectMapper.createObjectNode()

    private fun widenInterval(interval: PingInterval): Pair<Instant, Instant>? {
        val start = interval.physicalStartTime ?: return null
        val end = interval.physicalEndTime ?: return null
        return start.minus(OVERLAP) to end.plus(OVERLAP)
    }

    /**
     * The notification's local clock window, for the types Google stores by local time (daily
     * summaries and exercise), so their filter does not depend on the user's time zone setting.
     */
    private fun civilIntervalFor(dataType: String, interval: PingInterval): Pair<LocalDateTime, LocalDateTime>? {
        val axis = timeAxisFor(dataType)
        if (axis != TimeAxis.DAILY && axis != TimeAxis.CIVIL_INTERVAL) return null
        val start = interval.civilStartTime ?: return null
        val end = interval.civilEndTime ?: return null
        return start to end
    }

    private fun buildConverters(): Map<String, List<GoogleHealthAvroConverter>> = mapOf(
        "steps" to listOf(GoogleHealthStepsAvroConverter(googleConfig.stepsTopicName)),
        "floors" to listOf(GoogleHealthFloorsAvroConverter(googleConfig.floorsTopicName)),
        "sedentary-period" to listOf(
            GoogleHealthSedentaryPeriodAvroConverter(googleConfig.sedentaryPeriodTopicName),
        ),
        "activity-level" to listOf(
            GoogleHealthActivityLevelAvroConverter(googleConfig.activityLevelTopicName),
        ),
        "heart-rate" to listOf(GoogleHealthHeartRateAvroConverter(googleConfig.heartRateTopicName)),
        "heart-rate-variability" to listOf(
            GoogleHealthHeartRateVariabilityAvroConverter(googleConfig.heartRateVariabilityTopicName),
        ),
        "oxygen-saturation" to listOf(
            GoogleHealthOxygenSaturationAvroConverter(googleConfig.oxygenSaturationTopicName),
        ),
        "total-calories" to listOf(
            GoogleHealthTotalCaloriesAvroConverter(googleConfig.totalCaloriesTopicName),
        ),
        "daily-resting-heart-rate" to listOf(
            GoogleHealthDailyRestingHeartRateAvroConverter(googleConfig.dailyRestingHeartRateTopicName),
        ),
        "respiratory-rate-sleep-summary" to listOf(
            GoogleHealthRespiratoryRateSleepSummaryAvroConverter(
                googleConfig.respiratoryRateSleepSummaryTopicName,
            ),
        ),
        "daily-sleep-temperature-derivations" to listOf(
            GoogleHealthDailySleepTemperatureDerivationsAvroConverter(
                googleConfig.dailySleepTemperatureDerivationsTopicName,
            ),
        ),
        "sleep" to listOf(
            GoogleHealthSleepStageAvroConverter(googleConfig.sleepStagesTopicName),
            GoogleHealthSleepClassicAvroConverter(googleConfig.sleepClassicTopicName),
        ),
        "exercise" to listOf(
            GoogleHealthExerciseAvroConverter(googleConfig.exerciseTopicName),
        ),
        "electrocardiogram" to listOf(
            GoogleHealthElectrocardiogramAvroConverter(googleConfig.electrocardiogramTopicName),
        ),
        "irregular-rhythm-notification" to listOf(
            GoogleHealthIrregularRhythmNotificationAvroConverter(googleConfig.irregularRhythmNotificationTopicName),
        ),
    )

    private fun sleepWithJitter(base: Duration) {
        val jitterMs = (Math.random() * 1000).toLong()
        Thread.sleep(base.toMillis() + jitterMs)
    }

    private fun normalizedBaseUrl(raw: String) = if (raw.endsWith("/")) raw.toHttpUrl() else "$raw/".toHttpUrl()

    companion object {
        private data class CachedZone(val zone: ZoneId, val expiresAt: Instant) {
            fun isExpired(): Boolean = Instant.now().isAfter(expiresAt)
        }

        private enum class TimeAxis { INTERVAL, CIVIL_INTERVAL, SLEEP_INTERVAL, SAMPLE, DAILY, ECG_START }

        /**
         * ECG has no webhook and can only be filtered by `start_time >=` (no upper bound), so
         * chunking would re-fetch its large waveforms on every chunk. It is therefore backfilled in
         * a single non-chunked pass and excluded from the chunked backfill loop and per-ping
         * catch-up.
         */
        val NON_CHUNKED_TYPES = setOf("electrocardiogram")

        /** Types whose offset follows their newest point (see [offsetAfter]), with JSON field. */
        private val LATE_TYPES = mapOf(
            "oxygen-saturation" to "oxygenSaturation",
            "irregular-rhythm-notification" to "irregularRhythmNotification",
            "electrocardiogram" to "electrocardiogram",
        )
        private val MAX_LATE: Duration = Duration.ofHours(48)

        private val logger = LoggerFactory.getLogger(GoogleHealthApiService::class.java)

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val ISO_FMT: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT
        private val CIVIL_DT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

        private const val PAGE_SIZE = 1000

        private const val LIST_PAGE_SIZE = 25
        private const val MAX_CONCURRENT_PER_USER = 3
        private const val MAX_RATE_LIMIT_RETRIES = 3
        private const val MAX_5XX_RETRIES = 5
        private const val MAX_ERROR_BODY_BYTES = 4096L

        const val LIVE_ROUTE_PREFIX = "gh:live:"
        const val BACKFILL_ROUTE_PREFIX = "gh:bf:"
        const val CUTOFF_ROUTE = "gh:_historical_cutoff"

        private val DEDUP_TTL: Duration = Duration.ofMinutes(5)
        private const val DEDUP_KEY_PREFIX = "radar-push-googlehealth/dedup/"
        private const val DELETE_OPERATION = "DELETE"
        private const val CUTOFF_KEY_PREFIX = "radar-push-googlehealth/cutoff/"
        private val CUTOFF_SET_PARAMS: SetParams =
            SetParams().nx().px(Duration.ofDays(1).toMillis())
        private val DEDUP_SET_PARAMS: SetParams = SetParams().nx().px(DEDUP_TTL.toMillis())

        /** Far longer than a catch-up takes, short enough that a crashed instance delays little. */
        private val CATCH_UP_LOCK_TTL: Duration = Duration.ofMinutes(15)
        private val SETTINGS_CACHE_TTL: Duration = Duration.ofHours(6)
        private val OVERLAP: Duration = Duration.ofSeconds(10)
        private val CATCHUP_CHUNK: Duration = Duration.ofDays(1)
        private val RATE_LIMIT_INITIAL_BACKOFF: Duration = Duration.ofSeconds(30)
        private val RATE_LIMIT_MAX_BACKOFF: Duration = Duration.ofMinutes(10)
        private val SERVER_ERROR_INITIAL_BACKOFF: Duration = Duration.ofSeconds(2)
        private val SERVER_ERROR_MAX_BACKOFF: Duration = Duration.ofSeconds(60)
    }
}



