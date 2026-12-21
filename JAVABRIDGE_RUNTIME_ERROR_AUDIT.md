# JavaBridge Runtime Error Audit

**Audit date:** 2026-12-20  
**Workspace:** `/home/waqas/Documents/Projects/JavaBridge`  
**Mode:** Read-only investigation and documentation. No existing source, build, dependency, configuration, mod, jar, log, cache, backup, or Git file was edited, deleted, moved, or overwritten. No fixes were applied. No Gradle rebuild, reinstall, or runtime test was performed during this audit.  
**Only new file created by this audit:** `JAVABRIDGE_RUNTIME_ERROR_AUDIT.md`  
**Prior artifact preserved without modification:** `JAVABRIDGE_INVESTIGATION_REPORT.md`

**Primary evidence inspected**

- Source trees: `ViaFabricPlus/`, `ViaFabricPlus-test-viabedrock-1.20.70/`, `ViaBedrock-1.20.70/`, and `ViaBedrock/` (confirmed not to be the runtime source).
- Build metadata: Gradle build scripts, `gradle.properties`, local Maven POM, cached Gradle artifacts.
- Compiled artifacts: active runtime jars under `~/.local/share/FreesmLauncher/instances/1.20.4/minecraft/.fabric/processedMods/`, nested jars in `ViaFabricPlus-3.1.1.jar`, cached `ViaBedrock 0.0.7-SNAPSHOT`, and bytecode inspected with `javap`.
- Logs: `~/.local/share/FreesmLauncher/instances/1.20.4/minecraft/logs/latest.log` (1,594 lines) and `2026-12-20-1.log.gz` through `2026-12-20-7.log.gz`.
- Configuration metadata only: `config/viafabricplus/accounts.json` was checked for size and JSON top-level key count only. No credentials, tokens, or account contents are reproduced in this report.

**Target context supplied by the developer:** Minecraft Java 1.20.4, Bedrock 1.20.73 / Bedrock protocol 662, Fabric, Java 21, ViaFabricPlus revision `1c903e26d85b9e42b2717aa9490359197b21fa98`, ViaBedrock `0.0.6-SNAPSHOT`, CachyOS/fish. One discrepancy was found and is recorded in Part 10: the launcher Java runtime inspected at `~/.local/share/FreesmLauncher/java/java-runtime-gamma` reports OpenJDK `17.0.21.1`, not Java 21. This audit did not inspect the live process command line, so the JVM actually used for the recorded session remains unconfirmed.

**Severity legend**

| Severity | Meaning |
|---|---|
| Critical / Blocker | Prevents reaching the functional JavaBridge connection/play path. |
| High | Causes repeated or intermittent connection failure, or is a major latent runtime hazard. |
| Medium | Causes wrong state, breaks a required server mode, or is a significant secondary/lifecycle problem. |
| Low | Misleading diagnostic or maintenance hazard; does not itself block play. |
| Informational | Expected warning/noise or baseline client issue unrelated to JavaBridge. |

**Status legend**

- **Confirmed:** Directly proven by source, bytecode, jar metadata, configuration metadata, or log evidence.
- **Confirmed by inference:** Follows directly and unambiguously from confirmed code and log facts, but was not observed live in isolation.
- **Hypothetical:** Plausible risk or explanation that still needs a runtime test or additional evidence.

---

## Part 1 — Executive Summary

### 1.1 Bottom line

The JavaBridge connection currently does not reach a functional Bedrock-to-Java play state. In the primary session (`latest.log`), the client connected to the Bedrock target, received the Bedrock `START_GAME` packet (packet id `0x0B`), and crashed during ViaBedrock protocol transformation because the ViaFabricPlus mixin `MixinJoinPackets` was compiled against a different `JoinPackets` read sequence than the active `ViaBedrock 0.0.6-SNAPSHOT` jar.

The immediate crash is:

- `java.lang.ClassCastException: class [Lnet.raphimc.viabedrock.protocol.model.BlockProperties; cannot be cast to class java.lang.Integer`
- Thrown at `net.raphimc.viabedrock.protocol.packets.JoinPackets.redirect$eaf000$viafabricplus$trackEnchantmentSeed(JoinPackets.java:710)`
- Called from `JoinPackets.lambda$register$8(JoinPackets.java:316)`
- Logged under the misleading label `ERROR IN BedrockProtocol IN REMAP OF ADD_PLAYER (0x0B)` even though `0x0B` is `START_GAME` and the failure is in `START_GAME` handling.

The exact mechanism is confirmed: `MixinJoinPackets` redirects `PacketWrapper.read(...)` calls in `lambda$register$8` by ordinal `5`, `56`, and `64`. Those ordinals match the `ViaBedrock 0.0.7-SNAPSHOT` read sequence, which inserts one extra `Type.BOOLEAN` read (the `hardcore` field) at index 11. The active runtime jar is `ViaBedrock 0.0.6-SNAPSHOT`, whose read sequence lacks that boolean. Consequently, all reads after index 11 shift by one. Ordinal `56` now lands on `levelName` instead of `levelId` (a silent wrong-value bug), and ordinal `64` lands on `BLOCK_PROPERTIES_ARRAY` instead of `VAR_INT` enchantment seed, causing the fatal cast.

### 1.2 Cascading failure sequence in `latest.log`

1. At `19:20:29`, an earlier connection attempt failed independently with a RakNet negative-MTU `IllegalArgumentException: minimumReadableBytes : -8912 (expected: >= 0)` in `RakSessionCodec.createEncapsulated`. A retry succeeded later.
2. At `19:20:32`, `MixinConnectScreen_1` warned `Could not get Bedrock account. Joining online mode servers will not work!` because the ViaFabricPlus account store had no usable Bedrock account.
3. At `19:20:32`, the real connection created `GameSessionStorage@77bf4671` and entered the Bedrock protocol.
4. At `19:20:41`, `START_GAME` (`0x0B`) transformation threw the `ClassCastException` from the ordinal-misaligned mixin.
5. ViaBedrock's `StatelessProtocol` logged the remapping failure and rethrew it through the Netty/Via decoder pipeline; the connection was torn down.
6. At `19:20:41`, `GameSessionStorage.onRemove` logged `GameSessionStorage REMOVED GameSessionStorage@77bf4671` as part of disconnect cleanup. This log is a diagnostic consequence of teardown, not a cause of the disconnect.
7. Many packets arriving after the failed `START_GAME` were logged as `Received packet <NAME> outside PLAY state. Ignoring it.` and cancelled by `BedrockProtocol.transform`. These include `TRIM_DATA` and repeated `INVENTORY_CONTENT`, `PLAYER_HOTBAR`, and `CRAFTING_DATA`. These warnings are downstream of the connection never reaching PLAY.
8. At `19:20:41`, `AVAILABLE_COMMANDS` (`0x4C`) arrived in a `CONFIGURATION` state with an open channel reported as closed (`channelOpen=false`) and no stored `GameSessionStorage`. `ChatPackets` attempted to construct `CommandsStorage`, whose `buildCommandTree()` dereferenced the null `gameSession`, producing a secondary `NullPointerException` at `CommandsStorage.java:189`. The log again mislabels the packet as `RESOURCE_PACK_DATA_INFO (0x4C)`.
9. The client finally reported `Client disconnected with reason: Internal Exception: io.netty.handler.codec.DecoderException: com.viaversion.viaversion.exception.InformativeException...`.

### 1.3 Other confirmed findings

- **Dependency/version mismatch is central, not incidental.** The working tree's `ViaFabricPlus` source expects `ViaBedrock 0.0.7-SNAPSHOT` (protocol 671 / Bedrock 1.20.80), while the test build pins `viabedrock_version=0.0.6-SNAPSHOT` (protocol 662 / Bedrock 1.20.70) and the active runtime jar is `0.0.6-SNAPSHOT`. The `MixinJoinPackets` ordinals are only correct for `0.0.7`.
- **The mixin plugin does not version-gate ViaBedrock mixins.** `ViaFabricPlusMixinPlugin` has no `viabedrock`/`isModLoaded("viabedrock")` gating. Both ViaBedrock mixins (`MixinJoinPackets`, `MixinBedrockProtocol`) are listed in `viafabricplus.mixins.json`. `MixinJoinPackets` uses `@Redirect` without `require = 1` and with the default requirement behavior; server/client runtime does not stop deployment of an ordinal mismatch that still finds three read instructions.
- **A second ordinal target silently corrupts state.** Ordinal `56` in `0.0.6` targets `levelName` (source line 308), not `levelId` (source line 307). Its cast to `String` succeeds, so no exception exposes it; `JoinGameDataTracker.levelId` receives the level name. This is a confirmed latent logic error even though the subsequent ordinal-64 crash aborts startup first.
- **Netty packaging has a history of real breakage and a still-unverified mixed-version risk.** Archived log 4 contains `NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec` from `ResourcePackHttpServer$1.initChannel(ResourcePackHttpServer.java:57)` while using a different processed ViaBedrock jar. The latest session does not show that error, and its processed runtime contains `netty-codec-http 4.1.109` while Netty core is `4.1.97.Final`. The test build explicitly force-includes `netty-codec-http 4.1.97.Final`, but the runtime processed set does not match that intent. This is a confirmed packaging inconsistency and a high-risk latent problem; whether it currently fails is not proven in `latest.log`.
- **RakNet negative MTU is an independent, intermittent failure.** It occurred before `START_GAME` on the first attempt in `latest.log` and in archived logs 3, 4, and 7. Bytecode confirms a signed `readShort()` MTU can be stored as-is; a negative/too-small MTU propagates to `RakSessionCodec.createEncapsulated` and then to `AbstractByteBuf.readSlice`.
- **Diagnostics are preserved.** `JbDiag` logging (including `GameSessionStorage` create/remove, `BedrockProtocol.init`, packet snapshots, and `AVAILABLE_COMMANDS`) is deliberate instrumentation and must not be removed as part of fixes. Its evidence is essential for separating the primary failure from downstream teardown.
- **Duplicate runtime jars exist.** `.fabric/processedMods` includes three ViaBedrock 0.0.6 jars (one active, one older used in archived log 4, one other), one 0.0.7 jar, two substantially different RakNet jars (active `931c...` and older `f472...`), multiple ViaVersion/ViaBackwards copies, and the separate codec-http jar. Jar selection is by Fabric's processed-mod naming/hash behavior, not controlled solely by the source build. This creates reproducibility risk.
- **One archived startup failure is unrelated to JavaBridge.** Archived log 1 shows a third-party `viavanillaplus` mixin failure (`sanitizeCustomPayload` target not found). It is not part of the JavaBridge Bedrock error chain and must not be conflated with it.

### 1.4 What is and is not fixed

Nothing has been fixed. All recommendations in Part 8 are proposals only. The present audit does not rebuild, reinstall, alter dependencies, edit mixins, modify accounts, change logs, or remove diagnostics.

### 1.5 Classification summary

| ID | Problem | Classification | Independent? | Severity |
|---|---|---|---|---|
| C1 | `START_GAME` ClassCastException due to mixin ordinal mismatch (`BlockProperties[]` → `Integer`) | Confirmed | Yes (primary blocker) | Critical / Blocker |
| C2 | Silent `levelId` mis-target storing `levelName` (ordinal 56) | Confirmed | Part of C1 root cause | Medium (latent) |
| C3 | `CommandsStorage` NPE on `AVAILABLE_COMMANDS` during teardown | Confirmed | Secondary/downstream of C1 | Medium |
| C4 | RakNet negative MTU in `RakSessionCodec.createEncapsulated` | Confirmed | Yes (separate intermittent failure) | High |
| C5 | Missing Bedrock account warning / no online-mode auth chain | Confirmed | Yes (limits online-mode servers) | High for online-mode; Medium generally |
| C6 | Netty `codec-http` version/packaging inconsistency and duplicate jars; historical `NoClassDefFoundError` | Confirmed packaging; current live failure unconfirmed | Yes (independent risk) | High latent |
| C7 | Misleading packet labels in remapping error logs (`ADD_PLAYER` vs `START_GAME`, `RESOURCE_PACK_DATA_INFO` vs `AVAILABLE_COMMANDS`) | Confirmed | Diagnostic defect across C1/C3 | Low (diagnostic severity) |
| C8 | Post-disconnect "outside PLAY state" cancellations including `TRIM_DATA` / `INVENTORY_CONTENT` | Confirmed behavior | Secondary/downstream | Informational to Low |
| C9 | `JbDiag` diagnostic logging and lifecycle traces | Confirmed diagnostic feature | N/A (not an error) | Informational (preserve) |
| U1 | Current-session resource-pack/HTTP server failure risk under mixed Netty versions | Suspected | Independent risk | High if triggered |
| U2 | Other ordinal redirects or packet handlers affected by 0.0.6/0.0.7 drift | Suspected | Partly tied to C1 root cause | Medium to High latent |
| U3 | Online-mode Bedrock authentication cannot be validated in this environment | Suspected / untested | Depends on C5 + server mode | High for online-mode |
| U4 | Runtime JVM version discrepancy (Java 17 path vs Java 21 target) | Confirmed environment fact, impact hypothetical | Independent | Low to Medium (test validity) |
| H1 | Third-party `viavanillaplus` mixin failure in archived log 1 | Confirmed unrelated error | Independent | Informational for JavaBridge |

---

## Part 2 — Error Dependency Graph

### 2.1 High-level dependency graph

```text
[Version/dependency choice mismatch]
  Working-tree VFP source built for ViaBedrock 0.0.7-SNAPSHOT (protocol 671)
  Test build + active runtime use ViaBedrock 0.0.6-SNAPSHOT (protocol 662)
          |
          +--> MixinJoinPackets ordinals 5 / 56 / 64 assume 0.0.7 read sequence
          |       |
          |       +--> Ordinal 56 silently redirects levelName -> tracker.setLevelId
          |       |      (C2; no exception; latent wrong state)
          |       |
          |       +--> Ordinal 64 redirects BLOCK_PROPERTIES_ARRAY read to
          |              trackEnchantmentSeed and casts BlockProperties[] to Integer
          |              (C1; ClassCastException during START_GAME 0x0B)
          |                     |
          |                     +--> StatelessProtocol logs remap failure & rethrows
          |                     +--> Via decoder/Netty propagates DecoderException
          |                     +--> Connection teardown
          |                            |
          |                            +--> GameSessionStorage.onRemove logs REMOVED
          |                            |      (JbDiag diagnostic; not a cause)
          |                            |
          |                            +--> Server packets arrive outside PLAY state
          |                            |      -> BedrockProtocol whitelist/state check cancels
          |                            |      (C8; warnings, not root cause)
          |                            |
          |                            +--> AVAILABLE_COMMANDS arrives while
          |                                   GameSessionStorage is already removed/null
          |                                   -> CommandsStorage.buildCommandTree NPE
          |                                   (C3; secondary downstream failure)
          |                                   -> logged with wrong label (C7)
          |
          +--> Build/runtime dependency packaging drift (Netty codec-http, duplicates)
                 -> historical NoClassDefFoundError when ResourcePackHttpServer starts
                 -> present session has 4.1.109 codec-http + 4.1.97 Netty core
                 (C6 confirmed inconsistency; live failure U1 suspected)

[Independent runtime paths]
  RakNet reply/open-connection MTU parsing
     -> signed short negative/too-small value stored as RAK_MTU
     -> RakSessionCodec.getMtu() negative / createEncapsulated maxLength negative
     -> ByteBuf.readSlice negative length IllegalArgumentException
     (C4; intermittent, earlier attempt, separate from START_GAME)

  Bedrock account absence (accounts.json no usable entries)
     -> MixinConnectScreen_1 warning at login
     -> AuthChainData never put into UserConnection
     (C5; blocks online-mode servers; does not cause C1)

  Misleading log labels in StatelessProtocol wrapper
     -> id 0x0B labeled ADD_PLAYER; id 0x4C labeled RESOURCE_PACK_DATA_INFO
     (C7; diagnostic inaccuracy around C1/C3)
```

### 2.2 Chronological causal chain in `latest.log`

| Time | Line(s) | Event | Classification |
|---|---|---|---|
| `19:20:29` | 782–802 | First attempt: RakNet `minimumReadableBytes : -8912` in `RakSessionCodec.createEncapsulated` | C4, independent |
| `19:20:31` | — | Retry establishes connection | Recovery from C4 |
| `19:20:32` | 980 | `Could not get Bedrock account. Joining online mode servers will not work!` | C5, independent |
| `19:20:32` | 1023 | `GameSessionStorage CREATED GameSessionStorage@77bf4671` from `BedrockProtocol.init` | C9 diagnostic |
| `19:20:41` | 1109–1111 | Packets (`PLAYER_LIST`, `SET_TIME`, `LEVEL_EVENT_GENERIC`) received outside PLAY and cancelled | C8 downstream |
| `19:20:41` | 1112 | `ERROR IN BedrockProtocol IN REMAP OF ADD_PLAYER (0x0B)` | C1 + C7 label defect |
| `19:20:41` | 1117–1120 | `ClassCastException` at `JoinPackets.redirect...trackEnchantmentSeed:710` ← `lambda$register$8:316` | C1 confirmed root cause |
| `19:20:41` | 1130–1133 | `StatelessProtocol`/`BedrockProtocol`/`ViaDecoder`/VFP decoder stack propagates failure | C1 consequence |
| `19:20:41` | 1235–1241 | `GameSessionStorage REMOVED GameSessionStorage@77bf4671` via `UserConnectionImpl.clearStoredObjects` ← `ConnectionManagerImpl.onDisconnect` | C9 diagnostic of teardown; not cause |
| `19:20:41` | 1418–1424 | >25 additional packets cancelled outside PLAY (`TRIM_DATA`, `INVENTORY_CONTENT` ×4, etc.) | C8 downstream |
| `19:20:41` | 1425 | `[JB-DIAG] AVAILABLE_COMMANDS(CONFIG) ... hasGameSession=false channelOpen=false stored=[]` | C9 evidence that session already gone |
| `19:20:41` | 1426 | `ERROR IN BedrockProtocol IN REMAP OF RESOURCE_PACK_DATA_INFO (0x4C)` | C3 + C7 label defect |
| `19:20:41` | 1431 | `NullPointerException: Cannot invoke "...GameSessionStorage.areCommandsEnabled()" because "gameSession" is null` at `CommandsStorage.java:189` | C3 secondary downstream |
| `19:20:41` | 1550 | `Client disconnected with reason: Internal Exception: ... DecoderException: ... InformativeException...` | Final client-visible symptom of C1/C3 chain |

### 2.3 Dependency matrix

| Issue | Depends on | Causes / contributes to | Can occur without C1? |
|---|---|---|---|
| C1 mixin ordinal mismatch | Dependency/runtime version mismatch (0.0.6 vs 0.0.7 expectations) | Connection teardown, C3, C8 noise, client disconnect | Yes, whenever `START_GAME` is parsed with mismatched jar |
| C2 levelId mis-target | Same ordinal mismatch as C1 | Silent wrong `JoinGameDataTracker` state if parsing continued | Yes, but masked by C1 fatal cast in same packet |
| C3 CommandsStorage NPE | C1 teardown removes `GameSessionStorage`; late `AVAILABLE_COMMANDS` arrives after teardown | Additional remap failure logged; noise; possibly second exception in same disconnect chain | Yes, any path where `AVAILABLE_COMMANDS` is handled after session removal/without session |
| C4 RakNet negative MTU | Signed MTU value from RakNet offline reply; `getMtu` subtraction | Immediate attempt failure; retry may succeed | Yes, completely separate protocol layer/timing |
| C5 missing Bedrock account | Empty/invalid account store or failed refresh | Online-mode Bedrock server join failure | Yes, independent of protocol parsing |
| C6 Netty packaging / duplicates | Build resolution, `jij`, processed mods cache, mixed versions | Historical `NoClassDefFoundError`; potential future/live `ResourcePackHttpServer` failure | Yes, packaging/environment issue |
| C7 wrong labels | Diagnostic/remapping logger uses stale or mismapped packet name | Misleads debugging; does not alter gameplay | N/A (log-only; accompanies C1/C3) |
| C8 outside-PLAY cancellations | Server sends packets outside protocol PLAY state; worsened after failed `START_GAME` | Log noise; no root failure by itself | Yes, whenever state/whitelist mismatch occurs |
| C9 JbDiag logs | Deliberate instrumentation | Provides evidence; not an error | N/A |

### 2.4 Critical-path conclusion

Fixing only C3 (the NPE) or only C8 (outside-PLAY cancellations) would not make JavaBridge functional. The primary blocker is C1, rooted in the ViaBedrock/ViaFabricPlus version-and-ordinal mismatch. C2 must be corrected at the same time because it shares the same ordinal mapping. C3 should still be hardened defensively, but it is downstream and would likely disappear or be harmless once the connection reaches PLAY. C4, C5, and C6 are independent issues that can each prevent reliable connections or online-mode/resource-pack functionality after C1 is resolved.

## Part 3 — Confirmed Problems

Each confirmed issue below records: error name, exact log text, first and subsequent occurrences, source locations, call chain, root cause, evidence, confirmed/hypothetical status, independent/secondary status, severity, recommended fix, risks, and test method.

---

### C1 — `START_GAME` ClassCastException from `MixinJoinPackets` ordinal mismatch

**Error name:** `java.lang.ClassCastException: class [Lnet.raphimc.viabedrock.protocol.model.BlockProperties; cannot be cast to class java.lang.Integer` during Bedrock `START_GAME` (`0x0B`) remapping.

**Exact log messages (`latest.log`):**

```text
[19:20:41] [Netty Epoll Client IO #1/WARN]: ERROR IN BedrockProtocol IN REMAP OF ADD_PLAYER (0x0B)
[19:20:41] [Netty Epoll Client IO #1/ERROR]: DETAILED ViaBedrock packet remapping failure: Please report this on the Via support Discord or open an issue on the relevant GitHub repository
Caused by: java.lang.ClassCastException: class [Lnet.raphimc.viabedrock.protocol.model.BlockProperties; cannot be cast to class java.lang.Integer ([Lnet.raphimc.viabedrock.protocol.model.BlockProperties; is in unnamed module of loader 'knot' @5d740a0f; java.lang.Integer is in module java.base of loader 'bootstrap')
	at net.raphimc.viabedrock.protocol.packets.JoinPackets.redirect$eaf000$viafabricplus$trackEnchantmentSeed(JoinPackets.java:710) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
	at net.raphimc.viabedrock.protocol.packets.JoinPackets.lambda$register$8(JoinPackets.java:316) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
```

**First and subsequent occurrences:**

- Earliest captured occurrence: archived log `2026-12-20-4.log.gz` at `15:17:39` (`ERROR IN BedrockProtocol IN REMAP OF ADD_PLAYER (0x0B)` at line 543, with the same ClassCastException stack).
- Archived log 4 at `15:18:34` (line 649, second connection in the same log).
- Archived log 5 at `16:23:51` (line 482).
- Archived log 6 at `17:02:20` (line 482).
- Archived log 7 at `17:16:23` (line 503; stack at lines 508–510; that session used processed ViaBedrock jar `net_raphimc_viabedrock-0.0.6-SNAPSHOT-37aeb137af82446.jar`).
- `latest.log` at `19:20:41` (line 1112 warning; exception stack lines 1117–1133; active jar `net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar`).
- No occurrence in archived logs 1–3; archived log 2 had connection attempts without this Bedrock protocol error.

**Source files and exact locations:**

- `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/injection/mixin/viabedrock/MixinJoinPackets.java`
  - `trackWorldSeed` `@Redirect` ordinal `5` (lines 36–41), reads `LongLEType` and sets seed as `(long)`.
  - `trackLevelId` `@Redirect` ordinal `56` (lines 43–48), reads `StringType` and casts to `String`.
  - `trackEnchantmentSeed` `@Redirect` ordinal `64` (lines 50–55), reads `VarIntType` and casts result to `(Integer)`. This cast is the direct exception site after mixin injection (runtime line 710 in transformed class).
  - No `require = 1` or version condition on the redirects; mixin target is `JoinPackets` with `remap = false`.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/JoinPackets.java`
  - `START_GAME` handler read sequence in `lambda$register$8`, lines 248–326.
  - 0.0.6 packet reads: line 255 `LONG_LE` seed; line 307 `STRING` level id; line 308 `STRING` level name; line 315 `VAR_INT` enchantment seed; line 316 `BLOCK_PROPERTIES_ARRAY` block properties.
  - There is no `Type.BOOLEAN` hardcore read between line 260 `levelGameType` and line 261 `Difficulty` in the 0.0.6 source.
- Cached `ViaBedrock 0.0.7-SNAPSHOT` jar/source-equivalent bytecode:
  - `JoinPackets` 0.0.7 read sequence has 76 reads versus 75 in 0.0.6; the inserted read is `Type.BOOLEAN` at sequence index 11 / line 263, after level game type and before difficulty, with `hardcore` local state in `JoinPackets`/`GameSessionStorage`.
  - In 0.0.7, ordinal 56 = `STRING` level id at line 310, ordinal 64 = `VAR_INT` enchantment seed at line 318.
  - Confirmed via `javap`/bytecode comparison of the cached 0.0.7 jar and processed 0.0.6 jar, and via source line structure in `ViaBedrock-1.20.70`.

**Complete call chain (from `latest.log`, lines 1112–1133):**

```text
Netty Epoll Client IO #1 thread
  -> ViaFabricPlusViaDecoder.channelRead(ViaFabricPlusViaDecoder.java:42)
  -> net.raphimc.vialoader.netty.ViaDecoder.channelRead(ViaDecoder.java:56)
  -> ViaDecoder.decode(ViaDecoder.java:30 / 45)
  -> UserConnection.transformIncoming(UserConnection.java:248)
  -> UserConnectionImpl.transformClientbound(UserConnectionImpl.java:308)
  -> UserConnectionImpl.transform(UserConnectionImpl.java:330)
  -> ProtocolPipelineImpl.transform(ProtocolPipelineImpl.java:120)
  -> PacketWrapperImpl.apply(PacketWrapperImpl.java:371)
  -> BedrockProtocol.transform(BedrockProtocol.java:199)
  -> StatelessProtocol.transform(StatelessProtocol.java:42)
  -> AbstractProtocol.transform(AbstractProtocol.java:399)
  -> StatelessTransitionProtocol.lambda$registerClientboundTransition$1(StatelessTransitionProtocol.java:58)
  -> JoinPackets.lambda$register$8(JoinPackets.java:316)
  -> JoinPackets.redirect$eaf000$viafabricplus$trackEnchantmentSeed(JoinPackets.java:710)
     reads BLOCK_PROPERTIES_ARRAY -> BlockProperties[] -> casts to Integer
  -> ClassCastException
```

**Root cause:** The runtime pair is incompatible. The active ViaBedrock 0.0.6 `JoinPackets.lambda$register$8` has no hardcore boolean read at sequence index 11, while the ViaFabricPlus mixin redirect ordinals were authored for ViaBedrock 0.0.7's 76-read sequence with that boolean inserted. The extra 0.0.7 read shifts every subsequent read by +1 relative to 0.0.6. Thus the redirect declared for ordinal 64 (intended for `VAR_INT` enchantment seed) is physically injected onto the 0.0.6 `BLOCK_PROPERTIES_ARRAY` read; `trackEnchantmentSeed` receives a `BlockProperties[]` and casts it to `Integer`. This is a hard blocker on every `START_GAME` parse with this mixin/jar pairing.

**Supporting evidence:**

- Active jar version metadata (`ProtocolConstants`) for `net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar`: `BEDROCK_VERSION_NAME = "1.20.70"`, `BEDROCK_PROTOCOL_VERSION = 662`.
- Cached 0.0.7 jar metadata: `BEDROCK_VERSION_NAME = "1.20.80"`, `BEDROCK_PROTOCOL_VERSION = 671`.
- `ViaFabricPlus-test-viabedrock-1.20.70/build.gradle` pins test dependency to `viabedrock_version=0.0.6-SNAPSHOT`; original `ViaFabricPlus/gradle.properties` uses `0.0.7-SNAPSHOT`.
- `ViaFabricPlusMixinPlugin.java` (`shouldApplyMixin` at line 70) contains no `viabedrock` version gating; `viafabricplus.mixins.json` lines 200–201 list `MixinJoinPackets` and `MixinBedrockProtocol`.
- `MixinJoinPackets.java` has exactly three `@Redirect`s on `lambda$register$8` with ordinals 5, 56, 64 and no `require` element (default requirement is 1 in Mixin).
- Stack trace in log identifies transformed runtime method name `redirect$eaf000$viafabricplus$trackEnchantmentSeed` and reports the class argument type `BlockProperties[]` from the 0.0.6 `BLOCK_PROPERTIES_ARRAY` read.

**Confirmed or hypothetical:** **Confirmed.** The type mismatch, jar identity, source read sequence, and ordinal mapping are all directly evidenced by source, bytecode/jar metadata, and runtime stack traces.

**Independent or secondary:** **Independent primary blocker.** It occurs independently of RakNet MTU, account state, and downstream command handling. It is caused by the build/runtime version pairing.

**Severity:** **Critical / Blocker.** It prevents entering PLAY and terminates the connection.

**Recommended fix (proposal only):**

1. Decide which Bedrock protocol the JavaBridge profile must support. For the stated Bedrock 1.20.73 / protocol 662 target, keep `ViaBedrock 0.0.6-SNAPSHOT` (or a pinned build supporting protocol 662) and make ViaFabricPlus mixins match that exact jar, or obtain/pin a ViaFabricPlus revision whose ViaBedrock integration was built for 0.0.6.
2. If keeping the current ViaFabricPlus source integration, update `MixinJoinPackets` ordinals for 0.0.6: ordinal 5 for world seed; ordinal 55 for level id (0.0.6 line 307); ordinal 63 for enchantment seed (0.0.6 line 315). Make the redirects fail fast (`require = 1`) and/or use version-aware selection in `ViaFabricPlusMixinPlugin` so an incompatible ViaBedrock is not mixed with these redirects.
3. Alternatively, if moving to ViaBedrock 0.0.7/protocol 671 is acceptable, change the target server to Bedrock 1.20.80 and use the matching ViaBedrock 0.0.7 runtime instead of mixing 0.0.6 runtime with 0.0.7-authored mixins. Do not mix versions.
4. Prefer structural injection (e.g., matching read call order with assertions or modifying locals/returned values by named target) over naked ordinals where feasible, to reduce silent shift risk.
5. Keep `JbDiag` logging intact while validating the fix.

**Risks of fix:**

- Choosing 0.0.7 changes target compatibility from protocol 662/1.20.70–1.20.73 to protocol 671/1.20.80, which is not the stated target.
- Pinning 0.0.6 and changing ordinals may expose additional API/mixin drift in other ViaFabricPlus↔ViaBedrock integrations not covered by the three redirects; full compatibility audit and runtime test are required.
- Forcing `require = 1` can make startup fail fast on unrelated ViaBedrock changes, which is preferable to silent corruption but requires maintenance during upgrades.
- Any rebuild changes processed mods and may alter jar deduplication/order in `.fabric/processedMods`; verify clean runtime jars afterward.
- Configuring 0.0.6 compatibility without fixing accounts/resource-pack packaging will still leave online-mode/resource-pack paths unavailable.

**Test method:**

1. Cleanly build/install the chosen matched ViaBedrock/VFP pairing into a fresh test instance; verify the runtime `ProtocolConstants` and loaded jar hash in logs.
2. Join a Bedrock 1.20.73/protocol 662 server (and 1.20.70 if available); confirm `START_GAME` (`0x0B`) reaches play without `ClassCastException`.
3. Inspect `JoinGameDataTracker` values (seed, level id, enchantment seed) against known server world values via `JbDiag` or read-only diagnostic checks; confirm enchantment seed is the integer expected and level id is the actual level id.
4. Confirm no `ERROR IN BedrockProtocol IN REMAP` lines appear for `START_GAME` and the client remains connected past configuration/play.
5. Run repeated connect/reconnect cycles to cover packet ordering and startup.

---

### C2 — Silent wrong-target redirect: `levelId` receives `levelName`

**Error name:** No exception is thrown; silent state corruption in `MixinJoinPackets.trackLevelId` under ViaBedrock 0.0.6.

**Exact observable log messages:** No dedicated log message currently exposes the wrong value. It is observable indirectly through the same log line `ERROR IN BedrockProtocol IN REMAP OF ADD_PLAYER (0x0B)` and stack trace at ordinal 64, because the packet parse aborts before the wrong level ID can be used. The redirect itself at ordinal 56 succeeds without logging.

**First and subsequent occurrences:**

- Present in every session using the mismatched mixin/0.0.6 jar pairing: archived log 4 at `15:17:39` and `15:18:34`; archived log 5 at `16:23:51`; archived log 6 at `17:02:20`; archived log 7 at `17:16:23`; `latest.log` at `19:20:41`. In each, the ordinal-56 redirect executes before ordinal-64 throws.

**Source files and exact locations:**

- `ViaFabricPlus/.../injection/mixin/viabedrock/MixinJoinPackets.java` lines 43–48: `@Redirect(..., ordinal = 56)` → `trackLevelId` does `instance.user().get(JoinGameDataTracker.class).setLevelId((String) levelId);`.
- `ViaBedrock-1.20.70/.../JoinPackets.java`:
  - line 307: `wrapper.read(BedrockTypes.STRING); // level id` (0.0.6 ordinal 55).
  - line 308: `final String levelName = wrapper.read(BedrockTypes.STRING); // level name` (0.0.6 ordinal 56, the redirect target under 0.0.6).
- Cached ViaBedrock 0.0.7: ordinal 56 points to level id at line 310; the +1 shift from the hardcore boolean moves the 0.0.7 ordinal-56 target onto 0.0.6's line 308 levelName.

**Call chain:**

```text
START_GAME (0x0B) transform
  -> JoinPackets.lambda$register$8
  -> PacketWrapper.read(StringType) at 0.0.6 line 308 (levelName)
  -> injected redirect$...$viafabricplus$trackLevelId (ordinal 56)
  -> JoinGameDataTracker.setLevelId(levelName)
  -> returns normally; parsing continues to ordinal 64 and C1 crash
```

**Root cause:** Same dependency/version and ordinal shift as C1. Because both level id and level name are `STRING` values, the ordinal mismatch for this redirect does not raise a `ClassCastException`; it silently stores the wrong string into `JoinGameDataTracker.levelId` and returns the value to the original read call site, which assigns it to `levelName` in 0.0.6. Meanwhile the real level id at line 307 is read without update to the tracker.

**Supporting evidence:**

- Exact read sequence line numbering in `JoinPackets.java` lines 307–308.
- 0.0.7 jar/source has the hardcore boolean insertion causing the +1 shift; 0.0.6 jar lacks it.
- `trackLevelId` casts to `String`; both fields are `StringType`, so the cast cannot detect the mismatch.
- `JoinGameDataTracker` has distinct `setLevelId`/`setSeed`/`setEnchantmentSeed` usage as referenced by `MixinJoinPackets`.

**Confirmed or hypothetical:** **Confirmed** as a source/bytecode-level wrong-target mapping under the active 0.0.6 jar. The downstream visible consequence is currently masked by C1 aborting the same packet.

**Independent or secondary:** **Independent logic defect, same root cause as C1**, and directly coupled to the same fix. It is not downstream of C1; it occurs before C1 in the same handler.

**Severity:** **Medium (latent).** It would cause incorrect level identity/state if C1 were fixed alone without correcting the ordinal mapping or if other fields used the tracker.

**Recommended fix (proposal only):** Correct ordinal 56 to ordinal 55 when targeting ViaBedrock 0.0.6 (or retain ordinal 56 only with matched 0.0.7 jar), and add a diagnostic assertion/log (`JbDiag`) that compares observed level ID/level name at parse time during testing. Use version-gated mixins and `require = 1`.

**Risks of fix:** If the ordinal is changed without matching the runtime jar, the redirect may target the wrong field again or fail injection. Adding debug diagnostics could increase log volume; keep them INFO or gated for test builds. Verify `JoinGameDataTracker` default/usage paths for both 0.0.6/0.0.7.

**Test method:** With matched Java/Bedrock pairing, connect to a server whose level ID and level name are known and distinct; inspect `JoinGameDataTracker` via a diagnostic log or test harness to confirm `levelId` equals the wire level ID and not the display name. Confirm the ordinal redirect targets line 307's read in the 0.0.6 bytecode/source.

---

### C3 — Secondary `CommandsStorage` NullPointerException on `AVAILABLE_COMMANDS` after session teardown

**Error name:** `java.lang.NullPointerException: Cannot invoke "net.raphimc.viabedrock.protocol.storage.GameSessionStorage.areCommandsEnabled()" because "gameSession" is null` during clientbound `AVAILABLE_COMMANDS` (`0x4C`) remapping.

**Exact log messages (`latest.log`):**

```text
[19:20:41] [Netty Epoll Client IO #1/INFO]: [JB-DIAG] AVAILABLE_COMMANDS(CONFIG) user=UserConnectionImpl@19a75786 clientState=CONFIGURATION serverState=CONFIGURATION clientVer=1.20.3-1.20.4 (765) serverVer=Bedrock 1.20.70 (662) pipes=[BaseProtocol, BedrockBaseProtocol, BedrockProtocol] hasBedrockBase=true hasBedrockProtocol=true hasGameSession=false channelOpen=false stored=[]
[19:20:41] [Netty Epoll Client IO #1/WARN]: ERROR IN BedrockProtocol IN REMAP OF RESOURCE_PACK_DATA_INFO (0x4C)
[19:20:41] [Netty Epoll Client IO #1/ERROR]: DETAILED ViaBedrock packet remapping failure: Please report this on the Via support Discord or open an issue on the relevant GitHub repository
Caused by: java.lang.NullPointerException: Cannot invoke "net.raphimc.viabedrock.protocol.storage.GameSessionStorage.areCommandsEnabled()" because "gameSession" is null
	at net.raphimc.viabedrock.protocol.storage.CommandsStorage.buildCommandTree(CommandsStorage.java:189) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
	at net.raphimc.viabedrock.protocol.storage.CommandsStorage.<init>(CommandsStorage.java:92) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
	at net.raphimc.viabedrock.protocol.packets.ChatPackets.lambda$register$1(ChatPackets.java:184) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
	at net.raphimc.viabedrock.api.protocol.StatelessTransitionProtocol.lambda$registerClientboundTransition$1(StatelessTransitionProtocol.java:58) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
	at com.viaversion.viaversion.api.protocol.AbstractProtocol.transform(AbstractProtocol.java:399) ~[com_viaversion_viaversion-common0.3-SNAPSHOT-f9fdfda792f13cc.jar:?]
	at net.raphimc.viabedrock.api.protocol.StatelessProtocol.transform(StatelessProtocol.java:42) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
	at net.raphimc.viabedrock.protocol.BedrockProtocol.transform(BedrockProtocol.java:199) ~[net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar:?]
```

**First and subsequent occurrences:**

- Earliest captured: archived log 4 at `15:17:39` (same session as C1).
- Archived log 4 second connection at `15:18:34`.
- Archived log 5 at `16:23:51`.
- Archived log 6 at `17:02:20`.
- Archived log 7 at `17:16:23`.
- `latest.log` at `19:20:41` (line 1425 diagnostic snapshot, line 1426 misleading remap label, line 1431 NPE; final disconnect reason at line 1550).
- The exact `response` of the NPE is repeated in all archived logs 4–7 in the same post-`START_GAME`-failure position.

**Source files and exact locations:**

- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/ChatPackets.java` lines 179–191: clientbound transition handler for `ClientboundBedrockPackets.AVAILABLE_COMMANDS` from `State.CONFIGURATION`; line 181 logs `JbDiag.log("AVAILABLE_COMMANDS(CONFIG) " + ...)`, line 183 reads `COMMAND_DATA_ARRAY`, line 184 constructs `new CommandsStorage(wrapper.user(), commands)` and cancels.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/storage/CommandsStorage.java` line 92 constructor calls `this.buildCommandTree()`; line 188 gets `GameSessionStorage gameSession = this.getUser().get(GameSessionStorage.class)`; line 189 calls `gameSession.areCommandsEnabled()` with no null check.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/BedrockProtocol.java` lines 66–75: `AVAILABLE_COMMANDS` is included in `BEFORE_PLAY_STATE_WHITELIST`, so the generic outside-PLAY guard did not cancel it before the transition handler executed.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/storage/GameSessionStorage.java` lines 65–71: `onRemove()` only logs `JbDiag` removal; removal is caused by ViaVersion connection teardown, not by this method.
- `ConnectionManagerImpl.onDisconnect(ConnectionManagerImpl.java:76)` → `UserConnectionImpl.clearStoredObjects(UserConnectionImpl.java:146)` → `GameSessionStorage.onRemove(GameSessionStorage.java:68)` (confirmed from bytecode and `latest.log` stack at lines 1235–1241).

**Complete call chain:**

```text
START_GAME (0x0B) transform throws C1 ClassCastException
  -> ViaDecoder/Netty pipeline propagates failure
  -> ConnectionManagerImpl.onDisconnect(ConnectionManagerImpl.java:76)
  -> UserConnectionImpl.clearStoredObjects(UserConnectionImpl.java:146)
  -> GameSessionStorage.onRemove(GameSessionStorage.java:68), logs REMOVED
  (later/queued clientbound packet still processed on Netty client pipeline)
  -> AVAILABLE_COMMANDS (0x4C) in State.CONFIGURATION
  -> ChatPackets.lambda$register$1(ChatPackets.java:184)
  -> new CommandsStorage(user, commands)
  -> CommandsStorage.<init>(CommandsStorage.java:92)
  -> CommandsStorage.buildCommandTree(CommandsStorage.java:189)
  -> user.get(GameSessionStorage.class) == null
  -> gameSession.areCommandsEnabled() -> NullPointerException
  -> StatelessProtocol.transform logs remap failure and rethrows
  -> client disconnect reason includes DecoderException/InformativeException
```

**Root cause:** `ChatPackets` unconditionally constructs `CommandsStorage` for `AVAILABLE_COMMANDS` without verifying that a `GameSessionStorage` still exists or that the connection is still alive. Under normal healthy protocol flow, `GameSessionStorage` is created during `BedrockProtocol.init` and is present. Here the connection had already entered teardown after C1, and the `JbDiag` snapshot at line 1425 directly shows `hasGameSession=false channelOpen=false stored=[]` before the handler ran. The NPE is therefore a secondary/downstream failure caused by a late packet arriving after storage teardown. The handler's omission of a null/lifecycle guard turns teardown noise into an additional protocol remapping exception.

**Supporting evidence:**

- `latest.log` line 1425: `AVAILABLE_COMMANDS(CONFIG) ... hasGameSession=false channelOpen=false stored=[]`.
- `latest.log` lines 1431–1438: exact NPE stack at `CommandsStorage.java:189` ← `CommandsStorage.java:92` ← `ChatPackets.java:184`.
- `latest.log` lines 1235–1241: `GameSessionStorage REMOVED GameSessionStorage@77bf4671` with `ConnectionManagerImpl.onDisconnect` chain, occurring before line 1425.
- `latest.log` line 1550: client-visible disconnect reason includes `DecoderException`/`InformativeException`.
- `BedrockProtocol.java` lines 66–75 and 188–190: `AVAILABLE_COMMANDS` is whitelisted before PLAY, so it does not produce the `outside PLAY state` warning; it reaches the handler.
- `BedrockProtocol.java` lines 138–158: `init` creates `GameSessionStorage` before the session runs (confirmed by `JbDiag` CREATED line at 1023 in the same log).
- Archived logs 4–7 contain the same sequence after the same C1 failure.

**Confirmed or hypothetical:** **Confirmed.** Direct stack, null receiver, source null dereference, lifecycle diagnostic, and repeat occurrences prove the mechanism.

**Independent or secondary:** **Secondary / downstream of C1.** C1 triggers disconnect and storage removal; the NPE is the late packet's mishandling of an already torn-down session. It is not the original cause of the connection failure.

**Severity:** **Medium.** It produces a second severe remapping error and may obscure the primary C1 exception in logs, but it is downstream. It could also manifest independently if `AVAILABLE_COMMANDS` arrives after any disconnect/cleanup race.

**Recommended fix (proposal only):**

1. In `ChatPackets`'s `AVAILABLE_COMMANDS` configuration handler, retrieve `GameSessionStorage gameSession = wrapper.user().get(GameSessionStorage.class)` before constructing `CommandsStorage` (or check user/channel state); if `gameSession == null` or channel is closed, cancel the wrapper and return without throwing. Keep `JbDiag` logging so the condition remains visible.
2. Also harden `CommandsStorage.buildCommandTree()` against a null `GameSessionStorage` (e.g., default commands-disabled/allow-send behavior or skip building) as defense in depth, and document expected behavior when commands arrive out of lifecycle.
3. Fixing C1 is still required for normal connection; this defensive fix only prevents secondary teardown exceptions.
4. Optionally avoid processing queued packets after disconnect in the Via decoder, but do not stop diagnosing; a guard at the handler is lower-risk and targeted.

**Risks of fix:** Hiding a symptom if used as the only fix; logging may need rate limiting to avoid noise during mass teardown. Defaulting `areCommandsEnabled()` to false/true must match Bedrock client behavior and avoid presenting invalid commands; cancelling late packets is safer than synthesizing command trees. Rebuild must not remove `JbDiag` evidence.

**Test method:**

1. Reproduce a forced `START_GAME`/decoder failure or disconnect, then deliver/hold a late `AVAILABLE_COMMANDS` packet; confirm no NPE occurs and only the existing diagnostic snapshot is logged.
2. After C1 is fixed, join normally through CONFIGURATION and PLAY; confirm `AVAILABLE_COMMANDS` builds the command tree and commands work in-game.
3. Unit-test `CommandsStorage` with null `GameSessionStorage` if feasible; verify no uncaught NPE.
4. Run reconnect loops to exercise cleanup/delivery races.

---

### C4 — RakNet negative MTU causes `minimumReadableBytes` IllegalArgumentException

**Error name:** `java.lang.IllegalArgumentException: minimumReadableBytes : -8912 (expected: >= 0)` in `AbstractByteBuf.readSlice` from `RakSessionCodec.createEncapsulated`.

**Exact log messages (`latest.log`, lines 782–802):**

```text
[19:20:29] [Netty Epoll Client IO #1/WARN]: ...
java.lang.IllegalArgumentException: minimumReadableBytes : -8912 (expected: >= 0)
	at io.netty.buffer.AbstractByteBuf.readSlice(AbstractByteBuf.java:879)
	at org.cloudburstmc.netty.channel.raknet.RakSessionCodec.createEncapsulated(RakSessionCodec.java:720)
	at org.cloudburstmc.netty.channel.raknet.RakSessionCodec.send(RakSessionCodec.java:266)
	at org.cloudburstmc.netty.channel.raknet.RakSessionCodec.write(RakSessionCodec.java:210)
	at org.cloudburstmc.netty.channel.raknet.RakSessionCodec.onTick(RakSessionCodec.java:465)
	at org.cloudburstmc.netty.channel.raknet.RakSessionCodec.tryTick(RakSessionCodec.java:424)
```

(Exact line numbers and surrounding stack lines are in `latest.log` lines 782–802; the exception is logged at `19:20:29` and the retry succeeds at `19:20:31`.)

**First and subsequent occurrences:**

- Archived log 3 at `12:33:15`: negative value `-14592`, processed jar `org_cloudburstmc_netty_netty-traR3-SNAPSHOT-f472...jar`, `createEncapsulated` line 670.
- Archived log 4 at `15:14:09`: negative value `-6193`, active-line jar `...931c0aa8c691e961.jar`, `createEncapsulated`.
- Archived log 7 at `17:16:13`: negative value `-18330`, jar `...931c...`, `createEncapsulated`.
- `latest.log` at `19:20:29`: negative value `-8912`, active jar `org_cloudburstmc_netty_netty-traR3-SNAPSHOT-931c0aa8c691e961.jar`; connection attempt fails, later attempt succeeds at `19:20:31` and reaches C1 at `19:20:41`.

**Source files, bytecode, and exact locations:**

- Active runtime jar `org_cloudburstmc_netty_netty-traR3-SNAPSHOT-931c0aa8c691e961.jar` (from `.fabric/processedMods`).
- `org.cloudburstmc.netty.channel.raknet.RakClientOfflineHandler` bytecode:
  - `onOpenConnectionReply1`: reads `buffer.readShort()` (signed 16-bit) into local `mtu` and stores it into `RAK_MTU` (bytecode lines 171–177).
  - `onOpenConnectionReply2`: also reads `readShort()` into `mtu` and stores it into `RAK_MTU` (bytecode lines 187–195).
- `RakSessionCodec.getMtu()` returns `config.getMtu() - 8 - (20 or 40)` (bytecode line 889).
- `RakSessionCodec.createEncapsulated`: computes `maxLength = getMtu() - 28 - 4` (line 692); for IPv4, `maxSize = RAK_MTU - 60`; passes `Math.min(maxLength, readableBytes)` to `readSlice` (line 720).
- Older duplicate jar (`...f472...`) has corresponding `createEncapsulated` at line 670 and a substantially different class set (32 differing class files, absent `SipHash`/`RakServerCookieMode` and different `RakServerOfflineConnection` variants), confirming mixed versions exist in the processed mods directory.

**Call chain:**

```text
Bedrock/RakNet connection attempt
  -> server OpenConnectionReply1/2 parsed
  -> RakClientOfflineHandler.onOpenConnectionReply1/2
     -> ByteBuf.readShort() (signed) -> RAK_MTU (no range validation)
  -> RakSessionCodec.tryTick(RakSessionCodec.java:424)
  -> RakSessionCodec.onTick(RakSessionCodec.java:465)
  -> RakSessionCodec.write(RakSessionCodec.java:210)
  -> RakSessionCodec.send(RakSessionCodec.java:266)
  -> RakSessionCodec.createEncapsulated(RakSessionCodec.java:720)
     -> getMtu() negative/too small -> maxLength negative
     -> AbstractByteBuf.readSlice(AbstractByteBuf.java:879)
     -> IllegalArgumentException: minimumReadableBytes : -8912
```

**Root cause:** RakNet offline reply handling reads MTU as a signed short and stores it without checking that the resulting MTU is within a valid positive range. If the wire bytes decode as a negative short (whether due to malformed/desynchronized/proxy/network data or server behavior), `RAK_MTU` becomes negative. `RakSessionCodec.getMtu()` then subtracts overhead, `createEncapsulated` computes a negative maximum length, and Netty's `readSlice` rejects the negative `minimumReadableBytes`. The exact origin of the bad value on the wire (corrupt/odd server/proxy reply versus protocol desync) was not packet-captured, but the code path and lack of validation are confirmed.

**Supporting evidence:**

- `latest.log` lines 782–802 contain the full exception and preprocessing failure; subsequent lines show retry and successful connection at `19:20:31`.
- Bytecode and line numbers in active jar confirm signed `readShort()` and arithmetic chain to `readSlice`.
- Archived logs 3, 4, and 7 contain the same exception at the same `createEncapsulated` path with different negative values; log 3 used the older RakNet jar variant, showing the bug predates the active jar switch.
- Two RakNet jars with identical Fabric version string `1.0.0.CR3-SNAPSHOT` but different classes exist in `.fabric/processedMods`.

**Confirmed or hypothetical:** **Confirmed** as a code-path/log failure with lack of MTU validation; exact cause of the malformed/negative wire value is **hypothetical/unproven** due to no packet capture.

**Independent or secondary:** **Independent.** It occurs in the RakNet transport layer before `START_GAME` and does not depend on C1. It intermittently prevents the connection attempt before retry succeeds.

**Severity:** **High.** It causes connection failures on affected attempts and is intermittent across sessions.

**Recommended fix (proposal only):**

1. In the RakNet library (or a patched/pinned fork version), validate the MTU read from `OpenConnectionReply1`/`2` before storing `RAK_MTU`: reject non-positive or implausibly small/large values (define a protocol-safe valid range), log the raw value/server address, and abort the connection attempt cleanly instead of proceeding with negative arithmetic.
2. Harden `RakSessionCodec.getMtu()`/`createEncapsulated` with a guard that throws/closes with a clear invalid-MTU error or clamps to a safe fallback only if protocol semantics permit; never call `readSlice` with a negative length.
3. Consider using unsigned decoding only if the RakNet wire format and upstream implementation confirm MTU is unsigned; otherwise keep signed read but validate range. Confirm against upstream RakNet code before changing arithmetic.
4. Ensure a single RakNet jar/version is present in the runtime (`931c...` or pinned corrected build) and remove ambiguity from duplicate processed jars in a clean test profile.

**Risks of fix:** Rejecting unusual but valid MTUs could block some servers/networks; clamping could desynchronize framing if the value is truly wrong; patching a third-party dependency requires maintaining the fork; changing read semantics requires wire-format proof. Test with several servers and reconnect timing.

**Test method:**

1. Reproduce failed first attempts across repeated launches to confirm frequency; capture RakNet offline reply packet values and server address if possible.
2. Unit-test `RakClientOfflineHandler` with crafted reply buffers containing negative, zero, tiny, and typical MTUs; confirm invalid values are rejected/logged cleanly and valid values are accepted.
3. Test `RakSessionCodec.createEncapsulated` with boundary MTUs to ensure no negative `readSlice` call.
4. Join real Bedrock servers repeatedly and confirm retries are no longer needed due to this exception; verify clean error handling if an invalid reply occurs.

---

### C5 — Missing Bedrock account prevents online-mode authentication

**Error name:** No usable Bedrock account in ViaFabricPlus account storage; account refresh returns null and `AuthChainData` is not attached to the user connection.

**Exact log message (`latest.log` line 980):**

```text
[19:20:32] [Server Connector #2/WARN]: Could not get Bedrock account. Joining online mode servers will not work!
```

**First and subsequent occurrences:**

- `latest.log` at `19:20:32` (line 980), immediately before the connection to `cousins786.aternos.me, 30260` (`19:20:32`, line 979).
- Repeats in archived logs 3, 4, 5, 6, and 7 at corresponding connection attempts.

**Source files and exact locations:**

- `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/injection/mixin/fixes/minecraft/screen/MixinConnectScreen_1.java`
  - line 104: branch when target version is `BedrockProtocolVersion.bedrockLatest`.
  - line 105: `final var bedrockSession = ViaFabricPlus.global().getSaveManager().getAccountsSave().refreshAndGetBedrockAccount();`
  - line 106: non-null branch; lines 107–111 extract MC chain/device/PlayFab data and `userConnection.put(new AuthChainData(...))` at line 111.
  - lines 112–114: null branch logs `Could not get Bedrock account. Joining online mode servers will not work!` at line 113.
- Configuration metadata: `/home/waqas/.local/share/FreesmLauncher/instances/1.20.4/minecraft/config/viafabricplus/accounts.json` is 2 bytes, valid JSON, with zero top-level keys (no usable stored account). Contents were not printed to avoid exposing any credentials; the file size and key count confirm emptiness.
- ViaBedrock 0.0.6 `AuthChainData` exists in the active jar with public constructor `AuthChainData(String mojangJwt, String identityJwt, ECPublicKey publicKey, ECPrivateKey privateKey, UUID deviceId, String playFabId)` and implements `StorableObject`; verified by `javap`. The warning is therefore about missing account data, not a missing class/API.

**Call chain:**

```text
Minecraft ConnectScreen connection setup (Server Connector #2 thread)
  -> MixinConnectScreen_1 ... (line 104 branch for BedrockProtocolVersion.bedrockLatest)
  -> AccountsSave.refreshAndGetBedrockAccount() returns null
  -> warning at MixinConnectScreen_1.java:113
  -> AuthChainData not put into UserConnection
  -> subsequent Bedrock online-mode authentication cannot use player's account chain
```

**Root cause:** No Bedrock/Microsoft account session is present in ViaFabricPlus's saved account store (`accounts.json` has zero entries), and refreshing/downloading the account returned no session. Online-mode Bedrock servers require a valid authentication chain; without `AuthChainData`, joins to such servers will fail authentication even after protocol parsing is fixed.

**Supporting evidence:**

- `latest.log` lines 979–980 show connecting and the warning.
- `MixinConnectScreen_1.java` lines 104–114 show the null branch and exact warning.
- `accounts.json` is 2 bytes with zero keys (metadata only; no secret exposure).
- Active ViaBedrock jar contains `AuthChainData` constructor and storage usage.
- Warning repeats across archived logs 3–7.

**Confirmed or hypothetical:** **Confirmed** that no account was available in these sessions and that the online-mode branch was skipped. Whether the target server (`cousins786.aternos.me`) enforces online mode is **unknown/unconfirmed** because no server configuration or online auth result was available; no credential details were inspected.

**Independent or secondary:** **Independent** of C1/C3/C4. It is a separate login/authentication prerequisite. It does not explain the `START_GAME` ClassCastException, but it will block online-mode servers once parsing works.

**Severity:** **High for online-mode servers; Medium generally.** Offline-mode servers may still be reachable after protocol fixes, but online-mode JavaBridge use is impossible without an account.

**Recommended fix (proposal only):**

1. In the developer's environment, sign in to ViaFabricPlus's Bedrock account flow through the mod's UI and verify a valid account entry is saved in `accounts.json` (do not paste tokens or account files into logs/reports).
2. Confirm network access to Microsoft/Xbox Live endpoints and that refresh succeeds; investigate refresh errors without printing secrets if it still returns null.
3. If the target server is offline-mode or uses a custom authentication/proxy setup, document that instead of treating the warning as a blocker; coordinate with server/proxy requirements.
4. Never hand-edit account JSON with fabricated tokens as a fix; use the supported OAuth/device flow and secure storage.

**Risks of fix:** Re-authentication errors can be caused by expired tokens, clock skew, network/firewall issues, or Microsoft API changes; exposing tokens in diagnostics is a security risk. Account state changes affect local user configuration, not project files, but should be done deliberately. Online-mode success still depends on server-side whitelist/permissions.

**Test method:**

1. After legitimate sign-in, join an online-mode Bedrock server and confirm the warning no longer appears and no authentication kick occurs.
2. Inspect logs/diagnostics for `AuthChainData` presence without logging secrets; verify successful server login.
3. Join an offline-mode server and note whether the warning appears but connection succeeds.
4. Test reconnect/expired-session refresh behavior through the official flow.

---

### C6 — Netty `codec-http` packaging/version inconsistency, duplicate runtime jars, and historical `NoClassDefFoundError`

**Error name:**

- Historical runtime error (archived log 4): `java.lang.NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec` during `ResourcePackHttpServer` initialization.
- Environment/packaging defect (confirmed): mixed Netty versions and duplicate Via/RakNet runtime jars in `.fabric/processedMods`.

**Exact historical log messages (archived log `2026-12-20-4.log.gz` at `15:17:37` and again at `15:18:32`):**

```text
java.lang.NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec
	at net.raphimc.viabedrock.netty.ResourcePackHttpServer$1.initChannel(ResourcePackHttpServer.java:57)
...
Failed to download http://127.0.0.1:<port>/?token=<redacted>
Client resource pack download/loading failed
```

(The original log contains a localhost URL with a token query parameter; the token is intentionally redacted here. `latest.log` does not contain this `NoClassDefFoundError`.)

**First and subsequent occurrences:**

- Archived log 4, `15:17:37`: `NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec` from `ResourcePackHttpServer$1.initChannel(ResourcePackHttpServer.java:57)`, using processed ViaBedrock jar `net_raphimc_viabedrock-0.0.6-SNAPSHOT-6231ca9df6939b85.jar`; followed by failed resource pack download/login.
- Archived log 4, `15:18:32`: same error on the next attempt, same jar.
- `latest.log` at `19:20:32` used active processed jar `net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar`; no `HttpServerCodec` error appears, but mixed-version codec-http remains present.

**Source/build metadata and exact locations:**

- `ViaBedrock-1.20.70` local Maven POM (`~/.m2/repository/net/raphimc/ViaBedrock/0.0.6-SNAPSHOT/ViaBedrock-0.0.6-SNAPSHOT.pom`) declares `io.netty:netty-codec-http:4.1.109.Final` with wildcard exclusions.
- `ViaFabricPlus-test-viabedrock-1.20.70/build.gradle` lines 81–83 explicitly add `jij("io.netty:netty-codec-http:4.1.97.Final") { transitive = false }`.
- `ViaFabricPlus/build.gradle` excludes `io.netty` from ViaBedrock and has no explicit `netty-codec-http` dependency; original VFP dependency/version files target ViaBedrock `0.0.7-SNAPSHOT`.
- `ViaFabricPlus-test-viabedrock-1.20.70/gradle.properties` sets `viabedrock_version=0.0.6-SNAPSHOT`; original `ViaFabricPlus/gradle.properties` uses `0.0.7-SNAPSHOT`.
- Active runtime evidence from `latest.log` version block (lines 146–175):
  - `viafabricplus 3.1.1`
  - `net_raphimc_viabedrock 0.0.6-SNAPSHOT`
  - `io.netty:netty-codec-http 4.1.109`
  - ViaVersion/ViaBackwards `4.10.3-SNAPSHOT`, ViaLoader `2.22.13`, RakNet `1.0.0.CR3-SNAPSHOT`
  - Netty core/stack jars in logs: `netty-codec-4.1.97.Final.jar`, `netty-common-4.1.97.Final.jar`.
- Processed mods directory (`~/.local/share/FreesmLauncher/instances/1.20.4/minecraft/.fabric/processedMods/`) contains 142 jars, including:
  - three ViaBedrock 0.0.6 jars: `...37aeb137af82446.jar` (archived log 7), `...4a667596b518b847.jar` (active latest), `...6231ca9df6939b85.jar` (historical `NoClassDefFoundError`);
  - one ViaBedrock 0.0.7 jar (`c74fa...`, protocol 671/1.20.80);
  - two RakNet jars (`931c0aa8c691e961.jar` active, `f472...jar` older);
  - `io_netty_netty-codec-http-4.1.109-c45bfc4f6b3dbf40.jar`;
  - multiple ViaVersion/ViaBackwards copies.
- `mods/` contains only `ViaFabricPlus-3.1.1.jar` among Via jars.
- Resource-pack packet handling is present in `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/ResourcePackPackets.java`; `RESOURCE_PACK_DATA_INFO` is registered at lines 101–134 and uses dedicated `BedrockTypes` reads. It is also correctly in `BedrockProtocol.BEFORE_PLAY_STATE_WHITELIST` (line 68). The `0x4C` remapping error in `latest.log` is not a resource-pack handler failure (see C3/C7).

**Call chain for historical failure:**

```text
Bedrock join / resource-pack transfer flow
  -> ResourcePackHttpServer starts resource pack HTTP server
  -> Netty channel pipeline initialization
  -> ResourcePackHttpServer$1.initChannel(ResourcePackHttpServer.java:57)
  -> class lookup: io.netty.handler.codec.http.HttpServerCodec
  -> NoClassDefFoundError (codec-http not available on that runtime classpath/package set)
  -> pack download from http://127.0.0.1:<port> fails
  -> Client resource pack download/loading failed
```

**Root cause:** The dependency graph and runtime packaging are inconsistent. The local ViaBedrock 0.0.6 POM requests `netty-codec-http 4.1.109.Final`; the test build explicitly `jij`s `4.1.97.Final` (to match Netty core `4.1.97.Final`) while VFP excludes `io.netty` from ViaBedrock; the processed runtime nevertheless contains codec-http `4.1.109` alongside core modules `4.1.97`. Moreover, `.fabric/processedMods` contains multiple versions/hashes of ViaBedrock and RakNet and mixed ViaVersion copies, including a jar that previously failed to provide `HttpServerCodec` when `ResourcePackHttpServer` initialized. This indicates stale/duplicated processed mods and non-deterministic or unresolved Netty jij packaging rather than a single clean aligned dependency set. The exact current class-resolution behavior in `latest.log` is not proven because the resource-pack HTTP server error did not occur in that session.

**Supporting evidence:**

- Archived log 4 `NoClassDefFoundError` stack at both `15:17:37` and `15:18:32`, naming jar `...6231...`.
- Runtime version block shows codec-http `4.1.109` while Netty core stack jars are `4.1.97.Final`.
- Test build explicit `jij` of codec-http `4.1.97.Final` versus processed `4.1.109` jar.
- Local ViaBedrock 0.0.6 POM declares codec-http `4.1.109.Final`.
- VFP build excludes `io.netty` from ViaBedrock.
- Multiple jars with identical/similar mod IDs and versions in `.fabric/processedMods` (three ViaBedrock 0.0.6, one 0.0.7, two RakNet, mixed ViaVersion).
- Active runtime stack in `latest.log` uses `4.1.97.Final` Netty core jars.

**Confirmed or hypothetical:**

- **Confirmed:** dependency/packaging inconsistency, mixed versions in runtime, duplicate jar presence, and historical `NoClassDefFoundError` in archived logs.
- **Unconfirmed/hypothetical:** whether `latest.log`'s resource-pack path will fail with the current processed jar set, and whether codec-http `4.1.109` is binary-incompatible with core `4.1.97` for the specific APIs used.

**Independent or secondary:** **Independent** packaging/runtime-environment problem. It is not caused by C1/C3/C4 and could block resource pack download and/or startup on its own.

**Severity:** **High latent risk.** Confirmed historical failure on resource-pack path; current runtime remains misaligned and contaminated with stale jars.

**Recommended fix (proposal only):**

1. Establish one clean, reproducible runtime dependency set: align Netty core and `netty-codec-http` to the same version (prefer matching the explicit test intent `4.1.97.Final` if all ViaBedrock APIs used are available there, or upgrade all Netty modules consistently to a tested version—do not leave codec-http `4.1.109` with core `4.1.97`).
2. Fix Gradle `jij`/exclusion rules in the test build and ViaBedrock packaging so exactly one codec-http jar is included, with no duplicate/stale processed jars. Ensure `ResourcePackHttpServer`'s `HttpServerCodec` is available at runtime.
3. Recreate a clean launcher/instance profile or clear processed mods/build output through a deliberate rebuild/test process when validating; inspect the resulting `.fabric/processedMods` to confirm a single version of each mod/Netty module.
4. Do not manually edit existing processed jars as a fix; use the build system and clean test instance. Preserve `JbDiag` and resource-pack diagnostics.

**Risks of fix:** Changing Netty versions can break ViaBedrock/ViaLoader/RakNet API compatibility; downgrading codec-http to 4.1.97 may remove APIs ViaBedrock 0.0.6 expects, while upgrading core could affect Minecraft/Fabric or other mods. Clean processed mods may reveal other dependency gaps. Resource-pack HTTP server binds localhost and uses tokens; ensure logs still redact tokens, never print them. Rebuild is not performed in this audit.

**Test method:**

1. After a clean build/install in a fresh instance, verify runtime logs list a single consistent Netty version for core and codec-http and one active ViaBedrock/RakNet jar each.
2. Join a server that sends resource packs; confirm `ResourcePackHttpServer` initializes without `NoClassDefFoundError`, the pack downloads, and both accept/decline paths behave as expected.
3. Repeat joins enough times to catch jar-selection non-determinism; inspect `.fabric/processedMods` contents after install.
4. Check `latest.log` has no classloading/linkage errors for `io.netty.handler.codec.http.*` and no duplicate mod version warnings.

---

### C7 — Misleading packet labels in remapping failure logs

**Error name:** Diagnostic packet-name mismatch: errors for packet id `0x0B` are labeled `ADD_PLAYER`, and errors for id `0x4C` are labeled `RESOURCE_PACK_DATA_INFO`, although the actual packets are `START_GAME` and `AVAILABLE_COMMANDS`.

**Exact log messages:**

```text
[19:20:41] [Netty Epoll Client IO #1/WARN]: ERROR IN BedrockProtocol IN REMAP OF ADD_PLAYER (0x0B)
[19:20:41] [Netty Epoll Client IO #1/WARN]: ERROR IN BedrockProtocol IN REMAP OF RESOURCE_PACK_DATA_INFO (0x4C)
[19:20:41] [Netty Epoll Client IO #1/ERROR]: DETAILED ViaBedrock packet remapping failure: Please report this on the Via support Discord or open an issue on the relevant GitHub repository
```

**First and subsequent occurrences:**

- The `ADD_PLAYER (0x0B)` label appears with every C1 occurrence: archived log 4 (`15:17:39`, `15:18:34`), log 5 (`16:23:51`), log 6 (`17:02:20`), log 7 (`17:16:23`), `latest.log` (`19:20:41`).
- The `RESOURCE_PACK_DATA_INFO (0x4C)` label appears with every C3 occurrence in those same archived logs and at `latest.log` line 1426.

**Source/compiled evidence and exact locations:**

- Generated packet ID mapping (`MinecraftPacketIds` in ViaBedrock):
  - `StartGame(11)` = `0x0B`
  - `AddPlayer(12)` = `0x0C`
  - `AvailableCommands(76)` = `0x4C`
  - `ResourcePackDataInfo(82)` = `0x52`
  - `InventoryContent(49)`, `TrimData(302)`
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/api/protocol/StatelessProtocol.java` lines 41–49 logs `"DETAILED ViaBedrock packet remapping failure: " + e.getMessage()` at severe and rethrows the exception.
- `latest.log` lines 1112–1119 show `0x0B` label immediately followed by the `JoinPackets.lambda$register$8` / `START_GAME` `ClassCastException` stack.
- `latest.log` lines 1426–1431 show `0x4C` label immediately followed by the `ChatPackets.lambda$register$1` / `AVAILABLE_COMMANDS` NPE stack.
- `ChatPackets.java` lines 179–191 registers `ClientboundBedrockPackets.AVAILABLE_COMMANDS`; `ResourcePackPackets.java` lines 101–134 registers `RESOURCE_PACK_DATA_INFO` and is not in the exception stack.

**Call chain (diagnostic path):**

```text
Packet transform handler throws C1/C3 exception
  -> outer remapping failure logger emits packet label from mismatched/incorrect name table
       id 0x0B -> labeled ADD_PLAYER (actual START_GAME)
       id 0x4C -> labeled RESOURCE_PACK_DATA_INFO (actual AVAILABLE_COMMANDS)
  -> StatelessProtocol.transform (StatelessProtocol.java:41-49)
       logs DETAILED ViaBedrock packet remapping failure and rethrows
  -> Via decoder propagates error
```

**Root cause:** The packet-name shown in the `ERROR IN ... IN REMAP OF ...` line is inconsistent with the actual packet registry/name mapping for the reported numeric ID. The exact implementation site producing that short label was not identified in this read-only audit; the mismatch itself is conclusively proven by the packet ID constants, handler registration, and stack handler names. The `DETAILED ViaBedrock packet remapping failure` line at `StatelessProtocol.java:41–49` is accurate in rethrowing the underlying exception but omits the packet id/name in its own text.

**Supporting evidence:**

- Generated `MinecraftPacketIds` values: `START_GAME=11` (`0x0B`), `AVAILABLE_COMMANDS=76` (`0x4C`), `ADD_PLAYER=12`, `RESOURCE_PACK_DATA_INFO=82` (`0x52`).
- Stack frame proves actual handler: `JoinPackets.lambda$register$8` for `0x0B`; `ChatPackets.lambda$register$1` for `0x4C`.
- No resource-pack handler stack exists for the `0x4C` error, despite the label; actual handler is commands.
- `DETAILED...` log line matches `StatelessProtocol.java:41–49`.

**Confirmed or hypothetical:** **Confirmed** as a diagnostic/log-label defect. Exact code location of the short `ERROR IN ...` formatter is unconfirmed.

**Independent or secondary:** **Diagnostic defect accompanying C1/C3**, not a gameplay failure. It is independent as a logging bug and can mislead investigation of both primary and secondary failures.

**Severity:** **Low** (diagnostic/maintenance severity); it does not itself block play but materially slows debugging and can cause misdiagnosis (e.g., blaming resource packs or player-list handling).

**Recommended fix (proposal only):**

1. Correct the short remap-failure logger to resolve packet names from the actual generated packet registry/enum for the current direction and version (or print numeric ID verified by generated mapping). For the observed cases, `0x0B` must show `START_GAME` and `0x4C` must show `AVAILABLE_COMMANDS`.
2. Include direction, protocol state, packet id (hex/decimal), and actual handler context in the detailed failure line while preserving stack traces and `JbDiag` output.
3. Audit any other error labels emitted through the same path for similar off-by-one/name-table mistakes.

**Risks of fix:** No gameplay risk; avoid relying on stale hardcoded packet name arrays. Log format changes may affect scripts that parse old strings, so document the format change. Do not suppress detailed errors to reduce noise.

**Test method:**

1. Unit-test the label formatter against generated packet IDs for known IDs (`11`, `76`, `12`, `82`).
2. Trigger controlled failures in `START_GAME` and `AVAILABLE_COMMANDS` test cases and verify logs show `START_GAME (0x0B)` and `AVAILABLE_COMMANDS (0x4C)` with correct state/handler.
3. Confirm resource-pack handlers are clearly distinguishable and logs still contain full stack traces.

---

### C8 — Post-disconnect "outside PLAY state" cancellations (`TRIM_DATA`, `INVENTORY_CONTENT`, etc.)

**Error name:** Cancellation warnings: `Received packet <NAME> outside PLAY state. Ignoring it.` from `BedrockProtocol.transform`.

**Exact log messages (`latest.log`):**

```text
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet PLAYER_LIST outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet SET_TIME outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet LEVEL_EVENT_GENERIC outside PLAY state. Ignoring it.
...
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet TRIM_DATA outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet INVENTORY_CONTENT outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet INVENTORY_CONTENT outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet INVENTORY_CONTENT outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet INVENTORY_CONTENT outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet PLAYER_HOTBAR outside PLAY state. Ignoring it.
[19:20:41] [Netty Epoll Client IO #1/WARN]: Received packet CRAFTING_DATA outside PLAY state. Ignoring it.
```

**First and subsequent occurrences:**

- `latest.log`: first at `19:20:41` lines 1109–1111 (`PLAYER_LIST`, `SET_TIME`, `LEVEL_EVENT_GENERIC`), then lines 1418–1424 and many more after the C1 failure/teardown; total is 28+ play-state packets cancelled in that session. The four `INVENTORY_CONTENT` warnings are at lines 1419–1422 and are all `outside PLAY state. Ignoring it.` cancellations.
- Archived logs 4, 5, 6, and 7 show the same warning pattern after the same C1 failure, including `TRIM_DATA`/`INVENTORY_CONTENT`.

**Source files and exact locations:**

- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/BedrockProtocol.java`:
  - lines 66–75: `BEFORE_PLAY_STATE_WHITELIST` includes `RESOURCE_PACKS_INFO`, `RESOURCE_PACK_DATA_INFO`, `RESOURCE_PACK_CHUNK_DATA`, `RESOURCE_PACK_STACK`, biome definitions, dimension data, `AVAILABLE_COMMANDS` (and login whitelist added in static block).
  - lines 188–190: if `serverState != State.PLAY` and packet not in whitelist, logs warning and throws `CancelException.generate()`.
- `TRIM_DATA` is not in `BEFORE_PLAY_STATE_WHITELIST` and has no registered transition found (confirmed by grep/registration audit).
- `INVENTORY_CONTENT` is registered in `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/InventoryPackets.java` around line 120, but not in the before-PLAY whitelist, so it is cancelled before PLAY.

**Call chain:**

```text
C1 START_GAME failure aborts transition; serverState never reaches PLAY
  -> connection teardown / remaining incoming Bedrock packets delayed/queued
  -> BedrockProtocol.transform(BedrockProtocol.java:199)
  -> state != PLAY and packet not whitelisted
  -> log warning (line 189) + throw CancelException (line 190)
```

**Root cause:** Because `START_GAME` failed in C1, the protocol state never advanced to PLAY, while the server continued sending/queuing normal play-state packets before the socket fully closed. ViaBedrock's safety guard intentionally ignores such packets. These messages are a downstream symptom of failed START_GAME/teardown, not the cause of the crash. `TRIM_DATA` also lacks a before-PLAY whitelist entry/registration, but it is normally only relevant in PLAY; there is no confirmed evidence that it must be accepted before PLAY.

**Supporting evidence:**

- Warning text directly matches `BedrockProtocol.java:188–190`.
- `latest.log` contextual sequence: warnings start around `START_GAME` failure and continue after `GameSessionStorage REMOVED`; four `INVENTORY_CONTENT` and `TRIM_DATA` lines at 1418–1424.
- `BEFORE_PLAY_STATE_WHITELIST` lines 66–75 omits `TRIM_DATA` and `INVENTORY_CONTENT`.
- Archived logs 4–7 show the same pattern, including the same post-failure `TRIM_DATA`/`INVENTORY_CONTENT` warnings.

**Confirmed or hypothetical:** **Confirmed** as expected cancellation guard behavior under failed PLAY transition. One latent nuance is **hypothetical/untested:** whether a healthy server would ever send `TRIM_DATA` before PLAY; no evidence of that requirement exists.

**Independent or secondary:** **Secondary/downstream of C1** in these logs. The warnings will mostly disappear once `START_GAME` succeeds; they are not a fix target for connection failure.

**Severity:** **Informational to Low.** No gameplay impact in the observed failure chain; log noise and potential confusion only.

**Recommended fix (proposal only):**

1. Treat C1 as the real fix; do not whitelist play-state packets just to silence these warnings.
2. Optionally reduce repeated warning spam when the connection is closing/channel is closed, while retaining a rate-limited diagnostic (`JbDiag`/debug) for unexpected state mismatches.
3. If future testing proves a legitimate before-PLAY `TRIM_DATA` requirement, add the proper registration/whitelist entry only with protocol evidence; otherwise leave strict state checking in place.

**Risks of fix:** Blanket suppression could hide real state-machine bugs or packet-registration gaps; whitelisting packets without handling them could produce other errors. Changes to warning logging should preserve diagnostic visibility.

**Test method:**

1. After C1 fix, join normally and verify STATE advances to PLAY before inventory/time/trim packets arrive and no "outside PLAY" warnings occur during a healthy join.
2. During a forced disconnect, ensure the client closes cleanly with bounded/appropriate log noise and no secondary handler exceptions.
3. If any server sends `TRIM_DATA` before START_GAME in testing, capture full packet sequence and validate whether whitelist/registration is required.

---

### C9 — `JbDiag` diagnostic logging and lifecycle traces (not an error; preserve)

**Error name:** None. Diagnostics-only instrumentation in the modified ViaBedrock 1.20.70 source.

**Exact log examples:**

```text
[19:20:32] [Netty Epoll Client IO #1/INFO]: [JB-DIAG] init ENTER user=UserConnectionImpl@19a75786 ... hasGameSession=false channelOpen=true stored=[] | net.raphimc.viabedrock.protocol.BedrockProtocol loader=... src=file:/.../net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar
[19:20:32] [Netty Epoll Client IO #1/INFO]: [JB-DIAG] GameSessionStorage CREATED GameSessionStorage@77bf4671 ...
[19:20:41] [Netty Epoll Client IO #1/INFO]: [JB-DIAG] GameSessionStorage REMOVED GameSessionStorage@77bf4671 ...
[19:20:41] [Netty Epoll Client IO #1/INFO]: [JB-DIAG] AVAILABLE_COMMANDS(CONFIG) user=UserConnectionImpl@19a75786 ... hasGameSession=false channelOpen=false stored=[]
[19:20:31] [Netty Client IO #4/INFO]: [JB-DIAG] handshake handled by BedrockBase user=UserConnectionImpl@2f0c5966 ... serverVer=Bedrock 1.20.70 (662) ...
```

**First and subsequent occurrences:**

- `latest.log` lines 434–1067 contain numerous dummy/probe `BedrockProtocol.init` and `GameSessionStorage` diagnostic entries (expected from probes/attempts); real connection created `GameSessionStorage@77bf4671` at `19:20:32` (line 1023), removed at `19:20:41` (line 1235), and logged `AVAILABLE_COMMANDS` at line 1425.
- Archived logs 4–7 contain corresponding diagnostic traces around their failures.

**Source files and exact locations:**

- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/api/JbDiag.java`: helper emitting INFO logs prefixed `[JB-DIAG]`, with `snapshot`, `where`, `id` helpers.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/BedrockProtocol.java` lines 136–158: init ENTER/EXIT/FAILED logs and stack context.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/storage/GameSessionStorage.java` lines 55–63 and 65–71: CREATED in constructor, REMOVED in `onRemove`.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/ChatPackets.java` line 181: `AVAILABLE_COMMANDS(CONFIG)` snapshot.
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/api/protocol/BedrockBaseProtocol.java` line 43: handshake diagnostic.
- `GameSessionStorage.onRemove` only logs; it does not itself cause the disconnect (the removal stack shows ViaVersion `ConnectionManagerImpl.onDisconnect` → `clearStoredObjects`).

**Root cause / purpose:** Intentional instrumentation added to diagnose JavaBridge runtime lifecycle and packet state. No error condition is created by these logs; they exposed that the command NPE occurred after `GameSessionStorage` had been removed and `channelOpen=false`.

**Supporting evidence:** Exact source locations and output lines above; diagnostic snapshot at line 1425 directly aligns `hasGameSession=false`/`stored=[]` with C3.

**Confirmed or hypothetical:** **Confirmed** feature/log behavior.

**Independent or secondary:** Not an error; it is a diagnostic cross-cutting feature. It is *not* the cause of any failure.

**Severity:** **Informational** (must be preserved during fixes; can be noisy). Do not classify as a bug.

**Recommended fix (proposal only):** Preserve `JbDiag` logs and stack-context traces through all fixes. If production log volume becomes a problem, add a configurable verbosity/level gate (e.g., keep lifecycle + failures; reduce repetitive per-packet dumps), but retain enough to diagnose startup and teardown. Ensure no tokens/secrets are ever placed in diagnostics.

**Risks of modification:** Removing or suppressing it would destroy the evidence chain distinguishing primary failure from downstream removal/NPE. Per-packet logging may impact performance/log size and could handle sensitive data; gate/redact carefully.

**Test method:** After fixes, verify logs still include `GameSessionStorage` CREATED/REMOVED, `BedrockProtocol.init` enter/exit, real served jar path/version, and `AVAILABLE_COMMANDS` snapshots; ensure no credentials appear. Confirm diagnostic overhead is acceptable in normal play.

---

## Part 4 — Suspected Problems

The following are not proven current root causes. They are separated from Part 3 because either the code path was not triggered in `latest.log`, or the evidence is incomplete without live testing/packet captures. Each still records the required audit fields.

---

### U1 — Current resource-pack HTTP server failure under mixed Netty packaging (live occurrence unconfirmed)

**Error name:** Suspected `NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec` / resource pack transfer failure when `ResourcePackHttpServer` starts.

**Exact log message (historical; not present in `latest.log`):**

```text
java.lang.NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec
	at net.raphimc.viabedrock.netty.ResourcePackHttpServer$1.initChannel(ResourcePackHttpServer.java:57)
Failed to download http://127.0.0.1:<port>/?token=<redacted>
Client resource pack download/loading failed
```

**First and subsequent occurrences:** Archived log 4 at `15:17:37` and `15:18:32` only in inspected logs; `latest.log` has no occurrence and no matching stack.

**Source file/line:**

- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/netty/ResourcePackHttpServer.java` (referenced frame `ResourcePackHttpServer$1.initChannel(ResourcePackHttpServer.java:57)` in archived log).
- `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/ResourcePackPackets.java` lines 101–134.
- `ViaFabricPlus-test-viabedrock-1.20.70/build.gradle` lines 81–83 (codec-http jij pin); runtime processed jar `io_netty_netty-codec-http-4.1.109-...jar` versus core `4.1.97.Final`.

**Hypothetical call chain:**

```text
Bedrock server sends resource pack info/request
  -> ViaBedrock ResourcePackHttpServer starts
  -> Netty pipeline init calls HttpServerCodec
  -> class unavailable or version-mismatched in current classloader/package set
  -> NoClassDefFoundError / LinkageError / resource pack download failure
```

**Root cause (suspected):** The mixed Netty runtime and duplicate/stale processed jars described in C6 may still prevent `ResourcePackHttpServer` from loading or may cause runtime linkage errors when the resource-pack path is exercised. `latest.log` never reached/triggered that path, so current failure is not proven; the historical error proves this class of failure occurred in the same environment.

**Evidence:** Historical stack in log 4 with processed jar `6231...`; confirmed current mixed versions; explicit test jij declaration; absence of current-session resource-pack flow/error.

**Confirmed or hypothetical:** **Hypothetical for current runtime**; historical occurrence is confirmed. The packaging inconsistency itself is confirmed under C6.

**Independent or secondary:** **Independent** of C1 protocol parsing. Only triggered on resource-pack HTTP server startup.

**Severity:** **High if triggered.** Blocks resource-pack download/reload/login depending on server requirements.

**Recommended fix (proposal only):** Resolve C6 cleanly: align single Netty version including codec-http, ensure `jij` includes it, remove duplicate stale processed jars, and test both resource-pack accept and decline paths. Do not remove resource-pack support as a workaround without developer decision.

**Risks:** Netty version alignment may affect ViaLoader/RakNet APIs; resource-pack HTTP server uses localhost/token; ensure no token leakage; servers that require packs may fail if user declines or server unreachable.

**Test method:** Clean instance/build; join server sending resource packs; verify `ResourcePackHttpServer` initializes, pack downloads over loopback, accept path applies pack and reaches play, decline path reports properly; inspect logs for `io.netty.handler.codec.http` errors and check processed jars for one codec-http version.

---

### U2 — Other ViaFabricPlus↔ViaBedrock integration drift beyond `MixinJoinPackets`

**Error name:** Potential mixin/API/lifecycle failures in other ViaFabricPlus ViaBedrock integrations under ViaBedrock 0.0.6 runtime.

**Exact log message:** None yet isolated; currently masked by C1 blocking at `START_GAME`. Historical/C1 logs include generic remapping failures only.

**First and subsequent occurrences:** Not observed in inspected logs beyond C1/C3/C4/C5/C6. All inspected reference points are potential future failures.

**Source files/locations (audited references):**

- `ViaFabricPlus/.../injection/mixin/viabedrock/MixinBedrockProtocol.java` (injects `JoinGameDataTracker` at `BedrockProtocol.init` RETURN).
- `ViaFabricPlus/.../protocoltranslator/netty/ViaFabricPlusNettyPipelineProvider.java` (extends/uses `NettyPipelineProvider`, `ProtocolCompression`, `AesEncryptionCodec`, `CompressionCodec`).
- `ViaFabricPlus/.../protocoltranslator/netty/ViaFabricPlusViaDecoder.java`, `ViaFabricPlusVLLoader.java`.
- `ViaFabricPlus` references found in `ClientsideFixes`, `ProtocolTranslator`, `MixinChunkTracker` (shadows `ChunkTracker` fields `subChunkRequests`, `pendingSubChunks`, `chunks`), `MixinDebugHud` (uses `GameSessionStorage.getMovementMode()`, `ServerAuthMovementMode`, `ChunkTracker`, `JoinGameDataTracker`), `MixinClientConnection`, `MixinMultiplayerServerListPinger_1`, `MixinLivingEntity`, `MixinAllowedAddressResolver`, `MixinClientCommandSource`, `MixinGameRenderer`, `MixinTextRenderer`, `MixinClientPlayNetworkHandler`, `MixinConnectScreen_1`.
- `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/injection/ViaFabricPlusMixinPlugin.java` has no ViaBedrock version gating.
- `ViaBedrock-1.20.70` runtime source/compiled 0.0.6; cached 0.0.7 differs in protocol/readings; separate `ViaBedrock/` directory is `0.0.33-SNAPSHOT` and incomplete/different, not runtime.

**Hypothetical call chain:**

```text
START_GAME passes (after C1 fix)
  -> BedrockProtocol.init / tracker insertion / chunk handling / debug HUD / pipeline codec paths execute
  -> VFP mixins compiled against different ViaBedrock APIs or field layouts
  -> potential NoSuchMethodError / NoSuchFieldError / mixin injection failure / wrong state
```

**Root cause (suspected):** The working-tree ViaFabricPlus references were developed against a different ViaBedrock version (original build uses `0.0.7-SNAPSHOT`, protocol 671) than the active runtime (`0.0.6-SNAPSHOT`, protocol 662). `MixinJoinPackets` already proves drift in read sequences. Other mixins/APIs may have compatible bytecode signatures (many references exist in 0.0.6) but runtime behavior/field assumptions could differ; only a complete version-matched audit and live play test can establish compatibility.

**Evidence:** Confirmed version drift; confirmed no version gating; confirmed mixin list includes ViaBedrock mixins; `javap` shows core classes like `AuthChainData`, `GameSessionStorage`, `JoinGameDataTracker`, `NettyPipelineProvider` present in 0.0.6, reducing immediate obvious missing-class risk, but not proving behavioral compatibility. No additional failure in logs because C1 stops startup.

**Confirmed or hypothetical:** **Hypothetical** for additional failures; version-drift premise confirmed.

**Independent or secondary:** Potential consequences of the same dependency mismatch root cause as C1, but separate integration points; should be evaluated after C1 fix.

**Severity:** **Medium to High latent** depending on which path fails; unknown until tested.

**Recommended fix (proposal only):** After pinning an exact ViaBedrock version (prefer 0.0.6/protocol 662 for this target), audit every VFP reference against that version’s classes/source, add version gating in the mixin plugin, mark required mixins with `require`, and run integration tests through login, configuration, play, chunk/render/debug paths. Avoid mixing 0.0.6/0.0.7 jars.

**Risks:** Some VFP features may have no 0.0.6-compatible equivalent; changing ViaBedrock version changes protocol support; hidden mixin target failures can appear only in specific screens/entities/chunks. Do not disable diagnostics.

**Test method:** Compile against exact runtime artifact, inspect runtime mixin apply logs for failed injections, then live-test: connect, receive chunks, open debug HUD, move between dimensions, use commands, disconnect/reconnect, use client UI/server list, and check for `NoSuch*`/`ClassNotFound`/mixin errors.

---

### U3 — Online-mode Bedrock authentication success remains untested

**Error name:** Potential online-mode authentication rejection even after account warning is resolved.

**Exact log message:** Current known warning `Could not get Bedrock account. Joining online mode servers will not work!`; no server-side rejection observed because protocol parsing failed earlier and account was absent.

**First and subsequent occurrences:** Warning at `latest.log` `19:20:32` line 980 and archived logs 3–7. No online-mode auth attempt/rsponse captured.

**Source files/locations:** `MixinConnectScreen_1.java` lines 104–114; `AuthChainData` in active ViaBedrock 0.0.6 jar; `accounts.json` metadata 2 bytes/zero keys.

**Hypothetical call chain:**

```text
After C1/C5 fixes:
  -> MixinConnectScreen_1 obtains Bedrock session
  -> AuthChainData put into UserConnection
  -> Bedrock login/auth chain sent
  -> online-mode server validates chain
  -> possible rejection due to token expiry, network, server whitelist, protocol/auth mismatch
```

**Root cause (suspected):** The target server `cousins786.aternos.me` may enforce online mode; once account is configured, authentication might still fail due to expired/invalid session, Microsoft/Xbox network issues, or ViaBedrock auth compatibility. No evidence yet.

**Evidence:** Confirmed empty account store and warning; confirmed `AuthChainData` class present; target server online-mode setting unknown; no live auth trace.

**Confirmed or hypothetical:** **Hypothetical / untested.** The missing-account fact is confirmed; online auth behavior is unknown.

**Independent or secondary:** Depends on C5 (account) and is independent of protocol parsing once reachable.

**Severity:** **High for online-mode servers**, **Low** for offline-mode servers.

**Recommended fix (proposal only):** Follow the supported account sign-in flow, verify Microsoft/Xbox network access, and test against both an online-mode and an offline-mode Bedrock server. If auth still fails, collect non-secret diagnostic logs and confirm ViaBedrock 0.0.6 auth protocol compatibility. Never expose JWTs/XSTS tokens.

**Risks:** Account tokens are sensitive; device-code/login flows may require browser/network; server-side settings cannot be fixed by client changes; using third-party proxies may have separate auth requirements.

**Test method:** Sign in legitimately; confirm `refreshAndGetBedrockAccount()` non-null; join online-mode Bedrock server and observe successful authentication/play beyond START_GAME; inspect logs minus secrets; test expired session refresh and offline-mode fallback.

---

### U4 — Runtime JVM version discrepancy (Java 17 path inspected vs Java 21 target)

**Error name:** Environment discrepancy; not a runtime exception observed.

**Exact log message/evidence:** No version line in `latest.log`; stack traces include `java.lang.Thread.run(Thread.java:840)` (consistent with the inspected Java 17 runtime). Running `~/.local/share/FreesmLauncher/java/java-runtime-gamma/bin/java -version` reports:

```text
openjdk version "17.0.21.1" 2026-11-17 LTS
OpenJDK Runtime Environment Microsoft-16142585 (build 17.0.21.1+2-LTS)
OpenJDK 64-Bit Server VM Microsoft-16142585 (build 17.0.21.1+2-LTS, mixed mode, sharing)
```

**First and subsequent occurrences:** Present environment fact on audit date; no per-session timestamp. Launcher has `java-runtime-gamma` and `java-runtime-epsilon` directories; actual process JVM not inspected.

**Source file/line:** N/A (environment/runtime path, not project source).

**Call chain:** N/A.

**Root cause (suspected):** The FreesmLauncher instance may be launching with `java-runtime-gamma` (Java 17) instead of Java 21 as stated in target context. Minecraft 1.20.4 requires Java 17+, so this may be a test-environment mismatch rather than a functional error, but it can invalidate assumptions about Java 21 compatibility.

**Evidence:** Direct `java -version` from launcher gamma runtime; log stack `Thread.java:840`; directory listing shows two launcher runtimes; no live process command captured.

**Confirmed or hypothetical:** **Confirmed** that the inspected launcher runtime path is Java 17. **Hypothetical/unconfirmed** that the recorded session actually used it.

**Independent or secondary:** **Independent** environment/configuration issue; not caused by JavaBridge code.

**Severity:** **Low to Medium** (test-validity/risk of masking Java-version-specific issues), not a confirmed gameplay blocker.

**Recommended fix (proposal only):** Configure the launcher/test instance to use Java 21 as required by target environment, then capture `java -version` and runtime path in logs; re-run all protocol tests under Java 21. If Java 17 is intentionally used, update the environment specification and test both.

**Risks:** Changing JVM may affect mod compatibility, memory flags, native libraries; ensure ViaFabricPlus/Minecraft 1.20.4 support Java 21 config. Don't assume earlier logs represent Java 21 behavior.

**Test method:** Launch test instance with Java 21, verify in log/process (e.g., add temporary non-secret launch diagnostic or check launcher setting), run the full Part 9 suite, and compare behavior; document exact JVM vendor/version with results.

---

### U5 — Bedrock 1.20.73 vs ViaBedrock 0.0.6’s declared 1.20.70 mapping

**Error name:** Potential version-specific packet/field differences between Bedrock 1.20.70 and 1.20.73 within shared protocol 662.

**Exact log message:** `latest.log` version lines show `serverVer=Bedrock 1.20.70 (662)` (for the client protocol target) during connection; no explicit 1.20.73 mismatch error. The target server is reported by the developer as Bedrock 1.20.73.

**First and subsequent occurrences:** N/A; version block present in `latest.log` `19:20:32` handshake snapshot, not an error.

**Source file/line:** Active `ViaBedrock 0.0.6` `ProtocolConstants`: `BEDROCK_VERSION_NAME = "1.20.70"`, `BEDROCK_PROTOCOL_VERSION = 662`. Cached 0.0.7: `BEDROCK_VERSION_NAME = "1.20.80"`, `BEDROCK_PROTOCOL_VERSION = 671`.

**Hypothetical call chain:**

```text
Client negotiates protocol 662 with 1.20.73 server
  -> server sends packet layouts as implemented for 1.20.73
  -> if 1.20.73 changed any field/packet within protocol 662 not reflected in 0.0.6
  -> parsing mismatch/wrong values or exception beyond START_GAME
```

**Root cause (suspected):** Protocol number 662 covers Bedrock 1.20.70–1.20.73, and ViaBedrock 0.0.6 targets 1.20.70; if 1.20.73 introduced packet-shape changes without a protocol bump (or server-specific extensions), further mismatches could appear after C1 is fixed. This is not proven; many minor versions within the same protocol are wire-compatible.

**Evidence:** Protocol version 662 shared by 1.20.70–1.20.73; active jar says 1.20.70; target says 1.20.73; no post-START_GAME traffic captured yet.

**Confirmed or hypothetical:** **Hypothetical**; no evidence of a 1.20.73-specific parse error yet because C1 aborts first.

**Independent or secondary:** Independent server/version compatibility risk, assessed after C1 is fixed.

**Severity:** **Medium latent**; could block play on 1.20.73 servers if wire differences exist.

**Recommended fix (proposal only):** Test against a real 1.20.73 server after C1 is fixed and capture packet/parse outcomes via diagnostics. If specific differences appear, use a ViaBedrock build/source mapping validated for 1.20.73 with protocol 662 (not a 671 build). Avoid assuming 0.0.6 supports every 1.20.7x server nuance without testing.

**Risks:** Using newer 0.0.7/protocol 671 changes protocol compatibility; backporting 1.20.73 mappings into 0.0.6 requires source maintenance and testing; server plugins/custom content may differ regardless.

**Test method:** Join multiple 1.20.73 (and 1.20.70 if possible) servers; verify START_GAME and subsequent chunk/inventory/entity packets parse; inspect logs for `ClassCastException`, unknown packets, or malformed data; compare KnownPacket/player state with server.

---

## Part 5 — Harmless Warnings

The warnings below either are expected consequences of another failure, intentional diagnostic output, or baseline noise. None should be mistaken for the primary cause of the JavaBridge disconnect. This section distinguishes them clearly while preserving all diagnostics.

### 5.1 `Received packet <NAME> outside PLAY state. Ignoring it.`

- **Examples in `latest.log`:** `PLAYER_LIST`, `SET_TIME`, `LEVEL_EVENT_GENERIC` at lines 1109–1111; `TRIM_DATA` and four `INVENTORY_CONTENT` at lines 1418–1422; `PLAYER_HOTBAR`, `CRAFTING_DATA` at lines 1423–1424; 28+ occurrences total after the `START_GAME` failure. Same pattern in archived logs 4–7.
- **Source:** `BedrockProtocol.java` lines 188–190, using `BEFORE_PLAY_STATE_WHITELIST` lines 66–75.
- **Why harmless in this context:** The client never entered PLAY because C1 aborted `START_GAME`. Remaining queued incoming play-state packets are intentionally cancelled by the state guard rather than executed out of state. They are symptoms of connection failure/teardown, not independent crashes.
- **Caveat:** `TRIM_DATA` is absent from the whitelist and has no registered transition; if a real server legitimately sends it before PLAY in another scenario, that would need separate protocol investigation. No such evidence exists now.
- **Action:** Do not “fix” by whitelisting all play packets. Fix C1; optionally rate-limit spam on closing channels while retaining diagnostics.

### 5.2 `[JB-DIAG] ...` informational lifecycle lines

- **Examples:** `GameSessionStorage CREATED ...`, `GameSessionStorage REMOVED ...`, `init ENTER/EXIT ...`, `AVAILABLE_COMMANDS(CONFIG) ...`, handshake snapshot lines.
- **Source:** `JbDiag.java` and its call sites in `BedrockProtocol.java`, `GameSessionStorage.java`, `ChatPackets.java`, `BedrockBaseProtocol.java`.
- **Why harmless:** These are deliberate INFO diagnostics, not errors. `GameSessionStorage.onRemove` only logs removal caused by ViaVersion disconnect cleanup. The `init FAILED` variant would be an error signal, but no such line caused the primary crash here; the real `START_GAME` failure occurs later in `transform`.
- **Action:** Preserve them; gate verbosity only if needed, never remove the lifecycle/failure evidence.

### 5.3 `GameSessionStorage REMOVED ...` line

- **Exact line:** `[19:20:41] ... [JB-DIAG] GameSessionStorage REMOVED GameSessionStorage@77bf4671` with `removed-by` stack through `ConnectionManagerImpl.onDisconnect` → `UserConnectionImpl.clearStoredObjects` → `GameSessionStorage.onRemove`.
- **Why harmless as a cause:** It is a diagnostic consequence of connection teardown after C1. It is only relevant as evidence that C3’s `AVAILABLE_COMMANDS` handler later ran with a null session; it is not what initiated teardown.

### 5.4 `Could not get Bedrock account. Joining online mode servers will not work!`

- **Exact line:** `[19:20:32] [Server Connector #2/WARN]: Could not get Bedrock account. Joining online mode servers will not work!` (`latest.log` line 980), repeated in archived logs 3–7.
- **Why conditionally harmless:** On an offline-mode server or a connection where authentication is not required, the warning does not prevent reaching play once protocol errors are fixed. It is **not harmless for online-mode Bedrock servers** and is recorded as confirmed issue C5.
- **Action:** For offline-mode testing it may be acknowledged as expected; for online-mode JavaBridge use, configure an account via the supported flow. Do not ignore if the target enforces online mode.

### 5.5 Unrelated archived third-party startup mixin failure (`viavanillaplus`)

- **Log:** Archived `2026-12-20-1.log.gz` at `12:01:37` shows `Mixin apply for mod viavanillaplus failed viavanillaplus.mixins.json:carpet.Protocol1_20_2To1_20Mixin ... InvalidInjectionException ... could not find any targets matching 'sanitizeCustomPayload'`.
- **Classification:** **Not a JavaBridge warning/error.** It belongs to a third-party mod (`viavanillaplus`) and an unrelated mixin target/protocol version interaction during startup.
- **Why listed here:** To prevent misattribution. It should not be included in the JavaBridge causal chain or used as evidence of ViaBedrock failure. It may still matter to that mod's functionality, so it is documented as unrelated rather than declared safe for the overall modpack.
- **Action:** Track separately with that mod's compatibility owner; do not fix as part of ViaBedrock mixin ordinals.

### 5.6 Tokens/URLs in resource-pack logs must remain redacted

- Archived log 4 contains a localhost resource-pack URL with a `token=` query. This audit intentionally redacts it. Any warning/log review must not reproduce that token. The URL itself is a local loopback transfer detail, not evidence of the root failure.

---

## Part 6 — Dependency Compatibility Audit

### 6.1 Declared and observed versions

| Component | Declared / expected | Observed runtime/source | Compatibility assessment |
|---|---|---|---|
| Minecraft Java | 1.20.4 (target; Java protocol 765) | Logs show `clientVer=1.20.3-1.20.4 (765)`, Fabric 1.20.4 instance | Consistent with target. |
| Java runtime | Java 21 (developer target) | Inspected launcher `java-runtime-gamma` is OpenJDK `17.0.21.1`; logs have `Thread.java:840` stack line; live process not checked | **Discrepancy/unconfirmed** (U4). Must verify actual JVM before claiming Java 21 testing. |
| Bedrock target | Bedrock 1.20.73 (developer target), protocol 662 | Logs negotiate `serverVer=Bedrock 1.20.70 (662)` from active ViaBedrock constants | Protocol number matches 662; minor version label differs (1.20.70 vs 1.20.73) — likely compatible range, but 1.20.73 packet nuances untested (U5). |
| Fabric loader/API | Fabric 1.20.4 | Logs show Fabric/Knot loader and Minecraft 1.20.4 | Consistent. |
| ViaFabricPlus source/runtime | Revision target `1c903e26...` (per developer); original project targets ViaBedrock `0.0.7-SNAPSHOT` | Runtime mod `ViaFabricPlus-3.1.1.jar`; working tree `ViaFabricPlus/`; test module `ViaFabricPlus-test-viabedrock-1.20.70/` | VFP source apparently expects 0.0.7 APIs/ordinals, runtime uses 0.0.6 → **incompatible core pair**. |
| ViaBedrock source (runtime) | Must match runtime jar | `ViaBedrock-1.20.70/`: `0.0.6-SNAPSHOT`, `BEDROCK_VERSION_NAME=1.20.70`, `BEDROCK_PROTOCOL_VERSION=662`; local `~/.m2/.../0.0.6-SNAPSHOT/ViaBedrock-0.0.6-SNAPSHOT.pom` | Source matches active jar family (0.0.6) and protocol 662 target, but not VFP mixin ordinal assumptions. |
| ViaBedrock cached newer | Original VFP uses `0.0.7-SNAPSHOT` | Cached Gradle 0.0.7 jar: `BEDROCK_VERSION_NAME=1.20.80`, `BEDROCK_PROTOCOL_VERSION=671`; processed 0.0.7 jar also present (`c74fa...`) | **Protocol 671 target is 1.20.80, not 1.20.73/662**. Mixing 0.0.7 mixin ordinal expectations with 0.0.6 runtime is the C1 cause. |
| Separate `ViaBedrock/` checkout | Not runtime source | `maven_version=0.0.33-SNAPSHOT`; different structure, no expected `src/main/.../JoinPackets.java` path; incomplete/different branch | Not runtime source; must not be used to justify fix/version assumptions. |
| Test build ViaBedrock pin | `ViaFabricPlus-test-viabedrock-1.20.70/gradle.properties`: `viabedrock_version=0.0.6-SNAPSHOT` | Matches runtime 0.0.6 family, but working-tree VFP mixins are authored for 0.0.7 sequence | Build configuration and mixin source are out of sync. |
| ViaVersion / ViaBackwards | Runtime log: `4.10.3-SNAPSHOT` | Processed mods include multiple ViaVersion/ViaBackwards copies; stack jars `com_viaversion_viaversion-common0.3-SNAPSHOT-f9fdfda792f13cc.jar` | Potential duplicate-version risk; active stack works enough to reach handlers, but clean single-copy validation needed. |
| ViaLoader | Runtime log: `2.22.13` | Stack jar `net_raphimc_vialoader-2.2.13-fede7ac1c1d1dc0.jar` | Present and executing decoder pipeline; no loader-specific failure seen. |
| RakNet (`netty-transport-raknet` Cloudburst) | Runtime log: `1.0.0.CR3-SNAPSHOT` | Two processed jars with same version label: active `...931c0aa8c691e961.jar` and older `...f472...jar` differing in 32 class files | **Duplicate/version ambiguity**; active jar contains C4 signed-MTU path; archived log 3 used other jar and same failure. |
| Netty core | Test intent appears `4.1.97.Final` | Runtime stack jars `netty-codec-4.1.97.Final.jar`, `netty-common-4.1.97.Final.jar` | Core is 4.1.97. |
| Netty `codec-http` | Local 0.0.6 POM declares `4.1.109.Final`; test build explicitly `jij("io.netty:netty-codec-http:4.1.97.Final") { transitive = false }`; VFP excludes `io.netty` from ViaBedrock | Runtime processed jar `io_netty_netty-codec-http-4.1.109-c45bfc4f...jar` | **Mixed Netty versions** (codec-http 4.1.109 vs core 4.1.97); historical `NoClassDefFoundError`; current runtime drift (C6/U1). |
| `mods/` directory | Only VFP mod jar expected as entry point | Contains `ViaFabricPlus-3.1.1.jar` among Via jars | ViaBedrock/RakNet/ViaVersion are nested/jij/processed mods, not directly in `mods/`. |
| `.fabric/processedMods/` | Should contain one active copy per dependency | 142 jars: 3× ViaBedrock 0.0.6, 1× ViaBedrock 0.0.7, 2× RakNet, codec-http 4.1.109, multiple ViaVersion/ViaBackwards copies | **Not clean/reproducible**; stale hashes create nondeterministic runtime selection risk. |

### 6.2 Dependency compatibility conclusions

1. **Primary incompatibility:** ViaFabricPlus working-tree mixin code vs active ViaBedrock 0.0.6. The test build deliberately selects 0.0.6, but `MixinJoinPackets` uses ordinals matching 0.0.7’s extra boolean read. This is the proven cause of C1 and C2.
2. **Target-version caution:** Switching blindly to ViaBedrock 0.0.7 would change protocol support to 671 (Bedrock 1.20.80), contradicting the stated 1.20.73/662 target. A matched 0.0.6/protocol-662 integration or a protocol-662 backport is required.
3. **Netty is not a coherent set:** `netty-codec-http 4.1.109` alongside Netty core `4.1.97.Final` contradicts both the test build’s explicit 4.1.97 jij intent and normal minor-version consistency. Historical archived log 4 failed with `NoClassDefFoundError` on `HttpServerCodec`; the latest session did not hit that path, so current runtime failure is suspected rather than proven.
4. **Processed-mod duplication undermines reproducibility:** Three ViaBedrock 0.0.6 jars and two distinct RakNet jars with identical version labels are present. Logs show different jars used across archived sessions (`6231...`, `37aeb...`, `4a667...`; RakNet `f472...` vs `931c...`). Future tests must start from a clean, single-jar runtime.
5. **Protocol packet IDs are consistent within 0.0.6 generated mappings:** `START_GAME=11/0x0B`, `ADD_PLAYER=12`, `AVAILABLE_COMMANDS=76/0x4C`, `RESOURCE_PACK_DATA_INFO=82/0x52`, `INVENTORY_CONTENT=49`, `TRIM_DATA=302`. The error labels in logs are wrong (C7), not the IDs/handlers themselves.
6. **Java runtime mismatch must be resolved for valid test claims:** Inspected `java-runtime-gamma` reports Java 17.0.21.1, while target says Java 21. Until the launcher JVM is verified, tests cannot be claimed as Java 21 validation.

---

## Part 7 — ViaBedrock Integration Compatibility Audit

### 7.1 Source-of-truth determination

- **Runtime source of truth:** `ViaBedrock-1.20.70/` matches the active `0.0.6-SNAPSHOT` jar family and `BEDROCK_PROTOCOL_VERSION=662` (`BEDROCK_VERSION_NAME="1.20.70"`). The local Maven POM at `~/.m2/repository/net/raphimc/ViaBedrock/0.0.6-SNAPSHOT/ViaBedrock-0.0.6-SNAPSHOT.pom` supplies dependency metadata for that family.
- **Active runtime jar:** `.fabric/processedMods/net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar` (1,564,302 bytes, timestamp 19:19), confirmed by `latest.log` stack and `JbDiag` source path. It contains `JbDiag` instrumentation and the 0.0.6 read sequence.
- **Other ViaBedrock artifacts:** `...37aeb137af82446.jar` (used in archived log 7), `...6231ca9df6939b85.jar` (used during archived log 4 `NoClassDefFoundError`), and cached/processed `0.0.7-SNAPSHOT` jar (`c74fa...`, protocol 671). The separate `ViaBedrock/` directory is `maven_version=0.0.33-SNAPSHOT`, structurally different/incomplete (no runtime `JoinPackets.java` at expected path), and was **not** the runtime source.

### 7.2 ViaFabricPlus references to ViaBedrock (audited)

Confirmed references in `ViaFabricPlus/src/main/java`:

- **Mixins (package `de.florianmichael.viafabricplus.injection.mixin.viabedrock`):**
  - `MixinJoinPackets`: three `@Redirect`s on `JoinPackets.lambda$register$8` ordinals 5, 56, 64; casts `(long)`, `(String)`, `(Integer)`; no `require` element. **Incompatible with 0.0.6 read sequence (C1/C2).**
  - `MixinBedrockProtocol`: injects `JoinGameDataTracker` at `BedrockProtocol.init` RETURN. Active 0.0.6 has `init(UserConnection)` and `JoinGameDataTracker` class exists; general location appears compatible, but not behavior-tested past C1.
  - Both listed in `viafabricplus.mixins.json` lines 200–201; `defaultRequire` is 1; `ViaFabricPlusMixinPlugin.shouldApplyMixin` line 70 has no ViaBedrock version gating.
- **Netty/pipeline/protocol integration:**
  - `ViaFabricPlusViaDecoder`: extends/overrides `channelRead`; in default `ignorePacketTranslationErrors` mode 0 calls `super.channelRead`. Propagates protocol exceptions from `ViaDecoder`.
  - `ViaFabricPlusNettyPipelineProvider`: extends `NettyPipelineProvider`, uses `ProtocolCompression`, `AesEncryptionCodec`, `CompressionCodec`.
  - `ViaFabricPlusVLLoader`: ViaLoader integration. Active 0.0.6 classes inspected include `AuthChainData`, `NettyPipelineProvider`, `ChunkTracker`, `GameSessionStorage`, `JoinGameDataTracker` (via `javap`), so basic class presence is confirmed; full behavioral/API compatibility remains to be tested.
- **Client features/trackers/renderers:**
  - `ClientsideFixes`, `ProtocolTranslator` (use `BedrockProtocolVersion.bedrockLatest`/`ProtocolConstants`), `MixinChunkTracker` (shadows `ChunkTracker` fields `subChunkRequests`, `pendingSubChunks`, `chunks`), `MixinDebugHud` (uses `GameSessionStorage.getMovementMode()`, `ServerAuthMovementMode`, `ChunkTracker`, `JoinGameDataTracker`), `MixinClientConnection`, `MixinMultiplayerServerListPinger_1`, `MixinLivingEntity`, `MixinAllowedAddressResolver`, `MixinClientCommandSource`, `MixinGameRenderer`, `MixinTextRenderer`, `MixinClientPlayNetworkHandler`, `MixinConnectScreen_1`.
  - `MixinConnectScreen_1` references the 6-argument `AuthChainData` constructor; active 0.0.6 `javap` confirms that constructor exists. Its null-account warning is C5.
- **Diagnostics:** `JbDiag` is in `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/api/JbDiag.java` and is called from `BedrockBaseProtocol`, `BedrockProtocol`, `GameSessionStorage`, `ChatPackets`. This is modified diagnostic code in the 0.0.6 source, not upstream behavior to be removed.

### 7.3 Protocol/handler compatibility findings

| Area | Active 0.0.6 behavior | ViaFabricPlus assumption | Result |
|---|---|---|---|
| `START_GAME` read sequence | 75 reads; no hardcore boolean between `levelGameType` and difficulty | Ordinals 5/56/64 matching 0.0.7’s 76 reads with inserted boolean | **Broken (C1/C2).** |
| `START_GAME` packet ID | `0x0B` = `START_GAME` per generated `MinecraftPacketIds` | Log label says `ADD_PLAYER` | **Diagnostic mismatch (C7).** |
| `AVAILABLE_COMMANDS` | Packet id `0x4C`; whitelisted before PLAY; `ChatPackets.java:184` builds storage | Log label says `RESOURCE_PACK_DATA_INFO`; handler assumes session present | **NPE downstream (C3) + label defect (C7).** |
| Resource pack packets | `ResourcePackDataInfo=82/0x52`; registered in `ResourcePackPackets.java:101–134`; before-PLAY whitelist includes it | Log label incorrectly attached to `0x4C` error | No resource-pack handler failure in `latest.log`; historical HTTP server startup failure confirmed under C6. |
| `GameSessionStorage` lifecycle | Created in `BedrockProtocol.init`; removed by ViaVersion `ConnectionManagerImpl.onDisconnect` cleanup; `onRemove` only logs | `CommandsStorage` assumes non-null session on `AVAILABLE_COMMANDS` | C3 secondary NPE; removal is not a cause. |
| Outside-PLAY packets | `BedrockProtocol` cancels non-whitelisted packets before PLAY, logs warning | `TRIM_DATA` not whitelisted/registered; `INVENTORY_CONTENT` registered at `InventoryPackets.java:120` | Expected after C1 failure (C8); no root failure. |
| Decoder/error propagation | `StatelessProtocol.transform` logs detailed failure at severe and rethrows; ViaLoader/VFP decoder propagates; client disconnects with `DecoderException`/`InformativeException` | No VFP mixin/decoder swallowing errors in observed path | Confirmed propagation chain, consistent with C1 causing disconnect. |
| Netty resource-pack HTTP server | Requires `io.netty.handler.codec.http.HttpServerCodec` at `ResourcePackHttpServer.java:57` | Runtime has codec-http 4.1.109 vs core 4.1.97 and historical jar lacked class | Historical confirmed failure; current risk unconfirmed (C6/U1). |
| ViaBedrock load/version gate | `ViaFabricPlusMixinPlugin` has no `viabedrock` version check; mixins always apply when listed | 0.0.6 runtime paired with 0.0.7-authored ordinals | **Root integration hazard.** |

### 7.4 Packet ID/label reference table

| Packet | Generated ID (`MinecraftPacketIds`) | Observed log label on failure | Correct? |
|---|---|---|---|
| `START_GAME` | `11` (`0x0B`) | `ADD_PLAYER (0x0B)` | No — `ADD_PLAYER` is `12` (`0x0C`) |
| `AVAILABLE_COMMANDS` | `76` (`0x4C`) | `RESOURCE_PACK_DATA_INFO (0x4C)` | No — `RESOURCE_PACK_DATA_INFO` is `82` (`0x52`) |
| `INVENTORY_CONTENT` | `49` | — | N/A |
| `TRIM_DATA` | `302` | — | N/A |

### 7.5 Integration compatibility verdict

- **0.0.6 runtime + current working-tree ViaFabricPlus mixins: incompatible.** Proven by C1/C2; other integration points remain unverified past the `START_GAME` blocker.
- **0.0.7 runtime + working-tree mixin ordinals: ordinal-matching for `JoinPackets`**, but protocol 671 / Bedrock 1.20.80 does not match the stated 1.20.73/protocol-662 target.
- **Clean single-version runtime packaging is not currently present:** processed mods contain multiple ViaBedrock/RakNet copies and mixed Netty codec-http/core versions.
- **Diagnostic instrumentation is valuable and must remain:** `JbDiag` lifecycle snapshots directly proved the C1→C3 causal relationship.

## Part 8 — Prioritized Correction Plan (Proposals Only)

> **No fixes have been applied.** Every item below is a proposed action for a future, authorized change cycle. Each must be validated in a clean test instance; none is claimed as fixed here. Preserve `JbDiag` diagnostics and do not expose credentials/tokens during testing.

### Priority 0 — Unblock `START_GAME` and establish a matched dependency set

**P0-1. Freeze the intended runtime matrix before editing code.**
- **Problem addressed:** C1, C2, U2, U5, dependency drift.
- **Proposal:** Choose one target and one exact artifact pair. For the stated Bedrock 1.20.73/protocol 662 target, pin `ViaBedrock 0.0.6-SNAPSHOT` (or a known-good protocol-662 build) and a ViaFabricPlus revision/mixin set explicitly compatible with that exact artifact. If the team instead wants `0.0.7-SNAPSHOT`, accept its protocol 671/1.20.80 target and test accordingly; do not mix 0.0.6 runtime with 0.0.7-authored mixins. Record exact jar hashes/POM versions in test notes.
- **Why first:** Every subsequent connection test is invalid while this pair is mismatched.
- **Risks:** A 0.0.6-compatible VFP branch/mixins may require more backport work; choosing 0.0.7 changes server compatibility. `ViaBedrock/` (0.0.33) must not be substituted accidentally.
- **Verification:** Runtime log/`JbDiag` shows intended ViaBedrock version and jar hash; built source matches that jar; no stale duplicate versions.

**P0-2. Correct the `MixinJoinPackets` ordinal mapping for the chosen ViaBedrock version.**
- **Problem addressed:** C1 (fatal cast) and C2 (silent level-name-as-level-id).
- **Proposal:** With ViaBedrock 0.0.6, update the redirect targets to the verified 0.0.6 read order: ordinal `5` = world seed (`LONG_LE`, line 255), ordinal `55` = level id (`STRING`, line 307), ordinal `63` = enchantment seed (`VAR_INT`, line 315). For 0.0.7, retain the 0.0.7 ordinals `5`, `56`, `64` only with the 0.0.7 jar. Use `require = 1` (or equivalent fail-fast) and verify the exact target instructions in bytecode before/after build. Avoid mixing jar versions.
- **Why:** This is the direct blocker and prevents silent corruption.
- **Risks:** If other VFP↔ViaBedrock integration points rely on 0.0.7 API behavior, C1 fix may reveal new errors (U2). Ordinal assumptions remain fragile across upgrades; consider version-gated mixins or named/structural injection where practical. Do not blindly copy ordinals without checking compiled jar.
- **Verification:** `START_GAME` parses and enters PLAY; `JoinGameDataTracker` seed/levelId/enchantmentSeed match known server values; no ClassCastException and no wrong-target level ID.

**P0-3. Version/structure-gate ViaBedrock mixins and make mismatches fail fast.**
- **Problem addressed:** C1 root integration hazard; U2.
- **Proposal:** In `ViaFabricPlusMixinPlugin` (or build-time artifact checks), gate the ViaBedrock-specific mixins on the precise ViaBedrock version/protocol they were written for, or compile one mixin source per supported version. Ensure required injections use non-optional requirements. Run an audit that all VFP ViaBedrock mixins apply and target expected members in the chosen jar.
- **Risks:** Overly strict gating may reject slightly newer compatible snapshots; maintenance overhead. Fail-fast is safer than silent wrong casts but must be documented.
- **Verification:** Startup logs/mixin audit show all intended ViaBedrock mixins applied; intentionally pairing wrong jar yields clear startup error rather than runtime `START_GAME` corruption (test in a disposable test profile).

### Priority 1 — Independent blockers/risks required for reliable/online/resource-pack use

**P1-4. Clean and align Netty/Via runtime packaging.**
- **Problem addressed:** C6, U1, duplicate jars.
- **Proposal:** Align Netty core and `netty-codec-http` to one tested version (reconcile POM’s `4.1.109.Final`, test build’s explicit `4.1.97.Final` jij, and VFP `io.netty` exclusions). Ensure `ResourcePackHttpServer`’s `HttpServerCodec` is present in the configured jij output. Start validation from a clean instance/build and confirm `.fabric/processedMods` has exactly one active ViaBedrock, ViaVersion/ViaBackwards, RakNet, and codec-http version. Do not hand-edit jars.
- **Why:** Historical `NoClassDefFoundError` and mixed 4.1.109/4.1.97 versions are a confirmed packaging defect and could block resource-pack transfer.
- **Risks:** Netty version changes may affect ViaLoader/RakNet/Minecraft integration; clean rebuild could expose other hidden dependency conflicts. Keep redaction of resource-pack tokens.
- **Verification:** One consistent Netty version in runtime logs; resource-pack accept/decline tests pass without `NoClassDefFoundError`; repeated clean installs yield identical jar sets.

**P1-5. Add RakNet MTU validation and clean RakNet jar selection.**
- **Problem addressed:** C4.
- **Proposal:** Validate MTU values read in `RakClientOfflineHandler.onOpenConnectionReply1/2` before storing `RAK_MTU`, reject non-positive/implausibly small/large values with a clear connection error and diagnostic, and guard `RakSessionCodec.getMtu()`/`createEncapsulated()` against negative/underflow lengths. Confirm wire-format signedness upstream before altering read type. Use a single pinned RakNet jar in tests.
- **Risks:** Valid-but-unusual MTUs might be rejected if bounds are too tight; clamping could desync framing; third-party fork maintenance. Gather real server MTU values before finalizing bounds.
- **Verification:** Crafted negative/tiny MTU replies fail cleanly without `minimumReadableBytes`; real server repeated joins succeed without intermittent first-attempt failures.

**P1-6. Configure Bedrock account via supported flow for online-mode testing.**
- **Problem addressed:** C5, U3.
- **Proposal:** Determine whether target server enforces online mode. If yes, sign in through ViaFabricPlus’s supported Bedrock account UI to obtain a valid session; confirm refresh works and `AuthChainData` is attached. If offline mode, document that the warning is expected and proceed. Never hand-craft or log tokens.
- **Risks:** Microsoft/Xbox auth network/token issues, account security, potential server whitelist. Access tokens must remain secret; verification should use non-secret metadata/log presence only.
- **Verification:** Online-mode server login succeeds without warning; offline-mode behavior documented; no secrets in logs.

**P1-7. Verify JVM/runtime environment and Bedrock 1.20.73 behavior.**
- **Problem addressed:** U4, U5.
- **Proposal:** Launch tests with the required Java 21 runtime (verify actual JVM path/version), and test against a real Bedrock 1.20.73/protocol 662 server. If 1.20.73 introduces wire differences beyond 0.0.6/1.20.70, gather non-secret packet/parse diagnostics and either backport protocol-662 mappings or document version support limits.
- **Risks:** Java 21/mod compatibility issues; server-specific plugins/add-ons can vary; protocol 662 minor version changes might not be solvable by config alone.
- **Verification:** Log/test record captures Java 21 verification; full session works on 1.20.73 server beyond START_GAME; no new parsing/linkage errors.

### Priority 2 — Hardening, noise reduction, and diagnostic correctness

**P2-8. Harden `AVAILABLE_COMMANDS`/`CommandsStorage` against missing session during teardown.**
- **Problem addressed:** C3.
- **Proposal:** In `ChatPackets` config handler, check for `GameSessionStorage` (and/or open channel/user state) before constructing `CommandsStorage`; cancel and return cleanly if absent. Add a null guard in `CommandsStorage.buildCommandTree()`. Keep `JbDiag` logging. Treat this as defense-in-depth—not a substitute for fixing C1.
- **Risks:** Cancelling could hide ordering bugs if too broad; default `areCommandsEnabled` semantics must not allow invalid command sending. Keep diagnostics to detect unexpected null.
- **Verification:** Forced disconnect/late `AVAILABLE_COMMANDS` yields no secondary NPE; healthy join builds commands normally.

**P2-9. Correct remap-failure packet labels.**
- **Problem addressed:** C7.
- **Proposal:** Resolve packet names from the active generated registry or print the numeric ID verified by mapping. Ensure `0x0B` shows `START_GAME` and `0x4C` shows `AVAILABLE_COMMANDS`; include state/direction/handler in detailed errors while preserving stack traces and `JbDiag`.
- **Risks:** Log-format changes may affect parsers; avoid hardcoded stale name tables. No gameplay risk.
- **Verification:** Unit tests and controlled failure tests show correct labels; inspection confirms resource-pack errors are not fabricated for command failures.

**P2-10. Reduce only redundant outside-PLAY warnings during closing, not state protection.**
- **Problem addressed:** C8.
- **Proposal:** Preserve cancellation logic. Optionally rate-limit/suppress duplicate “outside PLAY” warnings when the channel is already closing, while keeping a summary diagnostic. Do not whitelist play packets to silence messages without evidence.
- **Risks:** Suppression could hide actual state-machine bugs; keep at least one diagnostic/summary. `TRIM_DATA` whitelist only if server evidence proves requirement.
- **Verification:** Healthy join produces no outside-PLAY warnings; forced disconnect logs bounded noise; no new handler errors.

**P2-11. Preserve and document `JbDiag` diagnostics.**
- **Problem addressed:** C9 and future diagnosability.
- **Proposal:** Keep lifecycle and failure diagnostics through all fixes; add a verbosity gate only if log volume is a problem. Ensure snapshots never include tokens/secrets. Document what each tag means for future audits.
- **Risks:** Excessive INFO logging/perf or sensitive data if extended; gate/redact carefully. Removing logs would lose key evidence.
- **Verification:** Post-fix logs still show init/lifecycle/packet snapshots; no secret leakage; acceptable overhead.

### Recommended order of execution

1. P0-1 version decision → P0-2 ordinal fix → P0-3 gating/apply audit.
2. P1-4 clean packaging and P1-5 RakNet MTU → P1-6 account (if online mode) → P1-7 Java 21/1.20.73 verification.
3. P2-8 NPE hardening, P2-9 labels, P2-10 noise, P2-11 diagnostics preservation.
4. Re-run the complete Part 9 test matrix before declaring JavaBridge functional.

---

## Part 9 — Tests Required Before Declaring JavaBridge Functional

A declaration that JavaBridge is functional requires passing all applicable tests below in a **clean** test environment with the exact intended dependency set. Because this audit was read-only, none of these tests were executed here.

### 9.1 Build, environment, and artifact hygiene tests

1. **Verified JVM:** Confirm the launched JVM is the required Java 21 runtime (record vendor/version and actual process path); do not rely on the launcher directory name.
2. **Clean build/install:** Build from the chosen ViaBedrock/ViaFabricPlus pairing without stale outputs; install into a fresh instance.
3. **Single-version runtime inventory:** Confirm `.fabric/processedMods` has one ViaBedrock version matching source/mixins, one ViaVersion/ViaBackwards set, one RakNet jar, and one Netty version across core and codec-http. Confirm no other ViaBedrock 0.0.7/0.0.6 or duplicate RakNet jars.
4. **Version constants:** Confirm runtime jar reports expected Bedrock protocol/version (662/1.20.70 for target) and intended ViaFabricPlus revision.
5. **Mixin application audit:** Confirm `MixinJoinPackets` and `MixinBedrockProtocol` (and all other ViaBedrock-targeted mixins) apply at the intended targets, with fail-fast behavior for mismatched dependencies. Confirm no failed/invalid injection exceptions (distinguish unrelated third-party mods).
6. **Static handler/ordinal verification:** Verify via bytecode/source that redirects target seed/level-id/enchantment-seed reads in the exact runtime jar (not level-name/block-properties). Verify packet ID/name table matches generated `MinecraftPacketIds`.

### 9.2 Unit/component tests (where feasible)

7. **`JoinPackets` read-order test:** Parse a representative `START_GAME` buffer (or test harness) and assert `JoinGameDataTracker` receives correct world seed, actual level id (not level name), and enchantment seed; assert block properties parse unchanged.
8. **`CommandsStorage` null-session test:** Construct/build command tree with no `GameSessionStorage`; assert no uncaught NPE and clean cancellation/fallback with diagnostic.
9. **MTU validation tests:** Crafted RakNet offline reply buffers with negative, zero, tiny, typical, and large MTUs; verify invalid values reject cleanly/log without `readSlice` negative length; valid values accepted. Test `createEncapsulated` boundary conditions.
10. **Packet label test:** Format remap errors for known packet IDs; verify `11/0x0B → START_GAME`, `76/0x4C → AVAILABLE_COMMANDS`, `12 → ADD_PLAYER`, `82/0x52 → RESOURCE_PACK_DATA_INFO`.
11. **Resource-pack HTTP server classloading test:** Start `ResourcePackHttpServer` in the runtime classpath and verify `HttpServerCodec` resolves; exercise a loopback download without exposing tokens.

### 9.3 Core connection/play tests (Bedrock target)

12. **Offline-mode and online-mode baseline:** Join a Bedrock 1.20.73/protocol 662 server (and 1.20.70 if available) with the final dependency set.
13. **START_GAME/configuration:** Confirm no `ClassCastException`, no `ERROR IN BedrockProtocol IN REMAP`, correct state transition to PLAY, and no secondary command NPE.
14. **Login/authentication:** For online mode, sign in via supported account flow; confirm warning absent and login succeeds. For offline mode, confirm warning is documented/expected if present and connection succeeds.
15. **In-game functionality:** Remain connected; verify chunks/world loads, movement/position, inventory/hotbar/container interaction, entity/player rendering, time/weather, chat, and command tree/commands work. No `NoSuchMethodError`/`NoSuchFieldError`/mixin errors in logs.
16. **Level tracker correctness:** Confirm actual level ID is tracked/used (not display name), seed/enchantment values sane, and any tracker-dependent behavior works.

### 9.4 Resource-pack tests

17. **Server requiring/offering resource packs:** Join server that sends resource packs; verify `ResourcePackHttpServer` starts, downloads complete, and both **accept** and **decline** paths behave according to server settings; no `NoClassDefFoundError`, HTTP/channel errors, or crashes. Confirm URL tokens remain out of audit/log copies.

### 9.5 Stability, reconnection, and failure-handling tests

18. **Repeated connections:** Perform many consecutive connect/disconnect/reconnect cycles across sessions to catch intermittent RakNet negative-MTU failures and startup nondeterminism.
19. **RakNet malformed/edge replies:** Where possible via test harness/proxy, verify invalid MTU replies are handled cleanly with a clear error, without `IllegalArgumentException`.
20. **Forced failure/teardown behavior:** Force a decoder/startup failure in a test profile; verify `JbDiag` lifecycle logs still show session create/remove, no secondary `CommandsStorage` NPE, outside-PLAY warnings are bounded/diagnostic, and client disconnects cleanly.
21. **Version-upgrade/regression check:** If moving between 0.0.6/0.0.7 or 1.20.70/1.20.80, repeat tests and confirm mixin ordinals/version gates fail safe when intentionally mismatched.

### 9.6 Diagnostics and log acceptance criteria

22. Confirm `JbDiag` logs remain present and useful, contain no tokens/secrets, and accurately identify active jar path/version and lifecycle events.
23. Confirm remaining WARN/ERROR lines are understood and documented (e.g., expected offline-mode account warning), with no unexplained remapping/decoder/NPE/linkage errors.

### 9.7 Minimum exit criteria

Do not declare JavaBridge functional until:

- C1 and C2 are eliminated on the exact target pairing: `START_GAME` parses without exceptions and level id/enchantment seed are correct.
- C3 secondary NPE is eliminated/hardened.
- C6 packaging is clean and one coherent Netty/ViaBedrock/RakNet version set is verified; resource-pack HTTP path works if packs are used.
- C4 and C5 are resolved or explicitly accepted/documented for the intended server mode (offline mode may not require account, but repeated RakNet failures must still be fixed or clearly proven external).
- Java 21 and Bedrock 1.20.73 protocol 662 are verified, or deviations are explicitly documented and accepted.
- Full in-game test and reconnect/regression suite pass with preserved diagnostics.

---

## Part 10 — Information Still Missing

The following information is required to close remaining uncertainties; none of it was available from read-only source/log inspection alone.

1. **Actual launched JVM:** Which runtime (Java 17 `java-runtime-gamma` vs Java 21) and full JVM arguments does the launcher actually use for this instance? The inspected gamma path reports OpenJDK 17.0.21.1, while the target states Java 21.
2. **Target server authentication mode and exact version:** Is `cousins786.aternos.me:30260` online-mode or offline-mode, and what exact Bedrock build does it run (1.20.73 confirmed by operator? server plugins/behavior packs)? Online-mode status determines whether C5 is blocking or expected.
3. **Intended ViaBedrock/ViaFabricPlus pairing:** Which version is supposed to ship for JavaBridge—protocol 662 with ViaBedrock 0.0.6, or protocol 671/1.20.80 with 0.0.7? Why is active runtime 0.0.6 while working-tree mixins match 0.0.7? Which `ViaBedrock` source tree is authoritative for builds (`ViaBedrock-1.20.70` vs the separate `ViaBedrock/` 0.0.33 tree)? Is the JbDiag modification intended to stay in the shipped fork?
4. **Provenance of stale processed jars:** How did three ViaBedrock 0.0.6 jars, one 0.0.7 jar, two RakNet jars, and mixed Netty versions accumulate in `.fabric/processedMods`? Is a clean launcher instance/build reproducible with the same failure, or does a fresh profile change behavior?
5. **Current resource-pack path behavior:** Does the target server send resource packs, are packs required, and does the current processed jar set actually load `HttpServerCodec` when `ResourcePackHttpServer` runs? `latest.log` never triggered that path; archived log 4 did and failed.
6. **Wire-level packet captures:** A capture of the Bedrock `START_GAME` bytes (to confirm exact 1.20.73 field layout and validate ordering) and RakNet offline replies containing the negative MTU values (to determine whether values are malformed, desynced, proxy-induced, or server behavior) is missing. No packet capture was found.
7. **Online authentication diagnostics:** If an account is configured via the supported UI, does Microsoft/Xbox auth refresh succeed and does online-mode server login succeed? No tokens/secrets should be shared; only success/failure and non-secret error classifications are needed.
8. **Bedrock 1.20.73-specific server compatibility:** Are there 1.20.73 changes/plugins within protocol 662 that differ from ViaBedrock 0.0.6’s 1.20.70 mapping? Only a live 1.20.73 server test or packet capture can prove this after C1 is fixed.
9. **Acceptance scope for “JavaBridge functional”:** Which features are required (basic play, commands, resource packs, online-mode auth, Bedrock version range, specific server/proxy)? The test matrix in Part 9 should be trimmed/extended to this agreed scope.
10. **Unrelated modpack health:** Does the `viavanillaplus` mixin failure in archived log 1 affect the player’s client/modpack independently? It is not JavaBridge, but its actual impact/owner should be confirmed separately if that mod remains installed.
11. **Prior session/commit context:** What was changed between archived sessions that used `6231...`, `37aeb...`, and `4a667...` jars and between the `f472...` and `931c...` RakNet jars? Change history outside the inspected workspace/caches was not available.

---

## Required Sections Map (Parts 1–10)

| Required section | Audit part |
|---|---|
| Executive Summary | Part 1 — Executive Summary |
| Error Dependency Graph | Part 2 — Error Dependency Graph |
| Confirmed Problems | Part 3 — Confirmed Problems |
| Suspected Problems | Part 4 — Suspected Problems |
| Harmless Warnings | Part 5 — Harmless Warnings |
| Dependency Compatibility Audit | Part 6 — Dependency Compatibility Audit |
| ViaBedrock Integration Compatibility Audit | Part 7 — ViaBedrock Integration Compatibility Audit |
| Prioritized Correction Plan | Part 8 — Prioritized Correction Plan (Proposals Only) |
| Tests Required Before Declaring JavaBridge Functional | Part 9 — Tests Required Before Declaring JavaBridge Functional |
| Information Still Missing | Part 10 — Information Still Missing |

**End of audit.** No existing project files, dependencies, logs, configurations, or diagnostics were modified; all fixes are proposals only.

