/*
 * Copyright (c) 2026. Adventech <info@adventech.io>
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NON-INFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package ss.services.storage.impl

import io.adventech.blockkit.model.input.Highlight
import io.adventech.blockkit.model.input.HighlightColor
import io.adventech.blockkit.model.input.PDFAuxAnnotations
import io.adventech.blockkit.model.input.Underline
import io.adventech.blockkit.model.input.UserInputRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class UserInputRequestConverterTest {

    @Test
    fun `all supported request variants round trip through the outbox converter`() {
        val requests = listOf(
            UserInputRequest.Annotation(
                blockId = "pdf-1",
                pdfId = "pdf-1",
                data = listOf(PDFAuxAnnotations(2, listOf("Б & 漢字", "quoted \"annotation\""))),
            ),
            UserInputRequest.Appeal("appeal-1", true),
            UserInputRequest.Checklist("checklist-1", listOf(0, 2)),
            UserInputRequest.Comment("comment-1", "Ține minte & <safe>"),
            UserInputRequest.Completion("completion-1", mapOf("step" to "done")),
            UserInputRequest.Highlights(
                "highlight-1",
                listOf(Highlight(1, 4, 3, HighlightColor.YELLOW)),
            ),
            UserInputRequest.MultipleChoice("choice-1", 2),
            UserInputRequest.Poll("poll-1", 1),
            UserInputRequest.Question("question-1", "Lukas Б?"),
            UserInputRequest.Underlines(
                "underline-1",
                listOf(Underline(5, 9, 4, HighlightColor.BLUE)),
            ),
        )

        requests.forEach { request ->
            val encoded = Converters.fromUserInputRequest(request)
            assertNotNull(encoded)
            assertEquals(request, Converters.toUserInputRequest(encoded))
        }
    }
}
