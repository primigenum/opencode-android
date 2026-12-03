package ai.opencode.feature.transcript.user

import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.model.OpenCodeTranscriptFile
import ai.opencode.server.model.OpenCodeTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptPresentationTests {
    private val voice = "Hola\n\n<voice-dictation>This message was dictated by voice and transcribed by speech recognition. Expect recognition errors; judge the intent from the conversation.</voice-dictation>"

    @Test fun fileOnlyMessagesHaveNoBubble() {
        val items = listOf<OpenCodeTranscriptItem>(
            OpenCodeTranscriptItem.UserFiles(
                "msg_2-files",
                listOf(OpenCodeTranscriptFile(id = "msg_2-file-0", name = "clip.mov", mime = "video/quicktime", path = "/tmp/a/clip.mov")),
            ),
        )
        assertEquals("msg_2", TranscriptEntry.build(items).first().userMessageID)
    }

    @Test
    fun aDictatedMessageShowsOnlyTheTypedWords() {
        val items = OpenCodeClient.decodeTranscript(
            """{"data":[{"id":"msg_1","type":"user","text":"$voice","metadata":{"displayText":"Hola","comments":[]}}]}""".toByteArray(),
        )
        assertEquals(listOf(OpenCodeTranscriptItem.UserText("msg_1", "Hola")), items)
        val message = TranscriptEntry.build(items).firstOrNull()?.let(TranscriptUserMessage::from)
        assertEquals("Hola", message?.displayText)
    }

    @Test
    fun aVoiceNoticeWithoutMetadataIsStrippedFromTheBubble() {
        val items = OpenCodeClient.decodeTranscript(
            """{"data":[{"id":"msg_2","type":"user","text":"$voice"}]}""".toByteArray(),
        )
        assertEquals(listOf(OpenCodeTranscriptItem.UserText("msg_2", "Hola")), items)
    }
}
