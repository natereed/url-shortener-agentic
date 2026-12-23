# Change request: URL shortener 1.2

This document turns the 1.2 decision into changes to the released service: operators can block and unblock a link, or everything an API key creates. O-n and Q-n refer to `decision.md`. FR-n and NFR-n refer to the baseline `requirements.md`, and CR-n to the 1.1 change request. Anything not mentioned here stays as it is in 1.1.

**Terms**

- **Operator credential:** a named secret that authorizes blocking and unblocking. It is not an API key.
- **Link block:** a block on one link, identified by its code.
- **Key block:** a block on everything an API key has created or creates later. The key is identified by its configured name, never by its secret value.
- **Blocked link:** a link with a link block, or whose owner has a key block, or both.
- **Confirmed:** the operator has been told that the action succeeded.

## Change requirements

### Blocking and unblocking

- SR-1: An operator can block one existing link by its code, whichever key owns it, without access to the database. *Extends FR-33, which lets only the owner stop a link.* (O-1)
- SR-2: An operator can block an API key by its name, without access to the database. Every link the key created before the block, including before the upgrade to 1.2, is then blocked. *Extends FR-33.* (O-1)
- SR-3: A create request from a blocked key is answered as it is today, and any link it creates is blocked from the start. *Extends FR-1 and FR-3.* (O-1)
- SR-4: A key block stays in force when the key's secret is replaced under the same name, or when the key is revoked, and a key that is already revoked can be blocked. *Extends FR-51.* (O-1)
- SR-5: An operator can remove a link block or a key block without access to the database. A link with no remaining block returns to the state it would otherwise have: it redirects again unless its `expiresAt` has passed, it had already expired when it was blocked, or its owner deleted it. *Extends FR-26.* (O-1)
- SR-6: Link blocks and key blocks are independent. Removing one leaves the link blocked while the other is in force. *New behaviour, extends FR-26.* (O-1)
- SR-7: Time spent blocked never makes a link expire through lack of use. When the last block on an unexpired idle link is removed, its idle period starts again in full. *Changes CR-14 and CR-15 for blocked links only.* (O-1)

### Who may do it

- SR-8: Blocking and unblocking require a valid operator credential. A request with an ordinary API key, an invalid credential or none is refused and changes nothing, and the refusal is the same whether or not the link or key exists. *Extends FR-50.* (O-1)
- SR-9: Several operator credentials can be valid at once, each with its own name, so that a record can show which one was used. *Extends FR-51.* (O-1)

### What visitors and owners see

- SR-10: `GET /{code}` and `HEAD /{code}` for a blocked link return the existing 410. Apart from request-specific values, the response is identical to the one for an expired or deleted link, and does not mention a block or a reason. *Extends FR-28 and FR-29.* (Q-5)
- SR-11: The details of a blocked link show its owner the new `status` value `blocked`. *Extends FR-32 and CR-25.* (Q-5)
- SR-12: A create request without an alias that matches the same key's blocked, unexpired and undeleted link returns that link with 200 and creates nothing. Repeating the request therefore does not get round a link block. *Changes FR-11 for blocked links and preserves FR-10.* (Q-4)

### What an operator sees

- SR-13: A block is confirmed only when it is in force on every instance and has been recorded. Any `GET /{code}` or `HEAD /{code}` for the blocked link that an instance receives after confirmation gets no 302. *Extends FR-30 and NFR-19.* (O-1)
- SR-14: Every successful block and unblock is recorded with the operator credential's name, the time, the reason, the action and its target. Records survive restarts and are kept after a block is removed. *Extends NFR-18.* (O-1)
- SR-15: A block or unblock without a reason, or with a blank one, is rejected with an error that names the missing reason, and changes nothing. *Extends FR-55.* (O-1)
- SR-16: A block or unblock for a code or key name that does not exist tells the operator so, and changes nothing. *Extends FR-35.* (O-1)
- SR-17: Using an operator credential, an operator can look up a link or key and see whether it is blocked and its records from SR-14. For a link, the operator also sees the owning key's name and whether the link block, the key block or both apply. *Extends FR-31, which serves only owners.* (O-1)

### Upgrading and documentation

- SR-18: The upgrade from 1.1 blocks nothing. Every existing link keeps its code, destination, owner, expiry, deletion state and clicks, and behaves as in 1.1 until an operator blocks it or its key. *Preserves CR-5 and NFR-18.* (O-1)
- SR-19: Without a configured operator credential, the service still starts and serves existing clients, and refuses every block and unblock. *Preserves NFR-3 for existing deployments.* (O-1)
- SR-20: The operations guide has a runbook procedure that takes the on-call operator from a confirmed report to a confirmed block within one hour, and covers undoing a mistaken block. *Extends the 1.1 runbook, which has no takedown procedure.* (Q-3)
- SR-21: The operations guide states that a block covers a link or a key and not a site, so another key can shorten the same URL again. *Extends the 1.1 operations guide.* (Q-4)
- SR-22: The operations guide states that 1.1 instances ignore blocks. It tells operators not to rely on a block until every instance runs 1.2, and how to keep blocked links stopped if they roll back to 1.1. *Extends the 1.1 upgrade and rollback instructions.* (O-1)
- SR-23: The API contract and README describe the `blocked` status, and tell clients that a link they own can be blocked by an operator. *Extends FR-56.* (Q-5)

## Unchanged behaviour

Existing clients rely on the following, and it must stay:

- **Operations:** the five operations, their paths, inputs, success statuses and existing fields. Clients need to send nothing new. The only new value they can receive is `status: blocked`.
- **Links that are not blocked:** they redirect with 302 to the URL exactly as submitted, with `Cache-Control: no-store` (FR-26, FR-30).
- **Other redirect outcomes:** 404 for unknown codes, and 410 for expired or deleted links, with the same problem type and text (FR-27 to FR-29).
- **Owner access:** the owner of a blocked link can still read its details and statistics and delete it. A blocked key still authenticates (FR-31 to FR-34, FR-49, FR-50).
- **Ownership:** other keys' links still give the same 404 as a missing code, blocked or not (FR-36).
- **Codes:** a blocked link's code or alias is never released, and asking for it gives 409 (FR-6).
- **Duplicates:** the rule is unchanged for links that are not blocked, and never matches another key's link (FR-10, FR-11).
- **Idempotent retries:** a retry returns the original response, even if the link has since been blocked (FR-17 to FR-20).
- **Clicks, visits and limits:** a 410 records no click, does not count as a visit, and counts towards the redirect limit (FR-37, FR-53, CR-20).
- **Privacy:** what is never stored or logged about visitors, keys and URLs (NFR-1, NFR-9 to NFR-11).
- **Performance and availability:** the redirect latency targets, and redirects that never wait for a click or visit to be stored (NFR-12, NFR-20, CR-28).
- **Rolling upgrades:** 1.1 instances keep serving existing clients by 1.1's rules while the upgrade is in progress (NFR-19).

## Assumptions

The decision does not settle these points.

- **Blocks are reliable only once every instance runs 1.2.** The success measure is read as applying from then on, because released 1.1 code cannot know about blocks.
- **Requests already in progress may finish.** A redirect that an instance received before confirmation can still return 302.
- **A blocked key can still create links.** The decision asks for later links to be blocked, not refused. The create response has no status, so the owner sees the block in the link's details.
- **The same key can still give a blocked URL a new alias.** This creates a separate link that is not covered by a link block. If a key does this, the operator can block the key.
- **Status precedence is `deleted`, then `blocked`, then `expired`.** `deleted` already comes first in 1.1. Putting `blocked` before `expired` lets the owner see the block.
- **Owners see only that a link is blocked.** They do not see the reason, the operator, or whether the link or the key was blocked. The operator tells them separately if needed.
- **Links in any state can be blocked**, including expired and deleted ones.
- **Repeating an action is harmless.** Blocking something already blocked, or unblocking something not blocked, succeeds, is recorded and changes no state. It does not restart an idle period.
- **A reason is free text of 1 to 500 characters.** Operators should not put personal data in it, because records have no automatic deletion.
- **Each operator has their own credential.** A shared one would record only the shared name, not the person.
- **Operator credentials are handled like API keys.** They come from configuration, are stored and logged only in forms that do not reveal them, and are replaced or withdrawn by changing the configuration. A value that is also an API key is refused at startup.
- **An operator credential is not an API key.** It cannot create links or act as an owner.
- **Blocking and unblocking need no restart**, so that the one-hour target is practical.
- **Blocked redirects count as `gone` in the existing metric**, like other 410 responses.
- **Reports arrive and are confirmed outside the service.** The one-hour target starts when a report is confirmed.

## Success

| Measure from the decision | Achieved by | How it is checked |
|---|---|---|
| Once a block is confirmed to the operator, no instance redirects the blocked link | SR-1, SR-2, SR-3, SR-4, SR-6, SR-10, SR-13 | With at least two instances, block a link and then a key. After each confirmation, every instance returns 410 for the affected links |
| An operator can block a link without touching the database | SR-1, SR-8, SR-9, SR-17, SR-20 | Follow the runbook with only an operator credential |
| Unblocking restores the link | SR-5, SR-6, SR-7 | After the last block is removed, the link redirects to its original URL, including an idle link blocked for longer than its idle period |

The one-hour response in Q-3 is a target for the on-call operator. The service supports it through SR-13, SR-14 and SR-20 but cannot guarantee it.

## Out of scope

- **O-2: refusing known-bad destinations automatically.** The decision says to reconsider it if reports show that listed sites are common.
- **O-3: links that strangers can't guess.** Owners can already use a random alias.
- **O-4: letting visitors see where a link goes first.** It leaves harmful links working.
- Blocking a whole site or destination URL, or stopping another key from shortening a blocked URL (Q-4).
- Telling visitors that a link was blocked, or why (Q-5).
- Sending destination URLs to an outside service (Q-6).
- Private links or any other change to links being public (Q-7).