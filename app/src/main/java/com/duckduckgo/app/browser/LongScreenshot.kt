/*
 * Copyright (c) 2026 DuckDuckGo
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.duckduckgo.app.browser

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.webkit.WebView
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Captures the whole page by scrolling it one screen at a time and drawing every screen into a single bitmap. */
object LongScreenshot {

    /** Limits memory use: with 2 bytes per pixel this is about 80 MB. */
    private const val MAX_PIXELS = 40_000_000
    private const val RENDER_DELAY_MS = 220L
    private const val SCRIPT_TIMEOUT_MS = 1_000L

    class Result(
        val bitmap: Bitmap,
        /** True when the page was too long and only its top part was captured. */
        val truncated: Boolean,
    )

    /** Must be called on the main thread. The scroll position and page styles are restored afterwards. */
    suspend fun capture(webView: DuckDuckGoWebView): Result {
        val width = webView.width
        val screenHeight = webView.height
        check(width > 0 && screenHeight > 0) { "WebView is not laid out" }

        val pageHeight = maxOf(webView.contentScrollRange(), screenHeight)
        val height = minOf(pageHeight, maxOf(MAX_PIXELS / width, screenHeight))
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        bitmap.eraseColor(Color.WHITE)
        val canvas = Canvas(bitmap)

        val originalX = webView.scrollX
        val originalY = webView.scrollY
        val scrollBarEnabled = webView.isVerticalScrollBarEnabled
        webView.isVerticalScrollBarEnabled = false
        try {
            var capturedHeight = 0
            var screen = 0
            while (capturedHeight < height) {
                webView.scrollTo(originalX, minOf(capturedHeight, pageHeight - screenHeight))
                // fixed and sticky elements would otherwise show up again on every screen
                if (height > screenHeight) {
                    if (screen == 0) webView.runScript(HIDE_BOTTOM_BARS) else if (screen == 1) webView.runScript(HIDE_FIXED_ELEMENTS)
                }
                delay(RENDER_DELAY_MS)

                val bottom = minOf(webView.scrollY + screenHeight, height)
                if (bottom <= capturedHeight) break
                canvas.save()
                canvas.clipRect(0, capturedHeight, width, bottom)
                // the WebView draws using page coordinates, so each screen lands at its own position
                canvas.translate(-webView.scrollX.toFloat(), 0f)
                webView.draw(canvas)
                canvas.restore()

                capturedHeight = bottom
                screen++
            }
        } catch (e: Throwable) {
            bitmap.recycle()
            throw e
        } finally {
            webView.evaluateJavascript(RESTORE_ELEMENTS, null)
            webView.scrollTo(originalX, originalY)
            webView.isVerticalScrollBarEnabled = scrollBarEnabled
        }
        return Result(bitmap, truncated = pageHeight > height)
    }

    private suspend fun WebView.runScript(script: String) {
        withTimeoutOrNull(SCRIPT_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                evaluateJavascript(script) { if (continuation.isActive) continuation.resume(Unit) }
            }
        }
    }

    private fun elementsScript(body: String): String = """
        (function() {
            var saved = window.__ddgLongShot || (window.__ddgLongShot = []);
            var elements = document.querySelectorAll('body *');
            for (var i = 0; i < elements.length; i++) {
                var element = elements[i];
                var position = getComputedStyle(element).position;
                var change = function(name, value) {
                    saved.push([element, name, element.style.getPropertyValue(name), element.style.getPropertyPriority(name)]);
                    element.style.setProperty(name, value, 'important');
                };
                $body
            }
        })();
    """.trimIndent()

    private val HIDE_BOTTOM_BARS = elementsScript(
        """
        if (position === 'fixed') {
            var rect = element.getBoundingClientRect();
            if (rect.top > window.innerHeight / 2) change('visibility', 'hidden');
        }
        """,
    )

    private val HIDE_FIXED_ELEMENTS = elementsScript(
        """
        if (position === 'fixed') {
            change('visibility', 'hidden');
        } else if (position === 'sticky') {
            change('position', 'relative');
            change('top', 'auto');
            change('bottom', 'auto');
        }
        """,
    )

    private val RESTORE_ELEMENTS = """
        (function() {
            var saved = window.__ddgLongShot || [];
            for (var i = saved.length - 1; i >= 0; i--) {
                var item = saved[i];
                if (item[2]) {
                    item[0].style.setProperty(item[1], item[2], item[3]);
                } else {
                    item[0].style.removeProperty(item[1]);
                }
            }
            delete window.__ddgLongShot;
        })();
    """.trimIndent()
}
