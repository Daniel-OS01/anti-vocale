package com.antivocale.app.transcription.diarization

/**
 * Map the concatenated speech used for clustering back to original cue time.
 * A turn that crosses a stripped gap contributes no votes inside the gap.
 */
internal class VadSpeakerTimeline private constructor(private val spans: List<Span>) {
    private data class Span(val start: Long, val end: Long, val original: Long)

    companion object {
        fun create(
            chunks: List<FloatArray>,
            rate: Int,
            ranges: List<Pair<Long, Long>>,
            anchors: List<List<Pair<Long, Long>>>,
        ): VadSpeakerTimeline? {
            if (rate <= 0 || chunks.isEmpty() || chunks.size != ranges.size) return null
            if (anchors.isNotEmpty() && anchors.size != chunks.size) return null
            val spans = mutableListOf<Span>()
            var samples = 0L
            chunks.forEachIndexed { index, chunk ->
                val base = samples * 1000 / rate
                samples += chunk.size
                val limit = samples * 1000 / rate
                val (start, end) = ranges[index]
                val points = anchors.getOrNull(index).orEmpty().ifEmpty { listOf(0L to start) }
                if (start < 0 || end <= start || points.first() != (0L to start)) return null
                points.forEachIndexed { i, (offset, original) ->
                    val from = base + offset
                    val to = points.getOrNull(i + 1)?.let { base + it.first } ?: limit
                    val originalLimit = points.getOrNull(i + 1)?.second ?: end
                    // Independent sample-to-ms truncations can differ by one tick.
                    if (from >= to || original < start || original >= originalLimit ||
                        original + (to - from) > originalLimit + 1) return null
                    spans.add(Span(from, to, original))
                }
            }
            return VadSpeakerTimeline(spans)
        }
    }

    fun restore(speech: List<DiarizedSegment>): List<DiarizedSegment> = buildList {
        for (turn in speech) {
            val start = (turn.startSec * 1000).toLong()
            val end = (turn.endSec * 1000).toLong()
            val match = spans.binarySearchBy(start) { it.start }
            var index = if (match >= 0) match else (-match - 2).coerceAtLeast(0)
            while (index < spans.size) {
                val span = spans[index++]
                if (span.start >= end) break
                val left = maxOf(start, span.start)
                val right = minOf(end, span.end)
                if (left < right) {
                    add(turn.copy(
                        startSec = (span.original + left - span.start) / 1000f,
                        endSec = (span.original + right - span.start) / 1000f,
                    ))
                }
            }
        }
    }
}
