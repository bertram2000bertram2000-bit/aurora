# Aurora

A mobile chat + coding-agent app for Android (Kotlin, Jetpack Compose). Milestone 1: UI skeleton with a mock agent.

## What works in this build

- Animated AGSL mesh-gradient background, glass panels, dark-first theme
- Chat UI with streaming text, markdown and code blocks (copy button)
- **Thinking blocks**: stream live, collapse to "Thought for Ns", tap to expand
- **Tool cards**: collapsed one-liner, expand for arguments, diff and output; parallel calls grouped
- **Permission modes** (Read-only, Ask, Auto-edit, Full auto) with inline Approve / Deny on the card
- **Steering**: send while the agent runs. Queued until the current tool call finishes, or delivered immediately if only text is streaming. Queued steers can be edited or cancelled.
- **Attachments**: no limit on count or size in the app. Only checks are what the selected model can read (image, PDF, audio, video) and any size cap its API publishes. Text files work with every model. Images get thumbnails.
- **Model picker**: provider categories (Mock, OpenRouter, Anthropic, OpenAI, Google, OpenCode), then models with context size, input/output capabilities and input/output price per 1M tokens
- A mock provider streams fake thinking, parallel tool calls, an edit that needs approval, and a final answer. Pick **Mock Text-only** to see attachment blocking.

The model catalog is **sample data**. Real lists and prices come from the provider APIs in milestone 2.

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
