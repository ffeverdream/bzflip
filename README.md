# BzFlip - Bazaar flipper for Hypixel SkyBlock (Fabric, Minecraft 26.2)

**B** = start / stop the macro (works with Bazaar menus open too) | **M** = settings | **K** = dump the open menu (debug)

## Build
1. Install JDK 25 and Gradle 9.5.1 (or open the folder in IntelliJ, it will do it for you).
2. `gradle wrapper --gradle-version 9.5.1` then `./gradlew build`
3. Jar is in `build/libs/bzflip-1.0.0.jar`. Put it in `.minecraft/mods` with Fabric Loader 0.19.3+ and Fabric API for 26.2.
4. If Gradle can't resolve `fabric_api_version`, take the current 26.2 string from https://fabricmc.net/develop/ and put it in `gradle.properties`.

## What it does
- Pulls the public Bazaar API every ~45s (no key needed) and keeps 2h of price history.
- Ranks flips by estimated coins/hour (margin after tax, order size limited by how fast the item really trades).
- Skips books that look manipulated: thin books, lone spoof orders at the top, prices far from the recent median,
  sudden spread spikes, one-sided volume, quick_status disagreeing with the real order book.
- Loop per flip: `/bz <item>` -> Create Buy Order -> custom amount/price -> wait for fill (chat + polling) -> claim ->
  Create Sell Offer at a fresh price (never below break-even) -> wait -> claim coins.
- Cancels stale orders, relists stale sell offers, pauses new buys when coins run out.

## Safety features (reduce risk, do not remove it)
Log-normal action delays with random longer pauses, minimum gap between commands, session length cap with random jitter,
scheduled breaks, automatic stop on leaving Hypixel/SkyBlock, on disconnect, on chat keywords (macro, watchdog, ...)
and after 4 consecutive failed tasks.

## If a step fails (very likely the first time)
The GUI labels in `config/bzflip.json` (`lblCreateBuy`, `lblConfirm`, ...) are best-effort defaults. Open the failing
Bazaar menu, press **K**, and look at `config/bzflip-dump.txt`; fix the label text and restart the game.
Chat patterns for "order filled / setup" live in `FlipEngine.java` (regexes at the top).

## Version-sensitive code
All Minecraft calls that tend to change between versions are in `McCompat.java`. Key bindings / screen key events are in
`BzFlipMod.java`. This project was written without being able to compile against 26.2, so expect to fix a handful of names.
