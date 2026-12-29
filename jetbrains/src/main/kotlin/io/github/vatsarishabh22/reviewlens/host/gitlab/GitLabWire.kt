package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.vatsarishabh22.reviewlens.core.*
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat

// GitLab's wire: the GraphQL GitLabClient sends and how it reads GitLab's answers into the host-neutral types (spec/gitlab.md,
// The flow). The list reads run alongside, as one with all of them took 4.8 to 6.4 s for 100 MRs and each alone about 3 s;
// only the MRs' own read can fail the list, so a field an older server lacks costs its part, never the list.

private const val OPEN = "project(fullPath:\$p){mergeRequests(state:opened,first:100){nodes{iid"

/** The open MRs. */
internal const val MERGE_REQUESTS_QUERY = "query(\$p:ID!){currentUser{username} $OPEN title description webUrl updatedAt sourceBranch targetBranch diffHeadSha " +
    "sourceProjectId targetProjectId author{username name}}}}}"

/** Each MR's reviewers with their state, and who approved it: which wait on the viewer, and whether their approval stands (the MRs' own read names who is asking). */
internal const val REVIEWERS_QUERY = "query(\$p:ID!){$OPEN approvedBy{nodes{username}} reviewers{nodes{username mergeRequestInteraction{reviewState}}}}}}}"

/** Each open MR's commits, newest first as GitLab gives them. ponytail: the last 100, as on GitHub; a parent further back is missed. */
internal const val COMMIT_IDS_QUERY = "query(\$p:ID!){$OPEN commits(first:100){nodes{sha}}}}}}"

/** Each open MR's size. */
internal const val COUNTS_QUERY = "query(\$p:ID!){$OPEN diffStatsSummary{additions deletions fileCount}}}}}"

/**
 * The list reads' `data` as [PullRequest]s; [commits], [counts] or [reviewers] null when that read failed: no commits (never
 * "none", which reads as no parent), zero counts, nobody waiting and no word of your approval. An MR with no head yet (`diffHeadSha` null while GitLab
 * computes its diff) takes its newest commit, and with neither it is left out: nothing to review or stack on yet.
 */
fun parseMergeRequests(list: JsonObject, commits: JsonObject?, counts: JsonObject?, reviewers: JsonObject?): List<PullRequest> {
    val viewer = gitlabViewer(list)
    val waiting = byIid(reviewers) { mr ->
        // still owed: added or asked again, or a draft of theirs exists (measured)
        mr.obj("reviewers")?.nodes().orEmpty().any { r -> r.str("username") == viewer && r.obj("mergeRequestInteraction")?.str("reviewState") in setOf("UNREVIEWED", "REVIEW_STARTED") }
    }
    val approved = byIid(reviewers) { mr -> mr.obj("approvedBy")?.nodes()?.any { it.str("username") == viewer }?.takeIf { viewer != null } }
    val mrs = list.obj("project")?.obj("mergeRequests") ?: throw CliException("GitLab did not return this project")
    val ids = byIid(commits) { it.obj("commits")?.let { c -> c.nodes().mapNotNull { n -> n.str("sha") }.reversed() } }
    val sizes = byIid(counts) { it.obj("diffStatsSummary") }
    return mrs.nodes().mapNotNull { mr ->
        val iid = mr.str("iid")!!.toInt()
        val head = mr.str("diffHeadSha") ?: ids[iid]?.lastOrNull() ?: return@mapNotNull null
        val author = mr.obj("author")
        val login = author?.str("username") ?: "ghost" // a deleted account
        val size = sizes[iid]
        PullRequest(iid, mr.str("title").orEmpty(), mr.str("sourceBranch").orEmpty(), head, mr.str("targetBranch").orEmpty(),
            Person(login, author?.str("name")?.ifBlank { null } ?: login), mr.str("description").orEmpty(),
            size?.int("additions") ?: 0, size?.int("deletions") ?: 0, size?.int("fileCount") ?: 0, mr.str("updatedAt").orEmpty(),
            requested = waiting[iid] == true,
            commits = ids[iid], fromFork = mr.get("sourceProjectId") != mr.get("targetProjectId"),
            files = attachments(mr.str("webUrl"), mr.str("targetProjectId")), approved = approved[iid])
    }
}

/** Each MR of a list read's [data], by iid, as [read] makes it; empty when the read failed. */
private fun <T> byIid(data: JsonObject?, read: (JsonObject) -> T?): Map<Int, T> =
    data?.obj("project")?.obj("mergeRequests")?.nodes().orEmpty().mapNotNull { mr -> read(mr)?.let { v -> mr.str("iid")!!.toInt() to v } }.toMap()

/** An MR's discussions, 100 a page; the viewer and the MR's latest push come with each. */
internal const val DISCUSSIONS_QUERY = "query(\$p:ID!,\$n:String!,\$endCursor:String){currentUser{username} project(fullPath:\$p){id mergeRequest(iid:\$n){diffHeadSha " +
    "discussions(first:100,after:\$endCursor){pageInfo{hasNextPage endCursor} nodes{id resolvable resolved resolvedBy{username} notes{nodes{id system url body author{username} " +
    "userPermissions{adminNote resolveNote} position{oldPath newPath oldLine newLine diffRefs{headSha}}}}}}}}}"

/** The pipeline of an MR's latest push, with its jobs that failed or were cancelled and weren't run again. ponytail: the first 100. */
internal const val PIPELINE_QUERY = "query(\$p:ID!,\$n:String!){project(fullPath:\$p){mergeRequest(iid:\$n){headPipeline{status jobs(statuses:[FAILED,CANCELED],retried:false){nodes{allowFailure}}}}}}"

/**
 * [PIPELINE_QUERY]'s answer as an MR's checks (spec/gitlab.md, Checks): a job allowed to fail is no failure, as GitLab
 * passes over it, and a failed pipeline that lists no other is one. A status not known here is never said as passed.
 */
fun parsePipeline(data: JsonObject): Checks {
    val mr = data.obj("project")?.obj("mergeRequest") ?: throw CliException("GitLab did not return this merge request")
    val pipeline = mr.obj("headPipeline") ?: return Checks.of(emptyList())
    val failed = pipeline.obj("jobs")?.nodes().orEmpty().filter { it.get("allowFailure")?.asBoolean != true }.map { CheckResult.FAILED }
    return Checks.of(when (pipeline.str("status")) {
        "SUCCESS", "SKIPPED" -> listOf(CheckResult.PASSED)
        "FAILED", "CANCELED" -> failed.ifEmpty { listOf(CheckResult.FAILED) }
        else -> failed + CheckResult.RUNNING
    })
}

/** The files of an MR's latest push and git's ids of them there (spec/gitlab.md, Files changed since your review). */
internal object PushedFiles {
    /** A renamed file is there by both its names. */
    const val QUERY = "query(\$p:ID!,\$n:String!){project(fullPath:\$p){mergeRequest(iid:\$n){diffHeadSha diffStatsSummary{fileCount} diffStats{path}}}}"

    /** How much alike, in percent, GitLab calls a file renamed (its source, 18.5 and 19). A comment on one sent with another old name posts and answers 500 each time (measured). */
    const val RENAMED_AT = 30

    /** GitLab refuses 120 paths in one query (measured signed in). */
    const val IDS_AT_ONCE = 100
    const val IDS_QUERY = "query(\$p:ID!,\$ref:String!,\$paths:[String!]!){project(fullPath:\$p){repository{blobs(ref:\$ref,paths:\$paths,first:$IDS_AT_ONCE){nodes{path oid}}}}}"

    /** [QUERY]'s paths; throws when they are another push's than [head], or fewer than GitLab counts: a file missing here would hide a push. The count itself falls short on some merged MRs (measured). */
    fun paths(data: JsonObject, head: String): Set<String> {
        val mr = data.obj("project")?.obj("mergeRequest") ?: throw CliException("GitLab did not return this merge request")
        val all = mr.get("diffStats")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { it.asJsonObject.str("path") }.orEmpty()
        if (mr.str("diffHeadSha") != head || all.size < (mr.obj("diffStatsSummary")?.int("fileCount") ?: Int.MAX_VALUE)) throw CliException("GitLab doesn't list every file of this push")
        return all.toSet()
    }

    /** [IDS_QUERY]'s ids by path; a path with no file there is left out. */
    fun ids(data: JsonObject): Map<String, String> {
        val blobs = data.obj("project")?.obj("repository")?.obj("blobs") ?: throw CliException("GitLab did not return this repository's files")
        return blobs.nodes().associate { it.get("path").asString to it.get("oid").asString }
    }
}

/** One push to an MR, as its diff versions list it: a comment is placed on its [head] against its [base]. */
internal data class Push(val base: String, val start: String, val head: String)

/** A diff version as a [Push]; null while GitLab still works it out. */
internal fun pushOf(version: JsonObject): Push? = Push(version.str("base_commit_sha") ?: return null, version.str("start_commit_sha") ?: return null, version.str("head_commit_sha") ?: return null)

/**
 * The draft for new comment [c] on [push] (spec/gitlab.md, Where a comment goes), [lines] what its file changed there; null: nothing.
 */
internal fun commentBody(c: Draft, push: Push, lines: LineChanges?): Map<String, Any?> {
    val file = lines ?: LineChanges(c.path, emptySet(), emptySet())
    // an added line has no old number to say, and an unchanged one without it is never placed
    fun at(n: Int) = mapOf("new_line" to n) + if (n in file.added) emptyMap() else mapOf("old_line" to file.oldLine(n))
    fun end(n: Int) = at(n) + mapOf("type" to if (n in file.added) "new" else null, "line_code" to "${sha1(c.path)}_${file.oldLine(n)}_$n")
    val from = c.startLine
    return mapOf("note" to if (from == null) c.body else suggestionsReaching(c.line - from, c.body),
        "position" to mapOf("position_type" to "text", "base_sha" to push.base, "start_sha" to push.start, "head_sha" to push.head,
            "old_path" to (file.oldPath ?: c.path), "new_path" to c.path) + at(c.line) + if (from == null) emptyMap() else mapOf("line_range" to mapOf("start" to end(from), "end" to end(c.line))))
}

/** A discussion's global id as REST names it. */
internal fun restId(thread: String) = thread.substringAfterLast('/')

/**
 * The one draft for your [replies] to [thread], as GitLab keeps one of yours a thread; [resolved] says it stays so, or
 * publishing would open it again (both measured).
 */
internal fun replyBody(thread: String, replies: List<Draft>, resolved: Boolean): Map<String, Any?> =
    mapOf("note" to replies.joinToString("\n\n") { it.body }, "in_reply_to_discussion_id" to restId(thread)) + if (resolved) mapOf("resolve_discussion" to true) else emptyMap()

private fun sha1(text: String) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(text.toByteArray()))

internal const val RESOLVE = "mutation(\$id:DiscussionID!,\$resolve:Boolean!){discussionToggleResolve(input:{id:\$id,resolve:\$resolve}){errors}}"
internal const val EDIT_NOTE = "mutation(\$id:NoteID!,\$body:String!){updateNote(input:{id:\$id,body:\$body}){errors}}"
internal const val DELETE_NOTE = "mutation(\$id:NoteID!){destroyNote(input:{id:\$id}){errors}}"

private fun discussions(data: JsonObject) = data.obj("project")?.obj("mergeRequest")?.obj("discussions")

/** The `pageInfo` of one [DISCUSSIONS_QUERY] answer. */
internal fun discussionsPage(data: JsonObject): JsonObject? = discussions(data)?.obj("pageInfo")

/**
 * [DISCUSSIONS_QUERY]'s pages as threads: each discussion on the diff (its first note has a position). GitLab moves a
 * thread's line with each push and leaves it on the older push once the line itself, or the file of one on the whole
 * file, changed (measured), so one not on the MR's latest push is outdated (none is while GitLab still works that push
 * out). One on a removed line has only its old line, one on the whole file or an image neither. Notes GitLab writes itself ("changed this line in version 3") are no comments. GraphQL has no first line of
 * a thread on several lines, so it shows at its last.
 */
fun parseDiscussions(pages: List<JsonObject>): List<ReviewThread> = pages.flatMap { page ->
    val me = page.obj("currentUser")?.str("username")
    // an MR the viewer can't see answers null, not an error: read as "no threads", replies waiting on one would lose it
    val list = discussions(page) ?: throw CliException("GitLab did not return this merge request")
    val latest = page.obj("project")?.obj("mergeRequest")?.str("diffHeadSha")
    list.nodes().mapNotNull { d ->
        val notes = d.obj("notes")?.nodes().orEmpty().filter { it.get("system")?.asBoolean != true }
        val first = notes.firstOrNull() ?: return@mapNotNull null
        val at = first.obj("position") ?: return@mapNotNull null
        val comments = notes.map { n ->
            val author = n.obj("author")?.str("username")
            val mayChange = n.allows("adminNote")
            ThreadComment(author ?: "ghost", n.str("body").orEmpty(), n.str("id").orEmpty(), mayChange, mayChange, author != null && author == me)
        }
        val written = at.int("newLine") ?: at.int("oldLine")
        val commit = at.obj("diffRefs")?.str("headSha")
        val resolver = d.obj("resolvedBy")?.str("username")
        val mayResolve = d.get("resolvable")?.asBoolean == true && first.allows("resolveNote")
        ReviewThread(d.str("id").orEmpty(), at.str("newPath") ?: at.str("oldPath").orEmpty(), written, written, at.int("newLine") == null, commit,
            d.get("resolved")?.asBoolean == true, resolver, first.str("url").orEmpty(), comments[0].mine, comments, mayResolve, mayResolve, resolver != null && resolver == me, outdated = latest != null && commit != latest,
            files = attachments(first.str("url"), page.obj("project")?.str("id")?.substringAfterLast('/')))
    }
}

/** Where project [id]'s attached files open, on the server of the page [url]: a text holds only `/uploads/<hash>/<name>`, and the project's own path answers 404 (measured). */
private fun attachments(url: String?, id: String?) = if (url == null || id == null) null else "${URI(url).resolve("/-/project/$id")}"

private fun JsonObject.allows(what: String) = obj("userPermissions")?.get(what)?.takeUnless(JsonElement::isJsonNull)?.asBoolean == true

/**
 * GitLab's reason in an error [body], or null when it gave none: GraphQL's first error, REST's `message` (a string, or
 * field errors keyed by field), OAuth's `error_description`, the rate limit's plain text said as a wait.
 */
fun gitlabRefusal(body: String): String? {
    Regex("""retry after (\d+)\s*s""").find(body)?.let { return "GitLab is limiting requests: try again in ${it.groupValues[1]} s" }
    if (body.trim().equals("Retry later", ignoreCase = true)) return "GitLab is limiting requests: try again in a minute"
    val json = runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    json.get("errors")?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()?.let { e -> (if (e.isJsonObject) e.asJsonObject.get("message") else e).text() }?.let { return it }
    json.get("error_description").text()?.let { return it }
    val m = json.get("message")
    return if (m?.isJsonObject == true) m.asJsonObject.entrySet().mapNotNull { (k, v) -> v.text()?.let { "$k $it" } }.joinToString("; ").ifEmpty { null }
    else m.text() ?: json.get("error").text()
}

/** Text GitLab wrote: a string, or a list of strings joined; anything else (null, a number, an object) is none. */
private fun JsonElement?.text(): String? = when {
    this == null -> null
    isJsonPrimitive && asJsonPrimitive.isString -> asString
    isJsonArray -> asJsonArray.mapNotNull { it.text() }.joinToString(", ").ifEmpty { null }
    else -> null
}

/** A connection's `nodes`, each an object. */
private fun JsonObject.nodes(): List<JsonObject> = get("nodes")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asJsonObject }.orEmpty()
/** The list reads as the list, and who they were answered as ([gitlabViewer]). */
fun gitlabList(list: JsonObject, commits: JsonObject?, counts: JsonObject?, reviewers: JsonObject?): OpenReviews =
    OpenReviews(parseMergeRequests(list, commits, counts, reviewers), gitlabViewer(list))

/** Who the list was answered as: GitLab's `currentUser{username}`, on the MRs' own read, the one read that can fail the list. */
private fun gitlabViewer(list: JsonObject): String? = list.obj("currentUser")?.str("username")

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
internal fun JsonObject.str(key: String) = get(key)?.takeUnless(JsonElement::isJsonNull)?.asString
internal fun JsonObject.long(key: String) = get(key)?.takeUnless(JsonElement::isJsonNull)?.asLong
private fun JsonObject.int(key: String) = get(key)?.takeUnless(JsonElement::isJsonNull)?.asInt
