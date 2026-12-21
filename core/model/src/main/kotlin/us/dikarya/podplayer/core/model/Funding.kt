/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

/**
 * M2-S7: one of a show's funding links (`podcast:funding`), for the episode page, so the owner can support shows whose
 * ads they skip. [url] is http or https; [title] is cleaned and may be missing, then [host] names it.
 */
data class FundingLink(val url: String, val title: String?, val host: String)
