package com.xianying.g0.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class MobileClipTokenizerTest {
    @Test
    fun tokenizesOfficialPromptIntoFixed77TokenSequence() {
        val vocab = File("src/main/assets/mobileclip/bpe_simple_vocab_16e6.gzip")
        val tokenizer = MobileClipTokenizer(
            GZIPInputStream(vocab.inputStream()),
            contextLength = 77,
        )
        val actual = tokenizer.encode("a photo of a sunset")

        assertEquals(77, actual.size)
        assertArrayEquals(
            longArrayOf(49406, 320, 1125, 539, 320, 3424, 49407, 0),
            actual.copyOfRange(0, 8),
        )
    }
}
