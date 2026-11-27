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

package com.duckduckgo.downloads.impl

import java.io.File

/**
 * Atomically creates a new file in [directory], appending -1, -2, ... to [fileName] while the name is taken.
 * Creating the file reserves the name, so concurrent downloads can't end up writing to the same file.
 */
internal fun createUniqueFile(directory: File, fileName: String): File {
    if (!directory.exists()) directory.mkdirs()

    val dotIndex = fileName.lastIndexOf('.').takeIf { it > 0 } ?: fileName.length
    val name = fileName.substring(0, dotIndex)
    val extension = fileName.substring(dotIndex)

    var file = File(directory, fileName)
    var count = 1
    while (!file.createNewFile()) {
        file = File(directory, "$name-${count++}$extension")
    }
    return file
}
