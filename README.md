# Aurora

An Android AI agent: chat with any model through your own API keys, and let it work on a folder you choose, under permissions you control. Kotlin + Jetpack Compose, Android 13+.

## Features

**Models and providers**
- OpenRouter, Anthropic, OpenAI, Google Gemini, OpenCode Zen, OpenCode Go, Cline, and any OpenAI-compatible server (Groq, DeepSeek, LM Studio, Ollama…) via a custom base URL
- API keys encrypted with AES-256-GCM under a key held in the Android Keystore
- Live model lists fetched with your key: context size, max output, input/output types and $/1M prices (OpenAI/Gemini details filled in from OpenRouter's public catalog, labelled as such)
- Picker grouped by provider, then by vendor for OpenRouter, with search and refresh
- Named system prompts, switchable from the chat

**Agent**
- Workspaces: pick a folder with Android's folder picker; the agent is sandboxed to it (Android grants only that folder, and every path is resolved inside it with `..` escapes rejected)
- Tools: list_dir, read_file, search_files, write_file, edit_file, move_file, delete_file
- Permission modes per workspace: Read-only, Ask, Auto-edit, Full auto, plus an emergency stop that drops to Read-only
- Approval cards with a diff before any change; deletes go to `.trash/`; every change has an Undo button
- Activity log per workspace, exportable as JSON lines
- `AGENTS.md` in the folder root is loaded as project instructions
- Streaming thinking in collapsible blocks; tool cards that expand to arguments, diff and output; parallel calls grouped
- Steering: messages sent mid-run are delivered after the current tool calls, or immediately if only text is streaming
- Runs continue in the background (foreground service) with an approval notification when needed

**Usage and caching**
- Usage dashboard (Settings → Usage & costs): today / 7 days / 30 days, spend with trend vs the previous period, cache-hit ring, spending or token bar chart, token mix (cache hits, misses, writes, output), per-model breakdown, and every request with provider, model, tokens and cost
- Exact cost from OpenRouter; other providers estimated from published prices including cache read/write rates
- Token, cache and cost line under every reply
- Prompt caching tuned for high hit rates: tools and system prompt never change within a chat, history is append-only (undo is reported in the next turn instead of rewriting old results), Claude gets cache breakpoints with an optional 1-hour lifetime (direct and via OpenRouter), OpenAI gets a per-chat prompt_cache_key, others cache the stable prefix automatically

**Chat**
- Attachments with no app-side limit (images, PDFs, text/code, WAV/MP3, video where the model accepts it), streamed into requests without loading whole files into memory; only blocked when the provider says the model can't read that type
- Saved chat history per folder

## Build the APK

### On GitHub (no PC needed)
1. Create a repo and push this folder to it.
2. Open the **Actions** tab, run **Build APK** (it also runs on every push to `main`).
3. Download the `aurora-apk` artifact, unzip, install `app-release.apk` (allow "install unknown apps").

### Android Studio
Open the folder, let it sync, run the `app` configuration.

## Signing

`app/aurora-dev.jks` is a committed **dev key** so every build has the same signature and updates install over each other. That is fine for a personal sideload. For anything you distribute, add your own key through the repository secrets named in `.github/workflows/build-apk.yml`.

## Requirements

Android 13+ (minSdk 33, target 36). Tested target: Galaxy Note 9 on LineageOS 23.2 (Android 16).

## Layout

```
app/src/main/kotlin/com/aurora/agent/
  model/      events, blocks, permission modes, attachments, sample catalog
  provider/   Provider interface, MockProvider
  tools/      tool catalog, permission gate, MockTools
  ui/theme/   colors, glass modifier, shader background
  ui/chat/    screen, thinking/tool views, markdown, input, attachments, model picker
  ChatViewModel.kt   agent loop, approvals, steering
```

## Built-in keys (optional)

Keys can be baked into your own build without committing them: set repository secrets `AURORA_SEED_OPENROUTER`, `AURORA_SEED_OPENCODE` (used for OpenCode Zen and Go) and `AURORA_SEED_CLINE`. On first launch the app stores each one encrypted, exactly like a typed key. Removing a key in Settings is permanent; it won't be re-added.
