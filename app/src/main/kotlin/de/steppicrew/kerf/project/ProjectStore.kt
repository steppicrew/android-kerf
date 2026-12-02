package de.steppicrew.kerf.project

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A video appended to a project's first one, to be joined with it. */
data class ProjectPart(
    val uri: String,
    val name: String,
    val durationUs: Long,
)

/**
 * A recently opened video and how it was edited, so the user can continue where they left off.
 * With [appended] videos, times are on the timeline that runs through all of them.
 */
data class Project(
    val uri: String,
    val name: String,
    val durationUs: Long,
    /** The kept segments' source ranges `[startUs, endUs)`. */
    val segments: List<Pair<Long, Long>>,
    val markInUs: Long? = null,
    val markOutUs: Long? = null,
    /** The playhead, in source time. */
    val positionUs: Long = 0,
    /** When it was last changed or opened, in epoch milliseconds. */
    val savedAt: Long = 0,
    val appended: List<ProjectPart> = emptyList(),
) {
    val resultUs: Long get() = segments.sumOf { (start, end) -> end - start }

    /**
     * The same video under another link: the picker and a sharing app name one file differently,
     * and a shared link stops working when Kerf closes. Name and length together identify it.
     */
    fun isSameVideo(other: Project): Boolean = uri == other.uri || (name == other.name && durationUs == other.durationUs)
}

/**
 * The recent projects, one JSON file each in app-private storage (never backed up). A video picked
 * in the system picker keeps its read permission while it is on the list; forgetting it, or
 * dropping off the end of the list, gives the permission back.
 */
class ProjectStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val dir = File(context.filesDir, "projects")
    private val lock = Mutex()
    private val _recent = MutableStateFlow<List<Project>>(emptyList())

    /** Most recently saved first. */
    val recent: StateFlow<List<Project>> = _recent.asStateFlow()

    private val loaded = scope.async(Dispatchers.IO) { _recent.value = load() }

    /** The saved project of [video], which needs only the link, name and length set. */
    suspend fun find(video: Project): Project? {
        loaded.await()
        return _recent.value.find { it.uri == video.uri } ?: _recent.value.find { it.isSameVideo(video) }
    }

    /**
     * Keeps the read permission for [uri] across restarts. Only a picker's URIs can keep it; a
     * shared or opened-with video is readable until Kerf's process ends.
     */
    fun keepAccess(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            Log.i(TAG, "No lasting permission for $uri")
        }
    }

    fun save(project: Project) =
        scope.launch {
            loaded.await()
            lock.withLock {
                val stamped = project.copy(savedAt = System.currentTimeMillis())
                val (same, others) = _recent.value.partition { it.isSameVideo(project) }
                val all = listOf(stamped) + others
                _recent.value = all.take(MAX_PROJECTS)
                withContext(Dispatchers.IO) {
                    // Under a new link, the old entry goes, along with its permission.
                    same.filter { it.uri != project.uri }.forEach(::delete)
                    write(stamped)
                    all.drop(MAX_PROJECTS).forEach(::delete)
                }
            }
        }

    fun forget(uri: String) =
        scope.launch {
            loaded.await()
            lock.withLock {
                val project = _recent.value.find { it.uri == uri } ?: return@withLock
                _recent.update { list -> list.filter { it.uri != uri } }
                withContext(Dispatchers.IO) { delete(project) }
            }
        }

    private fun load(): List<Project> =
        dir
            .listFiles { file -> file.extension == "json" }
            .orEmpty()
            .mapNotNull { file ->
                try {
                    parse(JSONObject(file.readText()))
                } catch (e: JSONException) {
                    Log.w(TAG, "Dropping unreadable project ${file.name}", e)
                    file.delete()
                    null
                } catch (e: IOException) {
                    Log.w(TAG, "Cannot read project ${file.name}", e)
                    null
                }
            }.sortedByDescending { it.savedAt }

    private fun write(project: Project) {
        dir.mkdirs()
        val target = file(project.uri)
        // Write aside and rename, so a crash mid-write never leaves a broken project behind.
        val temp = File(dir, target.name + ".tmp")
        try {
            temp.writeText(json(project).toString())
            if (!temp.renameTo(target)) throw IOException("Cannot replace ${target.name}")
        } catch (e: IOException) {
            Log.w(TAG, "Cannot save project", e)
            temp.delete()
        }
    }

    private fun delete(project: Project) {
        file(project.uri).delete()
        val stillListed = _recent.value.flatMap { listOf(it.uri) + it.appended.map(ProjectPart::uri) }.toSet()
        for (uri in listOf(project.uri) + project.appended.map(ProjectPart::uri)) {
            if (uri in stillListed) continue
            try {
                context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // It never had a lasting permission.
            }
        }
    }

    private fun file(uri: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    private fun json(project: Project): JSONObject =
        JSONObject()
            .put("version", FORMAT_VERSION)
            .put("uri", project.uri)
            .put("name", project.name)
            .put("durationUs", project.durationUs)
            .put("segments", JSONArray(project.segments.map { (start, end) -> JSONArray(listOf(start, end)) }))
            .put("markInUs", project.markInUs ?: JSONObject.NULL)
            .put("markOutUs", project.markOutUs ?: JSONObject.NULL)
            .put("positionUs", project.positionUs)
            .put("savedAt", project.savedAt)
            .put(
                "appended",
                JSONArray(
                    project.appended.map { JSONObject().put("uri", it.uri).put("name", it.name).put("durationUs", it.durationUs) },
                ),
            )

    private fun parse(json: JSONObject): Project {
        val segments = json.getJSONArray("segments")
        return Project(
            uri = json.getString("uri"),
            name = json.getString("name"),
            durationUs = json.getLong("durationUs"),
            segments = (0 until segments.length()).map { segments.getJSONArray(it).let { range -> range.getLong(0) to range.getLong(1) } },
            markInUs = json.optLongOrNull("markInUs"),
            markOutUs = json.optLongOrNull("markOutUs"),
            positionUs = json.optLong("positionUs"),
            savedAt = json.optLong("savedAt"),
            appended =
                json
                    .optJSONArray("appended")
                    ?.let { parts ->
                        (0 until parts.length()).map { i ->
                            parts.getJSONObject(i).let { ProjectPart(it.getString("uri"), it.getString("name"), it.getLong("durationUs")) }
                        }
                    }.orEmpty(),
        )
    }

    private fun JSONObject.optLongOrNull(name: String): Long? = if (isNull(name)) null else getLong(name)

    private companion object {
        const val TAG = "Kerf"
        const val FORMAT_VERSION = 1
        const val MAX_PROJECTS = 20
    }
}
