# Aurora 1.11.2

Fixes two wrong numbers on the Usage screen, and shows what ClinePass usage would cost at API prices.

## What was wrong

1. **Weekly showed 100% used** (Cline and OpenCode Go), while the monthly bar was 0% or low. The providers send a percent on a 0 to 100 scale ("percent": 1 means one percent). Aurora guessed that a value up to 1 was a 0 to 1 fraction, so a real 1% drew a full bar, and 0.5% drew half. A percent field is now always read as 0 to 100. Only fields named fraction or ratio are read as 0 to 1. Used/limit pairs (`usageDollars`/`limitDollars`) and the `usagePercent` spelling are read too.
2. **Cline credit balance showed $5,000.00.** Aurora divided Cline's balance by 100 (cents). Cline reports money in millionths of a dollar: the raw value 500000 is $0.50, which is what its dashboard shows. It is now divided by 1,000,000.

3. **ClinePass cost was always $0.00** because the plan is flat. Each ClinePass request now also shows what the same tokens would cost at the model's pay-per-token list price, marked "≈" and "API value": under the reply in the chat, in the request list, and in the Usage totals (the card then says "API VALUE" and notes that it is not what you paid). Past ClinePass requests are re-priced the same way when the Usage screen opens, using the current model list; nothing in your log is changed. List prices come from the OpenRouter catalog and Cline's own pay-per-token list. A model with no known list price stays at $0.00. Open the model picker once on Cline to refresh old lists so they carry the prices.

Small percentages now show a decimal below 10% (0.4% instead of 0%).

## Limits

- The percent scale is documented for OpenCode Go (0 to 100). For Cline's usage windows I could not find a published description; the fit with your numbers (weekly 100%, monthly 0%, which cannot both be true) points to the same 0 to 100 scale. If Cline's weekly bar still looks wrong, open Refresh once and tell me the values you expect.
- The API value is an estimate: list prices for the same model name, cache reads at the model's cache price (or 0.1x input when none is known). It is not a bill, and ClinePass models with no matching list price show nothing.
- The balance unit comes from Cline's published dashboard behavior as documented by third-party tools, not from an official Cline document.
- Not compiled on a device here (no Android SDK). The number rules are in a separate file and tested on the host (28 checks, all pass, including the real pricing code); the GitHub Actions build is the real compile.

## Build from Termux with GitHub Actions

```bash
( Z=$(ls -t ~/storage/downloads/aurora-v1.11.2*.zip | head -1) && T=$(mktemp -d ~/aurora-build.XXXXXX) && trap 'rm -rf "$T"' EXIT && unzip -q "$Z" 'aurora/build-in-termux.sh' -d "$T" && bash "$T/aurora/build-in-termux.sh" "$Z" )
```
