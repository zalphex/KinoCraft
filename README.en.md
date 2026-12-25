# KinoCraft

[Русский](README.md) · **English**

**Minecraft 26.4 · NeoForge · Java 25** &nbsp; [Download the mod](https://github.com/zalphex/KinoCraft/releases/latest) · [Quick start](Quick-start-EN.md)

Build a movie theater in Minecraft and watch videos with friends. One player opens a website in the in-game browser. Everyone within earshot of the speakers automatically sees the same screen. Walk around the room, hand over the controls, or pause the video for everyone.

![A shared screen with speakers on either side in a Minecraft home theater](docs/images/cinema.png)

[Installation](#installation) · [Your first screening](#your-first-screening) · [Controls](#controls) · [All 15 recipes](#all-15-recipes)

## Installation

Download **[KinoCraft-26.4-0.5.9.jar](https://github.com/zalphex/KinoCraft/releases/download/v0.5.9/KinoCraft-26.4-0.5.9.jar)**. Put the same JAR in the server’s `mods` folder and in each player’s `mods` folder. For single-player, install it only in your Minecraft instance.

Players need 64-bit Windows 10 or 11 with H.264 support. The player controlling the browser also needs Microsoft Edge WebView2 Runtime and .NET Framework 4.8. Tested with NeoForge 26.4.0.34-beta and Java 25.

The screenshots show the Russian interface. Choose **English** in Minecraft’s language settings to see the button and item names used below.

## Your first screening

### 1. Build the screen and connect the equipment

In Creative mode, open the **KinoCraft** tab. In Survival, start with the [crafting recipes](#all-15-recipes). A **7 × 4** screen takes 28 LCD Panels. Craft four batches of eight and you’ll have four panels left over.

![Speakers flank the screen. Cables run along the floor from the tower to the mouse and keyboard.](docs/images/connection.png)

1. Place the Computer Tower, Computer Mouse, and Keyboard. Arrange the LCD Panels in a flat wall facing the audience. Hold **Shift** to place a panel next to an existing one.
2. Hold a Cable and **right-click the tower**, then right-click the device. Repeat for the keyboard, mouse, each speaker, and one panel. You need at least one speaker for sound. Each speaker needs its own cable, while one cable connects the entire screen.
3. Keep each device within 32 blocks of the tower along each axis. Cables follow steps and corners. Cover floor cables with carpet to hide them.

### 2. Find a video

**Right-click the tower**, click the YouTube search field, and type your query. Press **Enter** and pick a video. To open another site, press **Ctrl + L** and enter a public HTTPS address.

> **Everyone nearby can see the page and what you type.** Keep passwords and personal information off the shared screen.

![The host typing a YouTube search in the in-game browser](docs/images/search.png)

### 3. Keep watching while you walk around

Use the video player’s fullscreen button. In the fullscreen remote, move your mouse and click **Back to game** in the upper-right corner. The video keeps playing on the wall as you move around. Press **K** to reopen the remote.

![Back to game is the middle button at the top right of the fullscreen remote](docs/images/full.png)

Viewers join automatically within speaker range. Volume stays constant for the first 8 blocks, then gradually fades to silence at 60 blocks. To play a different video on a second screen, connect it to a second tower.

![Two independent screens playing at different timestamps in the same world](docs/images/two.png)

## Controls

![The remote with shared playback controls and a personal volume slider](docs/images/controls.png)

| Action | Button or default shortcut | Affects |
|---|---|---|
| Open the remote while watching | **K** | Just you |
| Pause or resume | **Space** in the remote or **Numpad 5** in the world | Everyone |
| Skip back or forward 10 seconds | **−10** / **+10** or **Numpad 4** / **Numpad 6** | Everyone |
| Adjust volume | **Volume** slider or **Numpad 2** / **Numpad 8** | Just you |
| Take control of the browser | **Use** reloads the page on your computer | Everyone |
| Turn off viewing until you enable it again | **Disable for me** | Just you |
| End the screening | **Stop** | Everyone |

To change the shortcuts, go to **Options → Controls → Key Binds → KinoCraft**.

## All 15 recipes

These screenshots show the crafting table in Minecraft 26.4 with KinoCraft 0.5.9. Click any image for a closer look. Each ingredient list gives the amounts for one craft.

### Nine computer parts

Craft one of each part. The table below matches the order you’ll use to assemble the Computer Tower.

| Left | Center | Right |
|:---:|:---:|:---:|
| **CPU**<br>![CPU crafting recipe](docs/images/craft/cpu.png)<br>4 redstone dust · 4 copper ingots · 1 redstone comparator | **CPU Liquid Cooler**<br>![CPU Liquid Cooler crafting recipe](docs/images/craft/cpu_cooler.png)<br>2 copper ingots · 1 water bucket · 1 iron ingot | **RAM**<br>![RAM crafting recipe](docs/images/craft/ram.png)<br>3 redstone dust · 2 gold ingots · 1 copper ingot |
| **Graphics Card**<br>![Graphics Card crafting recipe](docs/images/craft/gpu.png)<br>4 iron ingots · 2 copper ingots · 1 redstone dust · 2 gold ingots | **Motherboard**<br>![Motherboard crafting recipe](docs/images/craft/motherboard.png)<br>6 copper ingots · 2 redstone dust · 1 redstone comparator | **SSD**<br>![SSD crafting recipe](docs/images/craft/ssd.png)<br>1 redstone dust · 1 iron ingot · 1 copper ingot · 1 gold ingot |
| **Power Supply**<br>![Power Supply crafting recipe](docs/images/craft/power_supply.png)<br>6 iron ingots · 2 copper ingots · 1 redstone dust | **PC Case**<br>![PC Case crafting recipe](docs/images/craft/pc_case.png)<br>6 iron ingots · 2 glass panes | **Case Fan Kit**<br>![Case Fan Kit crafting recipe](docs/images/craft/case_fans.png)<br>4 stone buttons · 1 iron ingot |

### Computer Tower

Place the CPU, CPU Liquid Cooler, and RAM across the top. Put the Graphics Card, Motherboard, and SSD in the middle. Finish with the Power Supply, PC Case, and Case Fan Kit along the bottom.

![The nine components arranged to craft a Computer Tower](docs/images/craft/computer.png)

### Screen, peripherals, and cables

| Item and materials | Crafting layout |
|:---|:---|
| **LCD Panel × 8**<br>6 glass panes · 2 copper ingots · 1 redstone dust | ![LCD Panel crafting recipe](docs/images/craft/lcd.png) |
| **Speaker × 2**<br>6 planks (any wood) · 1 iron ingot · 1 note block · 1 redstone dust | ![Speaker crafting recipe](docs/images/craft/speaker.png) |
| **Keyboard**<br>3 stone buttons · 2 iron ingots · 1 redstone dust | ![Keyboard crafting recipe](docs/images/craft/keyboard.png) |
| **Computer Mouse**<br>1 stone button · 1 iron ingot | ![Computer Mouse crafting recipe](docs/images/craft/mouse.png) |
| **Cable × 8**<br>6 string · 3 copper ingots | ![Cable crafting recipe](docs/images/craft/cable.png) |

## How it works

The browser runs on the computer of the player in control. The Minecraft server relays video and audio to the other players. KinoCraft targets 1280 × 720 at up to 60 FPS. Actual performance depends on your hardware and network. An adaptive buffer helps keep playback in sync across players.

[English quick start](Quick-start-EN.md) · [Build from source (Russian)](BUILD.md)
