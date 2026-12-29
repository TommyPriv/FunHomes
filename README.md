# FunHomes

A standalone homes plugin for FunSMP, built for Paper 26.4.1 and Java 25. SQLite-backed, MiniMessage-branded and designed for Java/Bedrock inventory parity.

## Features
- Named and default homes with world, coordinates and yaw/pitch persistence.
- Configurable limits, teleport cooldown/delay, movement and damage cancellation.
- World allowlist/blocklist, public-home sharing and permission-gated visitor teleport.
- Paginated inventory GUI with teleport, sharing toggle and delete confirmation.
- SQLite storage keyed by player UUID; database work runs asynchronously.
- MiniMessage messages and FunSMP branding.

## Installation
1. Build with Java 25: `mvn -B clean verify`.
2. Copy `target/FunHomes.jar` into the Paper server's `plugins` directory.
3. Restart the server and edit `plugins/FunHomes/config.yml` and `messages.yml`.

## Commands
| Command | Description |
|---|---|
| `/sethome [name]` | Save a home (defaults to `default`). |
| `/home [name]` | Teleport to your default or named home. |
| `/home player:name` | Visit a shared home with `funhomes.visit`. |
| `/homes` | Open the paginated GUI. |
| `/delhome <name>` | Delete a home. |
| `/renamehome <old> <new>` | Rename a home. |
| `/home reload` | Reload configuration and messages. |

In the GUI, left-click teleports, right-click toggles public sharing, shift + left-click opens delete confirmation, and shift + right-click starts a chat-based rename prompt.

## Permissions
| Permission | Default | Purpose |
|---|---|---|
| `funhomes.use` | true | Use homes and GUI. |
| `funhomes.sethome` | true | Create/update homes. |
| `funhomes.delete` | true | Delete and rename homes. |
| `funhomes.visit` | op | Visit homes explicitly shared by their owner. |
| `funhomes.admin` | op | Admin permission group. |
| `funhomes.admin.reload` | op | Reload configuration. |
| `funhomes.limit.<number>` | false | Set an individual home limit; highest matching limit applies. |

## Configuration
- `homes.default-limit`: fallback home count.
- `teleport.cooldown-seconds`, `teleport.delay-seconds`, `teleport.cancel-on-move`, `teleport.cancel-on-damage`.
- `worlds.whitelist` (empty means all worlds) and `worlds.blacklist`.
- `messages.yml`: MiniMessage message templates.
- GUI uses a six-row layout; home items show world, coordinates and sharing status.

## Build
Requires Maven and JDK 25. GitHub Actions runs `mvn -B clean verify` for pushes to `main`/`develop`, pull requests to `main`, and manual dispatch.
