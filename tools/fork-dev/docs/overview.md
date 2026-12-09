# slot. for KONKR — what this fork adds (plain-language overview)

slot. is the game front end (menus plus emulators) on the KONKR Pocket Advance.
Andrew's fork adds PlayStation and TurboGrafx-CD support and the extras below.
Each feature is kept on its own branch so it can be offered to slot.'s author
separately. The test builds combine all of them.

Latest build: **slot v2.2.2 (357) test run 12** (personal copy, with BIOS).
It installs as a separate app ("slot. diag") next to the normal slot., so the
normal app's saves are never touched.

## What changed in 3.0.13
FDS, N64 and PS2 games show their box art in a box again, instead of a drawn cartridge, disk or disc, because the drawn shapes did not look right on the device. Old scans from 3.0.12 are replaced by the box art by themselves. Neo Geo, PSX, Saturn and Dreamcast are as in 3.0.12. Not verified on device.

## What's new in 3.0.12 (newest round)

The sections after this one describe the earlier rounds (test runs 9 to 12).
Everything here is in slot AJ 3.0.12.

**Pick any colour for the bar at the bottom of the home screen.**
In Settings, Interface, Band Colour, the last choice is now **Custom**. It
opens a small keypad with 0-9, A-F, DEL and OK. Type a colour code such as
`#1A2B3C` (the # is optional, and a short code like `f80` works too), and press
OK. The row shows your code and the bar takes the colour. If the code is wrong
the page stays open and says so. B leaves without changing anything.

**Cartridge and disc pictures instead of box covers.**
For Nintendo 64, Neo Geo and Famicom Disk System games, slot. now looks first
for a photo of the real cartridge's label and puts it on the cart. If there is
none, it uses the box cover like before. For PlayStation, PS2, Saturn and
Dreamcast it looked for the printed disc picture first (3.0.15: no more, they show their box art in the case like PS2 and PlayStation; an old disc picture is replaced once by the box art). Games that already have
a label keep it. Library, Redo All Labels asks again for every game.

**Round discs on the shelf.**
A disc game that has a disc picture now sits on the shelf as a round silver
disc with that picture on it. A disc game without one keeps its case and box,
so one shelf can hold both. TurboGrafx-CD games stay in their case.

**More accurate shapes.**
The Neo Geo cart, the N64 cart and the PS2 case are redrawn to the real
proportions, and TurboGrafx-CD games get their own case (wide black spine on
the left) instead of the PlayStation one. The covers on them are fitted to the
real label area.

**Neo Geo games in .zip files show their real title**, like the `.neo` ones.

**Previous Versions (Settings, Interface).**
Lists the latest release and older ones (3.0.12 and newer only) and installs
the one you pick over the current one. Before it does, it backs up your
settings and controls, and it asks you twice. Your games and saves are not
touched. After going back, only newer versions are listed until a newer
release comes out.

**The personal build no longer offers the public update by itself.**
The copy with your BIOS packed in would lose them if you installed the public
build over it. Check for Updates still works when you press it, and it asks
first.

### Not verified on device yet (3.0.12)
- The Custom colour keypad: how it looks on the real screen and in other
  densities, and the tint of unusual colours.
- The cartridge and disc pictures: how they are cropped (the crop windows are
  estimates until checked on real LaunchBox pictures).
- The round disc on the shelf, and the redrawn Neo Geo, N64, PS2 and TG-CD
  shapes.
- Neo Geo `.zip` titles.
- Previous Versions: Android accepting a re-stamped APK, the dialogs, and the
  update offer after going back.
- Older builds reading 3.0.12's settings and controls after going back.

## Earlier round: test run 12

**Watomsk overlays for PS1 and TurboGrafx / PC Engine.**
These are the decorative frames around the game picture, made by the artist
Watomsk. They come in a 3:2 version (KONKR, RP Classic) and a 16:9 version
(RP Nova, 1080p screens). Choose one in Settings → Screen → Overlay.

**Your BIOS files come pre-installed (personal APK only).**
The BIOS from your own consoles are packed into the personal copy. On first
launch they are copied into slot.'s BIOS folder, so PS1, TurboGrafx-CD and the
GB/GBC/GBA boot screens work straight away. This copy is never uploaded
anywhere. The public branches don't contain any BIOS.

**Every game gets a box label.**
- ROM hacks and translations show the original game's box, labelled with the
  hack's own filename. Example: "Pokemon Emerald – Battle Frontier Start" shows
  the Pokémon Emerald box.
- PS1 and TurboGrafx-CD discs now get labels too. For PS1, slot. reads the
  game's product code off the disc, so even renamed files usually match.
- When slot. isn't sure, it still takes its best guess rather than leaving the
  cart blank.
- If a guess is wrong, open the game in **Cart Studio**: switch the label off
  or pick a different one with **Search game…**.

**Multi-disc PS1 games are one cart.**
Final Fantasy VII's three discs, for example, show up as one game. To switch
discs, open the pause menu's Settings and choose **Change Disc**. All discs share one
memory card, so your save from disc 1 carries on to disc 2. If you already
had saves from the separate discs, the most recent one is copied over to the
shared card the first time (the old saves are left in place).

**CRT shaders now look right on PS1 high-resolution screens.**
Some PS1 games switch to a 480-line picture (menus, FMVs, some 2D games).
Before, the CRT shaders drew twice as many, much thinner scanlines on those
screens. Now they look the same as the normal 240-line picture.

**Black Frame Insertion (BFI), off by default.**
BFI blanks the screen between game frames, the way a CRT flickers. This makes
fast motion look much sharper, but it needs a screen running at least twice the
game's speed (120 Hz for most games). Turn it on per system in the pause menu
→ Black Frame Insertion. The settings are:
- **Brightness boost**: brightens the lit frames, because BFI makes the
  picture darker.
- **Dark frame level**: how dark the blank frames are. 0 is fully black.
- **Frames**: how many blank frames go between game frames. Auto picks the
  number from the screen's speed.

On a 60 Hz screen the BFI option is hidden, because BFI would only flicker
there.

## Not done yet / ideas on the shelf
- CRT beam simulator (a closer CRT imitation that needs a 120 Hz+ screen).
  Parked by Andrew.
- Cheats for disc games (PS1/TG-CD).
- Small logo strips for NES/SNES/PS1/TG on narrow screens.

## What still needs testing on a real device
- Installing run 12 over run 11.
- BFI on a 120 Hz screen.
- Change Disc in a real multi-disc game.
- That labels appear for PS1 and TG-CD discs.

- 3.0.13 Neo Geo: the cart is now the official slot. for Android's Neo Geo cart (label on top, vents along the bottom) and its labels come from slot.'s own art collection first, then LaunchBox, then the box cover. Check a Neo Geo game's cart shape and label on the shelf.

## What changed in 3.0.14
The boxes on the shelf now match the real box art. The N64 box is wide and the Famicom Disk System box nearly square, because that is how their covers really are; before, both shared one box that stretched or left gaps. PlayStation games show their box in the jewel case again instead of a round disc. Old PlayStation disc pictures are replaced by the box art by themselves.
