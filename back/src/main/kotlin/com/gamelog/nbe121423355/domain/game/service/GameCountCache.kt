package com.gamelog.nbe121423355.domain.game.service

import com.gamelog.nbe121423355.global.exception.ServiceException
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component

@Component
@ConditionalOnProperty(name = ["game.count-cache.enabled"], havingValue = "true")
class GameCountCache(private val redis: StringRedisTemplate) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val ttl = Duration.ofMinutes(10)
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<Long>>()

    fun getOrLoad(catalogDate: LocalDate, loadCount: () -> Long): Long {
        // 한국 시각 자정에 출시일 조회 범위가 달라진다.
        val key = "gamelog:games:count:v1:$catalogDate"
        val first = read(key)
        first.getOrNull()?.let { return it }

        val future = CompletableFuture<Long>()
        val existing = inFlight.putIfAbsent(key, future)
        if (existing != null) return awaitCount(existing)

        try {
            // 첫 조회와 등록 사이에 다른 요청이 갱신했을 수 있다. Redis 장애 시에는 DB 조회만 공유한다.
            val rechecked = if (first.isSuccess) read(key) else first
            val count = rechecked.getOrNull() ?: loadCount().also {
                if (rechecked.isSuccess) write(key, it)
            }
            future.complete(count)
            return count
        } catch (failure: Throwable) {
            future.completeExceptionally(failure)
            throw failure
        } finally {
            inFlight.remove(key, future)
        }
    }

    private fun awaitCount(future: CompletableFuture<Long>): Long =
        try {
            // 한 요청이 대기를 포기해도 다른 요청의 작업은 취소하지 않는다.
            future.get(4, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ServiceException("503-1", "게임 목록 조회가 중단되었습니다.", e)
        } catch (e: TimeoutException) {
            throw ServiceException("503-1", "게임 전체 건수 조회가 지연되고 있습니다. 잠시 후 다시 시도해 주세요.", e)
        }

    private fun read(key: String): Result<Long?> =
        try {
            Result.success(redis.opsForValue().get(key)?.toLongOrNull()?.takeIf { it >= 0 })
        } catch (e: DataAccessException) {
            log.warn("게임 전체 건수 캐시 조회 실패: {}", e.message)
            Result.failure(e)
        }

    private fun write(key: String, count: Long) {
        try {
            redis.opsForValue().set(key, count.toString(), ttl)
        } catch (e: DataAccessException) {
            log.warn("게임 전체 건수 캐시 저장 실패: {}", e.message)
        }
    }
}
