# Aurora 1.19.1: the every-other-request cache miss

**What is and isn't proven.** The Kotlin logic (which messages carry reasoning back, the fingerprint, the miss explanation, the per-chat reasoning level) is tested on a computer with Kotlin 2.2.0: the whole host suite passes, 2,205 checks (`validation/all-kotlin-tests-1.19.1.log`). The request JSON itself and the Android side are compiled for the first time by GitHub's build, and your phone is the first place the fix meets the real provider.

## Install

Download `aurora-v1.19.1.zip` to Downloads, then paste this into Termux:

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.19.1*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```

Install `Downloads/aurora-apk/app-release.apk` over your current Aurora (version code 42).

## The symptom

DeepSeek V4.1 Flash, one tool run: requests alternated between 99% cached with a tiny reply (89–487 tokens) and 17–18% cached with a long reply (2K–6K tokens). The 18% is roughly the system prompt, the tools and your first message: everything after the start of the run was re-read at full price on every second request. The context sheet blamed the provider ("nothing in the request changed").

## The cause

DeepSeek's thinking mode with tools has a hard rule: the `reasoning_content` of every earlier reply must be sent back in later requests, or the API answers 400. Aurora's Chat Completions provider never sent it. It only replayed OpenRouter's `reasoning_details`, and when thinking was hidden it didn't even keep the reasoning.

The 400 was hidden by the reasoning-level fallback. With a level chosen, a 400 that mentions reasoning makes Aurora retry the same request with a lower level and, in the end, without the thinking switch. So the chat went:

1. A request with thinking was refused, retried without thinking, and accepted. A short reply with no reasoning, and the history rendered in non-thinking form, which is the same as two requests earlier: 99% cached.
2. The next request started at your level again. This time the provider took it, thinking on. Thinking and non-thinking requests render the earlier replies differently, so the cache only matched up to the start of the run: about 18%, and a long reply with reasoning.
3. Back to 1.

Two Aurora gaps made this invisible:

- The miss detector fingerprinted the request **before** it was sent. The fallback changed the request afterwards, so the detector saw "nothing changed" and blamed the provider.
- Each request forgot that the previous one had been refused, so the request shape flipped back and forth.

## The fix

| Change | Where |
|---|---|
| `reasoning_content` is kept for every reply from a server that streams it, even with thinking hidden, and sent back on every later request to the same model (tool-call replies and plain replies, as DeepSeek requires). A different model never gets it. A retry after a 400 leaves it out, like other replayed reasoning. | `OpenAiCompatProvider.kt`, `Turns.kt`, `Model.kt`, `ChatCodec.kt` (saved as `rc`), `ChatSession.kt` |
| A level a provider refused stays lowered for the rest of that chat (per chat, provider, model and chosen level), so requests keep one shape. Choosing another level starts over; an app restart tries the chosen level again. All four APIs. | `Reasoning.kt`, every provider |
| Providers report the reasoning setting the request really went out with. The miss detector compares it, and a flip now shows as **reasoning** ("thinking on and off are different requests") instead of "provider". | `ModelEvent.ReasoningSent`, `CachePrint.kt` |
| `reasoning_content` is part of each message's fingerprint. | `CachePrint.kt` |

## Chats from before this update

Their earlier replies have no saved reasoning. So DeepSeek may still refuse thinking there. The level now stays lowered after the first refusal, which keeps the cache stable, but thinking stays off in that chat. Run `/compact` (the summary replaces the old replies) or start a new chat, and thinking with full caching works.

## How to check it on the phone

- Settings → Debug log: before, there was a `reasoning` "Reasoning level refused" entry on every second request. Now there should be none in a new chat.
- The context sheet's Recent requests should stay green (high cache share) through a tool run.

## Tests

`cache` group: 15 new checks, 46 in all (`validation/cache-1.19.1.log`). They cover replay on tool-call and plain replies, nothing for another model, a stable prefix as the chat grows, merged replies keeping both reasonings, the fingerprint with and without replay, the new `reasoning` miss and when it doesn't apply, and the per-chat level (recall, other chat, other level, other API's plan type).
