# Aurora 1.19.3: the cache-miss explanation was wrong

**What is and isn't proven.** The cache test group passes (it compiled with Kotlin 2.0.21; the project's own runner uses 2.2.0 and could not be downloaded where this was built). The two edited Kotlin files that are not part of that group (`OpenAiCompatProvider.kt` only swaps a call) are compiled by GitHub's build first.

## Install

Download `aurora-v1.19.3.zip` to Downloads, then paste this into Termux (only the line itself):

```
Z=$(ls -t ~/storage/downloads/aurora-v1.19.3*.zip | head -1); T=$(mktemp -d ~/aurora-build.XXXXXX); unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z"; rm -rf "$T"
```

Install `Downloads/aurora-apk/app-release.apk` over your current Aurora (version code 44).

## What was wrong

1.19.2 compared the *shape* of each reply id to tell whether the gateway had answered from another upstream server. The shape was computed as "all leading letters, then the length". Ids look like `chatcmpl-` + random characters, and the random part often starts with letters of its own: `chatcmpl-RG…` and `chatcmpl-RN…` came out as two different shapes. So two replies of the same server could look like two servers, and the sheet said "answered by a different upstream server" while model name, id form and usage fields were identical.

## What changed

| Change | Why |
|---|---|
| `CachePrint.idShape` (new, tested): only a leading word and its separator (`chatcmpl-`, `resp_`, `gen-`) is a prefix; the rest counts by length, or as `uuid`. The provider uses it. | The false "route" verdict is gone. A miss is called a route change only when the model name, usage fields or id form really differ. |
| The "provider" verdict now says what was compared and found identical (model, reasoning setting, system prompt, tools, every earlier message). | It is the honest result for the miss in the report: Aurora's request was unchanged, the cache was lost on the provider's side. |

## What this does not fix

When the verdict is "provider", Aurora's request was byte-for-byte the same as the one that hit the cache, and the cache was still gone. OpenCode Go chooses the upstream itself. As far as I could read its gateway code, it keeps a chat on one upstream by the `x-opencode-session` header, which Aurora already sends, and it can still move a chat. Aurora cannot force it to stay.
