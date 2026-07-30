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

package ss.document

import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalView
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.ss.design.compose.theme.SsTheme
import app.ss.design.compose.widget.scaffold.LocalNavbarController
import app.ss.design.compose.widget.scaffold.NavbarController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DocumentScreenUiTest {

    @Test
    fun `ordinary document does not acquire or leak keep awake`() {
        assertKeepAwakeWhileMounted(expected = true) {
            Box(Modifier.keepScreenOn())
        }
        assertKeepAwakeWhileMounted(expected = false) {
            SsTheme(useDynamicTheme = false) {
                CompositionLocalProvider(
                    LocalNavbarController provides EnabledNavbarController,
                ) {
                    DocumentScreenUi(
                        State.Loading(
                            hasCover = true,
                            eventSink = {},
                        )
                    )
                }
            }
        }
    }

    private fun assertKeepAwakeWhileMounted(
        expected: Boolean,
        content: @Composable () -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        lateinit var hostView: View

        try {
            controller.get().setContent {
                hostView = LocalView.current
                content()
            }
            assertEquals(
                "An ordinary document must allow the configured display timeout",
                expected,
                hostView.keepScreenOn,
            )
        } finally {
            controller.pause().stop().destroy()
        }

        assertFalse("Disposal must release the keep-awake request", hostView.keepScreenOn)
    }

    private object EnabledNavbarController : NavbarController {
        override val enabled = true

        override fun hide() = Unit

        override fun show() = Unit
    }
}
