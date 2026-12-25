# KinoCraft 0.5.9 · Minecraft 26.4

[Full illustrated guide and recipes](README.en.md)

## Install

1. Close the clients and stop the server. Back up your world. Replace the previous KinoCraft JAR in the server's `mods` folder and each player's `mods` folder with `KinoCraft-26.4-0.5.9.jar`. Tested with NeoForge 26.4.0.34-beta and Java 25.
2. Players need 64-bit Windows 10 or 11 with H.264 media support. The player controlling the browser also needs Microsoft Edge WebView2 Runtime and .NET Framework 4.8. The dedicated server relays the stream using the existing game connection.
3. Choose English in Minecraft's language settings. Other players can keep their own language. Everyone sees the same website, including the host's search text. Keep passwords, private information and personal accounts off the shared screen.

## Set up the room

Craft the nine PC components and combine them at a crafting table. Place the Computer Tower, Keyboard, Computer Mouse, Speakers and a connected wall of LCD Panels. For each device, right-click the tower with a Cable, then right-click the device. One connection to any panel on the wall is enough for that screen. Use one cable per speaker. Each endpoint can be up to 32 blocks away on each axis. Place carpets over floor cables to hide them.

Right-click the tower, then select **Test** to check the picture and sound. Click the YouTube search field to type, or press Ctrl+L to enter a search or a public HTTPS address. To keep watching in the world, select **Minimize** or **Back to game**.

## Watch together

![Shared playback controls and personal volume slider](docs/images/controls.png)

- Walk within 60 blocks of a connected speaker to join automatically. Keep the equipment in loaded chunks. Sound is strongest within 8 blocks and then fades. Turn around to hear the speaker on the other side.
- Press **K** to open the remote. Choose **Use** to take control. The page reloads on your computer, which needs access to the site. Play, pause, seeking and **Stop** affect everyone. **Wait for me** pauses the group for up to 30 seconds.
- Your volume starts at 20% and is saved for each computer. **Disable for me** turns off all KinoCraft screens for you until you reopen the remote and select **Enable**. This setting survives a restart.
- Use the player's own fullscreen button or press **F** outside a text field. Esc exits fullscreen. Rebind shortcuts in Minecraft's Controls menu under KinoCraft.
- The stream targets 1280 × 720 at up to 60 FPS. The host and viewers schedule shared video and audio against the same server clock. The initial reserve is 340 ms for everyone. It adapts to network conditions. Sudden stalls can still cause gaps. Remove old `-Dkinocraft.bufferMs` overrides to use the default. Version 0.5.9 requires all clients and the server to use protocol 9. If FPS falls after a minute of inactivity, try the **Minimized** inactivity FPS limit in Minecraft's video settings.
