# Decision

## Chosen

- O-1: it addresses the highest-rated risk and works on links already in use. Build blocking and unblocking of one link, or of everything an API key has created or creates later. Only a separate operator credential may do this, never an ordinary API key. Each action records who, when and why.

## Not chosen

- O-2: needs a list supplier and ongoing work. Reconsider it if reports show that listed sites are common.
- O-3: solves a different problem, and owners can already use a random alias.
- O-4: leaves harmful links working.

## Answers

- Q-1: Visitors come first.
- Q-2: Assume outside customers can hold API keys.
- Q-3: No known incidents. The on-call operator blocks within one hour of a confirmed report.
- Q-4: A link or a key, not a whole site. Document that another key can shorten the same URL again.
- Q-5: Visitors get the existing 410 without a reason. Owners see that the link is blocked.
- Q-6: No. Destination URLs are not sent to an outside service.
- Q-7: No. Links are still treated as public.

## Success

Once a block is confirmed to the operator, no instance redirects the blocked link. An operator can block a link without touching the database, and unblocking restores it.
