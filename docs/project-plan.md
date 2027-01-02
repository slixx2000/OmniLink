# OmniLink --- Project Plan

> **Working name:** OmniLink\
> **Status:** Initial product and architecture plan\
> **Project type:** Independent open-source Linux--Android
> device-integration ecosystem\
> **Primary desktop target:** Omarchy / Arch Linux\
> **Mobile target:** Android\
> **Protocol:** Independent protocol (working name: OmniLink Protocol /
> OLP)

------------------------------------------------------------------------

## 1. Vision

OmniLink aims to make a Linux computer and an Android phone feel like
parts of one connected computing environment.

It will provide secure local device discovery, pairing, file sharing,
synchronization, remote controls, hardware integration and automation.
Omarchy will be its first-class desktop experience, but the core
platform must remain independent of Omarchy so it can support other
Linux distributions and desktop environments.

### Product principles

1.  Native performance and low resource usage.
2.  Secure, local-first communication.
3.  No mandatory account, cloud service or subscription.
4.  Modular capabilities that users can enable independently.
5.  A reliable background engine separated from the user interface.
6.  Extensible architecture with carefully permissioned plugins.
7.  Omarchy-first integration without Omarchy-only dependencies.

## 2. Product components

### 2.1 Linux desktop application

A native desktop control centre providing:

-   Connected-device dashboard.
-   Device details and permissions.
-   File-transfer management and history.
-   Synchronization settings.
-   Plugin management.
-   Connection and troubleshooting information.
-   Quick actions.

**UI:** Qt Quick (C++ and QML), the way Omarchy's own apps are built; it talks to the daemon over D-Bus with QtDBus and follows the Omarchy theme (chosen 2026-12-07, replacing the proposed GTK4).

**Status (2026-12-07):** the dashboard exists in `desktop/app` (binary `omnilink`): paired phones with connection, battery and clipboard sync, live from the daemon's signals; a phone's detail (id, send a link, unpair); pairing with a countdown, the computer's addresses and an in-app code prompt; the built-in plugins; settings; about; and a clear state when the daemon is not running. It follows the Omarchy theme live and uses OmniLink's own palette elsewhere. Not yet: transfers, per-device permissions beyond what the phone switches, quick actions, translations, and an Arch package (4.5).

### 2.2 Linux background daemon

A persistent user-level service responsible for:

-   Device discovery and connections.
-   Pairing and authentication.
-   Encryption and session management.
-   File transfers and synchronization.
-   Plugin lifecycle and event routing.
-   Local D-Bus API for the desktop interface and integrations.

The daemon must continue operating when the desktop window is closed. It
should run as the logged-in user, not root.

### 2.3 Android companion application

A native Android application providing:

-   Device discovery and pairing.
-   File and link sharing.
-   Clipboard synchronization.
-   Notification forwarding.
-   Media and remote controls.
-   Device status.
-   Camera and microphone streaming in later releases.
-   Custom desktop actions and automation.

**Proposed stack:** Kotlin, Jetpack Compose, coroutines and Flow.

### 2.4 Shared protocol and SDK

The shared protocol defines:

-   Device identity and discovery.
-   Pairing and authentication.
-   Secure sessions.
-   Message envelopes and message types.
-   Capability negotiation.
-   File-transfer sessions.
-   Synchronization events.
-   Remote-control requests.
-   Plugin contracts and versioning.

The protocol schemas are the source of truth for generated Rust and
Kotlin code.

## 3. Functional scope

### 3.1 Core device integration

  -----------------------------------------------------------------------
  Feature                 Description             Priority
  ----------------------- ----------------------- -----------------------
  Device discovery        Automatic local-network MVP
                          discovery               

  Secure pairing          QR/manual discovery and MVP
                          approval on both        
                          devices                 

  Device management       Names, trusted devices, MVP
                          removal and revocation  

  Reconnection            Recover after network   MVP
                          interruption            

  Multiple devices        Support multiple phones MVP
                          and computers           

  Battery status          Show phone battery and  MVP
                          charging state          

  File sharing            Bidirectional file      MVP
                          transfers               

  Clipboard               Text synchronization in MVP
                          both directions         

  Link sharing            Send URLs between       MVP
                          devices                 

  Transfer history        Track recent and active MVP
                          transfers               

  Notifications           Forward Android         Early release
                          notifications to Linux  

  Media control           Control supported       Early release
                          desktop media players   

  Phone finder            Trigger a sound on the  Early release
                          phone                   

  Remote touchpad         Use phone for pointer   Later
                          and gesture input       

  Remote input            Explicitly authorized   Later
                          keyboard and mouse      
                          input                   

  Custom actions          Trigger configured      Early release
                          desktop actions         
  -----------------------------------------------------------------------

### 3.2 Advanced hardware integration

  -----------------------------------------------------------------------
  Feature                 Linux integration       Priority
  ----------------------- ----------------------- -----------------------
  Wireless webcam         V4L2 virtual camera     Later

  Wireless microphone     PipeWire audio source   Later

  Camera streaming        Android camera capture  Later
                          and stream              

  Phone audio routing     Supported desktop audio Later
                          endpoints               

  Advanced storage        Permissioned phone      Later
  browsing                storage access          
  -----------------------------------------------------------------------

Camera and microphone use must be visibly indicated and require explicit
user activation and permissions.

### 3.3 Omarchy integration

Integrations should be optional adapters around the independent core.

-   Waybar device-status module.
-   Walker searchable device actions.
-   Hyprland shortcuts and automation.
-   Native desktop notifications through the available notification
    service.
-   PipeWire audio integration.
-   V4L2 webcam integration.
-   systemd user service.
-   Theme-aware styling.

The exact integration points should be checked against the current
Omarchy repository and maintainer conventions before submitting changes.

**Update (checked on Omarchy 4.5.0, 2026-12-07):** the desktop no longer
uses Waybar, Walker or Mako. Section 20 lists the current integration
points and supersedes the Waybar and Walker items above.

## 4. Technical architecture

### 4.1 Proposed technology stack

  Area                  Technology
  --------------------- ----------------------
  Linux core            Rust
  Async runtime         Tokio
  Desktop UI            Qt Quick
  Desktop IPC           D-Bus using zbus
  Android               Kotlin
  Android UI            Jetpack Compose
  Android persistence   Room / DataStore
  Shared messages       Protocol Buffers
  Discovery             mDNS / DNS-SD
  Transport             TCP with TLS 1.3
  Rust TLS              Rustls
  Local persistence     SQLite
  Configuration         TOML
  Logging               tracing
  Linux service         systemd user service
  Webcam                V4L2
  Audio                 PipeWire

These are proposed choices. Validate library maturity, Android
requirements and packaging before locking dependencies.

### 4.2 System structure

``` text
ANDROID COMPANION
  Compose UI
  Device services
  Notification listener
  Clipboard integration
  Camera / audio services
  Local storage
          |
          | OLP over authenticated TLS
          |
SHARED PROTOCOL
  Discovery
  Identity and pairing
  Session manager
  Message router
  Capability negotiation
  Transfer protocol
          |
          |
LINUX DAEMON
  Connection manager
  Security manager
  Transfer engine
  Synchronization engine
  Plugin host
  Device registry
  Event dispatcher
          |
          | D-Bus
          |
LINUX INTEGRATIONS
  Qt Quick desktop UI
  Waybar / Walker
  Hyprland
  Notifications
  PipeWire / V4L2
```

The UI must not own network connections. Closing the UI must not stop
the daemon or active background operations.

### 4.3 Networking model

**Discovery**

-   Use mDNS/DNS-SD for local-network discovery.
-   Advertise only non-sensitive service information.
-   Provide QR pairing and manual connection fallback when multicast
    discovery is unavailable.
-   Treat discovery as finding a device, never as proof of trust.

**Transport**

-   Use persistent TCP connections protected by TLS 1.3.
-   Authenticate the remote device after pairing.
-   Support connection recovery and version negotiation.
-   Use a separate streaming channel for file transfers rather than
    embedding file contents in ordinary messages.

**Message format**

Use Protocol Buffers with a common envelope containing:

-   `message_id`
-   `request_id`
-   `protocol_version`
-   `message_type`
-   `sender_id`
-   `timestamp`
-   `payload`

Messages should support acknowledgements, timeouts, safe retries and
duplicate detection.

### 4.4 Protocol modules

  Module       Responsibility
  ------------ ---------------------------------------
  Discovery    Find compatible devices
  Identity     Establish device identities
  Pairing      Establish and revoke trust
  Session      Maintain authenticated connections
  Messaging    Exchange structured messages
  Transfer     Stream and verify files
  Sync         Synchronize supported data
  Control      Perform explicitly authorized actions
  Capability   Negotiate supported features

### 4.5 Protocol versioning

Working protocol name: **OmniLink Protocol (OLP)**.

Use semantic versioning:

-   Major: breaking protocol changes.
-   Minor: backward-compatible capabilities.
-   Patch: non-breaking corrections and documentation.

Every connection must negotiate protocol compatibility. Unsupported
capabilities should be disabled gracefully rather than causing the
entire connection to fail.

The protocol should work without an OmniLink account, central server,
cloud database or internet connection.

## 5. Security requirements

Security is a foundational requirement, not a later enhancement.

1.  Each device has a persistent cryptographic identity.
2.  Pairing requires explicit approval on both devices.
3.  Pairing establishes trusted credentials.
4.  Every connection authenticates the remote device.
5.  Connections use TLS 1.3.
6.  Revocation invalidates the device's trusted credentials.
7.  Permissions are configurable per device and capability.
8.  Sensitive actions require explicit authorization.
9.  Unpaired devices cannot access device services.
10. No unauthenticated remote-command interface is exposed.
11. Secrets are stored using appropriate platform-protected storage.
12. Clipboard and notification synchronization are opt-in and support
    exclusions.

Use established cryptographic libraries and protocols. Do not design
custom cryptographic algorithms.

### Pairing flow

1.  Linux advertises an available pairing service.
2.  Android discovers Linux or scans its pairing QR code.
3.  Devices exchange temporary pairing information.
4.  The user confirms the matching request on both devices.
5.  Devices establish trusted cryptographic identities.
6.  Credentials are stored securely for future connections.

## 6. Plugin architecture

The platform should support independent feature modules without
requiring changes to the core engine.

### Plugin categories

-   Sharing: files, images and links.
-   Synchronization: clipboard and notifications.
-   Remote controls: media, presentation and touchpad.
-   Hardware: camera and microphone.
-   Automation: configured desktop actions.
-   Desktop integration: Waybar and Walker.
-   Mobile integration: Android services and hardware.

### Plugin contract

Each plugin should define:

-   Unique identifier.
-   Name and description.
-   Version.
-   Supported platforms.
-   Required permissions.
-   Supported capabilities.
-   Configuration schema.
-   Message handlers.
-   Lifecycle events.

### Plugin execution strategy

For the first release, use statically registered first-party Rust
plugins. Do not initially execute arbitrary third-party native code.

A sandboxed extension model, potentially WebAssembly-based, can be
considered after the core is stable.

## 7. Repository structure

Use a monorepo to keep the applications, protocol and documentation in
sync.

``` text
omnilink/
├── README.md
├── LICENSE
├── CONTRIBUTING.md
├── SECURITY.md
├── CODE_OF_CONDUCT.md
│
├── docs/
│   ├── architecture/
│   │   ├── overview.md
│   │   ├── networking.md
│   │   ├── security.md
│   │   ├── protocol.md
│   │   └── plugins.md
│   ├── development/
│   │   ├── building.md
│   │   ├── testing.md
│   │   └── debugging.md
│   ├── user/
│   │   ├── installation.md
│   │   ├── pairing.md
│   │   └── troubleshooting.md
│   └── decisions/
│       └── ADR/
│
├── desktop/
│   ├── Cargo.toml
│   ├── daemon/
│   ├── app/
│   ├── ipc/
│   ├── integrations/
│   │   ├── waybar/
│   │   ├── walker/
│   │   ├── hyprland/
│   │   ├── notifications/
│   │   ├── pipewire/
│   │   └── v4l2/
│   └── plugins/
│
├── android/
│   ├── app/
│   ├── core/
│   ├── networking/
│   ├── pairing/
│   ├── storage/
│   ├── notifications/
│   ├── clipboard/
│   ├── transfers/
│   └── plugins/
│
├── protocol/
│   ├── schemas/
│   │   ├── common.proto
│   │   ├── discovery.proto
│   │   ├── pairing.proto
│   │   ├── device.proto
│   │   ├── transfer.proto
│   │   ├── clipboard.proto
│   │   ├── notifications.proto
│   │   └── remote_control.proto
│   ├── generated/
│   └── README.md
│
├── packages/
│   ├── arch/
│   ├── systemd/
│   ├── desktop-entry/
│   └── omarchy/
│
├── assets/
│   ├── icons/
│   ├── branding/
│   └── screenshots/
│
└── tests/
    ├── protocol/
    ├── integration/
    ├── security/
    └── interoperability/
```

Generated protocol code must not be edited manually. The `.proto`
schemas are the source of truth.

### Linux installed files

``` text
/usr/bin/omnilink
/usr/bin/omnilinkd
/usr/share/applications/omnilink.desktop
/usr/share/icons/hicolor/...
/usr/lib/systemd/user/omnilink.service
```

User data:

``` text
~/.config/omnilink/
/~/.local/share/omnilink/
/~/.cache/omnilink/
```

Use the correct XDG paths in the implementation; the examples above are
illustrative.

## 8. Android architecture

Organize Android code into modules with clear responsibilities.

``` text
android/
├── app/
├── core/
│   ├── model/
│   ├── common/
│   └── permissions/
├── networking/
│   ├── discovery/
│   ├── transport/
│   └── connection/
├── pairing/
├── storage/
├── transfers/
├── clipboard/
├── notifications/
├── remote/
├── camera/
├── audio/
└── plugins/
```

Use Kotlin coroutines and Flow for asynchronous work and observable
state.

Design around Android background-execution limits, foreground-service
requirements, battery optimization and runtime permissions. Camera and
microphone streaming must be explicitly activated and use the
appropriate foreground-service types and permissions for the supported
Android versions.

Validate the minimum Android version before implementation. Android 10
is a proposed starting point, not a finalized compatibility promise.

## 9. User interface plan

### Desktop navigation

-   Overview
-   Devices
-   Transfers
-   Notifications
-   Automations
-   Plugins
-   Settings

The overview should show connection status, connected devices, battery
levels, recent transfers, recent notifications, active services and
quick actions.

Each device detail page should show its identity, connection state,
battery, supported capabilities, permissions, transfer history and
synchronization settings.

### Android navigation

Suggested bottom navigation:

1.  Home
2.  Devices
3.  Share
4.  Controls
5.  Settings

Common actions, particularly sending a file to a computer, should be
accessible with minimal navigation.

### Visual direction

-   Dark-first interface.
-   Minimal visual clutter.
-   Subtle borders and surfaces.
-   Compact device cards.
-   Smooth transitions.
-   Keyboard-first desktop navigation.
-   Theme-aware accent colours.

Omarchy styling should be supported without forcing its appearance on
other Linux users.

## 10. Development roadmap

Development is milestone-driven. Each milestone must meet its completion
conditions before the next is considered complete.

### Milestone 0 --- Project foundation

**Deliverables**

-   Create GitHub monorepo.
-   Establish repository structure.
-   Write architecture and security documentation.
-   Define initial protocol schemas.
-   Set up Rust and Android build environments.
-   Configure CI.
-   Generate shared protocol code.

**Completion criteria:** Both applications build and the shared schemas
generate usable Rust and Kotlin code.

### Milestone 1 --- Communication foundation

**Deliverables**

-   Linux daemon.
-   Android networking module.
-   Device discovery.
-   QR/manual pairing.
-   Authentication.
-   Encrypted connections.
-   Device registry.

**Completion criteria:** Android and Linux can discover, pair and
maintain an authenticated connection.

### Milestone 2 --- First useful product

**Deliverables**

-   Desktop dashboard.
-   Android dashboard.
-   Bidirectional file transfers.
-   Clipboard synchronization.
-   Battery information.
-   Link sharing.
-   Transfer history.

**Completion criteria:** Users can perform useful everyday
device-integration tasks.

### Milestone 3 --- Feature differentiation

**Deliverables**

-   Notification synchronization.
-   Media controls.
-   Remote touchpad.
-   Custom desktop actions.
-   Automation triggers.
-   Per-device permissions.

**Completion criteria:** OmniLink offers useful functionality beyond
basic file and clipboard sharing.

### Milestone 4 --- Omarchy integration

**Deliverables**

-   Omarchy shell plugin (bar widget, menu entry, launcher actions); see
    section 20 for why this replaces the Waybar module and Walker actions.
-   Hyprland shortcuts.
-   systemd user service.
-   Theme integration.
-   Arch package.

**Completion criteria:** OmniLink feels natural on Omarchy while
remaining independently installable.

### Milestone 5 --- Advanced capabilities

**Deliverables**

-   Wireless webcam.
-   Wireless microphone.
-   Advanced storage browsing.
-   Expanded plugin SDK.
-   Additional desktop integrations.

**Completion criteria:** The platform expands beyond basic
phone-to-desktop synchronization.

### Milestone 6 --- Public release

**Deliverables**

-   Security review.
-   Installation documentation.
-   User guides.
-   Release binaries.
-   Issue templates.
-   Contribution guidelines.
-   Stable release tagging.

**Completion criteria:** An independent developer can install, configure
and use OmniLink without assistance from the project creator.

## 11. OmniLink 0.1 beta scope

The first public beta should include:

**Core** - \[ \] Device discovery. - \[ \] Secure pairing. - \[ \]
Device management. - \[ \] Reconnection. - \[ \] Multiple-device
support.

**Sharing and synchronization** - \[ \] Bidirectional file transfers. -
\[ \] Transfer progress and history. - \[ \] Clipboard
synchronization. - \[ \] Link sharing. - \[ \] Battery monitoring.

**Integration** - \[ \] Notification forwarding. - \[ \] Media
controls. - \[ \] Basic remote actions. - \[ \] Custom desktop
shortcuts.

**Applications** - \[x\] Qt Quick desktop dashboard (`desktop/app`). - \[ \] Android
companion. - \[ \] Background Linux daemon. - \[ \] Android background
connection handling.

**Security and reliability** - \[ \] Device revocation. - \[ \]
Permission controls. - \[ \] Encrypted communication. - \[ \]
Reconnection testing. - \[ \] File-integrity verification.

Webcam and microphone support are deliberately excluded from the initial
beta so they do not delay the core product.

## 12. Testing and quality assurance

  Test category         Coverage
  --------------------- ------------------------------------------
  Unit tests            Individual modules
  Protocol tests        Rust/Kotlin message compatibility
  Pairing tests         Trust establishment and revocation
  Security tests        Authentication and unauthorized requests
  Network tests         Disconnections and reconnections
  Transfer tests        Large files, interruption and integrity
  Integration tests     Desktop and Android workflows
  UI tests              Essential user interactions
  Compatibility tests   Multiple Linux desktop environments

### Essential release scenarios

-   Pair two devices on the same network.
-   Transfer files in both directions.
-   Interrupt Wi-Fi during a transfer.
-   Resume an interrupted transfer where supported.
-   Close the desktop UI while the daemon continues running.
-   Restart Linux and verify service recovery.
-   Restart Android and verify reconnection behaviour.
-   Revoke a paired device and verify that access is denied.
-   Test a network that blocks multicast discovery.
-   Verify that normal operation does not require elevated privileges.
-   Test latency, packet loss and network changes.

## 13. Installation and distribution

### Linux

Initial targets:

1.  Arch Linux PKGBUILD.
2.  AUR package.
3.  GitHub release binaries.
4.  Optional Omarchy installation integration.

Later targets:

-   Flatpak.
-   AppImage.
-   Debian packages.
-   Fedora packages.

Prefer proper distribution packaging over an installation script as the
primary installation method.

### Android

Initial distribution:

-   APK through GitHub Releases.

Potential later distribution:

-   F-Droid, after meeting its requirements.
-   Google Play, if appropriate.

The Android application should not require Google Play Services for
essential local-network functionality.

## 14. Omarchy contribution strategy

Keep OmniLink independently developed and maintained.

First:

1.  Build and test the standalone application.
2.  Verify it on a clean Omarchy installation.
3.  Ensure installation and removal do not damage existing
    configuration.
4.  Document the integration.
5.  Open an Omarchy discussion or issue to introduce the project.
6.  Ask maintainers which integration points they would consider
    appropriate.
7.  Submit small, focused pull requests.

Potential contributions:

  Proposed PR   Scope
  ------------- ----------------------------------------
  PR 1          Optional OmniLink installation support
  PR 2          Waybar integration
  PR 3          Walker actions and shortcuts
  PR 4          Theme-aware desktop configuration

These are proposals, not assumed acceptance. Follow current maintainer
guidance and repository conventions.

Official repository: https://github.com/omacom/omarchy

OmniLink should not imply official Omarchy endorsement or use its
branding as its own identity without permission.

## 15. Governance and licensing

  Area               Proposed decision
  ------------------ ---------------------------------
  Source code        Open source
  License            MIT (decided 2026-12-09)
  Development        Public GitHub repository
  Issues             GitHub Issues
  Planning           GitHub Projects
  Documentation      Markdown
  Releases           Semantic versioning
  Contributions      Pull requests
  Security reports   Private vulnerability reporting

Apache-2.0 is a candidate because it permits broad reuse and includes an
explicit patent grant. Confirm licensing and third-party dependency
obligations before the first release.

## 16. Main engineering risks

  -----------------------------------------------------------------------
  Risk                                Mitigation
  ----------------------------------- -----------------------------------
  Android background restrictions     Use appropriate foreground services
                                      and platform APIs

  Multicast discovery unavailable     QR pairing and manual connection
                                      fallback

  Large transfers fail                Chunking, checksums and resumable
                                      transfers

  Security vulnerabilities            Established cryptography, threat
                                      modelling and review

  Linux desktop differences           Separate desktop adapters

  Plugin instability                  Permission declarations and
                                      controlled execution

  Protocol changes break clients      Version negotiation and
                                      compatibility tests

  Omarchy conventions change          Keep integrations modular and core
                                      independent

  Sensitive data exposure             Opt-in synchronization and
                                      application exclusions
  -----------------------------------------------------------------------

## 17. Immediate implementation order

Build the communication engine before elaborate interfaces.

Recommended workstreams:

**Linux engineering** - Rust daemon. - Networking. - Pairing and
security. - D-Bus. - Qt Quick desktop interface.

**Android engineering** - Kotlin application. - Discovery and pairing. -
Networking. - Background connection handling. - Mobile features.

**Protocol and integration engineering** - Shared schemas. - Rust/Kotlin
code generation. - Security model. - Integration tests. - Packaging. -
Omarchy adapters.

Start with a vertical slice: discover a device, pair securely, establish
an encrypted connection, exchange a test message and reconnect after a
network interruption. Only then expand into file transfers and
synchronization.

## 18. Reference documentation

-   Omarchy: https://github.com/omacom/omarchy
-   Qt Quick: https://doc.qt.io/qt-6/qtquick-index.html
-   Rust mDNS: https://docs.rs/mdns-sd/latest/mdns_sd/
-   Android foreground services:
    https://developer.android.com/develop/background-work/services/fgs
-   Protocol Buffers: https://protobuf.dev/
-   Rustls: https://docs.rs/rustls/latest/rustls/
-   Tokio: https://tokio.rs/
-   Kotlin: https://kotlinlang.org/
-   Jetpack Compose: https://developer.android.com/compose

------------------------------------------------------------------------

## 19. Long-term ambition

OmniLink should grow into a recognized open-source platform for
connecting Linux computers and Android devices.

Potential future directions:

-   Support for Arch, Fedora, Ubuntu and other Linux distributions.
-   Support for GNOME, KDE Plasma and other desktop environments.
-   A public plugin ecosystem.
-   A documented protocol that independent clients can implement.
-   More advanced phone hardware integration.
-   Optional relay capabilities without making cloud connectivity
    mandatory.

**Immediate next deliverable:** A development documentation package
containing detailed architecture documents, protocol definitions,
database schemas, API contracts, repository setup instructions,
milestone issues and sequenced Claude implementation prompts.

The guiding principle is simple: one secure communication ecosystem,
multiple native integrations, and no unnecessary cloud dependency.

------------------------------------------------------------------------

## 20. Feature candidates and build phases

This section is a **backlog of candidates, not a commitment**. Before each
phase we pick the candidates worth building, then build them one at a
time. Milestones in section 10 stay as the outer structure; this section
decides what goes into them and in what order.

### 20.1 What Omarchy provides today

Checked on an Omarchy 4.5.0 machine on 2026-12-07. Re-check before
writing any adapter; this moves quickly.

-   The desktop is one Quickshell process ("Omarchy shell") hosting
    plugins. Plugin kinds: `bar`, `bar-widget`, `service`, `menu`,
    `overlay`, `panel`. Each plugin has a `manifest.json`.
-   Third-party plugins install to `~/.config/omarchy/plugins/<plugin-id>/`
    and use the same manifest contract as first-party ones. This is the
    integration surface for OmniLink: no patch to Omarchy is needed to
    ship a bar widget.
-   First-party plugins relevant to OmniLink: `omarchy.bar`,
    `omarchy.menu`, `omarchy.notifications`, `omarchy.clipboard`,
    `omarchy.media`, `omarchy.battery`, `omarchy.idle`, `omarchy.lock`.
-   Waybar, Walker and Mako are not installed. The plan's "Waybar
    module" and "Walker actions" become a shell plugin.
-   LocalSend is installed by default. Manual, unpaired file transfer is
    therefore already covered; file transfer alone does not set OmniLink
    apart.
-   Reference docs on an Omarchy machine: `/usr/share/omarchy/shell/README.md`,
    `/usr/share/omarchy/docs/omarchy-shell.md`,
    `/usr/share/omarchy/manual/32-shell-plugins.md`,
    `/usr/share/omarchy/docs/theming.md`.

Checked on 2026-12-08: Omarchy's launcher (Super+Space) is the Omarchy
menu, and its search covers every row of every submenu, so launcher
actions are menu rows. A third-party menu entry can only be added through
the user's `~/.config/omarchy/extensions/omarchy-menu.jsonc` (the shell's
providers are a fixed list). Plain `.desktop` launches show "Launching…"
until a window appears or 15 s pass, so a windowless action does not
belong there. Desktop Actions (`[Desktop Action]`) are not shown.

Not yet checked: how the shell
exposes lock and idle state to other programs, and whether notification
actions (reply, dismiss) can be passed back to the sender.

### 20.2 What Omarchy lacks

-   Any paired phone integration (nothing like KDE Connect).
-   Clipboard sync between devices (there is only local clipboard history).
-   Phone notifications on the desktop.
-   Phone battery and status in the bar.
-   Phone as webcam or microphone.
-   Find my phone, remote touchpad, presentation remote.
-   Phone-triggered automation. Presence-based locking would stand out,
    since Omarchy only locks on an idle timeout.
-   SMS and call handling from the desktop.

### 20.3 Candidates by phase

Status is `candidate` until we pick it, then `picked`, `building`,
`done` or `dropped`.

**Phase 1 (Milestone 1) --- connection.** No user-facing features. The
vertical slice from section 17: discover, pair, encrypted connection,
test message, reconnect.

Status: **built**, 2026-12-07. Pairing, sessions, reconnect and
revocation pass automated tests in both directions and were exercised
through the real app on an emulator and on a real phone (Galaxy S21,
Android 15): discovery over Wi-Fi, pairing, and reconnecting about 14
seconds after the phone's Wi-Fi came back from a 20-second outage.
Carried forward as known gaps: reconnection was only checked with the
app in the foreground; the daemon is
driven from the terminal (no D-Bus or desktop UI yet), and the phone
holds its connection only while the app's process is alive (no
foreground service yet).

**Phase 2 (Milestone 2) --- first useful features**

Picked on 2026-12-07: 2.1, 2.2, 2.5 and 2.4, built in that order.
2.1, 2.2 and 2.5 are done. The systemd user service from 4.5 was pulled
forward (2026-12-07): packages/systemd/omnilink.service, tied to
graphical-session.target; the app's desktop entry
(packages/desktop-entry/omnilink.desktop) exists; the Arch package
(packages/arch) came with 4.5 on 2026-12-08. File
transfer (2.3) was picked later the same day, so 2.4 is built on it;
both are done (2026-12-08). Before 2.1, two foundations
that every feature needs: an Android foreground service so the
connection survives with the app closed, and a D-Bus API on the daemon
with sessions that carry messages in both directions.

  ---------------------------------------------------------------------------
  \#    Feature                   Omarchy hook                  Status
  ----- ------------------------- ----------------------------- -------------
  2.1   Phone battery and         Bar widget plugin             done
        connection status                                       

  2.2   Clipboard sync, both      None needed; pauses while     done
        directions (text; images  locked (`omarchy.lock`)       
        building, as clipboard
        file transfers; new phone
        screenshots go by
        themselves, opt-in)

  2.3   File transfer, both       Menu entry / launcher action  done     
        directions                "send file to phone"          

  2.4   Send last screenshot to   Omarchy screenshot tool       done    
        phone                     output directory              

  2.5   Link sharing              Opens in default browser      done
  ---------------------------------------------------------------------------

**Phase 3 (Milestone 3) --- what Omarchy users do not already have**

Picked on 2026-12-08, with 4.2, 4.3, 4.5's Arch package, 4.6 and 4.7:
every remaining Phase 3 candidate, built in the order 3.3, 3.7, 3.4,
3.5, 3.6, 3.8. Picked later that day, to finish what is there: replying
(the rest of 3.2), 3.9, 4.1, 4.8 and 4.4, in that order. Omarchy 4.6's
notifications take no typed text, but `omarchy-menu-input` asks for a
line of it, so Reply is a button that opens that prompt.

  ---------------------------------------------------------------------------
  \#    Feature                   Omarchy hook                  Status
  ----- ------------------------- ----------------------------- -------------
  3.1   Phone notifications on    Desktop notification service; done
        desktop                   content hidden while locked   

  3.2   Notification actions      Depends on unchecked item in  done
        (reply, dismiss) sent     20.1                          
        back to phone                                           

  3.3   Media control from phone  MPRIS, no per-app code        done     

  3.4   Find my phone             Menu entry, keybinding        done     

  3.5   Keybindings: send         Hyprland binds calling the    done     
        clipboard, send file,     daemon over D-Bus             
        ring phone                                              

  3.6   Presence lock: lock       `omarchy.lock`                done     
        desktop when phone leaves                               
        the network                                             

  3.7   Pause media on incoming   MPRIS                         done     
        call                                                    

  3.8   Remote touchpad /         Needs explicit authorization  done     
        presentation remote       (section 5)                   

  3.9   Low phone battery as a    Desktop notification          done
        desktop notification                                    
  ---------------------------------------------------------------------------

**Phase 4 (Milestone 4) --- Omarchy polish and packaging**

  ---------------------------------------------------------------------------
  \#    Feature                   Omarchy hook                  Status
  ----- ------------------------- ----------------------------- -------------
  4.1   Transfer progress in bar  Bar widget plugin             done

  4.2   OmniLink entry in the     `omarchy.menu`                done     
        Omarchy menu                                            

  4.3   Launcher actions: pair,   Depends on unchecked item in  done     
        send, ring                20.1                          

  4.4   Follow the live theme in  Theme tokens                  done
        the Qt Quick app and bar  (`docs/theming.md`)           
        widget                                                  

  4.5   Clean install and removal Follow the optional-app       done    
        with desktop entry,       install pattern               
        systemd user unit, Arch                                 
        package                                                 

  4.6   AI agent usage on the     `omarchy.agents` bar panel    done     
        phone: usage, rate        and its `omarchy-agent-usage-*`
        limits, pace and prepaid  collectors; elsewhere           
        balances of the desktop's OmniLink's own collectors       
        AI agents (Claude, Codex,                               
        Copilot, OpenRouter, ...)                               
        in the phone app and a                                  
        home-screen widget,                                     
        requested by the user                                   
        2026-12-07                                              

  4.7   Agentic actions from the  `omarchy-agent-prompt`,       done     
        phone: start or follow a  default agent                 
        desktop AI agent task                                   
        (needs explicit                                         
        authorization, like 3.8)                                

  4.8   "Chameleon tongue" style  OmniLink's own look (not an   done
        for usage and progress    Omarchy theme); a setting to  
        bars (agent limits,       turn it off                   
        transfers, battery): the                                
        meter drawn as the                                      
        mark's tongue, on by                                    
        default, suggested by                                   
        the user 2026-12-08                                     

  4.9   Pairing by QR code, for   None (`qrencode`, in Omarchy  done    
        networks that block mDNS; base)                         
        picked by the user                                      
        2026-12-09                                              

  4.10  The phone app follows the  Omarchy's current theme       done    
        computer's desktop theme   (`colors.toml`)
        (picked by the user
        2026-12-10)

  4.11  Animated ASCII chameleon   None (OmniLink's own look)    done
        on waiting and connecting
        screens, phone and
        desktop app (picked by the
        user 2026-12-10)

  4.12  The computer's battery     `/sys/class/power_supply`     done
        and lock state on the
        phone, with a home-screen
        widget (from
        `future-features.md`)

  4.13  Agent alerts: a phone     Herdr's local socket          building
        notification when a       (`agent.list`,
        coding agent on the       `events.subscribe`); other
        computer is blocked or    sources behind `AgentSource`
        finished, and a list of
        the agents; read-only,
        requested by the user
        2026-12-25
  ---------------------------------------------------------------------------

4.6 sends numbers only (usage, limits, balances, model names), never
prompts, code or account credentials; it is opt-in per desktop like the
other sync features, and the desktop does the collecting so the phone
needs no AI accounts. 4.7 is a remote-command feature and needs the same
per-device authorization and visible indicator as 3.8.

**Phase 5 (Milestone 5) --- hardware and telephony**

  ---------------------------------------------------------------------------
  \#    Feature                   Omarchy hook                  Status
  ----- ------------------------- ----------------------------- -------------
  5.1   Phone as webcam           V4L2 virtual camera           done

  5.2   Phone as microphone       PipeWire source               done

  5.3   SMS and call handling     Notifications, menu           done
        from desktop (new; not in                               
        the original scope)                                     

  5.4   Send new photos to the    Pictures/OmniLink             done
        desktop as they are taken
        (new)                    

  5.5   Browse the phone's photos Desktop app                   done
        from the desktop (new)   

  5.6   Phone screen mirroring:   Desktop window                done  
        the phone's screen in a
        window on the desktop
        (picked by the user
        2026-12-10)
  ---------------------------------------------------------------------------

**Road to the first release** (decided 2026-12-10): 5.6 is the last
feature before it. After 5.6: a round of UI/UX work on the phone and
desktop apps, then optimization (battery, memory, startup, binary and APK
size), then the release itself (M6). Ideas not picked for it are in
`docs/future-features.md`, open to volunteers.

**Phase 6 (after the core is stable) --- third-party plugins**

  ---------------------------------------------------------------------------
  \#    Feature                   Omarchy hook                  Status
  ----- ------------------------- ----------------------------- -------------
  6.1   Third-party plugins:      None                          candidate
        sandboxed runtime                                       
        (possibly WebAssembly),                                 
        per-plugin permissions                                  
        granted per device, a                                   
        plugin SDK and a way to                                 
        publish and install                                     
        plugins (requested by the                               
        user, 2026-12-07)                                       
  ---------------------------------------------------------------------------

Section 6's rule stands until 6.1 is designed: no arbitrary third-party
native plugin code in the first release. The Android app already presents
the built-in features as plugins so the UI does not change shape later.

A bar widget needs only the daemon's D-Bus API, so 2.1 can ship its
widget in Phase 2 rather than waiting for Phase 4.

**Phase 7 (after the first release) --- the phone as part of the desk**

  ---------------------------------------------------------------------------
  \#    Feature                   Omarchy hook                  Status
  ----- ------------------------- ----------------------------- -------------
  7.1   Second display: an        Hyprland headless output      candidate
        Android tablet or phone   (`hyprctl output create
        as an extra monitor;      headless`), placed like any
        the desktop streams the   monitor; touch back through
        output as H.264 (the      the virtual pointer (3.8)
        reverse of 5.6), the
        phone decodes it full
        screen (added by the
        user 2026-12-11)

  7.2   Workspace map: the        Hyprland event socket         building
        phone shows the           (`socket2`) and `clients -j`
        workspaces and their      for state, the control
        windows live; tap to      socket for dispatchers
        focus, drag to move or
        swap, long-press to
        float, fullscreen or
        close (added by the
        user 2026-12-11)

  7.3   Gesture shortcuts:        Hyprland dispatchers, mapped  done    
        multi-finger swipes and   in a config file on the
        pinches on the touchpad   computer
        (3.8) and shapes drawn
        on the phone run named
        actions (switch
        workspace, screenshot,
        lock, play/pause) (added
        by the user 2026-12-11)

  7.4   Theme from a photo: the   `colors.toml` written as a    building
        phone's camera picks a    user theme, then Omarchy's
        palette and the desktop   theme switch; the phone
        switches to it (the       follows back through 4.10
        chameleon takes the
        colour of what it sees)
        (added by the user
        2026-12-11)

  7.5   Flick to send: swipe a    File transfer (2.3); the bar  building
        photo or file off the     widget animates the arrival
        top of the phone screen
        and it lands on the
        desktop (added by the
        user 2026-12-11)

  7.6   Dictation: hold a button  The virtual keyboard (3.8)    building
        on the phone and speak;
        Android's on-device
        recognizer turns it into
        text, typed where the
        desktop's cursor is
        (added by the user
        2026-12-11)

  7.7   Computer screens: the     Hyprland's monitor list,      building
        phone shows how many      pictures from `grim`
        monitors the computer
        has and what each one
        shows, live; tap one to
        look closer (added by
        the user 2027-01-02)
  ---------------------------------------------------------------------------

7.1 (when touch is sent back), 7.2, 7.3 and 7.6 control the desktop and
need the same per-device authorization and indicator as 3.8. 7.3's
gestures send only an action's name, never a command line: the computer's
config decides what each one runs. 7.7 shows the desktop without
controlling it, so it has a permission of its own, with an indicator like
3.8's. 7.6 must use the on-device recognizer
(`SpeechRecognizer.createOnDeviceSpeechRecognizer`, Android 13+), never a
cloud one. Outside Hyprland, 7.1 needs a compositor that can create a
virtual output (GNOME and KDE through the ScreenCast portal's virtual
monitor source).

**Phase 8 --- living wallpaper, motion and the iPhone**

  ---------------------------------------------------------------------------
  \#    Feature                   Omarchy hook                  Status
  ----- ------------------------- ----------------------------- -------------
  8.1   Living wallpaper: the     `current/background`, the     building
        phone shows the           theme's `backgrounds/loops/`;
        computer's current        `ffmpeg` makes the portrait
        wallpaper, moving where   copy
        the theme's does, in
        portrait: behind the
        app's screens and as
        Android's live wallpaper
        (picked by the user
        2026-12-28)

  8.2   One motion system: the    The theme switch, followed at picked
        same timings and springs  once instead of by polling;
        in the phone app, the     `Style` in the bar widget
        desktop app and the bar
        widget; a theme change
        runs from the desktop to
        the phone as one wave;
        the wallpaper reacts to
        touch, files and
        connections (picked by
        the user 2026-12-28)

  8.3   iPhone app: SwiftUI over  None; the same daemon and     picked
        the Rust client           protocol
        (`client.rs`,
        `pairing.rs`, `olp`)
        through UniFFI. First a
        spike: pair and ping from
        a real iPhone (picked by
        the user 2026-12-28)

  8.4   iPhone notifications over BlueZ on the computer; the    picked
        Bluetooth: the computer   notifications of 3.1
        reads them itself
        (Apple's ANCS), even with
        the app closed (picked by
        the user 2026-12-28)
  ---------------------------------------------------------------------------

Order: 8.1, the 8.3 spike, 8.2, then the rest of 8.3 and 8.4.

8.1 is off until the user turns it on, per computer, and sends the
computer's own wallpaper file: OmniLink ships no theme's art. 8.3 cannot do
what iOS does not allow: a connection that lives on in the background,
sending SMS unasked, reading other apps' notifications (hence 8.4), or
setting a live wallpaper.

### 20.4 How each feature is built

One feature at a time. A feature is `done` only when all of these hold,
and the next one does not start before that:

1.  Its messages are in `protocol/schemas/` and covered by the Rust and
    Kotlin protocol tests.
2.  The daemon side and the Android side each have at least one
    automated test of the feature's logic.
3.  It has been exercised end to end between a real phone and a real
    desktop, including the failure case that matters for it (Wi-Fi drop
    for transfers, locked screen for clipboard and notifications,
    revoked device for anything remote-triggered).
4.  It is behind a per-device permission and is off until enabled, where
    section 5 requires that.
5.  The status column above is updated.

