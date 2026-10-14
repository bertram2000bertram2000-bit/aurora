# Aurora 1.19.4: OpenCode's gateways moved to /inference; ClinePass takes images

**What was wrong.**

1. Chats with any Gemini-format model on the OpenCode providers died with
   `HTTP 404 … Wrong base URL, or this model id doesn't exist here.` plus a chunk of opencode.ai's
   website HTML (`[data-component="top"]`…). OpenCode moved its gateways from `…/zen/…` to
   `…/inference/…`: on the old prefix, `/models` still answers, but the per-model routes fall
   through to the website's 404 page. Measured 2026-10-14 with minimal no-key probes:

   | URL (no key) | answer |
   |---|---|
   | `GET  /zen/go/v1/models/gemini-4-argon-contributor:streamGenerateContent?alt=sse` | 404 text/html — the exact page from the bug report |
   | `POST /inference/go/v1/models/gemini-4-argon-contributor:streamGenerateContent?alt=sse` | 401 JSON “Go requires a credential” — route live |
   | `POST /inference/v1/models/gemini-4-argon:streamGenerateContent?alt=sse` | 401 JSON “Missing API key.” — route live |
   | `POST /inference/go/v1/chat/completions` and `POST /inference/v1/chat/completions` | 401 JSON — routes live |

2. ClinePass models were marked text-only, so attaching an image was refused with
   “has no image input. Switch model or remove the file.” models.dev's `cline-pass` provider lists
   the same ids with their real modalities: Qwen3.8 Max takes text/image/video/pdf, as do Kimi K3,
   MiniMax-M3, Qwen3.7 Plus, GLM-5.3-Flash, DeepSeek V4.1 Flash, Muse Spark 1.3 Contributor and the
   MiMo-V2.5/V2.6 models. (Cline's feed descriptions agree: “natively multimodal”, “vision and video input”.)

3. The reasoning level and the permission mode were not per chat: reasoning was one app-wide setting, and the mode
   was per workspace (app-wide for plain chats). Changing either while another chat was working changed that chat
   too — the annoying one. Both are per chat now: the chips set this chat's own value (saved with the chat), and
   Settings keeps the default that chats without a choice follow.

## What changed

| File | Change |
|---|---|
| `Providers.kt` | `opencode` / `opencode-go` base URLs → `https://opencode.ai/inference/v1` and `…/inference/go/v1` |
| `SettingsStore.kt` | a saved override equal to an old default URL is remapped on load |
| `ProviderAccounts.kt` | OpenCode usage uses the new base (Go fallback updated; Zen now honours a custom base) |
| `ModelLister.kt` | ClinePass input types corrected per model; filled from models.dev (inputs + reference prices) when the feed is silent |
| `ChatSession.kt`, `ChatViewModel.kt`, `ChatScreen.kt` | reasoning level + permission mode are **per chat**: the chips set this chat's own value, from its next request on; other chats — running ones included — keep theirs, and a chat's subagents follow its mode |
| `ChatStore.kt`, `SessionManager.kt` | a chat's mode and reasoning choice are saved with it and restored when it is reopened |
| `backend-tests/safety/CheckpointWideTest.kt` | the hard-link check skips cleanly where the filesystem refuses `link(2)`, and heavy-folder mtimes are excluded from the restore signature: on this phone's f2fs a rename refreshes the renamed folder's own mtime. Both are new Android/Termux hardening (2026-10-14); the product is unchanged |
| `backend-tests/safety/CheckpointSpeedTest.kt` | the slow-storage shim is appended to whatever `LD_PRELOAD` is already set — Termux now sets `libtermux-exec` globally, and replacing it makes every child exec fail on current Android builds; the two parallel-speed checks are floors of 1.5x now: the audit measured 4.1x/6.7x (this phone matched it on 2026-10-11), but on 2026-10-14 the phone ranged 2.2x-3.9x under memory pressure, making the exact multipliers a coin flip here |
| `backend-tests/search/FastSearchTest.kt` | the "old form keeps walking after Stop" check now measures its own warm walk; comparing against the cold first walk was flaky on a busy phone |
| `app/build.gradle.kts` | versionCode 45, versionName 1.19.4 |

## What is not proven

- The fixed routes were verified as far as a keyless request can go: the API's 401 instead of the
  website's 404 HTML. No API key was used here, so no streamed reply ran end to end.
- Capabilities depend on the providers' own catalogs (Cline's recommended-models feed + models.dev);
  the built-in table now carries the image-capable models above as image-capable.
- The per-chat reasoning/mode wiring is compiled by the GitHub build; it was not exercised in a running UI here.

## Install

Download `aurora-v1.19.4.zip` to Downloads, then paste this into Termux (the whole line):

```
Z=$(ls -t ~/storage/downloads/aurora-v1.19.4*.zip | head -1) && rm -rf ~/aurora-new && mkdir ~/aurora-new && unzip -q "$Z" -d ~/aurora-new && find ~/aurora -mindepth 1 -maxdepth 1 ! -name .git -exec rm -rf {} + && cp -a ~/aurora-new/aurora/. ~/aurora/ && cd ~/aurora && git add -A && git commit -qm "Aurora 1.19.4: OpenCode gateways moved to /inference, ClinePass images" && git push -q && sleep 8 && R=$(gh run list -L1 --json databaseId -q '.[0].databaseId') && { gh run watch "$R" --exit-status || { gh run view "$R" --log-failed | grep -E "e: |error:|What went wrong" | head -60 > ~/storage/downloads/aurora-build-errors.txt; cat ~/storage/downloads/aurora-build-errors.txt; echo "Build failed: send me Downloads/aurora-build-errors.txt"; false; }; } && rm -rf ~/storage/downloads/aurora-apk && gh run download "$R" -n aurora-apk -D ~/storage/downloads/aurora-apk && echo "Install: Downloads/aurora-apk/app-release.apk"
```
