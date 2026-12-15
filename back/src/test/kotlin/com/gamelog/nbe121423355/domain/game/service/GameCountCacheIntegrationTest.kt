package com.gamelog.nbe121423355.domain.game.service

import com.gamelog.nbe121423355.domain.game.dto.GameSearchRequest
import com.gamelog.nbe121423355.domain.game.dto.GameSort
import com.gamelog.nbe121423355.domain.game.dto.IgdbGameResponse
import com.gamelog.nbe121423355.domain.game.entity.Game
import com.gamelog.nbe121423355.domain.game.repository.GameRepository
import com.gamelog.nbe121423355.support.MySqlIntegrationTest
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager

@SpringBootTest(properties = ["game.count-cache.enabled=true"])
@MySqlIntegrationTest
class GameCountCacheIntegrationTest {
    @Autowired private lateinit var service: GameService
    @Autowired private lateinit var games: GameRepository
    @MockitoBean private lateinit var redis: StringRedisTemplate

    @Test
    fun `캐시 미스 후 다른 페이지와 정렬에서 건수만 재사용하고 목록은 새로 조회한다`() {
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        val cache = mutableMapOf<String, String>()
        `when`(redis.opsForValue()).thenReturn(values)
        `when`(values.get(anyString())).thenAnswer {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            cache[it.getArgument<String>(0)]
        }
        doAnswer {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            cache[it.getArgument<String>(0)] = it.getArgument<String>(1)
            null
        }.`when`(values).set(anyString(), anyString(), any(Duration::class.java) ?: Duration.ZERO)

        val fixtures = listOf("Delta", "Alpha", "Charlie", "Bravo").mapIndexed { index, title ->
            Game.createFromIgdb(IgdbGameResponse(
                id = 9400L + index, name = title, first_release_date = 1704067200L,
                summary = null, cover = null, rating = null, involved_companies = emptyList(),
                genres = emptyList(), platforms = emptyList(), collections = emptyList(),
            ))
        }
        try {
            games.saveAll(fixtures.take(3))
            val first = service.getGamesPage(GameSearchRequest(0, 2, null, null, null, null))
            assertThat(first.content.map { it.title }).containsExactly("Delta", "Alpha")
            assertThat(first.totalElements).isEqualTo(3L)
            assertThat(cache.values).containsExactly("3")

            // 새 게임은 제목순 두 번째에 나타나지만, 캐시가 유지되는 동안 전체 건수는 이전 값이다.
            games.save(fixtures.last())
            val second = service.getGamesPage(GameSearchRequest(1, 1, GameSort.TITLE, null, null, null))
            assertThat(second.content.map { it.title }).containsExactly("Bravo")
            assertThat(second.totalElements).isEqualTo(3L)
        } finally {
            games.deleteAllById(fixtures.mapNotNull { it.id })
        }
    }

    @Test
    fun `기본 목록은 페이지와 크기와 정렬이 바뀌어도 캐시된 건수를 사용한다`() {
        @Suppress("UNCHECKED_CAST")
        val values = mock(ValueOperations::class.java) as ValueOperations<String, String>
        `when`(redis.opsForValue()).thenReturn(values)
        `when`(values.get(anyString())).thenReturn("24")

        // 빈 DB에서 첫 페이지를 요청하면 Spring Data가 COUNT 없이 0건으로 추론한다.
        val requests = listOf(
            GameSearchRequest(3, 10, null, null, null, null),
            GameSearchRequest(5, 5, GameSort.TITLE, "  ", mutableListOf(), mutableListOf()),
        )
        for (request in requests) {
            val result = service.getGamesPage(request)
            assertThat(result.totalElements).isEqualTo(24L)
            assertThat(result.content).isEmpty()
        }
    }

    @Test
    fun `검색어와 장르와 플랫폼 필터는 기본 건수 캐시를 읽거나 쓰지 않는다`() {
        val requests = listOf(
            GameSearchRequest(1, 10, null, "Zelda", null, null),
            GameSearchRequest(1, 10, null, null, mutableListOf(1L), null),
            GameSearchRequest(1, 10, null, null, null, mutableListOf(2L)),
            GameSearchRequest(1, 10, GameSort.LATEST, "Zelda", mutableListOf(1L), mutableListOf(2L)),
        )
        for (request in requests) {
            assertThat(service.getGamesPage(request).totalElements).isZero()
        }
        verifyNoInteractions(redis)
    }

    @Test
    @Transactional
    fun `기존 트랜잭션에서는 공유 캐시를 사용하지 않는다`() {
        service.getGamesPage(GameSearchRequest(1, 10, null, null, null, null))
        verifyNoInteractions(redis)
    }
}
