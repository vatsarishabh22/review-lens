package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.vatsarishabh22.reviewlens.core.*

// GitLab's wire: the GraphQL GitLabClient sends and how it reads GitLab's answers into the host-neutral types (spec/gitlab.md,
// The flow). The list reads run alongside, as one with all of them took 4.8 to 6.4 s for 100 MRs and each alone about 3 s;
// only the MRs' own read can fail the list, so a field an older server lacks costs its part, never the list.

private const val OPEN = "project(fullPath:\$p){mergeRequests(state:opened,first:100){nodes{iid"

/** The open MRs. */
internal const val MERGE_REQUESTS_QUERY = "query(\$p:ID!){currentUser{username} $OPEN title description updatedAt sourceBranch targetBranch diffHeadSha " +
    "sourceProjectId targetProjectId author{username name}}}}}"

/** Each MR's reviewers with their state: which wait on the viewer (the MRs' own read names who is asking). */
internal const val REVIEWERS_QUERY = "query(\$p:ID!){$OPEN reviewers{nodes{username mergeRequestInteraction{reviewState}}}}}}}"

/** Each open MR's commits, newest first as GitLab gives them. ponytail: the last 100, as on GitHub; a parent further back is missed. */
internal const val COMMIT_IDS_QUERY = "query(\$p:ID!){$OPEN commits(first:100){nodes{sha}}}}}}"

/** Each open MR's size. */
internal const val COUNTS_QUERY = "query(\$p:ID!){$OPEN diffStatsSummary{additions deletions fileCount}}}}}"

/**
 * The list reads' `data` as [PullRequest]s; [commits], [counts] or [reviewers] null when that read failed: no commits (never
 * "none", which reads as no parent), zero counts, nobody waiting. An MR with no head yet (`diffHeadSha` null while GitLab
 * computes its diff) takes its newest commit, and with neither it is left out: nothing to review or stack on yet.
 */
fun parseMergeRequests(list: JsonObject, commits: JsonObject?, counts: JsonObject?, reviewers: JsonObject?): List<PullRequest> {
    val viewer = gitlabViewer(list)
    val waiting = byIid(reviewers) { mr ->
        // still owed: added or asked again, or a draft of theirs exists (measured)
        mr.obj("reviewers")?.nodes().orEmpty().any { r -> r.str("username") == viewer && r.obj("mergeRequestInteraction")?.str("reviewState") in setOf("UNREVIEWED", "REVIEW_STARTED") }
    }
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
            commits = ids[iid], fromFork = mr.get("sourceProjectId") != mr.get("targetProjectId"))
    }
}

/** Each MR of a list read's [data], by iid, as [read] makes it; empty when the read failed. */
private fun <T> byIid(data: JsonObject?, read: (JsonObject) -> T?): Map<Int, T> =
    data?.obj("project")?.obj("mergeRequests")?.nodes().orEmpty().mapNotNull { mr -> read(mr)?.let { v -> mr.str("iid")!!.toInt() to v } }.toMap()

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
private fun JsonObject.str(key: String) = get(key)?.takeUnless(JsonElement::isJsonNull)?.asString
private fun JsonObject.int(key: String) = get(key)?.takeUnless(JsonElement::isJsonNull)?.asInt
