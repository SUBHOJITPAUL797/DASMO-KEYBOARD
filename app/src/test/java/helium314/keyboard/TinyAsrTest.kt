// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.voice.VoiceTranslateManager
import helium314.keyboard.latin.voice.tinyasr.TinyAsrEventParser
import helium314.keyboard.latin.voice.tinyasr.TinyAsrModelManager
import helium314.keyboard.latin.voice.tinyasr.TinyAsrNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TinyAsrTest {

    @Test
    fun testDefaultVoiceEngineIsTinyAsr() {
        assertEquals("tinyasr", VoiceTranslateManager.ENGINE_TINYASR)
        assertEquals("google", VoiceTranslateManager.ENGINE_GOOGLE)
        assertEquals(VoiceTranslateManager.ENGINE_TINYASR, Defaults.PREF_VOICE_ENGINE)
        assertEquals("auto", Defaults.PREF_TINYASR_VOICE_LANG)
        assertEquals(10, TinyAsrNative.versionOrDefault())
        assertEquals(listOf("bn", "en", "hi"), TinyAsrModelManager.SUPPORTED_LANGUAGES)
    }

    @Test
    fun testLidConfidenceThresholds() {
        assertEquals(0.85f, TinyAsrModelManager.minLidProbabilityForDuration(1.0f, isFinal = false), 0.001f)
        assertEquals(0.75f, TinyAsrModelManager.minLidProbabilityForDuration(2.5f, isFinal = false), 0.001f)
        assertEquals(0.60f, TinyAsrModelManager.minLidProbabilityForDuration(6.0f, isFinal = false), 0.001f)
        assertEquals(0.40f, TinyAsrModelManager.minLidProbabilityForDuration(0.8f, isFinal = true), 0.001f)
    }

    @Test
    fun testResolveModelsJsonResolvesMultilingualPacksAndLid() {
        val sampleJson = """
            [
              { "languages": ["tinylid"], "model": "https://example.com/tinylid.bin.gz", "version": 10 },
              { "languages": ["tinypar"], "model": "https://example.com/tinypar.tpar.gz", "version": 10 },
              { "languages": ["silero-vad"], "model": "https://example.com/vad.onnx.gz", "version": 10 },
              { "languages": ["en", "ru", "uk"], "model": "https://example.com/en-ru-uk.tzf.gz", "version": 10 },
              { "languages": ["hi", "hi-Deva", "mr", "ur"], "model": "https://example.com/hi-mr-ur.tzf.gz", "version": 10 },
              { "languages": ["bn"], "model": "https://example.com/bn.tzf.gz", "version": 10 }
            ]
        """.trimIndent()
        val resolved = TinyAsrModelManager.resolveModelsJson(sampleJson, maxVersion = 10)
        assertEquals("https://example.com/bn.tzf.gz", resolved["bn"]?.url)
        assertEquals("https://example.com/en-ru-uk.tzf.gz", resolved["en"]?.url)
        assertEquals("https://example.com/hi-mr-ur.tzf.gz", resolved["hi"]?.url)
        assertEquals("https://example.com/tinylid.bin.gz", resolved["tinylid"]?.url)
    }

    @Test
    fun testResolveModelsJsonFollowsVersionRule() {
        val sampleJson = """
            [
              { "languages": ["tinylid"], "model": "https://example.com/tinylid-v10.bin.gz", "version": 10 },
              { "languages": ["tinypar"], "model": "https://example.com/tinypar-v10.tpar.gz", "version": 10 },
              { "languages": ["silero-vad"], "model": "https://example.com/vad-v10.onnx.gz", "version": 10 },
              { "languages": ["bn"], "model": "https://example.com/bn-v10.tzf.gz", "version": 10 },
              { "languages": ["bn"], "model": "https://example.com/bn-v10-second.tzf.gz", "version": 10 },
              { "languages": ["gu", "bn", "pa"], "model": "https://example.com/multi-v9.tzf.gz", "version": 9 },
              { "languages": ["bn"], "model": "https://example.com/bn-v11-future.tzf.gz", "version": 11 },
              { "languages": ["SILERO_VAD"], "model": "https://example.com/vad-v12-future.onnx.gz", "version": 12 }
            ]
        """.trimIndent()

        val resolvedV10 = TinyAsrModelManager.resolveModelsJson(sampleJson, maxVersion = 10)
        // Highest version <= 10 wins; for ties at version 10, first entry wins
        assertEquals("https://example.com/bn-v10.tzf.gz", resolvedV10["bn"]?.url)
        assertEquals(10, resolvedV10["bn"]?.version)
        assertEquals("https://example.com/vad-v10.onnx.gz", resolvedV10["silero-vad"]?.url)
        assertEquals("https://example.com/tinypar-v10.tpar.gz", resolvedV10["tinypar"]?.url)
        assertEquals("https://example.com/multi-v9.tzf.gz", resolvedV10["gu"]?.url)

        val resolvedV11 = TinyAsrModelManager.resolveModelsJson(sampleJson, maxVersion = 11)
        assertEquals("https://example.com/bn-v11-future.tzf.gz", resolvedV11["bn"]?.url)
        assertEquals(11, resolvedV11["bn"]?.version)
    }

    @Test
    fun testEventParserCommitPartialJoinAndReplace() {
        val parser = TinyAsrEventParser()

        val changed1 = parser.applyEvents(
            """[{"type":"partial","open":[{"text":"তুমি","start":0.1,"end":0.3}],"tail":[{"text":"কেমন","start":0.3,"end":0.6}]}]"""
        )
        assertTrue(changed1)
        assertEquals("", parser.committedText)
        assertEquals("তুমি কেমন", parser.previewText)

        val changed2 = parser.applyEvents(
            """[
                {"type":"commit","words":[
                    {"text":"তুমি","start":0.1,"end":0.3},
                    {"text":"কেমন","start":0.3,"end":0.6},
                    {"text":"আছো","start":0.6,"end":0.9},
                    {"text":"?","start":0.9,"end":0.95,"join":true}
                ]},
                {"type":"eou","at":1.20,"p":0.94}
            ]"""
        )
        assertTrue(changed2)
        assertEquals("তুমি কেমন আছো?", parser.committedText)
        assertEquals("তুমি কেমন আছো?", parser.finalText)

        // Replace event replaces all prior committed words (e.g. tinypar paragraph formatting at finish)
        val changed3 = parser.applyEvents(
            """[{"type":"replace","words":[
                {"text":"তুমি","start":0.1,"end":0.3},
                {"text":"কেমন","start":0.3,"end":0.6},
                {"text":"আছো?","start":0.6,"end":0.95},
                {"text":"\n\n","start":0.95,"end":0.95,"join":true},
                {"text":"ভালো।","start":1.0,"end":1.4}
            ]}]"""
        )
        assertTrue(changed3)
        assertEquals("তুমি কেমন আছো?\n\nভালো।", parser.finalText)

        // Malformed JSON does not crash or corrupt state
        assertFalse(parser.applyEvents("not valid json"))
        assertEquals("তুমি কেমন আছো?\n\nভালো।", parser.finalText)
    }

    @Test
    fun testEventParserEmptyEvents() {
        val parser = TinyAsrEventParser()
        assertFalse(parser.applyEvents(null))
        assertFalse(parser.applyEvents(""))
        assertFalse(parser.applyEvents("[]"))
        assertEquals("", parser.finalText)
    }
}
