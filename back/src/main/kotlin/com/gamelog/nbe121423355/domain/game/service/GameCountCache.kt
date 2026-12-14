package com.gamelog.nbe121423355.domain.game.service

import com.gamelog.nbe121423355.domain.game.dto.GameListResponse
import java.time.Duration
import java.time.LocalDate
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessException
import org.springframework.data.domain.Page
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component

@Component
@ConditionalOnProperty(name = ["game.count-cache.enabled"], havingValue = "true")
class GameCountCache(private val redis: StringRedisTemplate) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val ttl = Duration.ofMinutes(10)

    fun loadPage(
        catalogDate: LocalDate,
        load: (Long?) -> Page<GameListResponse>,
    ): Page<GameListResponse> {
        // 한국 시각 자정에 출시일 조회 범위가 달라진다.
        val key = "gamelog:games:count:v1:$catalogDate"
        val cachedCount = try {
            redis.opsForValue().get(key)?.toLongOrNull()?.takeIf { it >= 0 }
        } catch (e: DataAccessException) {
            log.warn("게임 전체 건수 캐시 조회 실패: {}", e.message)
            return load(null)
        }

        val page = load(cachedCount)
        if (cachedCount == null) {
            try {
                redis.opsForValue().set(key, page.totalElements.toString(), ttl)
            } catch (e: DataAccessException) {
                log.warn("게임 전체 건수 캐시 저장 실패: {}", e.message)
            }
        }
        return page
    }
}
