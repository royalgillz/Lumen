package com.lumen.app.domain.usecase

import com.lumen.app.data.db.FtsQuerySanitizer
import com.lumen.app.data.repository.SearchRepository
import com.lumen.app.domain.model.ScorerVariant
import com.lumen.app.domain.model.SearchFilters
import com.lumen.app.domain.model.SearchResult
import javax.inject.Inject

class SearchUseCase @Inject constructor(
    private val searchRepository: SearchRepository,
) {
    // @spec SEARCH-RANK-007
    suspend operator fun invoke(
        raw: String,
        filters: SearchFilters = SearchFilters(),
        variant: ScorerVariant = ScorerVariant.DEFAULT,
    ): SearchRepository.Output {
        val trimmed = raw.trim()
        val query = FtsQuerySanitizer.sanitize(trimmed)
            ?: return SearchRepository.Output(emptyList(), false)
        return searchRepository.search(trimmed, query, filters, variant)
    }

    /** Pages with only some of the words, for below the results in [exact]. */
    // @spec SEARCH-SOME-001
    suspend fun someWords(raw: String, filters: SearchFilters, exact: SearchRepository.Output): List<SearchResult> =
        searchRepository.searchSomeWords(raw, filters, exact)
}
