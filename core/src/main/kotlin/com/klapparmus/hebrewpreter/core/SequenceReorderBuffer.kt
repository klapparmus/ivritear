package com.klapparmus.hebrewpreter.core

/**
 * Restores strict sequence order when concurrent Gemma 4 AICore translations complete out of order.
 * Also allows marking suppressed (__IGNORE__) or failed seqNos so later phrases never deadlock.
 */
class SequenceReorderBuffer {
    private var nextExpectedSeqNo: Long = 1L
    private val readyBySeq = LinkedHashMap<Long, TranslatedPhrase?>()

    fun reset(startSeqNo: Long = 1L) {
        nextExpectedSeqNo = startSeqNo
        readyBySeq.clear()
    }

    fun submitTranslated(phrase: TranslatedPhrase): List<TranslatedPhrase> {
        val seq = phrase.chunk.seqNo
        if (seq < nextExpectedSeqNo) return emptyList()
        readyBySeq[seq] = phrase
        return drainInOrder()
    }

    fun markDropped(seqNo: Long): List<TranslatedPhrase> {
        if (seqNo < nextExpectedSeqNo) return emptyList()
        readyBySeq[seqNo] = null
        return drainInOrder()
    }

    fun pendingCount(): Int = readyBySeq.size

    private fun drainInOrder(): List<TranslatedPhrase> {
        val released = mutableListOf<TranslatedPhrase>()
        while (readyBySeq.containsKey(nextExpectedSeqNo)) {
            val item = readyBySeq.remove(nextExpectedSeqNo)
            if (item != null) {
                released.add(item)
            }
            nextExpectedSeqNo++
        }
        return released
    }
}
