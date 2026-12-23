# Options for v1.2: "Make links safer"

The whole request is "Make links safer." It has at least four defensible readings, each leading to a different product. I recommend O-1, letting operators block harmful links.

## What the request doesn't say

- **Who it's for.** It could mean visitors who follow links, owners who create them, or the operator whose domain is abused.
- **Against what.** Candidates are phishing and malware, strangers discovering destinations, and visitors not knowing where a link leads. It could also mean protecting owners from mistaken deletion or a leaked key, which is not developed here.
- **How much.** It doesn't say whether to prevent harm, detect it or limit it afterwards. It also doesn't say whether existing links are included, or how many good links may be blocked by mistake.
- **How anyone would know it worked.** It gives no incident, target or deadline. The baseline has no count of harmful links or complaints, so there is nothing to compare against yet.

## What exists today

**Already protected**

- Only `http` and `https` URLs are accepted. User information and links to the service itself are rejected (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:68`, `service/src/main/java/com/example/shortener/links/UrlPolicy.java:75`, `service/src/main/java/com/example/shortener/links/UrlPolicy.java:85`).
- A redirect always goes to the stored URL, and requests cannot change it (`threat-model.md:73`).
- Owners can delete their own links, and this takes effect at once (`requirements.md:61`, `requirements.md:67`).
- Each creation is logged with its code, key name and destination host (`service/src/main/java/com/example/shortener/links/LinkService.java:123`).

**Left open**

- **Harmful destinations.** This threat is rated High likelihood and High impact (`threat-model.md:34`). Destination reputation is not checked, and there is no administrative delete (`threat-model.md:387`).
- **Revoking a key does not stop its links.** They keep redirecting, and nobody can manage them through the API (`docs/README.md:171`).
- **Takedown means editing the database.** The threat model calls for a documented procedure (`threat-model.md:387`), but the runbook has none (`docs/operations.md:408`).
- **Destinations can be harvested.** Codes are sequential (`service/src/main/java/com/example/shortener/codes/CodeSequence.java:20`), and rate limits only slow enumeration (`threat-model.md:155`). All destinations must be treated as public (`threat-model.md:390`).
- **Visitors get no warning.** An active link redirects immediately (`service/src/main/java/com/example/shortener/redirects/RedirectController.java:110`).

Malicious-URL detection, private links and a web UI were all out of scope for 1.0 (`requirements.md:209`, `requirements.md:210`, `requirements.md:211`). The remaining risks need the service owner's acceptance before public deployment (`threat-model.md:385`), and the baseline does not record it. The threat model was also not updated for 1.1 (`changes/v1.1/release.json:55`).

## Options

### O-1: Let operators stop harmful links quickly

- **Who benefits:** visitors to a reported link, and the operator, whose domain reputation is at stake.
- **Problem and evidence:** once a harmful link is known, only its owner can stop it through the API. The operator must edit the database (`threat-model.md:387`). The same key can then shorten the same URL again, because deleted links are ignored by the duplicate check (`requirements.md:30`).
- **Smallest version worth releasing:** an authorized operator can block or unblock one link, or everything a key has created or creates later. Each action is logged with who, when and why.
- **Existing clients and links:** nothing changes until something is blocked. Blocks work on existing links, and visitors get the current 410. Owners may see a new status value.
- **Cost and dependencies:** small to medium. It needs a database change and the first operator role, since every valid key has the same rights today. No outside service is needed.
- **Harm or misuse:** a mistaken or malicious report can take down good links. A stolen operator credential could block everything. Rolling back to 1.1 would revive blocked links unless they are also marked deleted.
- **Leaves unsolved:** harm before someone reports it, the same URL shortened by another key, and guessable codes.
- **Success measure:** time from confirmed report to block, redirects served after a block (target: none), and blocks later reversed as mistakes.

### O-2: Refuse known-bad destinations automatically

- **Who benefits:** visitors, including the first to click, and the operator.
- **Problem and evidence:** validation looks only at the URL's text and never at its reputation (`service/src/main/java/com/example/shortener/links/UrlPolicy.java:14`, `threat-model.md:387`). Any key holder can put a known phishing site behind the trusted domain.
- **Smallest version worth releasing:** check new links against a regularly updated threat list held locally, and refuse matches. Re-check existing links when the list changes, and stop those that match. Include an operator override for mistakes.
- **Existing clients and links:** some creates that succeed today would get an error. Some existing links could stop working without their owner acting.
- **Cost and dependencies:** medium to large, and ongoing. It needs a list supplier, licence, updates, monitoring and someone to handle appeals. A live lookup service would also add delay and a new way for creates to fail.
- **Harm or misuse:** false matches block legitimate links, and attackers can test which URLs pass. A live lookup may disclose URLs containing tokens or personal data (`threat-model.md:148`). Fetching destinations would need new controls against internal-network access (`threat-model.md:117`).
- **Leaves unsolved:** new or targeted phishing that is not listed. Handling it still needs O-1.
- **Success measure:** share of reported harmful links that were caught first, share of refusals overturned, and age of the list.

### O-3: Offer links that strangers can't guess

- **Who benefits:** owners whose destinations are not meant for everyone, and the people named in those URLs.
- **Problem and evidence:** at the default limit, one address can make 432,000 requests a day per instance (`threat-model.md:257`), enough to walk through that many codes. The README warns owners not to rely on links for secrecy (`docs/README.md:248`).
- **Smallest version worth releasing:** an option at creation that gives a long random code. Such a request must never return an existing guessable link for the same URL.
- **Existing clients and links:** nothing changes unless requested. Existing links stay guessable, and owners must create and share new ones. The new short URLs are longer.
- **Cost and dependencies:** small, with no outside service. Clients can already get much of this by sending a random alias of up to 32 characters (`service/src/main/java/com/example/shortener/codes/AliasPolicy.java:9`). The gain is making it easy and hard to get wrong.
- **Harm or misuse:** "unguessable" may be read as "private", but anyone who receives the link can use it. Older instances ignore unknown fields (`docs/README.md:228`), so during an upgrade they would silently issue a guessable code. Harmful links also become harder for researchers to find.
- **Leaves unsolved:** phishing, forwarded links and all existing links. It is not access control.
- **Success measure:** share of new links using the option, and no unguessable link found by an enumeration test.

### O-4: Let visitors see where a link goes first

- **Who benefits:** cautious visitors, and support or security staff checking a link.
- **Problem and evidence:** a short link hides its destination, which the threat model names as the way attackers disguise phishing (`threat-model.md:66`). A `HEAD` request already reveals it without recording a click (`docs/README.md:447`), but few visitors can send one.
- **Smallest version worth releasing:** a public preview page for each active link, at a separate address, showing the full destination. Previews don't count as clicks or visits, and the normal short URL still redirects at once.
- **Existing clients and links:** it works for every active link with no change to redirects. Showing the page to everyone would instead break clients that expect an immediate 302.
- **Cost and dependencies:** small to medium. It is the service's first web page, so it brings accessibility, wording and browser-security work. No outside service is needed.
- **Harm or misuse:** visitors may take the page as approval. It displays text chosen by attackers, so unsafe display could create a new attack. It also makes harvesting destinations slightly easier.
- **Leaves unsolved:** visitors who don't look or can't judge the destination. Harmful links stay live.
- **Success measure:** previews per 1,000 redirects, and the share of previews not followed by a visit. Neither proves harm avoided.

## Comparison

| | O-1: Operator block | O-2: Automatic screening | O-3: Unguessable links | O-4: Preview |
|---|---|---|---|---|
| **Protects** | Visitors, operator | Visitors, operator | Owners | Cautious visitors |
| **Against** | Known harmful links | Listed harmful sites | Discovery by strangers | Hidden destinations |
| **When it acts** | After a report | Before or soon after harm | At creation | Before a visit |
| **Helps existing links** | Yes | Yes, if re-checked | No | Yes |
| **Changes for clients** | Only when blocked | Some creates refused | Only if requested | None |
| **Relative cost** | Small to medium | Medium to large, ongoing | Small | Small to medium |
| **New outside dependency** | No | Yes | No | No |
| **Main danger** | Wrong or abusive blocks | False matches, disclosed URLs | False sense of privacy | False reassurance |

## Recommendation

**Choose O-1.**

- It addresses the only threat rated High for both likelihood and impact.
- It works on links already in circulation and needs no outside supplier.
- It comes first in any case: O-2 will miss some harmful links, and operators will still need to stop them.

Its weakness is that it limits harm rather than preventing it, and it works only if someone receives and acts on reports. O-2 is the natural next step if reports show that listed sites are common.

**What would change my mind**

- **To O-2:** harmful links are already frequent, most are on known lists, or nobody can handle reports.
- **To O-3:** only trusted teams hold API keys, or links already lead to sensitive destinations.
- **To O-4:** the main complaint is that visitors don't trust short links, rather than that links cause harm.

## Questions

- Q-1: Whose safety comes first: visitors, link owners or the operator? This selects the option. Suggested default: visitors, which points to O-1 or O-2.
- Q-2: Who can hold an API key: only trusted internal teams, or outside customers too? Trusted teams make deliberate abuse less likely and favour O-3. Suggested default: outside customers, who may misuse the service.
- Q-3: Have harmful links been reported, and who would act on reports, how quickly? Without someone to act, O-1 does not work. Suggested default: no known incidents, with the on-call operator blocking within one hour of a confirmed report.
- Q-4: What should one block cover: a link, everything from a key, or every link to a site? Blocking a shared site can hit unrelated owners. Suggested default: a link or a key, but not a site.
- Q-5: What should visitors and owners see when a link is blocked? Suggested default: visitors get the existing 410 without a reason, and owners see that the link is blocked.
- Q-6: May destination URLs be sent to an outside checking service? This decides which form of O-2 is possible. Suggested default: no, use only a locally held list.
- Q-7: Do any links lead to something that is not meant to be public? If so, O-3 becomes urgent. Suggested default: no, as the current requirements assume (`requirements.md:174`).