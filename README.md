# Swarm TV

Swarm TV is a local BitTorrent client and media library for Android TV, Google TV and Android phones. The TV edition builds on Swarm Pro and retains its torrent engine and playback implementation. The release handover contains the build, signing, permissions and dependency details.

## Build

Use Android SDK Platform 35 and JDK 17 or 21. Point ANDROID_HOME to the SDK or set sdk.dir in a local local.properties file. Keep the release keystore beside this project as delivered and run ./gradlew assembleRelease.

## Network behaviour

Use a compatible P2P-capable Android VPN or import your provider's WireGuard configuration from the VPN screen. Swarm TV blocks internet features without a verified route. Android permits one VPN per user profile. The built-in tunnel is limited to this app. Search history starts off and VPN profiles are stored separately from app backups.

The phone and TV must be on the same local network for the optional QR handoff. Magnet links use a short-lived browser form. WireGuard configuration transfers use the phone app and an encrypted, single-use QR session.

## Licence

Swarm TV and the Swarm Pro project it builds on are copyright Jonathan Jackson and distributed under the GNU GPL version 3. See LICENSE and the third-party notices supplied with the project.
