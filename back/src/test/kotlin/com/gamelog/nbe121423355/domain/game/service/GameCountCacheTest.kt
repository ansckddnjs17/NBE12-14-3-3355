package com.gamelog.nbe121423355.domain.game.service

import com.gamelog.nbe121423355.domain.game.dto.GameListResponse
import java.time.Duration
import java.time.LocalDate
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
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
    private val item = GameListResponse(1L, "게임", null, date, null)
    private val page = PageImpl(listOf(item), PageRequest.of(0, 1), 31)

    @Test
    fun `같은 날의 전체 개수만 10분간 공유하고 목록은 매번 조회한다`() {
        `when`(values.get(key)).thenReturn(null, "31")
        val nextPage = PageImpl(listOf(item.copy(id = 2L)), PageRequest.of(1, 1), 31)
        val first = cache.loadPage(date) {
            assertThat(it).isNull()
            page
        }
        val second = cache.loadPage(date) {
            assertThat(it).isEqualTo(31L)
            nextPage
        }
        assertThat(first).isSameAs(page)
        assertThat(second).isSameAs(nextPage)
        verify(values).set(key, "31", ttl)

        val tomorrow = date.plusDays(1)
        cache.loadPage(tomorrow) {
            assertThat(it).isNull()
            page
        }
        verify(values).set("gamelog:games:count:v1:$tomorrow", "31", ttl)
    }

    @Test
    fun `잘못된 개수는 다시 저장하고 0건은 그대로 재사용한다`() {
        `when`(values.get(key)).thenReturn("invalid", "-1", "0")
        for (count in listOf(31L, 0L)) {
            val result = PageImpl<GameListResponse>(emptyList(), PageRequest.of(40, 1), count)
            cache.loadPage(date) {
                assertThat(it).isNull()
                result
            }
            verify(values).set(key, count.toString(), ttl)
        }
        cache.loadPage(date) {
            assertThat(it).isZero()
            PageImpl(emptyList())
        }
        verify(values).set(key, "0", ttl)
    }

    @Test
    fun `Redis 읽기 실패 시 개수를 DB에서 조회한다`() {
        doThrow(RedisConnectionFailureException("Redis offline")).`when`(values).get(key)
        val result = cache.loadPage(date) {
            assertThat(it).isNull()
            page
        }
        assertThat(result).isSameAs(page)
    }

    @Test
    fun `Redis 쓰기 실패 시 DB를 다시 조회하지 않는다`() {
        doThrow(RedisConnectionFailureException("Redis offline")).`when`(values).set(key, "31", ttl)
        var loads = 0
        val result = cache.loadPage(date) {
            loads++
            page
        }
        assertThat(result).isSameAs(page)
        assertThat(loads).isOne()
    }

    @Test
    fun `DB 조회 실패는 재시도나 캐시 기록 없이 전파한다`() {
        val failure = DataAccessResourceFailureException("DB offline")
        var loads = 0
        assertThatThrownBy {
            cache.loadPage(date) {
                loads++
                throw failure
            }
        }.isSameAs(failure)
        assertThat(loads).isOne()
        verify(values).get(key)
        verifyNoMoreInteractions(values)
    }
}
