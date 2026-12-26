package com.wmwlwmwl.lumeterm

import android.content.Context
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.registry.FileProviderRegistry
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel
import io.github.rosemoe.sora.langs.textmate.registry.provider.AssetsFileResolver
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import org.eclipse.tm4e.core.registry.IThemeSource
import java.util.concurrent.atomic.AtomicBoolean

object EditorLanguages {
    private val loaded = AtomicBoolean(false)
    private val lock = Any()

    fun ensureLoaded(context: Context): Boolean {
        if (loaded.get()) return true
        synchronized(lock) {
            if (loaded.get()) return true
            return runCatching {
                FileProviderRegistry.getInstance().addFileProvider(AssetsFileResolver(context.applicationContext.assets))
                val themeRegistry = ThemeRegistry.getInstance()
                listOf("darcula" to true, "quietlight" to false).forEach { (name, dark) ->
                    val path = "textmate/$name.json"
                    val input = FileProviderRegistry.getInstance().tryGetInputStream(path)
                        ?: throw IllegalStateException("缺少主题资源 $path")
                    themeRegistry.loadTheme(
                        ThemeModel(IThemeSource.fromInputStream(input, path, null), name).apply { isDark = dark },
                    )
                }
                GrammarRegistry.getInstance().loadGrammars("textmate/languages.json")
                loaded.set(true)
                AppLog.i("Editor", "textmate loaded")
            }.onFailure { AppLog.e("Editor", "textmate load failed", it) }.isSuccess
        }
    }

    fun colorScheme(dark: Boolean): EditorColorScheme? = runCatching {
        ThemeRegistry.getInstance().setTheme(if (dark) "darcula" else "quietlight")
        TextMateColorScheme.create(ThemeRegistry.getInstance())
    }.onFailure { AppLog.e("Editor", "textmate color scheme failed", it) }.getOrNull()

    fun languageFor(fileName: String): Language? {
        val scope = scopeNameFor(fileName) ?: return null
        return runCatching { TextMateLanguage.create(scope, false) }
            .onFailure { AppLog.e("Editor", "textmate language failed scope=$scope", it) }
            .getOrNull()
    }
}
