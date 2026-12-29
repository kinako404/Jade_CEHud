# Jade

> **CE Block HUD fork** (branch base: upstream `26.3-fabric`). On servers running the CEBlockHud Paper plugin
> (`../ce-block-hud`), Jade shows the real CraftEngine block/furniture name, icon and pack instead of the vanilla
> carrier block (mushroom stem, note block, tripwire …), and the server stops sending its boss bar to this player.
> Mobs and vehicles that are an invisible vanilla mob with a model on it (the AshTown ports') get their real name, hearts,
> armor and pack like any other mob, never the invisible host (needs CEBlockHud 0.4.0).
> This also covers the CraftEngine client mod's real custom blocks (`craftengine:custom_N` placeholders).
> On other servers it behaves exactly like upstream Jade.
>
> - Code: `src/main/java/snownee/jade/addon/cehud/` (protocol in `CEHudPackets`, must match `ClientModBridge` in the plugin).
>   Hooks in upstream files: payload registration (`CommonProxy`, `ClientProxy`), plugin entrypoint (`fabric.mod.json`),
>   and `RayTracing.canBeTarget` (allows the furniture's hidden Interaction entities and the mob the server names, except the one the player rides, and ignores CraftEngine's display
>   entities, whose inflated empty bounding box would otherwise show the backing item, e.g. "Paper").
> - Build: `./gradlew build` → `build/libs/Jade-mc26.3-Fabric-<version>.jar` (mod id stays `jade`; replaces upstream Jade).
> - End-to-end tests: the shared headless client in `../mc-test-client` (scenario `scenarios/cehud-jade.txt`,
>   mod set `jade-cehud`; copy a freshly built jar there first).
> - License: upstream is CC BY-NC-SA 4.0; this fork inherits it (non-commercial, share-alike).

[Documentation](https://jademc.readthedocs.io/en/latest/)

Jade is a UI improvement mod which shows information about what you are looking at. Jade is a fork of [HWYLA](https://github.com/TehNut/HWYLA) by TehNut
