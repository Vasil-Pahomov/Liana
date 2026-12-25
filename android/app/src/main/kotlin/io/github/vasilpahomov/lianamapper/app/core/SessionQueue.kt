package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.base.model.MappingSession
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The stored sessions as the app changes and lists them: saves, deletes and listings are carried out one at a
 * time, in the order they were asked for, in [scope] (which should outlive the screens: IO, not the view model's).
 *
 * The listing goes through the same queue as the changes. Listed beside it, a listing asked for right after a
 * delete could read the files before the delete ran and put the deleted session back on the screen, and one asked
 * for when a session ends could miss its last save.
 *
 * What is queued when [close] is called is still carried out; after that, requests are ignored.
 */
internal class SessionQueue(
    private val library: SessionLibrary,
    scope: CoroutineScope,
    private val onProblem: (MapperProblem) -> Unit,
) {
    private sealed interface Op {
        class Save(val session: MappingSession) : Op
        class Delete(val unit: String, val name: String) : Op
        data object Refresh : Op
    }

    private val ops = Channel<Op>(Channel.UNLIMITED)
    private val listed = MutableStateFlow<List<SavedSession>>(emptyList())

    /** The stored sessions of every unit as the last [refresh] found them, the most recently saved first. */
    val sessions: StateFlow<List<SavedSession>> = listed.asStateFlow()

    init {
        scope.launch {
            for (op in ops) {
                try {
                    when (op) {
                        is Op.Save -> library.save(op.session)
                        is Op.Delete -> library.delete(op.unit, op.name)
                        Op.Refresh -> listed.value = library.list()
                    }
                } catch (e: IOException) {
                    onProblem(MapperProblem(MapperError.STORAGE, e.toString()))
                } catch (e: IllegalArgumentException) {
                    // a name the store cannot take (too long)
                    onProblem(MapperProblem(MapperError.STORAGE, e.toString()))
                }
            }
        }
    }

    fun save(session: MappingSession) {
        ops.trySend(Op.Save(session))
    }

    /** Deletes a stored session (and its frame dumps) for good; it leaves [sessions] at once. */
    fun delete(unit: String, name: String) {
        listed.update { list -> list.filterNot { it.unit == unit && it.name == name } }
        ops.trySend(Op.Delete(unit, name))
    }

    /** Lists the stored sessions again, after every change asked for before. */
    fun refresh() {
        ops.trySend(Op.Refresh)
    }

    fun close() {
        ops.close()
    }
}
