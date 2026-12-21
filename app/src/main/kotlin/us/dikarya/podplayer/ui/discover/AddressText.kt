/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.discover

/**
 * Whether text holds a web address, or a piece of one that can carry a private feed's token: a scheme with `//`
 * (`feed:https://…` included), `http:` or `https:`, a host followed by a path or query, a query parameter, or
 * a user name and password before a host. Such text is never sent to Apple's search (UI1-1; CLAUDE.md "Feed URLs are
 * secrets ... never send them anywhere except their own host"). It errs towards "address": a refused search only
 * asks the owner to paste the address alone, while a missed one sends a token away.
 */
object AddressText {
    private val patterns = listOf(
        // Any scheme followed by slashes, wherever it is: "feed:https://…", "<https://…>", "[Show](https://…)".
        Regex("://"),
        Regex("""(?i)\bhttps?:\S"""),
        // A host name with a path, query or fragment: "feeds.example.com/private/TOKEN.rss".
        Regex("""(?i)\b[a-z0-9-]+(?:\.[a-z0-9-]+)*\.[a-z]{2,63}(?::\d{1,5})?[/?#]\S"""),
        // An IPv4 address with a port, path or query.
        Regex("""\b\d{1,3}(?:\.\d{1,3}){3}(?::\d{1,5})?[/?#:]"""),
        // A query parameter: "?auth=TOKEN", "&token=TOKEN".
        Regex("""[?&][\w.~-]+=\S"""),
        // A user name and password before a host: "alice:TOKEN@feeds.example.com".
        Regex("""(?i)\S+:\S+@[a-z0-9-]+(?:\.[a-z0-9-]+)+"""),
    )

    fun contains(text: String): Boolean = patterns.any { it.containsMatchIn(text) }
}
