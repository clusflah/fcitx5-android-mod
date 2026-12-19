/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024-2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.utils

import java.io.File
import java.util.zip.ZipInputStream

/**
 * @return top-level files in zip file
 */
fun ZipInputStream.extract(destDir: File): List<File> {
    var entry = nextEntry
    val canonicalDest = destDir.canonicalPath
    val canonicalDestPrefix = if (canonicalDest.endsWith(File.separator)) canonicalDest else canonicalDest + File.separator
    while (entry != null) {
        val dest = File(destDir, entry.name)
        val destCanonical = dest.canonicalPath
        if (destCanonical != canonicalDest && !destCanonical.startsWith(canonicalDestPrefix)) {
            throw SecurityException("Zip Slip blocked: ${entry.name}")
        }
        if (entry.isDirectory) {
            dest.mkdirs()
        } else {
            val parent = dest.parentFile
            if (parent?.exists() == false) {
                parent.mkdirs()
            }
            dest.outputStream().use { out -> copyTo(out) }
        }
        entry = nextEntry
    }
    return destDir.listFiles()?.toList() ?: emptyList()
}
