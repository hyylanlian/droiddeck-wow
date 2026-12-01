# DroidDeck 魔兽无限服

Integration suite that embeds the wow-forever 魔兽无限服 (native Windows ARM64 WoW) launch path into
DroidDeck as its own store. Source and docs: [`droiddeck-wow/README.md`](droiddeck-wow/README.md).

CI `build` clones DroidDeck at the pinned tag, validates every anchor, applies the overlay, runs the
`com.droiddeck.launcher.wow.*` unit tests and builds the release APK (artifact `droiddeck-wow-apk`).
`wow-upstream` checks the newest upstream tag weekly and reports anchor drift.
