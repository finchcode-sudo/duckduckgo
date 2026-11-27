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

package com.duckduckgo.app.browser.omnibar

import android.content.Context
import androidx.core.content.edit
import javax.inject.Inject

enum class SearchEngine(val displayName: String) {
    DUCKDUCKGO("DuckDuckGo"),
    BING("Bing"),
}

/** Stores the search engine used for queries typed by the user. */
class SearchEnginePreference @Inject constructor(
    private val context: Context,
) {
    private val preferences by lazy { context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE) }

    var searchEngine: SearchEngine
        get() {
            val name = preferences.getString(KEY_SEARCH_ENGINE, null)
            return SearchEngine.entries.firstOrNull { it.name == name } ?: SearchEngine.DUCKDUCKGO
        }
        set(value) = preferences.edit { putString(KEY_SEARCH_ENGINE, value.name) }

    private companion object {
        const val FILE_NAME = "com.duckduckgo.app.search_engine"
        const val KEY_SEARCH_ENGINE = "SEARCH_ENGINE"
    }
}
