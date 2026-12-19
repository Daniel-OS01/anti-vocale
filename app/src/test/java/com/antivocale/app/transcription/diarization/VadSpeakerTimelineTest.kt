package com.antivocale.app.transcription.diarization

import com.antivocale.app.transcription.TimedSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VadSpeakerTimelineTest {
    @Test
    fun singleSpanKeepsOriginalSpeechOnset() {
        val timeline = requireNotNull(VadSpeakerTimeline.create(
            listOf(FloatArray(32000)), 16000, listOf(5000L to 7000L), emptyList(),
        ))
        assertEquals(
            listOf(DiarizedSegment(5.25f, 6.5f, 2, 0.8f)),
            timeline.restore(listOf(DiarizedSegment(0.25f, 1.5f, 2, 0.8f))),
        )
    }

    @Test
    fun mergedSpeechAndChunkSeamsVoteOnlyInOriginalSpeechSpans() {
        val timeline = requireNotNull(VadSpeakerTimeline.create(
            listOf(FloatArray(32000), FloatArray(16000)), 16000,
            listOf(2000L to 7000L, 9000L to 10000L),
            listOf(listOf(0L to 2000L, 1000L to 6000L), emptyList()),
        ))
        val mapped = timeline.restore(listOf(
            DiarizedSegment(0f, 1.5f, 0, null), DiarizedSegment(1.5f, 3f, 1, null),
        ))
        val cues = listOf(
            TimedSegment(2000, 3000, "א"), TimedSegment(3000, 6000, "…"),
            TimedSegment(6000, 6500, "ב"), TimedSegment(6500, 7000, "в"),
            TimedSegment(9000, 10000, "г"),
        )
        assertEquals(listOf(0, null, 0, 1, 1), SpeakerLabeler.label(cues, mapped))
        assertEquals(4, mapped.size)
    }

    @Test
    fun missingOrInconsistentTimingIsNotGuessed() {
        val chunks = listOf(FloatArray(16000))
        assertNull(VadSpeakerTimeline.create(chunks, 16000, emptyList(), emptyList()))
        assertNull(VadSpeakerTimeline.create(chunks, 16000, listOf(0L to 100L), emptyList()))
        assertNull(VadSpeakerTimeline.create(chunks, 16000, listOf(0L to 1000L), listOf(listOf(1L to 0L))))
    }
}
