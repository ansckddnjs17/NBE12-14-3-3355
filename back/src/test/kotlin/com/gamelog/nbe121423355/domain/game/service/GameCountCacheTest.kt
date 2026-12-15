package com.gamelog.nbe121423355.domain.game.service

import com.gamelog.nbe121423355.global.exception.ServiceException
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations

class GameCountCacheTest {
    private val date = LocalDate.of(2026, 12, 9)
    private val key = "gamelog:games:count:v1:$date"
    private val ttl = Duration.ofMinutes(10)
    @Suppress("UNCHECKED_CAST")
    private val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
    private val redis = mock(StringRedisTemplate::class.java).also { `when`(it.opsForValue()).thenReturn(values) }
    private val cache = GameCountCache(redis)

    @Test
    fun `동시에 미스가 나면 건수를 한 번만 계산하고 다른 날짜의 조회는 기다리지 않는다`() {
        val tomorrow = date.plusDays(1)
        lateinit var followers: List<FutureTask<Long>>
        val count = cache.getOrLoad(date) {
            followers = List(3) { waitingRequest() }
            assertThat(cache.getOrLoad(tomorrow) { 32L }).isEqualTo(32L)
            31L
        }
        assertThat(count).isEqualTo(31L)
        followers.forEach { assertThat(it.get(2, TimeUnit.SECONDS)).isEqualTo(31L) }
        verify(values).set(key, "31", ttl)
        verify(values).set("gamelog:games:count:v1:$tomorrow", "32", ttl)
        // Redis가 다시 비어 있으면 완료된 작업을 재사용하지 않는다.
        assertThat(cache.getOrLoad(date) { 33L }).isEqualTo(33L)
    }

    @Test
    fun `작업 등록 전 다른 요청이 저장한 값은 재확인 후 그대로 공유한다`() {
        lateinit var follower: FutureTask<Long>
        var reads = 0
        `when`(values.get(key)).thenAnswer {
            if (++reads == 2) {
                follower = waitingRequest()
                "31"
            } else null
        }
        assertThat(cache.getOrLoad(date) { error("이미 저장된 건수") }).isEqualTo(31L)
        assertThat(follower.get(2, TimeUnit.SECONDS)).isEqualTo(31L)
        verify(values, times(3)).get(key)
        verifyNoMoreInteractions(values)
    }

    @Test
    fun `잘못된 개수는 다시 저장하고 0건은 그대로 재사용한다`() {
        `when`(values.get(key)).thenReturn("invalid", "invalid", "-1", "-1", "0")
        for (count in listOf(31L, 0L)) {
            assertThat(cache.getOrLoad(date) { count }).isEqualTo(count)
            verify(values).set(key, count.toString(), ttl)
        }
        assertThat(cache.getOrLoad(date) { error("0건도 캐시 적중") }).isZero()
        verify(values, times(5)).get(key)
    }

    @Test
    fun `Redis 읽기 실패 때도 동시 요청이 DB 조회를 공유한다`() {
        doThrow(RedisConnectionFailureException("Redis offline")).`when`(values).get(key)
        lateinit var follower: FutureTask<Long>
        val count = cache.getOrLoad(date) {
            follower = waitingRequest()
            31L
        }
        assertThat(count).isEqualTo(31L)
        assertThat(follower.get(2, TimeUnit.SECONDS)).isEqualTo(31L)
        verify(values, times(2)).get(key)
        verifyNoMoreInteractions(values)
    }

    @Test
    fun `Redis 쓰기가 실패해도 대기 중인 요청에 DB 결과를 전달한다`() {
        doThrow(RedisConnectionFailureException("Redis offline")).`when`(values).set(key, "31", ttl)
        lateinit var follower: FutureTask<Long>
        val count = cache.getOrLoad(date) {
            follower = waitingRequest()
            31L
        }
        assertThat(count).isEqualTo(31L)
        assertThat(follower.get(2, TimeUnit.SECONDS)).isEqualTo(31L)
        verify(values).set(key, "31", ttl)
    }

    @Test
    fun `DB 실패는 원인 그대로 전파하고 다음 요청은 새로 집계한다`() {
        val failure = DataAccessResourceFailureException("DB offline")
        lateinit var follower: FutureTask<Long>
        assertThatThrownBy {
            cache.getOrLoad(date) {
                follower = waitingRequest()
                throw failure
            }
        }.isSameAs(failure)
        assertThatThrownBy { follower.get(2, TimeUnit.SECONDS) }
            .isInstanceOf(ExecutionException::class.java)
            .hasCause(failure)
        verify(values, times(3)).get(key)
        verifyNoMoreInteractions(values)
        assertThat(cache.getOrLoad(date) { 32L }).isEqualTo(32L)
    }

    @Test
    fun `대기 시간이 지난 요청은 503으로 끝나고 진행 중인 작업은 유지한다`() {
        lateinit var follower: FutureTask<Long>
        val count = cache.getOrLoad(date) {
            val timedOut = waitingRequest()
            assertThatThrownBy { timedOut.get(6, TimeUnit.SECONDS) }
                .cause().isInstanceOfSatisfying(ServiceException::class.java) {
                    assertThat(it.resultCode).isEqualTo("503-1")
                }
            follower = waitingRequest()
            31L
        }
        assertThat(count).isEqualTo(31L)
        assertThat(follower.get(2, TimeUnit.SECONDS)).isEqualTo(31L)
    }

    @Test
    fun `대기 요청의 인터럽트 상태를 보존하고 대표 요청은 정상 완료한다`() {
        val count = cache.getOrLoad(date) {
            val interrupted = FutureTask {
                Thread.currentThread().interrupt()
                assertThatThrownBy { cache.getOrLoad(date) { error("중복 집계") } }
                    .isInstanceOf(ServiceException::class.java)
                    .hasCauseInstanceOf(InterruptedException::class.java)
                Thread.currentThread().isInterrupted
            }
            Thread.ofPlatform().start(interrupted)
            assertThat(interrupted.get(2, TimeUnit.SECONDS)).isTrue()
            31L
        }
        assertThat(count).isEqualTo(31L)
    }

    // 대표 요청을 끝내기 전에 후속 요청이 실제로 결과를 기다리고 있는지 확인한다.
    private fun waitingRequest(): FutureTask<Long> {
        val request = FutureTask<Long> { cache.getOrLoad(date) { error("중복 집계") } }
        val thread = Thread.ofPlatform().start(request)
        await().atMost(Duration.ofSeconds(2)).until { thread.state == Thread.State.TIMED_WAITING }
        return request
    }
}
