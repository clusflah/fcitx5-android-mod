/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Built-in plugins shipped inside the app's assets (release builds).
 */
package org.fcitx.fcitx5.android.core.data

import androidx.annotation.StringRes
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.utils.appContext

object BundledPlugins {

    private class Entry(
        val name: String,
        val domain: String?,
        @StringRes val description: Int,
        /** true: the plugin has data files (assets/bundled/<name>/), skipped if they are missing */
        val hasData: Boolean = true,
        val serviceClass: String? = null,
        val settingsActivity: String? = null
    )

    private val entries = listOf(
        Entry("rime", "fcitx5-rime", R.string.bundled_rime),
    )

    /** assets directory holding a plugin's data files and its descriptor.json */
    fun assetPrefix(name: String) = "bundled/$name/"

    private fun hasData(name: String) =
        runCatching { appContext.assets.list(assetPrefix(name).trimEnd('/')) }
            .getOrNull()?.isNotEmpty() == true

    /** The built-in plugins present in this build (release builds only, debug builds are plain). */
    fun descriptors(): List<PluginDescriptor> = entries
        .filter { BuildConfig.BUILD_TYPE == "release" }
        .filter { !it.hasData || hasData(it.name) }
        .map {
            PluginDescriptor(
                packageName = PluginDescriptor.pluginPackagePrefix + it.name,
                apiVersion = PluginDescriptor.pluginAPI,
                domain = it.domain,
                description = appContext.getString(it.description),
                hasService = it.serviceClass != null,
                versionName = "${appContext.getString(R.string.bundled_plugin)} ${BuildConfig.VERSION_NAME}",
                nativeLibraryDir = "",
                bundled = true,
                hasData = it.hasData,
                serviceClass = it.serviceClass,
                settingsActivity = it.settingsActivity
            )
        }
}
