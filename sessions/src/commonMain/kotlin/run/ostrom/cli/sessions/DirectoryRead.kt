// SPDX-License-Identifier: Apache-2.0
package run.ostrom.cli.sessions

/**
 * What `list_sessions` read of the directory: the sessions shown, where the next read starts ([cursor], none at the
 * end) and how many pages were read.
 */
internal class DirectoryRead(val found: List<DirectoryEntry>, val cursor: String?, val pages: Int) {
    companion object {
        /** The most sessions one call shows, and the size of the pages read for a query. */
        const val MAX_LIMIT = 50

        /** The most pages a query reads. */
        const val MAX_PAGES = 5

        /**
         * Without [query], one page of [limit]. With it (words of a name, lowercase), pages of [MAX_LIMIT] until [limit]
         * match, at most [MAX_PAGES]; a page cut short by the limit continues after the last session shown, otherwise
         * after the page.
         */
        fun of(api: SessionsApi, member: String?, from: String?, limit: Int, query: List<String>?): DirectoryRead {
            val found = mutableListOf<DirectoryEntry>()
            var cursor = from
            var pages = 0
            do {
                val page = api.directory(member, cursor, if (query == null) limit else MAX_LIMIT)
                pages++
                val matching = query?.let { words ->
                    page.items.filter { entry -> words.all { it in entry.name.lowercase() } }
                } ?: page.items
                val room = limit - found.size
                found += matching.take(room)
                cursor = if (matching.size > room) found.last().id else page.next
                val full = cursor == null || found.size >= limit
            } while (!full && query != null && pages < MAX_PAGES)
            return DirectoryRead(found, cursor, pages)
        }
    }
}
