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

    /** Changes the present without a step of its own: undo goes back past it as before. */
    fun replace(state: T): History<T> = History(state, past, future, limit)

    /** Every step changed alike, e.g. to express the edits on a longer video; the position stays. */
    fun map(transform: (T) -> T): History<T> = History(transform(present), past.map(transform), future.map(transform), limit)

    fun undo(): History<T> = if (canUndo) History(past.last(), past.dropLast(1), listOf(present) + future, limit) else this

    fun redo(): History<T> = if (canRedo) History(future.first(), past + present, future.drop(1), limit) else this

    private companion object {
        const val DEFAULT_LIMIT = 100
    }
}
