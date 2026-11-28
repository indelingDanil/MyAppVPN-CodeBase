package com.myappvpn.ui.screens

import android.content.Context
import com.myappvpn.R
import com.myappvpn.data.model.EmptySubscriptionReason
import com.myappvpn.data.model.EmptySubscriptionReason.Kind
import com.myappvpn.data.model.EmptySubscriptionReason.Rejection

/** Short localized "why no servers" text, e.g. "all servers are unencrypted (Xray forbids them)". */
fun emptySubscriptionText(context: Context, r: EmptySubscriptionReason): String = when (r.kind) {
    Kind.UNREACHABLE -> context.getString(R.string.subs_empty_unreachable)
    Kind.HTTP_ERROR -> context.getString(R.string.subs_empty_http, r.httpCode)
    Kind.EMPTY_BODY -> context.getString(R.string.subs_empty_body)
    Kind.HTML_PAGE -> context.getString(R.string.subs_empty_html)
    Kind.UNSUPPORTED_FORMAT -> context.getString(R.string.subs_empty_format)
    Kind.UNSUPPORTED_PROTOCOLS -> context.getString(R.string.subs_empty_protocols, r.schemes.take(4).joinToString(", "))
    Kind.ALL_PLAINTEXT -> context.getString(R.string.subs_empty_plaintext)
    Kind.SS_PLUGINS -> context.getString(R.string.subs_empty_ss_plugin)
    Kind.ALL_INVALID -> context.getString(R.string.subs_empty_mixed, rejectionCounts(context, r))
    Kind.XRAY_JSON_NO_SERVERS -> context.getString(R.string.subs_empty_xray_json, rejectionCounts(context, r))
    Kind.ALL_FILTERED -> context.getString(R.string.subs_empty_filtered)
}

/** "unencrypted: 3, other protocol: 1". */
private fun rejectionCounts(context: Context, r: EmptySubscriptionReason): String =
    r.counts.entries.joinToString(", ") { (why, n) ->
        context.getString(
            when (why) {
                Rejection.PLAINTEXT -> R.string.subs_reject_plaintext
                Rejection.SS_PLUGIN -> R.string.subs_reject_ss_plugin
                Rejection.UNSUPPORTED_PROTOCOL -> R.string.subs_reject_protocol
                Rejection.INVALID -> R.string.subs_reject_invalid
            },
            n,
        )
    }
