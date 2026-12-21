# JavaBridge Investigation Report

**Date:** 2026-12-20  
**Workspace:** `/home/waqas/Documents/Projects/JavaBridge`  
**Scope:** Read-only technical investigation of the JavaBridge / ViaFabricPlus / ViaBedrock workspace, the runtime connection failure, RakNet transport errors, storage lifecycle, authentication state, and Bedrock 1.20.73 compatibility.

**Status:** Investigation complete. No source files, build files, mod jars, Maven publications, backups, Git branches, or existing files were modified or deleted. The only new workspace file is this report. All proposed fixes are for developer review and have **not** been implemented.

**Evidence inspected:** workspace sources and build scripts; Git history/status; built jar contents and sizes; local Maven artifacts; Gradle/runtime artifacts in the FreesmLauncher instance; `latest.log` and archived logs from 2026-12-20; and bytecode-level comparison of `ViaBedrock 0.0.6-SNAPSHOT` versus `ViaBedrock 0.0.7-SNAPSHOT` using temporary artifacts in `/tmp/opencode/jb_investigate`.

---

## 1. Executive Summary

The connection does **not** fail because Bedrock 1.20.73 uses an incompatible protocol, and it is **not** primarily caused by missing authentication. The connection reaches the Bedrock `START_GAME` configuration packet and then crashes during packet translation:

```text
java.lang.ClassCastException:
  [Lnet.raphimc.viabedrock.protocol.model.BlockProperties;
  cannot be cast to java.lang.Integer

at net.raphimc.viabedrock.protocol.packets.JoinPackets
    .redirect$eaf000$viafabricplus$trackEnchantmentSeed(JoinPackets.java:710)
at net.raphimc.viabedrock.protocol.packets.JoinPackets
    .lambda$register$8(JoinPackets.java:316)
```

This is caused by a **version mismatch between the mixin ordinals in ViaFabricPlus and the ViaBedrock jar that is actually bundled**:

- `ViaFabricPlus`'s `MixinJoinPackets` redirects `PacketWrapper.read(...)` calls by ordinal `5`, `56`, and `64`. Those ordinals match `ViaBedrock 0.0.7-SNAPSHOT`.
- The test build and runtime actually load `ViaBedrock 0.0.6-SNAPSHOT`, built from the historical `ViaBedrock-1.20.70` source directory. Its `START_GAME` reader method `lambda$register$8` has 75 read calls instead of 76, shifting the ordinals after the missing read down by one.
- As a result, ordinal `64` — intended to be the enchantment seed (`VAR_INT`, returned as `Integer`) — instead hits `BLOCK_PROPERTIES_ARRAY`, returned as `BlockProperties[]`. The mixin unconditionally casts it to `Integer`, causing the `ClassCastException`.
- Ordinal `56` also silently mis-targets the level-name read in 0.0.6 instead of the level-id read (ordinal `55` in 0.0.6). This does not crash, but it stores the wrong string in `JoinGameDataTracker.levelId`.

The `minimumReadableBytes: -8912` RakNet exception is a **separate, intermittent transport/handshake problem**. It occurred on the first connection attempt to the Aternos server and then disappeared on retry. The retry reached `START_GAME`, where the primary mixin failure occurred. The negative value is produced by the RakNet MTU arithmetic after `RakClientOfflineHandler` reads a negative signed `short` from the server reply and stores it directly as `RAK_MTU`; the exact upstream/server reason for the malformed reply is still unknown.

The later `NullPointerException` in `CommandsStorage.buildCommandTree` is **downstream of the primary crash**. The primary exception closes the Netty channel, ViaVersion tears down the `UserConnection` and removes `GameSessionStorage`, and then buffered inbound packets are still decoded. An `AVAILABLE_COMMANDS` configuration packet reaches `ChatPackets`, which constructs `CommandsStorage` and calls `GameSessionStorage.areCommandsEnabled()` on the now-null storage object. This NPE is a symptom, not the root cause.

Key compatibility correction:

- Bedrock **1.20.70 through 1.20.73 use protocol 662**.
- Bedrock **1.20.80 / 1.20.81 use protocol 671**.
- `ViaBedrock 0.0.6-SNAPSHOT` targets `1.20.70` / protocol `662`, so at the protocol-ID level it **is compatible with 1.20.73**.
- `ViaBedrock 0.0.7-SNAPSHOT` targets `1.20.80` / protocol `671`, not 1.20.73. The premise that 1.20.73 requires protocol 671 is incorrect.

Authentication is currently missing: the ViaFabricPlus `accounts.json` is a valid JSON object with zero top-level keys. The client warns that it cannot add `AuthChainData`, which will block online-mode Bedrock servers. The current Aternos server nevertheless accepted the connection up to the game-join packets, so authentication is not the cause of the observed disconnect. No credentials or tokens are present in this report.

---

## 2. Workspace Inventory

### 2.1 Repository state

- Repository root: `/home/waqas/Documents/Projects/JavaBridge`
- Git branch: `main`
- Recent commits:
  - `d31bb4d Still not Fixed!` — adds `JbDiag` diagnostics and modifies `BedrockBaseProtocol`, `BedrockProtocol`, `ChatPackets`, and `GameSessionStorage`.
  - `07f5de0 Initial commit` — imports the workspace directories.
- Working tree was clean at inspection time (`git status --short` produced no output).
- The repository is a single monorepo. `ViaBedrock`, `ViaBedrock-1.20.70`, `ViaFabricPlus`, and `ViaFabricPlus-test-viabedrock-1.20.70` do **not** have nested `.git` directories.
- Remote: `https://github.com/WaqasKayani786/JavaBridge.git`

### 2.2 Directory roles

| Directory | Role | Key versions / notes |
|---|---|---|
| `ViaBedrock` | Latest upstream ViaBedrock source snapshot | `0.0.33-SNAPSHOT`; Gradle 9.9.4; Bedrock `1.26.70` / protocol `2259`; ViaVersion `5.13.2`; Netty `4.2.22.Final`; Java 17 build convention. Not used by the 1.20.4 ViaFabricPlus runtime. |
| `ViaBedrock-1.20.70` | Historical ViaBedrock source used to build the local test ViaBedrock | `0.0.6-SNAPSHOT`; Gradle 8.7; Java 8 toolchain; Bedrock `1.20.70` / protocol `662`; RakNet protocol `11`; compile-time ViaVersion `4.10.0-24w09a-SNAPSHOT`; compile-time Netty `4.1.109.Final`; `api netty-codec-http:4.1.109.Final` with `transitive = false`. Contains the `JbDiag` instrumentation added in commit `d31bb4d`. |
| `ViaFabricPlus` | Original historical ViaFabricPlus source/build | `3.1.1`; Minecraft `1.20.4`; Yarn `1.20.4+build.3`; Fabric Loader `0.15.11`; Fabric API `0.97.1+1.20.4`; ViaVersion `4.10.3-SNAPSHOT`; ViaLoader `2.2.13`; ViaBedrock `0.0.7-SNAPSHOT`; RakNet transport `1.0.0.CR3-SNAPSHOT`; Java 17 source/target. Its README says Bedrock `1.20.80`. |
| `ViaFabricPlus-test-viabedrock-1.20.70` | Test copy of ViaFabricPlus intended to bundle the local 1.20.70 ViaBedrock | Source tree is identical to `ViaFabricPlus/src`. `gradle.properties` changes ViaBedrock to `0.0.6-SNAPSHOT`. `build.gradle` adds `mavenLocal()`, an explicit `jij("io.netty:netty-codec-http:4.1.97.Final") { transitive = false }`, and formatting changes. Built jar is the one installed in the launcher. |

### 2.3 Runtime instance inventory

The launcher instance inspected is:

```text
~/.local/share/FreesmLauncher/instances/1.20.4/minecraft/
```

Important runtime locations:

- Installed mod: `mods/ViaFabricPlus-3.1.1.jar`
  - Size: 10,865,757 bytes
  - Timestamp: 19:18:14
  - Matches the test build output from 19:16:54 (same size), not the original `ViaFabricPlus` jar (10,269,101 bytes from 13:31:58).
- Active processed ViaBedrock jar shown in runtime stack traces/logs:
  - `net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar`
  - Size: 1,564,302 bytes
  - Timestamp: 19:19 on 2026-12-20
  - Its hash matches the nested, Loom-processed `ViaBedrock-0.0.6-SNAPSHOT.jar` inside the installed test ViaFabricPlus jar.
- Multiple older processed jars remain in `.fabric/processedMods/`, including other `ViaBedrock-0.0.6-SNAPSHOT` copies and two different `netty-transport-raknet-1.0.0.CR3-SNAPSHOT` jars. They are not being deleted; they are a diagnostic and dependency-hygiene concern.
- Runtime Netty core jars are `4.1.97.Final` (Minecraft 1.20.4's Netty), while the test ViaFabricPlus jar embeds a nested `netty-codec-http-4.1.109.Final.jar`.
- Logs:
  - `logs/latest.log` (1,594 lines; run around 19:19–19:20)
  - Archived logs: `logs/2026-12-20-1.log.gz` through `logs/2026-12-20-7.log.gz`
- ViaFabricPlus configuration: `config/viafabricplus/accounts.json`
  - Size: 2 bytes
  - Valid JSON object with zero top-level keys (no stored Bedrock account credentials).
- Diagnostic artifacts created outside the workspace for this investigation:
  - `/tmp/opencode/jb_investigate/`
  - Includes Python classfile parsing/disassembly helpers and extracted jar snapshots used to compare ViaBedrock bytecode.

No workspace source or configuration was altered during this investigation.

---

## 3. Version Compatibility Matrix

### 3.1 Project and dependency versions

| Component | `ViaBedrock` (latest upstream) | `ViaBedrock-1.20.70` (local historical) | Cached `0.0.7-SNAPSHOT` expected by original VFP | `ViaFabricPlus` / test copy |
|---|---|---|---|---|
| Project version | `0.0.33-SNAPSHOT` | `0.0.6-SNAPSHOT` | `0.0.7-SNAPSHOT` | `3.1.1` |
| Gradle wrapper | `9.9.4` | `8.7` | Gradle-managed artifact | `8.7` |
| Java compilation target | Java 17 convention (checkstyle uses 21) | Java 8 toolchain | Java 8-era artifact | Java 17 source/target |
| Minecraft target | Modern upstream target | Java `1.20.3` / pack `22`; designed for Bedrock `1.20.70` | Bedrock `1.20.80` era | Java `1.20.4` (protocol 765) |
| Bedrock version name | `1.26.70` | `1.20.70` | `1.20.80` | Displays bundled ViaBedrock target (currently `1.20.70`) |
| Bedrock protocol ID | `2259` | `662` | `671` | Depends on bundled ViaBedrock |
| RakNet protocol | `11` | `11` | `11` | `11` configured by VFP |
| ViaVersion | `5.13.2` compile-time | `4.10.0-24w09a-SNAPSHOT` compile-time | 2024-era snapshot | `4.10.3-SNAPSHOT` bundled |
| Netty | `4.2.22.Final` | `4.1.109.Final` compile-time; `api netty-codec-http:4.1.109.Final` | 2024-era | Runtime core `4.1.97.Final`; test jar nested `netty-codec-http 4.1.109.Final` |
| RakNet library | Not this workspace's VFP dependency | ViaFabricPlus dependency | `1.0.0.CR3-SNAPSHOT` | `1.0.0.CR3-SNAPSHOT` (two different processed jar builds exist) |
| Authentication library | Modern upstream | Not applicable | Not applicable | MinecraftAuth `4.0.0` bundled |

### 3.2 Bedrock protocol version compatibility

| Bedrock version | Protocol ID | Compatibility with local `ViaBedrock 0.0.6-SNAPSHOT` |
|---|---:|---|
| `1.20.70` | 662 | Target version of the local source and jar |
| `1.20.71` | 662 | Same protocol ID; usually minor content differences only |
| `1.20.72` | 662 | Same protocol ID |
| `1.20.73` | 662 | **Protocol-ID compatible** with 0.0.6; this is the requested target |
| `1.20.80` | 671 | Target of cached `ViaBedrock 0.0.7-SNAPSHOT`; not protocol-compatible with 0.0.6 if packet changes apply |
| `1.20.81` | 671 | Same protocol ID as 1.20.80 |

**Important distinction:** matching protocol IDs does not automatically guarantee full behavioral compatibility. Bedrock minor updates can change packet structures, mappings, registries, or resource-pack data without changing the protocol number. However, 1.20.73 is definitely **not** a protocol-671 version. The `serverVer=Bedrock 1.20.70 (662)` text in the logs is ViaFabricPlus displaying the version constant of the bundled ViaBedrock 0.0.6, not evidence that the remote server is literally running 1.20.70.

---

## 4. Build Status

### 4.1 Existing build artifacts

No fresh Gradle build was run during this investigation. The current investigation shell is restricted by the Flatpak sandbox and cannot access the host Java toolchain/Gradle environment reliably. Earlier user builds produced the following artifacts, which were inspected directly:

| Artifact | Timestamp | Size | Contents / observations |
|---|---|---:|---|
| `ViaBedrock-1.20.70/build/libs/ViaBedrock-0.0.6-SNAPSHOT.jar` | 19:09:48 | 1,554,960 bytes | Historical ViaBedrock 0.0.6 with `JbDiag` diagnostics; SHA-256 prefix `44db73f9...`. |
| `~/.m2/repository/net/raphimc/ViaBedrock/0.0.6-SNAPSHOT/ViaBedrock-0.0.6-SNAPSHOT.jar` | 19:15:24 | 1,554,960 bytes | Same hash as the build output above; published locally for `mavenLocal()` resolution. |
| `ViaBedrock-1.20.70/build/libs/ViaBedrock-0.0.6-SNAPSHOT-sources.jar` | 19:09:53 | 1,183,246 bytes | Sources artifact. |
| `ViaBedrock-1.20.70/build/libs/ViaBedrock-0.0.6-SNAPSHOT-javadoc.jar` | 19:09:53 | 1,525,999 bytes | Javadoc artifact. |
| `ViaFabricPlus/build/libs/ViaFabricPlus-3.1.1.jar` | 13:31:58 | 10,269,101 bytes | Original build; nests `ViaBedrock-0.0.7-SNAPSHOT.jar` (1,565,258 bytes); has **no** nested `netty-codec-http`; has one RakNet jar (147,211 bytes). |
| `ViaFabricPlus-test-viabedrock-1.20.70/build/libs/ViaFabricPlus-3.1.1.jar` | 19:16:54 | 10,865,757 bytes | Test build; nests `ViaBedrock-0.0.6-SNAPSHOT.jar` (1,564,302 bytes, Loom-processed copy; hash prefix `6481952b...`, same as runtime processed jar) and an unexpected nested `netty-codec-http-4.1.109.Final.jar` (668,329 bytes). |
| `~/.local/share/FreesmLauncher/instances/1.20.4/minecraft/mods/ViaFabricPlus-3.1.1.jar` | 19:18:14 | 10,865,757 bytes | Installed copy of the test build above. |

### 4.2 Build observations and known issues

1. **The test build succeeds and produces a runnable jar.** Runtime logs show the mod loading and the protocol translation pipeline executing, so the failure is not a missing class or a total build failure.
2. **The original ViaFabricPlus jar lacks `netty-codec-http`.** ViaBedrock 0.0.6's `ResourcePackHttpServer` uses `io.netty.handler.codec.http.HttpServerCodec` at `ResourcePackHttpServer.java:57`. An earlier archived log (`2026-12-20-4.log.gz`, around 15:17–15:18) showed `NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec` from that server. The test `build.gradle` added an explicit `netty-codec-http` dependency to address this.
3. **The explicit Netty version in the test build did not end up in the jar.** `ViaFabricPlus-test-viabedrock-1.20.70/build.gradle` requests `io.netty:netty-codec-http:4.1.97.Final` with `transitive = false`, but the built jar contains `netty-codec-http-4.1.109.Final.jar`. The local ViaBedrock build declares `api("io.netty:netty-codec-http:4.1.109.Final")`, and the build's `afterEvaluate` `jij` dependency-resolution block likely pulls in/resolves that declared API version instead of the requested 4.1.97. Regardless of the exact Gradle conflict-resolution path, the observed result is a version mismatch: Netty core at runtime is `4.1.97.Final`, while the nested HTTP codec is `4.1.109.Final`.
4. **Built ViaBedrock jar size differs from the nested runtime jar size.** The standalone/Maven jar is 1,554,960 bytes; the nested jar inside the test ViaFabricPlus jar and the extracted runtime processed jar are 1,564,302 bytes. The runtime hash matches the nested copy, indicating Fabric/Loom processing of the nested jar. This is why the active classpath jar should be identified by the runtime stack trace/process-mod hash rather than by standalone jar size alone.
5. **Multiple stale processed jars exist.** The `.fabric/processedMods` directory contains more than one ViaBedrock 0.0.6 jar and two different RakNet CR3-SNAPSHOT jars. Existing files were left untouched. Runtime evidence identifies which jars are actually loaded: stack traces point to `net_raphimc_viabedrock-0.0.6-SNAPSHOT-4a667596b518b847.jar` and `org_cloudburstmc_netty_netty-traR3-SNAPSHOT-931c0aa8c691e961.jar`.
6. **No source/config fixes were applied.** The build outputs are pre-existing investigation artifacts. The working tree remains clean.

---

## 5. Complete Architecture

### 5.1 High-level data path

```text
Minecraft 1.20.4 client
  └─ Netty ClientConnection (Java packet handler / Netty Bootstrap)
       └─ RakChannelFactory.client(EpollDatagramChannel / NioDatagramChannel)
            └─ RakNet client pipeline (CloudburstMC netty-transport-raknet)
                 ├─ RakClientOfflineHandler   (offline handshake, MTU negotiation)
                 ├─ RakSessionCodec           (reliability, ordering, encapsulation)
                 └─ ProxyChannel / route handlers
                      └─ ViaFabricPlusVLLegacyPipeline
                           ├─ ViaFabricPlusViaDecoder (ViaLoader ViaDecoder)
                           ├─ Bedrock frame / packet encapsulation
                           ├─ compression/encryption handlers
                           └─ ViaVersion ProtocolPipelineImpl
                                ├─ BaseProtocol
                                ├─ BedrockBaseProtocol
                                └─ BedrockProtocol (local ViaBedrock 0.0.6)
                                     ├─ packet registrations (JoinPackets, ChatPackets, ...)
                                     ├─ Bedrock-to-Java translation
                                     └─ UserConnection stored objects
                                          ├─ GameSessionStorage
                                          ├─ ClientSettingsStorage
                                          ├─ BlobCache
                                          ├─ PacketSyncStorage
                                          ├─ ChannelStorage
                                          ├─ PlayerListStorage
                                          ├─ ScoreboardTracker
                                          ├─ InventoryTracker
                                          └─ JoinGameDataTracker (added by VFP mixin)
    └─ Java clientbound/serverbound packet flow back through the same layers
```

In plain terms: Minecraft and its Netty channel expect Java Edition packets. ViaFabricPlus inserts a ViaVersion translation pipeline into that channel. ViaBedrock understands Bedrock packets and translates them into Java 1.20.3/1.20.4-style packets. Because Bedrock servers speak RakNet over UDP instead of Java's TCP framing, ViaFabricPlus also swaps Minecraft's Netty channel factory for a RakNet UDP channel factory and configures RakNet options. Mixins bridge the gaps between Minecraft/ViaFabricPlus and the bundled ViaBedrock classes.

### 5.2 Key components

| Component | Files / locations | Responsibility |
|---|---|---|
| Minecraft client connection hook | `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/injection/mixin/base/connect/MixinClientConnection.java` | Swaps the Netty bootstrap to `RakChannelFactory.client(...)` for `bedrockLatest`, manually invokes `channelActive` on registration for Bedrock, handles Bedrock status pings via `PingEncapsulationCodec`, and tracks the target protocol version on the connection. |
| Via pipeline injection | `ProtocolTranslator.java` (`injectViaPipeline`, lines 128–149) | Sets RakNet options when the target is `bedrockLatest` (`RAK_PROTOCOL_VERSION=11`, connect timeout 4000 ms, session timeout 30000 ms, random `RAK_GUID`), creates `UserConnectionImpl(channel, true)`, installs `ProtocolPipelineImpl`, and adds `ViaFabricPlusVLLegacyPipeline`. |
| Dummy pipeline | `ProtocolTranslator.createDummyUserConnection` (lines 205–228) | Creates a `UserConnection` backed by `NoPacketSendChannel`, adds each protocol in the path, and calls `protocol.init(user)`. This is used for simulated packets and explains some extra stored-object initialization traces. |
| ViaLoader pipeline subclass | `protocoltranslator/netty/ViaFabricPlusVLLegacyPipeline.java` | Extends `VLLegacyPipeline`, overrides handler names and `createViaDecoder()` to use `ViaFabricPlusViaDecoder`, and contains a compatibility workaround for Krypton compression reorder events. |
| Decoder subclass | `protocoltranslator/netty/ViaFabricPlusViaDecoder.java` | Reads the `ignorePacketTranslationErrors` setting. The default option is index 0 (`kick`), so exceptions from `ViaDecoder.channelRead` propagate instead of being swallowed. This is why the `ClassCastException` closes the Netty channel. |
| ViaVersion pipeline / connection | ViaVersion `ProtocolPipelineImpl`, `UserConnectionImpl`, `ConnectionManagerImpl` (bundled in `viaversion-common-4.10.3-SNAPSHOT.jar`) | Owns stored objects, protocol transformations, packet wrapper transforms, and disconnect cleanup. The close future triggers `ConnectionManagerImpl.onDisconnect`, which calls `UserConnectionImpl.clearStoredObjects`. |
| Bedrock base protocol | `BedrockProtocol.transform`, `BedrockBaseProtocol.java` | Establishes Bedrock state/version handshake and packet mapping flow. `BedrockProtocol.transform` filters clientbound packets before `PLAY`: only packets in `BEFORE_PLAY_STATE_WHITELIST` (plus login-state whitelist) are processed; other packets are cancelled with "Received packet ... outside PLAY state. Ignoring it." |
| Bedrock protocol/storage init | `BedrockProtocol.init` (around lines 136–159) | Creates `ClientSettingsStorage`, `GameSessionStorage`, `BlobCache`, `PacketSyncStorage`, `ChannelStorage`, `PlayerListStorage`, `ScoreboardTracker`, and `InventoryTracker`, with `JbDiag` entry/exit/error logging. |
| Tracker injection | VFP `MixinBedrockProtocol.java` | Injects into `BedrockProtocol.init` at `RETURN` and calls `user.put(new JoinGameDataTracker(user))`. |
| Join packet translation | `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/JoinPackets.java` | Registers Bedrock `START_GAME` and related packets. The `START_GAME` `CONFIGURATION` handler is compiled to `lambda$register$8` and reads the entire Bedrock start-game payload. |
| VFP join-data mixin | VFP `MixinJoinPackets.java` | Redirects specific `PacketWrapper.read` calls inside `JoinPackets.lambda$register$8` to record world seed, level ID, and enchantment seed in `JoinGameDataTracker`. This is the location of the primary bug. |
| Command packet translation and storage | `ChatPackets.java`, `CommandsStorage.java` | Handles `AVAILABLE_COMMANDS`. In `CONFIGURATION`, it reads `COMMAND_DATA_ARRAY`, constructs `CommandsStorage`, and cancels the original packet. `CommandsStorage` builds a Brigadier command tree using `GameSessionStorage.areCommandsEnabled()`. |
| Netty pipeline provider | `ViaFabricPlusNettyPipelineProvider.java` | Enables ViaBedrock compression before the `"splitter"` handler and AES encryption after the Bedrock frame-encapsulation handler; uses ViaLoader/ViaBedrock codecs. |
| Resource-pack HTTP server | `ViaBedrock-1.20.70/.../api/http/ResourcePackHttpServer.java` | Uses Netty `HttpServerCodec` to serve Bedrock resource packs to the local client. This is why `netty-codec-http` must be present and version-compatible. |
| Diagnostics | `ViaBedrock-1.20.70/.../api/JbDiag.java` and additions in `BedrockProtocol`, `GameSessionStorage`, `ChatPackets` | Logs pipeline/user/storage snapshots, init/creation/removal, and packet-handler entry points. It is intentionally preserved and must not be removed during debugging. |

### 5.3 How Mixins fit into this architecture

Mixin modifies compiled Java classes at runtime. `MixinJoinPackets` targets `JoinPackets` with `remap = false` and redirects calls to `PacketWrapper.read(Type)` using **ordinal numbers**. Ordinals count occurrences of the matching bytecode call inside the target method. Mixin does not verify that the ordinal still refers to a read of the intended Bedrock field; it simply intercepts the Nth matching call. This makes ordinal-based redirects fragile when the targeted dependency changes between versions. A one-call shift can redirect a mixin to a different data type without any compile-time error.

---

## 6. Connection Lifecycle

### 6.1 Expected lifecycle for a Bedrock connection

1. Minecraft creates a `ClientConnection` and Netty bootstrap.
2. `MixinClientConnection` sees the target protocol version is Bedrock and replaces the channel factory with RakNet UDP (`RakChannelFactory.client(...)`).
3. `ProtocolTranslator.injectViaPipeline` sets RakNet options, creates `UserConnectionImpl`, creates the ViaVersion protocol pipeline, and appends `ViaFabricPlusVLLegacyPipeline`.
4. During RakNet offline handshake, `RakClientOfflineHandler` exchanges Open Connection Request/Reply packets and negotiates MTU.
5. After RakNet connects, ViaLoader/ViaVersion run BaseProtocol, BedrockBaseProtocol, and BedrockProtocol.
6. `BedrockProtocol.init` installs per-connection storage objects, and `MixinBedrockProtocol` adds `JoinGameDataTracker`.
7. Bedrock login/configuration packets are translated. `START_GAME` causes ViaBedrock to switch the connection into play/configuration translation and construct the Java join-game flow.
8. On normal disconnect, the channel closes; ViaVersion's disconnect listener calls `clearStoredObjects`; each storage object's `onRemove` diagnostics run.
9. On translation errors, the default VFP decoder setting (`kick`) propagates the exception; Netty's pipeline invokes `exceptionCaught`, and the connection is closed.

### 6.2 Observed timeline from `latest.log`

| Time (2026-12-20) | Event | Evidence |
|---|---|---|
| 19:20:25–19:20:26 | Multiple `UserConnection`/pipeline initializations create `GameSessionStorage` objects during connection/probe attempts. | `latest.log` lines 434–802 (`JB-DIAG` init/creation logs). Multiple instances exist; the failing real connection is not the first created storage object. |
| 19:20:28 | Client initiates connection to `cousins786.aternos.me:30260`. | `latest.log` line ~804. |
| 19:20:29 | First connection attempt fails inside RakNet with `IllegalArgumentException: minimumReadableBytes : -8912` while `RakSessionCodec` is ticking in `CONNECTED` state with `channelActive=false`. | `latest.log` lines 782–810. The subsequent server-connector error is `DefaultPromise$LeanCancellationException`. |
| 19:20:31–19:20:32 | Retry succeeds through RakNet setup. The real ViaBedrock pipeline initializes and creates `GameSessionStorage@77bf4671` at line 1023. | `latest.log` lines 847–1023. |
| 19:20:32 | Authentication warning: `Could not get Bedrock account. Joining online mode servers will not work!` | `latest.log` line 980. This is a warning, not the disconnect cause, because connection setup continues. |
| 19:20:41 | Bedrock `START_GAME` packet reaches the `JoinPackets.lambda$register$8` transition. The mixin redirect at ordinal 64 reads `BlockProperties[]` instead of the `VAR_INT` enchantment seed and casts it to `Integer`, throwing `ClassCastException`. | `latest.log` lines 1112–1122. The logged label says `IN REMAP OF ADD_PLAYER (0x0B)`, but the stack trace and `JoinPackets` source identify the failing code as the `START_GAME` CONFIGURATION transition (`START_GAME` is id 11 = `0x0B`; `ADD_PLAYER` is id 12 = `0x0C`). |
| 19:20:41 | The exception propagates through `ViaDecoder` and `ViaFabricPlusViaDecoder` (default mode 0 does not catch it). Netty closes the channel. | `latest.log` lines 1112–1235. |
| 19:20:41 | ViaVersion's channel close listener calls `ConnectionManagerImpl.onDisconnect` → `UserConnection.clearStoredObjects` → `GameSessionStorage.onRemove`, logging `GameSessionStorage REMOVED GameSessionStorage@77bf4671`. | `latest.log` line 1235 and following stack trace. |
| 19:20:41 | While teardown is underway, already-buffered inbound frames are still decoded. Bedrock protocol state is still CONFIGURATION, so play-state packets are warned/cancelled as "outside PLAY state". | `latest.log` lines 1401–1424; warnings for `PLAYER_LIST`, `SET_TIME`, `CRAFTING_DATA`, etc. |
| 19:20:41 | `AVAILABLE_COMMANDS(CONFIG)` runs with `hasGameSession=false`, `channelOpen=false`, `stored=[]`, constructs `CommandsStorage`, and throws `NullPointerException` in `CommandsStorage.buildCommandTree` because `gameSession` is null. | `latest.log` around lines 1425–1431; stack shows `CommandsStorage.java:189`, `ChatPackets.java:184`. |

### 6.3 Why the logged packet name is confusing

The log line says:

```text
ERROR IN BedrockProtocol IN REMAP OF ADD_PLAYER (0x0B)
```

However:

- `MinecraftPacketIds.StartGame` is `11` (`0x0B`).
- `MinecraftPacketIds.AddPlayer` is `12` (`0x0C`).
- The stack trace points directly at `JoinPackets.redirect$eaf000$viafabricplus$trackEnchantmentSeed` and `JoinPackets.lambda$register$8`.
- In the local `JoinPackets.java`, `lambda$register$8` is the `registerClientboundTransition(ClientboundBedrockPackets.START_GAME, State.CONFIGURATION, ...)` startup reader. Line 316 is the `BLOCK_PROPERTIES_ARRAY` read, immediately after line 315's enchantment seed read.

Therefore the failing packet is the `START_GAME` configuration transition, and the `ADD_PLAYER (0x0B)` text is a misleading diagnostic label (the numeric `0x0B` and name `ADD_PLAYER` are inconsistent with each other). This does not change the root-cause conclusion.

### 6.4 Auth warning timing

The authentication warning occurs at 19:20:32, nine seconds before the `START_GAME` failure. If authentication had blocked the connection, the failure would have happened during login/authentication before the server sent `START_GAME`. The server did proceed to send startup/configuration packets, so the immediate disconnect is the translation exception.

---

## 7. RakNet Failure Analysis

### 7.1 Observed error

From `latest.log` lines 782–802:

```text
[19:20:29] [Netty Epoll Client IO #0/ERROR]:
[cousins786.aternos.me/...:30260] Error while ticking RakSessionCodec
state=CONNECTED channelActive=false

java.lang.IllegalArgumentException: minimumReadableBytes : -8912 (expected: >= 0)
    at io.netty.util.internal.ObjectUtil.checkPositiveOrZero(...)
    at io.netty.buffer.AbstractByteBuf.checkReadableBytes(...)
    at io.netty.buffer.AbstractByteBuf.readSlice(...)
    at org.cloudburstmc.netty.handler.codec.raknet.common.RakSessionCodec
        .createEncapsulated(RakSessionCodec.java:720)
    at ...RakSessionCodec.send(RakSessionCodec.java:266)
    at ...RakSessionCodec.write(RakSessionCodec.java:210)
    at ...RakSessionCodec.onTick(RakSessionCodec.java:465)
    ...
```

The next error is the server connector failure (`DefaultPromise$LeanCancellationException`), because the channel's connect promise was cancelled when the RakNet session tick failed.

### 7.2 Exact arithmetic and call chain

The error is not caused by trying to read a giant packet. It is caused by a **negative computed slice length**.

1. `RakClientOfflineHandler.onOpenConnectionReply1` (in the RakNet dependency) reads the server's MTU field with a **signed** `ByteBuf.readShort()` at bytecode line 171 and immediately stores that value as `RAK_MTU` in the channel configuration.
2. `RakClientOfflineHandler.onOpenConnectionReply2` likewise reads a signed `short` at bytecode line 187 and stores it as `RAK_MTU` at line 194.
3. `RakSessionCodec.getMtu()` computes:

   ```text
   getMtu() = channelConfig.getMtu() - 8 - (remoteAddress is IPv6 ? 40 : 20)
   ```

   For IPv4 this is `RAK_MTU - 28`; for IPv6 it is `RAK_MTU - 48`.
4. `RakSessionCodec.createEncapsulated` computes:

   ```text
   maxSize = getMtu() - 28 - 4 = getMtu() - 32
   ```

   Combined for IPv4:

   ```text
   maxSize = RAK_MTU - 60
   ```

5. It then calls `content.readSlice(Math.min(maxSize, content.readableBytes()))`. When `maxSize` is negative, Netty throws `IllegalArgumentException: minimumReadableBytes : <negative> (expected: >= 0)`.

For the observed `-8912` error:

```text
maxSize        = -8912
RAK_MTU        = -8912 + 60 = -8852
```

A normal IPv4 MTU such as 1400 would produce `maxSize = 1340`, not a negative number. The logged `state=CONNECTED` with `channelActive=false` indicates the session handler had reached the connected state and was trying to flush/tick queued data but had a corrupt/negative configured MTU.

### 7.3 Evidence across archived logs

The same failure appears intermittently on first connection attempts in multiple historical logs:

- `latest.log`: `-8912` on the 19:20:28 attempt; the retry at 19:20:31 reached `START_GAME`.
- Archived `2026-12-20-7.log.gz` around 17:16:13: `-18330` to `cousins786.aternos.me`.
- Archived logs also show `-14592` and `-6193` on other attempts/connections.

The negative values vary per attempt and server/connection. This is consistent with parsing a malformed, unexpected, misaligned, or otherwise non-standard initial UDP reply as a signed 16-bit MTU, rather than with a constant client-side configuration error. Both the older and newer `netty-transport-raknet-1.0.0.CR3-SNAPSHOT` jars contain the same signed-read logic (only line numbers differ due to jar rebuilds).

### 7.4 Classification and impact

- **Confirmed defect occurrence:** `RakClientOfflineHandler` does not validate the signed value before setting `RAK_MTU`; `RakSessionCodec` later performs arithmetic on it and requests a negative slice.
- **Confirmed behavior:** the failure is intermittent; after a failed first handshake, a manual retry usually completes the RakNet handshake and reaches Bedrock packet translation.
- **Not the cause of the 19:20:41 disconnect:** the 19:20:41 failure happened on a later, successfully established connection during Bedrock `START_GAME` translation. Even if the RakNet MTU bug were fixed, the mixin `ClassCastException` would still disconnect at `START_GAME`.
- **Root cause of the negative signed value is unresolved:** it could be a server/proxy reply quirk (the target is an Aternos server), a malformed or unexpected offline-handshake packet being interpreted in the wrong state, an alignment/field-layout issue, or another transport bug. A raw packet capture and a handshake test against a controlled Bedrock server are needed before deciding whether the right fix is a RakNet dependency update, a validation patch, or retry handling.

This issue should be tracked separately so it is not conflated with the primary translation bug. It should not motivate a rewrite of RakNet or broad dependency upgrades without evidence.

---

## 8. Storage Lifecycle Failure

### 8.1 Normal storage lifecycle

ViaVersion's `UserConnection` holds `StorableObject` instances that live for the duration of a protocol connection:

- `BedrockProtocol.init(user)` creates:
  - `ClientSettingsStorage`
  - `GameSessionStorage`
  - `BlobCache`
  - `PacketSyncStorage`
  - `ChannelStorage`
  - `PlayerListStorage`
  - `ScoreboardTracker`
  - `InventoryTracker`
- `MixinBedrockProtocol` injects `JoinGameDataTracker` after `BedrockProtocol.init`.
- On disconnect, the Netty channel close future triggers ViaVersion's `ConnectionManagerImpl.onDisconnect`, which calls `UserConnection.clearStoredObjects`, invoking each object's `onRemove()` method.

`GameSessionStorage.onRemove()` currently contains only `JbDiag` diagnostics. It is not the cause of a disconnect; it is teardown evidence added to understand the lifecycle.

### 8.2 What happened at 19:20:41

1. The `START_GAME` translation exception propagated out of `ViaDecoder` because `ViaFabricPlusViaDecoder` default mode 0 (`kick`) does not catch it.
2. Netty's channel exception handling closed the channel.
3. The channel close future triggered ViaVersion disconnect cleanup:
   - `ConnectionManagerImpl.onDisconnect` (ViaVersion line 76)
   - `UserConnectionImpl.clearStoredObjects` (ViaVersion line 146)
   - `GameSessionStorage.onRemove` (local ViaBedrock line 68)
4. `JbDiag` logged:

   ```text
   GameSessionStorage REMOVED GameSessionStorage@77bf4671
   ```

   at `latest.log` line 1235, with a `removed-by` stack trace pointing at `clearStoredObjects`. This storage was the one created for the real connection at `latest.log` line 1023 (`GameSessionStorage@77bf4671`).
5. Inbound frames that had already been parsed/scheduled in the pipeline continued through the decoder after the close:
   - Many play-state packets were rejected/cancelled with warnings such as `Received packet PLAYER_LIST outside PLAY state. Ignoring it.`
   - Then `AVAILABLE_COMMANDS(CONFIG)` arrived. Its handler at `ChatPackets.java:179–191` read `COMMAND_DATA_ARRAY`, created `new CommandsStorage(wrapper.user(), commands)`, and cancelled the wrapper.
   - `CommandsStorage` construction called `buildCommandTree()` at `CommandsStorage.java:186–189`.
   - `this.getUser().get(GameSessionStorage.class)` returned `null` because storage cleanup had already removed it.
   - Line 189 dereferenced `gameSession.areCommandsEnabled()` and threw:

   ```text
   NullPointerException: Cannot invoke
   "GameSessionStorage.areCommandsEnabled()" because "gameSession" is null
   ```

   The `JB-DIAG` line immediately before it showed `hasGameSession=false channelOpen=false stored=[]`.

### 8.3 Why the NPE is secondary

The NPE is a **downstream symptom** of the channel closing during the primary translation failure and of post-close packet decoding still reaching handlers. The storage was only removed because the primary `ClassCastException` closed the channel. Fixing the NPE with a null check or suppressing translation exceptions would hide the real packet-translation failure and allow invalid state to continue. The correct primary fix is to make the `START_GAME` translation succeed; lifecycle behavior should be rechecked afterward.

The diagnostic instrumentation in `GameSessionStorage` and `JbDiag` is valuable for proving this sequence and must be preserved.

---

## 9. Authentication Status

### 9.1 Configuration state

File inspected:

```text
~/.local/share/FreesmLauncher/instances/1.20.4/minecraft/config/viafabricplus/accounts.json
```

Observed:

- File exists.
- Size: 2 bytes.
- Valid JSON object with zero top-level keys.
- Contains no Bedrock account data; no tokens or credentials are exposed in this report.

### 9.2 Code path in ViaFabricPlus

In `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/injection/mixin/fixes/minecraft/screen/MixinConnectScreen_1.java`:

- Around line 105, `MixinConnectScreen_1` calls:

  ```java
  ViaFabricPlus.global().getSaveManager().getAccountsSave()
      .refreshAndGetBedrockAccount();
  ```

- `AccountsSave.refreshAndGetBedrockAccount()` (in `save/impl/AccountsSave.java`) returns `null` when no stored Bedrock account is available.
- When it returns `null`, the mixin logs:

  ```text
  Could not get Bedrock account. Joining online mode servers will not work!
  ```

  and does not attach `AuthChainData` to the `UserConnection`.
- When an account exists, the mixin builds `AuthChainData` from the account's Mojang chain, identity JWT, public/private key, device ID, and PlayFab ID (the values themselves must never be logged or placed in reports).

The warning appears in `latest.log` at line 980 and was also present in earlier archived connection attempts. The log contains no "Failed to read bedrock account" or token/credential exposure.

### 9.3 Impact on the current failure

The current Aternos target still proceeded to Bedrock `START_GAME`, so the absence of a Bedrock account did not prevent this server from getting to game-join translation. The target appears to accept unauthenticated/offline-style joins, or otherwise does not require the missing chain in this path. Authentication would matter for **online-mode Bedrock servers**, which require a valid Bedrock account chain. It is a real configuration limitation, but not the cause of the `ClassCastException` or the observed disconnect.

---

## 10. Bedrock 1.20.73 Compatibility

### 10.1 Protocol facts

| Bedrock version | Protocol ID | Local source/support |
|---|---:|---|
| `1.20.70` | 662 | `ViaBedrock-1.20.70` / `0.0.6-SNAPSHOT` (`BEDROCK_VERSION_NAME="1.20.70"`, `BEDROCK_PROTOCOL_VERSION=662`) |
| `1.20.71` | 662 | Same protocol ID as 1.20.70 |
| `1.20.72` | 662 | Same protocol ID as 1.20.70 |
| `1.20.73` | 662 | Same protocol ID as 1.20.70; compatible at the protocol-number level with 0.0.6 |
| `1.20.80` | 671 | Cached `ViaBedrock 0.0.7-SNAPSHOT` (`BEDROCK_VERSION_NAME="1.20.80"`); original VFP README advertises Bedrock 1.20.80 |
| `1.20.81` | 671 | Same protocol ID as 1.20.80 |
| `1.26.70` | 2259 | Latest upstream `ViaBedrock 0.0.33-SNAPSHOT`; not the target of this 1.20.4/VFP 3.1.1 workspace |

### 10.2 Correcting the premise

The working assumption that "Bedrock 1.20.73 needs protocol 671 / ViaBedrock 0.0.7" is not correct:

- Protocol `671` corresponds to Bedrock `1.20.80`/`1.20.81`.
- Protocol `662` covers `1.20.70` through `1.20.73` in the public protocol table.
- `ViaBedrock 0.0.6-SNAPSHOT` is built for `1.20.70`/`662` and therefore matches the protocol ID of a 1.20.73 server.
- `ViaBedrock 0.0.7-SNAPSHOT` is built for `1.20.80`/`671`. It is the version that the original `ViaFabricPlus` build and its `MixinJoinPackets` ordinals were written against, but it is not the protocol-671 prerequisite for 1.20.73 because 1.20.73 does not use 671.

### 10.3 Why the log says "Bedrock 1.20.70 (662)"

The logs show `serverVer=Bedrock 1.20.70 (662)` because ViaFabricPlus obtains that display value from the bundled ViaBedrock protocol version constant (`ViaBedrock-1.20.70/.../ProtocolConstants.java`). It identifies the translator target version, not a live version negotiation result from the remote server. Thus connecting to a 1.20.73 server through 0.0.6 still displays `1.20.70 (662)` in diagnostics.

### 10.4 Compatibility caveat

Protocol ID equality is necessary but not sufficient for complete compatibility. Even when 1.20.71–1.20.73 keep protocol 662, a server can send updated data (block registries, item data, resource packs, command data, or packet edge cases) that stresses ViaBedrock 0.0.6 differently from the original 1.20.70 target. After fixing the mixin mismatch, the client should be tested through login, configuration, resource-pack transfer, command tree building, chunk/world join, movement, and inventory before declaring full 1.20.73 support. But the current disconnect happens before that broader compatibility can be evaluated, and it is caused by the local `MixinJoinPackets` version mismatch, not by protocol 662 versus 671.

---

## 11. Root Causes (Classified)

| # | Classification | Confidence | Evidence | Impact / relation to disconnection |
|---:|---|---|---|---|
| 1 | **Primary blocking root cause:** Mixin ordinal contract mismatch between VFP `MixinJoinPackets` and bundled `ViaBedrock 0.0.6-SNAPSHOT` | Confirmed / high | Bytecode comparison: 0.0.6 `lambda$register$8` has 75 `PacketWrapper.read` calls; 0.0.7 has 76. 0.0.6 ordinal 64 is `BLOCK_PROPERTIES_ARRAY` at source line 316; 0.0.7 ordinal 64 is `VAR_INT` enchantment seed. Runtime stack shows `ClassCastException` at `redirect$...trackEnchantmentSeed` / `JoinPackets.java:316`. | Direct cause of channel close at 19:20:41 during `START_GAME` translation. Also ordinal 56 silently records level name instead of level ID in the 0.0.6 target (0.0.6 ordinal 55 is level ID). |
| 2 | **Downstream/secondary:** Post-close packet decoding + `CommandsStorage.buildCommandTree` NPE | Confirmed / high | `GameSessionStorage REMOVED` at line 1235 via `clearStoredObjects`; later `AVAILABLE_COMMANDS(CONFIG)` log shows `hasGameSession=false channelOpen=false`; NPE at `CommandsStorage.java:189`, called from `ChatPackets.java:184`. | Symptom of primary channel closure and storage teardown. Not the cause of the initial disconnect; fixing this alone would not make the connection work. |
| 3 | **Separate intermittent transport defect:** RakNet signed MTU read leads to negative `minimumReadableBytes` | Occurrence confirmed; upstream cause unknown | `RakClientOfflineHandler` uses `readShort()` and stores directly as `RAK_MTU`; `RakSessionCodec` computes `RAK_MTU - 60`; log negative values `-8912`, `-14592`, `-6193`, `-18330`; retry generally succeeds. | Causes intermittent first-attempt connection failure before Bedrock login. Separate from 19:20:41 disconnect; should be investigated without rewriting RakNet hastily. |
| 4 | **Configuration/auth limitation:** no stored Bedrock account (`accounts.json` empty) | Confirmed / high | `accounts.json` is a 2-byte empty JSON object; `MixinConnectScreen_1` calls `refreshAndGetBedrockAccount()`, logs warning at line 980, omits `AuthChainData`. | Blocks online-mode servers. Not the current disconnect cause because the Aternos connection reached `START_GAME`. |
| 5 | **Dependency/packaging hygiene:** Netty codec version mismatch, stale duplicate processed jars, and original jar missing codec-http | Confirmed observations; latent risk | Built test jar embeds `netty-codec-http-4.1.109.Final` while runtime core is `4.1.97.Final`; build.gradle requested 4.1.97. Original VFP jar lacks codec-http, and archived log 4 showed `NoClassDefFoundError: HttpServerCodec`. Multiple ViaBedrock 0.0.6 and RakNet processed jars exist. | Did not directly cause the current `ClassCastException`, but can cause classpath ambiguity, future `NoClassDefFoundError`/linkage errors, and misleading debugging. Should be cleaned up only under developer review. |
| 6 | **Compatibility/doc mismatch:** premise that 1.20.73 requires protocol 671 / 0.0.7 | Confirmed / high | Public Bedrock protocol tables: 1.20.73 = 662; 1.20.80/81 = 671. `ViaBedrock-1.20.70` constant is 1.20.70/662; cached 0.0.7 constant is 1.20.80/671. | Not the cause of the current crash. Corrects the version-selection strategy: 0.0.6 is the protocol-662 candidate for 1.20.73, while VFP's mixins must match whichever ViaBedrock version is bundled. |
| 7 | **Potential silent bug from same ordinal mismatch:** level-ID tracker receives the wrong string | Confirmed mechanism; downstream effect not yet tested | 0.0.6 ordinal 56 is `STRING` level name at source line 308; 0.0.7 ordinal 56 is level ID. VFP `trackLevelId` uses ordinal 56. | Does not crash, but stores the wrong value in `JoinGameDataTracker.levelId`. Should be corrected with the primary fix and verified after login. |

### 11.1 Bytecode-level ordinal comparison

The comparison was performed against the actual jars used/expected by the workspace:

- `0.0.6-SNAPSHOT`: `ViaBedrock-1.20.70/build/libs/ViaBedrock-0.0.6-SNAPSHOT.jar` / corresponding Maven local artifact
- `0.0.7-SNAPSHOT`: `~/.gradle/caches/modules-2/files-2.1/net.raphimc/ViaBedrock/0.0.7-SNAPSHOT/.../ViaBedrock-0.0.7-SNAPSHOT.jar`

Inside `JoinPackets.lambda$register$8`:

| Read ordinal | `ViaBedrock 0.0.6-SNAPSHOT` (75 reads total) | `ViaBedrock 0.0.7-SNAPSHOT` (76 reads total) | VFP redirect in `MixinJoinPackets` |
|---:|---|---|---|
| 5 | `LONG_LE` seed, source line 255 | `LONG_LE` seed, source line 257 | `trackWorldSeed` (correct for both) |
| 55 | `STRING` level ID, source line 307 | boolean/other read (not targeted) | Not targeted |
| 56 | `STRING` level name, source line 308 | `STRING` level ID, source line 310 | `trackLevelId` (wrong for 0.0.6; correct for 0.0.7) |
| 63 | `VAR_INT` enchantment seed, source line 315 | `LONG_LE` current tick/other read | Not targeted |
| 64 | `BLOCK_PROPERTIES_ARRAY`, source line 316 | `VAR_INT` enchantment seed, source line 318 | `trackEnchantmentSeed` (wrong for 0.0.6; correct for 0.0.7) |
| 65 | `ITEM_ENTRY_ARRAY`, source line 317 | `BLOCK_PROPERTIES_ARRAY`, source line 319 | Not targeted |

The extra read in 0.0.7 occurs before the level-ID read and shifts the level-ID and later ordinals upward by one. The VFP mixin was compiled with ordinals intended for the 76-read 0.0.7 method, but applied at runtime to the 75-read 0.0.6 method.

### 11.2 What is not the root cause

- **Not account credential/token corruption:** no credentials are present in this report; `accounts.json` is simply empty.
- **Not proof that ViaVersion 4.10.3-SNAPSHOT is incompatible:** the stack trace reaches the ViaBedrock packet handler normally and fails in the mixin redirect.
- **Not a general Bedrock 1.20.73 protocol mismatch:** 1.20.73 is protocol 662, matching the local 0.0.6 source target.
- **Not the `minimumReadableBytes` error for the 19:20:41 disconnect:** that happened on the earlier attempt; the later attempt had a connected RakNet session and reached `START_GAME`.
- **Not the `CommandsStorage` NPE as an independent primary bug:** it only occurs after the channel has already closed and storage has been cleared.
- **Not a reason to remove `JbDiag`:** the diagnostics are precisely what made the lifecycle and exception sequence observable.

---

## 12. Recommended Fixes (Detailed)

**All recommendations below are proposals for developer review. No code or configuration has been changed. Do not implement fixes until the developer has reviewed the findings and chosen the target compatibility strategy. Preserve `JbDiag` and all existing files.**

### Fix 1 (P0, primary): Align `MixinJoinPackets` ordinals with the ViaBedrock version actually bundled

- **File(s) / method(s):**
  - `ViaFabricPlus-test-viabedrock-1.20.70/src/main/java/de/florianmichael/viafabricplus/injection/mixin/viabedrock/MixinJoinPackets.java`
  - Methods: `trackWorldSeed`, `trackLevelId`, `trackEnchantmentSeed`
  - Related build/version files: `ViaFabricPlus-test-viabedrock-1.20.70/gradle.properties` (`viabedrock_version=0.0.6-SNAPSHOT`) and `ViaFabricPlus-test-viabedrock-1.20.70/build.gradle`.
  - The original `ViaFabricPlus` source tree is identical to the test source tree but its `gradle.properties` uses `0.0.7-SNAPSHOT`; do not blindly edit both trees with one set of ordinals.
- **Current behavior:**
  - `MixinJoinPackets` redirects `PacketWrapper.read(Type)` at ordinals `5`, `56`, and `64` inside `JoinPackets.lambda$register$8`.
  - These ordinals match `ViaBedrock 0.0.7-SNAPSHOT` and its 76-read method.
  - The test project bundles `ViaBedrock 0.0.6-SNAPSHOT` whose method has 75 reads. As a result:
    - `trackLevelId` at ordinal `56` reads the level-name string rather than the level-ID string.
    - `trackEnchantmentSeed` at ordinal `64` reads `BLOCK_PROPERTIES_ARRAY` (`BlockProperties[]`) and casts it to `Integer`, throwing `ClassCastException` at `JoinPackets.java:316`.
  - The default decoder error mode (`kick`) propagates this exception and closes the connection.
- **Proposed behavior:**
  - **If staying on `ViaBedrock 0.0.6-SNAPSHOT` for Bedrock 1.20.70–1.20.73 (protocol 662):** update only the test project's `MixinJoinPackets` ordinals to the 0.0.6 bytecode:
    - `trackWorldSeed`: ordinal `5` (unchanged)
    - `trackLevelId`: ordinal `55` (instead of `56`)
    - `trackEnchantmentSeed`: ordinal `63` (instead of `64`)
    - Keep the existing type-compatible casts/reads; verify the redirect parameter descriptors still match the target `read` invocation in the 0.0.6 jar.
  - **If instead choosing `ViaBedrock 0.0.7-SNAPSHOT`:** keep ordinals `5`, `56`, and `64` and explicitly change the test project's ViaBedrock version to `0.0.7-SNAPSHOT`. This path targets Bedrock 1.20.80/protocol 671 and should not be described as a 1.20.73 protocol-671 fix.
  - Pick one coherent pairing (VFP mixin ordinals + bundled ViaBedrock version) rather than mixing a 0.0.7-oriented source tree with a 0.0.6 artifact.
- **Reason:** The exception stack and bytecode comparison prove the ordinal shift is the direct cause of `trackEnchantmentSeed` reading a `BlockProperties[]`. Correcting the ordinal mapping fixes the crash at its source and also fixes the silent level-ID mis-target.
- **Risks / caveats:**
  - Ordinal redirects are brittle. Any future ViaBedrock update can shift them again, possibly silently for same-type reads and fatally for different-type reads.
  - The two VFP source directories are duplicates; editing one without documenting its matching ViaBedrock version creates a maintenance trap.
  - `0.0.6` and `0.0.7` target different Bedrock protocol families (662 versus 671); do not assume changing only the mixin is enough if the dependency version changes.
  - Rebuild and verify the actual bundled jar after any Gradle/Maven resolution change; existing Loom-processed and cached jars can otherwise leave stale classes.
- **Expected result:** `trackEnchantmentSeed` receives the integer from the `VAR_INT` enchantment-seed read; `trackLevelId` receives the actual level ID; the `START_GAME` `CONFIGURATION` handler completes; no `ClassCastException` or immediate channel close during `START_GAME`; the client proceeds to configuration/play translation.
- **Test / verification:**
  1. Inspect the bundled jar's `JoinPackets.lambda$register$8` bytecode and confirm the read ordinals and types (the same Python/bytecode inspection used here is sufficient).
  2. Rebuild `ViaBedrock-1.20.70` and publish locally if needed, rebuild `ViaFabricPlus-test-viabedrock-1.20.70`, and inspect `META-INF/jars/ViaBedrock-*.jar` inside the output jar.
  3. Replace the test mod in a controlled launcher/profile (with developer approval; do not delete existing files).
  4. Connect to the Bedrock 1.20.73 server and check logs for:
     - no `ClassCastException` at `JoinPackets.java:316`;
     - no `GameSessionStorage REMOVED` immediately after `START_GAME`;
     - no post-close `AVAILABLE_COMMANDS` NPE;
     - progress to world join / login success.
  5. If instrumenting temporarily, verify `JoinGameDataTracker` records the expected seed, level ID, and enchantment seed; preserve existing `JbDiag` logging.
  6. Repeat the connection with a known Bedrock 1.20.70 server and, if testing protocol 671, separately with a 1.20.80/0.0.7 pairing.

### Fix 2 (P1, packaging hygiene): Make the nested Netty HTTP codec version consistent with the runtime Netty core

- **File(s) / method(s):**
  - `ViaFabricPlus-test-viabedrock-1.20.70/build.gradle` (the explicit `jij("io.netty:netty-codec-http:4.1.97.Final") { transitive = false }` block and the `jij`/`afterEvaluate` dependency configuration)
  - `ViaBedrock-1.20.70/build.gradle` (`api("io.netty:netty-codec-http:4.1.109.Final") { transitive = false }`) — only if developer decides to align the ViaBedrock artifact itself.
  - `ViaFabricPlus/build.gradle` for the original non-test jar if it is still expected to work without a `NoClassDefFoundError`.
- **Current behavior:**
  - The test build requests `netty-codec-http:4.1.97.Final`, but the built jar embeds `META-INF/jars/netty-codec-http-4.1.109.Final.jar` (668,329 bytes).
  - Runtime Minecraft provides Netty core `4.1.97.Final`; stack traces show `netty-common-4.1.97.Final`, `netty-buffer-4.1.97.Final`, `netty-transport-4.1.97.Final`, `netty-codec-4.1.97.Final`, and `netty-handler-4.1.97.Final`.
  - The original VFP jar has no nested `netty-codec-http` at all; an earlier archived log showed `NoClassDefFoundError: io/netty/handler/codec/http/HttpServerCodec` from `ResourcePackHttpServer` line 57.
- **Proposed behavior:**
  - Resolve the Gradle dependency graph explicitly and make the bundled `netty-codec-http` version match the selected Netty core version (most likely align it to `4.1.97.Final` for Minecraft 1.20.4, assuming binary compatibility with ViaBedrock 0.0.6), or otherwise make **one** deliberate, documented Netty version choice.
  - Investigate why the `afterEvaluate` `jij` resolution includes ViaBedrock's `api netty-codec-http:4.1.109.Final` despite the explicit `4.1.97.Final` request; use proper constraints/exclusions instead of relying on declaration order.
  - Ensure the original `ViaFabricPlus` build also has a codec-http jar if it is intended to support Bedrock resource packs.
- **Reason:** Mixing Netty codec classes from 4.1.109 with core classes from 4.1.97 is a latent classpath/linkage hazard and makes builds non-reproducible. The missing codec in the original jar already caused a real `NoClassDefFoundError`.
- **Risks / caveats:** `netty-codec-http` 4.1.97 may have API differences against ViaBedrock 0.0.6's expectations; verify rather than assuming. Upgrading all Netty components or all dependencies is out of scope and risky for Minecraft 1.20.4. Do not delete existing jars or cache directories as part of this change without explicit developer approval.
- **Expected result:** The test jar contains a single, deliberate `netty-codec-http` version consistent with the runtime Netty core; `ResourcePackHttpServer` starts without `NoClassDefFoundError`; no mixed-version Netty stack frames are observed.
- **Test / verification:**
  1. Inspect the Gradle resolved `jij` configuration (for example via Gradle dependency report in the developer's unrestricted environment).
  2. Build and run `unzip -l ViaFabricPlus-test-viabedrock-1.20.70/build/libs/ViaFabricPlus-3.1.1.jar` and verify nested jars.
  3. Launch the game with resource packs enabled and confirm `ResourcePackHttpServer` binds and serves without codec errors.
  4. Search runtime logs for Netty version lines and verify no `NoClassDefFoundError` or linkage error appears.

### Fix 3 (P2, separate issue): Investigate and validate the RakNet server-reply MTU before changing transport code

- **File(s) / method(s):**
  - Dependency: `org.cloudburstmc.netty:netty-transport-raknet:1.0.0.CR3-SNAPSHOT` (configured in `ViaFabricPlus/build.gradle` and the test project).
  - Methods in the RakNet dependency: `RakClientOfflineHandler.onOpenConnectionReply1` (MTU read at bytecode line 171), `RakClientOfflineHandler.onOpenConnectionReply2` (lines 187–194), and `RakSessionCodec.createEncapsulated` (line 720), `RakSessionCodec.getMtu` (line 889 in the inspected jar).
- **Current behavior:**
  - `onOpenConnectionReply1` reads `readShort()` and immediately sets `RAK_MTU`; `onOpenConnectionReply2` does the same.
  - Negative signed values propagate to `RAK_MTU`, producing a negative `maxSize` (`RAK_MTU - 60` for IPv4) and `IllegalArgumentException: minimumReadableBytes : -8912` (or other negative values) on first attempts.
  - Retry often succeeds, masking the issue.
- **Proposed behavior:**
  - **First, diagnose without rewriting:** capture/log the raw Open Connection Reply datagrams and parsed server address/MTU for a failing first attempt and a succeeding retry, compare against a controlled Bedrock server, and identify whether the server/Aternos reply is malformed, misaligned, or being interpreted in the wrong state.
  - Once the cause is known, choose the narrowest valid fix: test a known-good/pinned `netty-transport-raknet` version, or (if maintaining a small transport patch) validate the MTU at the handshake boundary (read the intended unsigned/range value and reject implausible MTUs with a clear handshake failure/retry rather than setting a negative `RAK_MTU`).
  - Do **not** rewrite RakNet or update all dependencies as a speculative response.
- **Reason:** The stack trace and arithmetic prove `RAK_MTU` is negative at `createEncapsulated`; the logged values vary per attempt. The correct fix depends on whether the server is sending unusual data or the client parser is misreading it, which is currently unknown.
- **Risks / caveats:** Changing RakNet behavior affects every Bedrock connection, including normal servers. A range check could reject a legitimate server if bounds are too strict. A transport patch inside a dependency jar is harder to maintain than pinning a version. This issue is independent of the primary `START_GAME` crash and should not block the P0 mixin fix.
- **Expected result:** First-attempt handshakes either negotiate a valid MTU or fail cleanly with a diagnosable transport error; `minimumReadableBytes` never becomes negative; no regression on connections that already succeed.
- **Test / verification:**
  1. Reproduce repeated first connections to the Aternos target and record raw reply packets/MTU values for failures and successes.
  2. Test against at least one local/known-good Bedrock server.
  3. After a candidate fix, run repeated fresh connections and confirm no negative `minimumReadableBytes` exceptions.
  4. Confirm normal login and resource-pack transfer remain unaffected.

### Fix 4 (P2, configuration): Add a Bedrock account through ViaFabricPlus for online-mode servers

- **File(s) / method(s):**
  - User configuration: `~/.local/share/FreesmLauncher/instances/1.20.4/minecraft/config/viafabricplus/accounts.json` (do not hand-edit or print tokens).
  - Code path: `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/injection/mixin/fixes/minecraft/screen/MixinConnectScreen_1.java` around lines 105–113; `save/impl/AccountsSave.java` `refreshAndGetBedrockAccount()`.
- **Current behavior:**
  - `accounts.json` contains a valid empty JSON object with zero top-level keys.
  - `refreshAndGetBedrockAccount()` returns `null`; VFP logs `Could not get Bedrock account. Joining online mode servers will not work!` and does not attach `AuthChainData`.
- **Proposed behavior:**
  - Use ViaFabricPlus's in-game account/settings UI or launcher flow to sign in to the intended Bedrock/Microsoft account, allowing VFP to store the account normally and attach `AuthChainData` to the connection.
  - Keep credential handling inside VFP/launcher; never log, copy into reports, or commit account tokens.
- **Reason:** Online-mode Bedrock servers require the authentication chain. This is a user configuration action, not a source-code defect in the mixin/ordinal path.
- **Risks / caveats:** Requires valid account credentials and network access to authentication services; stored account data is sensitive. Do not paste its contents into logs or reports. Not required to reproduce the current Aternos `START_GAME` failure.
- **Expected result:** The account warning disappears; `AuthChainData` is present for Bedrock connections; online-mode servers can authenticate. Offline-style servers continue to work.
- **Test / verification:**
  1. Sign in through the supported VFP flow.
  2. Check `latest.log` for absence of the missing-account warning.
  3. Connect to an online-mode Bedrock server if available and verify login; also reconnect to the current target to ensure no regression.
  4. Confirm no credentials appear in logs or the investigation report.

### Fix 5 (P3, secondary only): Handle post-close packet/storage lifecycle only after the primary fix

- **File(s) / method(s):**
  - `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/storage/CommandsStorage.java` `buildCommandTree` line 189
  - `ViaBedrock-1.20.70/src/main/java/net/raphimc/viabedrock/protocol/packets/ChatPackets.java` lines 179–191 (`AVAILABLE_COMMANDS` CONFIGURATION handler)
  - `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/protocoltranslator/netty/ViaFabricPlusViaDecoder.java` (default mode 0 `kick`)
- **Current behavior:**
  - After the channel closes from the primary exception, buffered frames continue to decode. `AVAILABLE_COMMANDS` creates `CommandsStorage` after `GameSessionStorage` has been removed, causing the null dereference at line 189.
  - The `JB-DIAG` line at `latest.log` line 1425 shows `channelOpen=false`, `hasGameSession=false`, `stored=[]` immediately before the NPE.
- **Proposed behavior:**
  - Do **not** add a blanket null check or suppress/ignore translation exceptions as the first response; that would mask real packet-translation errors and leave invalid session state.
  - First apply Fix 1 and verify whether the secondary NPE disappears naturally because the connection no longer closes during `START_GAME`.
  - If post-close decoding still occurs after a genuinely successful fix or during other disconnect scenarios, investigate the Netty/ViaVersion lifecycle ordering and, under developer review, consider stopping further inbound packet processing once the channel/session is closing, while preserving error visibility and `JbDiag` diagnostics.
- **Reason:** The NPE is a consequence of the primary crash and teardown; treating it as the primary bug would misdirect debugging.
- **Risks / caveats:** Suppressing exceptions or adding a defensive null check can hide future protocol errors and produce half-torn-down sessions. Changing decoder lifecycle behavior incorrectly could drop legitimate final packets or interfere with clean disconnects.
- **Expected result:** After Fix 1, no `AVAILABLE_COMMANDS` NPE occurs during normal join. If a disconnect still happens, teardown is clean and does not process invalid play-state packets against cleared storage.
- **Test / verification:**
  1. Repeat the normal join test and verify no post-close warnings/NPE.
  2. Force a disconnect during configuration and during play; inspect logs for storage removal ordering and absence of post-close handler exceptions.
  3. Confirm real packet-translation errors still propagate/log according to the configured VFP setting; do not switch the setting to ignore errors as a workaround.

### Fix 6 (P3, process/reproducibility): Record the target version pairing and add a regression check for mixin ordinals

- **File(s) / method(s):**
  - `ViaFabricPlus-test-viabedrock-1.20.70/gradle.properties` / `build.gradle`
  - `ViaFabricPlus/src/main/java/de/florianmichael/viafabricplus/injection/mixin/viabedrock/MixinJoinPackets.java` and/or its test-project copy
  - Optional developer test script or build check (do not modify or delete existing diagnostics)
- **Current behavior:**
  - The workspace has two near-identical VFP source trees with different `viabedrock_version` values, and the mixin relies on fragile ordinal numbers without a build-time assertion.
  - The README/version assumptions (Bedrock 1.20.80) do not match the local 0.0.6/1.20.70 test build or the 1.20.73 target.
- **Proposed behavior:**
  - Document a single target pairing for each build, for example:
    - `ViaFabricPlus` original: ViaBedrock `0.0.7-SNAPSHOT` / Bedrock 1.20.80 / protocol 671, with ordinals `5/56/64`.
    - `ViaFabricPlus-test-viabedrock-1.20.70`: ViaBedrock `0.0.6-SNAPSHOT` / Bedrock 1.20.70–1.20.73 / protocol 662, with ordinals `5/55/63` if the 0.0.6 alignment is chosen.
  - Add a lightweight developer verification step that inspects the bundled `ViaBedrock` jar's `JoinPackets.lambda$register$8` read ordinal/type table and fails or warns if the mixin ordinals no longer match.
  - Longer term, consider reducing duplicate source trees and/or replacing ordinal-based redirects with a less brittle integration point if feasible; do not broaden this into a general dependency update.
- **Reason:** This bug was a silent version contract mismatch; an explicit pairing plus regression check prevents the same class of failure when jars are rebuilt or snapshots move.
- **Risks / caveats:** Build-check tooling adds maintenance; do not over-engineer or update all dependencies at once. Keep `JbDiag` intact during investigation.
- **Expected result:** A reproducible build where the bundled ViaBedrock version and VFP mixin ordinals are explicitly compatible, with automated or scripted warning if drift occurs.
- **Test / verification:**
  1. Run the verification against both the 0.0.6 and 0.0.7 cached jars and confirm expected ordinal/type mappings.
  2. Perform clean rebuilds in the developer environment and verify jar contents, protocols, and connection tests for the chosen target.
  3. Record the tested Bedrock server version and protocol ID in the test notes.

### 12.1 Explicitly not recommended as a first fix

- Adding a null check in `CommandsStorage.buildCommandTree` to hide the secondary NPE.
- Suppressing exceptions or switching `ignorePacketTranslationErrors` away from the default `kick` mode to mask the real `ClassCastException`.
- Rewriting RakNet, replacing all Netty/Via dependencies, or upgrading the entire workspace to the latest upstream snapshots.
- Removing or disabling `JbDiag`/diagnostic instrumentation.
- Deleting stale mods, processed jars, Maven caches, backups, or Git history without explicit developer approval.

---

## 13. Remaining Unknowns

1. **Exact cause of the RakNet negative signed MTU reply**
   - What packet/bytes are actually being received from the Aternos target on failed first attempts?
   - Is the server/proxy sending a malformed or unexpected reply, or is the client reading the wrong field/state?
   - Does a controlled local Bedrock server ever reproduce the negative value?
   - Resolution: capture raw UDP handshake replies and compare failed versus successful attempts; test against known-good servers and, if approved, a pinned/pached RakNet version.

2. **Why the log prints `ADD_PLAYER (0x0B)` for a `START_GAME` remap error**
   - `StartGame` is ID 11 (`0x0B`) and `AddPlayer` is ID 12 (`0x0C`); the numeric value and name in the log line are inconsistent. The stack trace unambiguously identifies `JoinPackets.lambda$register$8`. The exact logging path that produced the mismatched label has not been fully traced; it is a diagnostic-label issue rather than the cause.

3. **Whether 0.0.6 fully handles a real 1.20.73 server after the mixin fix**
   - Protocol 662 matches, but post-login packet contents, registries, block/item mappings, resource packs, commands, and world data may differ from the 1.20.70 target.
   - Resolution: apply Fix 1 in a developer-approved build and test the full join/world/play flow against the actual 1.20.73 server.

4. **Downstream effect of the silent level-ID mis-target**
   - The ordinal `56` redirect currently stores the level-name string as `levelId` in 0.0.6. Which parts of ViaFabricPlus/ViaBedrock consume `JoinGameDataTracker.levelId` and whether this causes observable world/level behavior issues has not been tested.
   - Resolution: verify the tracker values after Fix 1 and audit consumers of `getLevelId()`.

5. **Origin and impact of stale/duplicate processed jars**
   - Multiple ViaBedrock 0.0.6 processed jars and two RakNet CR3-SNAPSHOT jars remain in `.fabric/processedMods/`. Runtime stack traces identify the active ViaBedrock jar (`4a667596b518b847`) and RakNet jar (`931c0aa8c691e961`), but the exact history/reason for all duplicate jars and whether any launcher/classloader path can load an older copy are not fully established.
   - Resolution: inspect launcher/processed-mod metadata with developer approval; avoid deleting anything during investigation.

6. **Whether the mixed Netty 4.1.109 HTTP codec / 4.1.97 core causes latent failures**
   - The latest run loaded resource packs without another `NoClassDefFoundError`, but binary compatibility across all HTTP server code paths has not been exhaustively tested.
   - Resolution: perform the dependency alignment and targeted resource-pack tests in Fix 2.

7. **Online-mode authentication end-to-end**
   - The current target appears to accept the connection without an auth chain; no online-mode server test has been performed with a signed-in account.
   - Resolution: after user sign-in, test against an online-mode Bedrock server if available.

8. **Fresh build reproducibility in the current environment**
   - Existing artifacts were inspected, but a fresh Gradle build/test could not be rerun in the restricted investigation shell. The developer should reproduce the build in the normal host environment after review.

---

## 14. Development Roadmap

All steps below are for developer review first. No implementation should begin until the target compatibility pairing and fix scope are approved.

### Phase 0 — Decision gate (developer review)

- [ ] Decide the supported target for this branch:
  - **Path A (recommended for Bedrock 1.20.73):** ViaBedrock `0.0.6-SNAPSHOT` / protocol 662 / local `ViaBedrock-1.20.70` source, with VFP test mixins aligned to 0.0.6 ordinals (`5/55/63`).
  - **Path B (if targeting Bedrock 1.20.80/1.20.81):** ViaBedrock `0.0.7-SNAPSHOT` / protocol 671, keeping ordinals `5/56/64` and updating documentation/tests accordingly.
- [ ] Confirm whether to maintain two VFP source trees or consolidate them.
- [ ] Confirm constraints: preserve `JbDiag`, no broad dependency upgrades, no deletion of existing artifacts without approval.

### Phase 1 — Fix the primary translation failure (P0)

- [ ] Apply Fix 1 only to the build/source tree chosen in Phase 0.
- [ ] Verify bundled ViaBedrock jar bytecode ordinal/type mapping.
- [ ] Rebuild ViaBedrock (if needed), rebuild the test ViaFabricPlus jar, and inspect nested jar contents.
- [ ] Install into a controlled launcher profile with developer approval; do not delete old files.
- [ ] Reproduce the connection to the Bedrock 1.20.73 target.
- **Exit criteria:** No `ClassCastException` in `JoinPackets`; `START_GAME` translation completes; connection proceeds beyond configuration; `JbDiag` still functions.

### Phase 2 — Verify full join and secondary lifecycle behavior (P1)

- [ ] Check for absence of post-close `AVAILABLE_COMMANDS` NPE and `outside PLAY state` warnings during a successful join.
- [ ] Inspect `JoinGameDataTracker` seed/levelId/enchantmentSeed values after the mixin fix.
- [ ] Verify resource packs, command tree, chunks, player spawn, movement, and basic interaction with the 1.20.73 server.
- [ ] If secondary lifecycle issues remain after a successful `START_GAME`, investigate Fix 5 under developer review; do not mask errors with null checks.
- **Exit criteria:** Stable play join on the target server, or a new clearly documented protocol/content issue unrelated to the mixin ordinal mismatch.

### Phase 3 — Dependency and packaging cleanup (P1)

- [ ] Apply Fix 2: align nested `netty-codec-http` with the chosen Netty runtime strategy and make Gradle resolution explicit.
- [ ] Verify original VFP build has codec-http if it remains a supported artifact.
- [ ] Audit processed/installed jars with developer approval; document which jar is active and remove duplicates only when explicitly authorized.
- [ ] Add/perform documentation update for the exact tested versions (Bedrock 1.20.73 = 662, not 671).
- **Exit criteria:** Jar contents match declared dependency versions; `ResourcePackHttpServer` works reliably; no classpath ambiguity.

### Phase 4 — RakNet handshake reliability (P2)

- [ ] Capture raw handshake responses for failing first attempts versus successful retries.
- [ ] Compare with a controlled local Bedrock server.
- [ ] Choose a narrow fix: pinned transport version or validated MTU handling, subject to developer review; avoid rewriting RakNet.
- [ ] Run repeated connection tests and verify no negative `minimumReadableBytes`.
- **Exit criteria:** Reliable first-attempt handshake, or clean diagnosable failure without negative slice exceptions; no regression for normal connections.

### Phase 5 — Authentication and long-term regression protection (P2/P3)

- [ ] User signs in through VFP account flow for online-mode server testing (no tokens in logs/reports).
- [ ] Test with an online-mode server if available; confirm account warning disappears.
- [ ] Implement the regression check/documentation proposed in Fix 6.
- [ ] Revisit ordinal-mixin fragility long-term; consider a more robust integration point without expanding scope into a general dependency upgrade.
- **Exit criteria:** Online-mode auth path verified where available; version pairing documented and guarded; repeatable investigation/build process.

### Immediate next action

After developer review, start with **Phase 0 and Phase 1 only**: choose the 0.0.6/protocol-662 path for Bedrock 1.20.73 (recommended) or the 0.0.7/protocol-671 path for Bedrock 1.20.80, then align `MixinJoinPackets` ordinals with the bundled ViaBedrock jar and verify the `START_GAME` path. Do not start with the RakNet, authentication, NPE, or dependency-upgrade workarounds.
