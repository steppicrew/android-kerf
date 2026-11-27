package de.steppicrew.kerf.edit

/** Undo/redo over immutable snapshots. Pushing a new state drops the redo branch. */
class History<T> private constructor(
    val present: T,
    private val past: List<T>,
    private val future: List<T>,
    private val limit: Int,
) {
    constructor(initial: T, limit: Int = DEFAULT_LIMIT) : this(initial, emptyList(), emptyList(), limit)

    val canUndo: Boolean get() = past.isNotEmpty()
    val canRedo: Boolean get() = future.isNotEmpty()

    fun push(state: T): History<T> = if (state == present) this else History(state, (past + present).takeLast(limit), emptyList(), limit)

    fun undo(): History<T> = if (canUndo) History(past.last(), past.dropLast(1), listOf(present) + future, limit) else this

    fun redo(): History<T> = if (canRedo) History(future.first(), past + present, future.drop(1), limit) else this

    private companion object {
        const val DEFAULT_LIMIT = 100
    }
}
