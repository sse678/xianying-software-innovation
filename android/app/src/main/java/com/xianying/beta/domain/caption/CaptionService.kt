package com.xianying.beta.domain.caption

import com.xianying.beta.domain.model.Caption
import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EvidenceStatus

class CaptionService {

    fun buildCaption(facts: List<CaptionEvidence>): Caption? {
        val confirmed = facts
            .filter { it.status == EvidenceStatus.CONFIRMED }
            .map { it.copy(factText = it.factText.trim()) }
            .filter { it.factText.isNotEmpty() && it.factText.length <= MAX_LENGTH }
            .distinctBy { it.factText }
        if (confirmed.isEmpty()) return null

        val used = mutableListOf<CaptionEvidence>()
        var text = ""
        for (fact in confirmed) {
            val candidate = if (text.isEmpty()) fact.factText else "$text，${fact.factText}"
            if (candidate.length <= MAX_LENGTH) {
                text = candidate
                used.add(fact)
            }
        }
        return if (used.isEmpty()) null else Caption(text, used)
    }

    private companion object {
        const val MAX_LENGTH = 24
    }
}
