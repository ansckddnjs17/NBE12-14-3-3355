package com.gamelog.nbe121423355.domain.game.service

import com.gamelog.nbe121423355.domain.game.dto.GameListResponse
import com.gamelog.nbe121423355.domain.game.dto.GameSearchRequest
import com.gamelog.nbe121423355.domain.game.repository.GameFilteredQueryRepository
import com.gamelog.nbe121423355.domain.game.repository.GameRepository
import com.gamelog.nbe121423355.global.interop.javaIsBlank
import com.gamelog.nbe121423355.global.interop.strip
import java.time.LocalDate
import java.time.ZoneId
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.support.PageableExecutionUtils
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

@Service
class GameService(
    private val gameRepository: GameRepository,
    private val gameFilteredQueryRepository: GameFilteredQueryRepository,
    private val countCache: GameCountCache?,
    transactionManager: PlatformTransactionManager,
) {
    private val readOnly = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    fun getGamesPage(request: GameSearchRequest): Page<GameListResponse> {
        val today = LocalDate.now(CATALOG_ZONE)
        val keyword = request.keyword
        val keywordPattern: String? =
            if (keyword == null || keyword.javaIsBlank()) null
            else toContainsPattern(keyword.strip())

        // Redis 입출력은 DB 트랜잭션 밖에서 수행한다.
        fun load(cachedCount: Long?): Page<GameListResponse> =
            checkNotNull(readOnly.execute {
                queryPage(request, keywordPattern, today.plusDays(1), cachedCount)
            })

        // 정렬은 전체 건수를 바꾸지 않는다. 외부 트랜잭션의 미커밋 데이터는 공유하지 않는다.
        val unfiltered = keywordPattern == null && !request.hasFilters()
        if (countCache == null || !unfiltered || TransactionSynchronizationManager.isActualTransactionActive()) {
            return load(null)
        }
        return countCache.loadPage(today, ::load)
    }

    private fun GameSearchRequest.hasFilters() = !genreIds.isNullOrEmpty() || !platformIds.isNullOrEmpty()

    private fun queryPage(
        request: GameSearchRequest,
        keywordPattern: String?,
        maxDate: LocalDate,
        cachedCount: Long?,
    ): Page<GameListResponse> {
        if (!request.hasFilters() && request.sort == null) {
            // 전체 목록의 기존 응답에 포함되던 pageable.sort 메타데이터도 유지합니다.
            val pageable =
                if (keywordPattern == null) request.toPageable()
                else PageRequest.of(request.page, request.size)
            val minDate = MIN_RELEASE_DATE
            val content =
                gameRepository.findDefaultSearchContent(
                    keywordPattern,
                    minDate,
                    maxDate,
                    pageable.pageSize,
                    pageable.offset,
                )
            // 마지막 부분 페이지는 크기로 총 개수를 알 수 있습니다.
            // 범위를 벗어난 빈 페이지도 전체 건수를 유지합니다.
            return PageableExecutionUtils.getPage(content, pageable) {
                    cachedCount ?: gameRepository.countDefaultSearch(keywordPattern, minDate, maxDate)
                }
                .map(::GameListResponse)
        }
        return gameFilteredQueryRepository
            .findPage(
                keywordPattern,
                request.genreIds,
                request.platformIds,
                request.sort,
                MIN_RELEASE_DATE,
                maxDate,
                request.toPageable(),
                cachedCount,
            )
            .map(::GameListResponse)
    }

    @Transactional(readOnly = true)
    fun getSuggestions(keyword: String?): List<GameListResponse> {
        if (keyword == null || keyword.javaIsBlank()) return emptyList()
        val normalized = keyword.strip()
        val escaped = escapeLike(normalized)
        return gameRepository
            .findSuggestions(
                normalized,
                "${escaped}%",
                "%${escaped}%",
                MIN_RELEASE_DATE,
                LocalDate.now(CATALOG_ZONE).plusDays(1),
            )
            .map(::GameListResponse)
    }

    private fun escapeLike(keyword: String): String =
        keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_")

    private fun toContainsPattern(keyword: String): String = "%${escapeLike(keyword)}%"

    companion object {
        private val MIN_RELEASE_DATE: LocalDate = LocalDate.of(1970, 1, 1)
        private val CATALOG_ZONE: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
