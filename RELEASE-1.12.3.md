# Aurora 1.12.3

Seven things: background commands died when you closed Aurora, the phone ran hot and short of memory, and place search used a fixed word list and had no way to look at reviews or facilities. Then two bugs found in use: place search could run for 90 s and time out, and a stopped background job kept showing as running. This supersedes the earlier 1.12.x files. Everything from 1.11.0 to 1.11.3 is included (terminal safety net, Auto-edit, usage fixes, wrapped card text).

## 1. Background commands keep running when you close Aurora

**Before:** a command the AI started with "run in background" lived inside Aurora. Closing the app (or Android ending it) made the card say "lost".

**Now:**
- The command runs detached inside Termux, in its own folder (`~/.aurora/jobs/…`). Closing Aurora cannot touch it, and it keeps its own time limit.
- While Aurora is alive (it stays alive through its notification, also with the screen off), the chat itself keeps going. When the job ends, the model picks the result up right away, while its context is still cached.
- If Android kills Aurora anyway, the job still finishes in Termux. When you reopen Aurora it finds the job again and shows the result on the card. **It does not call the model by itself.** The result is handed to the model together with your next message, so reopening Aurora never starts a surprise paid request on a cold context.
- Stop on the card (or "Stop" for the chat) ends the command in Termux too, and Undo works for what it changed.
- Only commands the AI starts with `run_in_background` are detached. A command you move to the background yourself, mid-run, stays attached to Aurora (it is already running, so it can't be moved).

Limits you should know: the AI cannot think while Aurora's process is dead, and Android may still end Termux's own processes when the phone is very short of memory. If that happens, the card says the command ended without an exit code and shows the output up to that point.

## 2. Lighter on memory and heat

Found by reading the code (not measured on a phone):
- **Search (SearXNG) loaded ~200 search engines**, and once started it never stopped. It now loads 8 (DuckDuckGo, Brave, Startpage, Google, Bing, Mojeek, Wikipedia, Wikidata), has metrics off, **starts when Aurora needs it, and stops itself after 10 idle minutes.** The change is applied on its next start to your existing install; your old `settings.yml` is kept next to it as `settings.yml.before-lean`.
- **No more autostart.** Setup used to add a line to `~/.bashrc` that started search every time you opened Termux. New setups don't add it; an existing line is now harmless.
- **No permanent wake lock.** The Termux setup and the search launcher held a CPU wake lock forever. That lock is released (once, automatically), and Aurora now keeps the CPU awake only while the agent or a background job is working.
- **Animated background:** 20 frames per second at a quarter of the resolution (was 30 fps at a third), and **frozen while the AI streams**, when the screen redraws constantly anyway.

## 3. Place search: no fixed word list, free translation

**Before:** `find_places` only understood words from a built-in list, and a list in one query ("forest, wood, nature, field, meadow") was treated as one phrase and found nothing.

**Now:**
- **Any words work.** Whatever the AI writes is searched as it is: in place names and in the values of OpenStreetMap tags (so "nature reserve", "playground", "ice cream" or a word that is on no list). The built-in list is only a shortcut for exact tags and an extra, not a limit.
- **Every query is translated into the local language of the area** (Germany: Wald, Wiese, Apotheke…; anywhere else its own language), for free, with the MyMemory translation service. No key and no account. The search results say which translations were also tried.
- A list in one query (commas, semicolons, slashes, line breaks, " or ", " oder ") is split into several searches and merged.
- A search that finds nothing is repeated once with a 4× wider radius (up to 20 km) before it reports "nothing found".
- If translation is not reachable, a small built-in German word list is used as a fallback for Germany, Austria and Switzerland.

## 4. New tool: `place_details` (free, no Google key)

Looks closer at one place. The AI chooses what it wants:
- **details**: opening hours, phone, website, wheelchair access, fees, toilets, outdoor seating and every other tag OpenStreetMap has for the place.
- **nearby**: things around it, with `look_for` in any words (toilet, bench, parking, drinking water, playground, bbq, "Spielplatz"…), checked within a radius of 30 to 1000 m. Default checklist: toilets, drinking water, benches, picnic tables, shelter, parking, playground, bins, cafés.
- **reviews**: what people write, from a free web search (snippets with ratings when the pages show them). With a Google key set, Google's own reviews are used.
- **wikipedia**: a short summary when the place has an article.
- **tags**: every raw OpenStreetMap tag.

It does not use your position, so it runs without asking, like `look_at_place`.

## 5. Fix: place search failed or timed out (broken in 1.12.0 to 1.12.2)

`find_places` ran into the 90 s limit, and later failed with "map service failed: timeout". Causes, all fixed:
- **One failing request cancelled the whole search**, so the fallback never ran. Now a failing search only counts if nothing else answered, and the name search (Nominatim) takes over when the main map server is down.
- **The open-ended word search was too heavy.** It made the map server test every name in the world, once per word. Now the quick exact search (amenity=cafe…) runs first and on its own; the wider word search is a second query that reads your area once, has its own 20 s limit, and cannot spoil the first.
- **Duplicate requests** (every word asked again, all at once) are gone.
- **No time limit on one request** (it was 5 minutes). Every map, translation and name request now gives up after 6 to 12 s, three map servers are tried in turn, and the whole search has a 60 s budget.
- **Translation never holds the result back** (at most 3.5 s).
- If every server is down you get a clear "the map servers didn't answer, try again" message, not "nothing found".

## 6. Fix: a stopped background job still showed as running

Stopping a job (its card, the Stop button, or the AI's stop_job) asked it to end, but the card only changed once the job had finished cleaning up. For a background command that waits on Termux this could take a minute, or never if Termux was slow. Now the card shows **Stopped** at once, the chat stops counting it as running, and the cleanup in Termux finishes in the background.

## 7. Faster searching and commands

Why a tool is slow is often not the phone: in your screenshot the command ran in 0.4 s while the AI spent 74 s writing a 15 KB Python script, because search_files skips binary files.
- **New: `binary: true` on search_files and device_search.** Searches inside binary files (libraries, .so, databases) and reports `path @0xOFFSET: text around the hit`. It streams the file, so a 40 MB library is searched in about half a second with little memory, and finds text in UTF-16 too. No script needed.
- **Normal file search is faster:** binary files are recognized from their first 8 KB instead of being read whole, images, archives and similar are not opened at all, each file is checked once (it was checked dozens of times while sorting), and the search runs at background priority with 4 threads so it can't make the screen stutter. The text cache is a third of its old size (less memory).
- **Web search no longer waits for the search engine to wake up.** SearXNG stops itself when idle; the next search used to wait up to 20 s for it to start. It now starts for the *next* search and this one is answered at once by the free engines.
- **Commands: `read_only: true`.** Before a command that may change files Aurora saves the working folder, and that is the slow part of running a program. The AI can now declare a command read-only (grep, rg, an analysis script): then only files the command itself names as changed are saved. Dangerous commands are still blocked or asked about, whatever the flag says.
- **Commands: script checks in one call** (they were one Termux call per script) and, when the safety net took 2 s or more, the result says where the time went.
- **The AI is told how to be fast:** one-line tools (rg, strings, od, jq…) instead of long scripts, `rg` instead of `grep -r`, write a script to a file once and edit it, do several steps in one command.

## Limits

- **Translation:** the free MyMemory service allows roughly 5,000 characters a day without an account. Searches are short, so that is a lot, but if it is used up Aurora falls back to the original words (and the small German list).
- **OpenStreetMap is volunteer data.** "No toilet found" means none is mapped, not that there is none; the AI is told to say so.
- **Reviews are web-search snippets**, not a ratings database. They are right as often as the pages found. Real Google ratings need a Google key.
- The place search was tested on a computer against fake map servers (down, half-down, slow translation), not against the real ones. Speeds on your phone were not measured; the improvements are from reading what each tool does.
- `read_only` trusts the AI's word: a command declared read-only that writes anyway cannot be undone. If you prefer the old behavior, tell the AI never to use it.
- Not compiled on a device here (no Android SDK); the GitHub Actions build is the real compile. The Termux-side scripts and the search launcher were run for real on a Linux machine (stop, time limit, odd characters, killed runner, idle stop).
- The real search engine could not be installed here, so the engine list change was checked against SearXNG's own settings loader code, not by running it.
- If you want to undo the lean search engines: `mv ~/.aurora/searxng-native/*/settings.yml.before-lean` over the `settings.yml` next to it.

## Build from Termux with GitHub Actions

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.12.3*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```
