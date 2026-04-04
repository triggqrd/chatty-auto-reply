# Chatty Auto-Reply

Fork of [Chatty](https://chatty.github.io) (v0.28), a Java Twitch chat desktop client. This fork adds an auto-reply system that automatically responds to chat messages matching configurable patterns.

## Build & Run

```bash
./gradlew build          # compile + test
./gradlew shadowJar      # uber JAR (all deps bundled)
java -jar build/libs/Chatty.jar
```

- Java 8+ required (sourceCompatibility = 1.8)
- Gradle 6.5.1 via wrapper
- Main class: `chatty.Chatty`
- Recommended JVM flag: `-Xmx600M`

## Auto-Reply Architecture

The auto-reply feature is the core addition of this fork. Three main classes:

### `src/chatty/AutoReplyManager.java` (~1050 lines)
Configuration layer. Manages profiles, triggers, and persistence. Key model classes (inner):
- **AutoReplyConfig** - root config: profiles list, global cooldown, self-ignore, enabled flag
- **AutoReplyProfile** - named group of triggers (has UUID id)
- **AutoReplyTrigger** - individual rule: pattern, reply text, cooldown, delay range, author whitelist, sequential/random selection, notification/sound settings

Serializes to/from JSON via `SettingsManager`. Settings keys all prefixed `autoReply*`.

### `src/chatty/AutoReplyService.java` (~800 lines)
Runtime engine. Message flow:
1. `handleMessage(User, text, tags)` called on incoming chat
2. Checks master enable, self-ignore
3. For each trigger: match pattern (PLAIN substring or REGEX), check author whitelist, track mention counts in time window, check per-trigger + global cooldowns
4. Select reply (RANDOM or SEQUENTIAL with per-channel state)
5. Schedule dispatch with random delay via `ScheduledExecutorService`
6. On send: update cooldowns, persist sequential progress, fire notification/sound, emit `AutoReplyEvent`

Hardcoded minimum global cooldown: 2 seconds.

### `src/chatty/AutoReplyEvent.java` (~60 lines)
Immutable event record: match time, send time, profile/trigger name, channel, user, reply text.

### UI Components (in `src/chatty/gui/components/`)
- `AutoReplySettings.java` - settings panel (profiles, triggers, global config)
- `AutoReplyLogSidebar.java` - recent activity sidebar
- `AutoReplyLogStore.java` - in-memory log storage
- `AutoReplyLogDialog.java` - log viewer dialog
- `AutoReplyStatusIndicator.java` - enabled/disabled indicator

### Integration Point
`TwitchClient.java` wires it all together - creates the service, passes incoming messages to it, and provides `sendAutoReplyMessage()` for outbound replies.

## Project Structure

```
src/chatty/              # main source
  ├── Chatty.java        # entry point
  ├── TwitchClient.java  # twitch connection + auto-reply wiring
  ├── AutoReply*.java    # auto-reply core (3 files)
  ├── gui/               # Swing UI
  │   ├── components/    # includes auto-reply UI components
  │   └── components/settings/  # settings panels
  ├── util/              # utilities (IRC, API, settings, etc.)
  └── lang/              # localization
build.gradle             # build config (shadow JAR, dependencies)
assets/lib/              # bundled library JARs
```

## Key Dependencies

- JNA 5.12.1 (native access)
- FlatLaf 3.2.5 (modern L&F)
- SLF4J 1.7.36 (logging)
- Java-Websocket (Twitch connection)
- json-simple (JSON parsing)
- JUnit 4.12 (tests)

## Configuration Persistence

All auto-reply config stored as JSON via Chatty's `SettingsManager`. Key settings:
- `autoReplyProfiles` - profile/trigger tree
- `autoReplyActiveProfile` - selected profile UUID
- `autoReplyGlobalCooldown` - seconds between any replies
- `autoReplyEnabled` - master switch
- `autoReplySequentialProgress` - per-channel sequential reply state (keyed `#channel|triggerUUID`)
- `autoReplyLogEntries` - historical log

## Thread Safety

- `CopyOnWriteArrayList` for listeners
- `ConcurrentHashMap` for trigger state
- Synchronized config updates in manager
- Single-thread `ScheduledExecutorService` ("AutoReplyScheduler", daemon) for dispatch

## Upstream Sync

Regularly merges from upstream `chatty/chatty` master. Auto-reply code is additive - it doesn't modify core Chatty files extensively, mainly hooks into `TwitchClient` for message handling.
