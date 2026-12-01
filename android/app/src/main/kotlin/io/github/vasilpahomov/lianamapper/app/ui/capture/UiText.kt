package io.github.vasilpahomov.lianamapper.app.ui.capture

import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/**
 * Text to show, built without Android so that it can be unit-tested; resolved in composition.
 *
 * An argument may itself be a [UiText]: it is resolved first, so that one message can quote another (the
 * snackbar about a rejected station quotes the problem that sank it).
 */
sealed interface UiText {
    data class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : UiText

    /** [count] picks the quantity; with no [args] it is also the one format argument. */
    data class Plural(@PluralsRes val id: Int, val count: Int, val args: List<Any> = emptyList()) : UiText
}

@Composable
@ReadOnlyComposable
fun UiText.resolve(): String {
    // read so that the text is resolved again when the locale changes, as stringResource does
    LocalConfiguration.current
    return resolve(LocalContext.current.resources)
}

/** The same outside composition: a snackbar shown from a coroutine, a log line. */
fun UiText.resolve(resources: Resources): String = when (this) {
    // without arguments the string is not run through the formatter, so a lone "%" stays as written
    is UiText.Res -> if (args.isEmpty()) resources.getString(id) else resources.getString(id, *formatArgs(args, resources))
    is UiText.Plural -> {
        val formatArgs = if (args.isEmpty()) arrayOf<Any>(count) else formatArgs(args, resources)
        resources.getQuantityString(id, count, *formatArgs)
    }
}

private fun formatArgs(args: List<Any>, resources: Resources): Array<Any> =
    Array(args.size) { i ->
        val arg = args[i]
        if (arg is UiText) arg.resolve(resources) else arg
    }
