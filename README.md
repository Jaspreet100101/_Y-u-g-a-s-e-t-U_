
#  _Y-u-g-a-s-e-t-U_ (V1)

Mirror an Android phone to any browser on the same Wi-Fi and control it with mouse and keyboard.
The phone hosts everything: it serves the web page, streams JPEG frames over a WebSocket, and receives input back.
Nothing needs to be installed on the receiving computer.

```
Phone                                              Computer
MediaProjection -> ImageReader -> JPEG ->  WebSocket  -> <canvas>
AccessibilityService  <- gestures/text <-  WebSocket  <- mouse / keyboard
```

## Build and run
1. Open this folder in Android Studio (Koala or newer). Let Gradle sync.
2. Run on your phone (USB debugging on).
3. In the app, tap **1. Enable remote control**, switch on *Yug_setu* under Accessibility.
   If the toggle is greyed out (sideloaded app, Android 13+): App info -> top-right menu -> *Allow restricted settings*, then retry.
4. Tap **2. Start mirroring** and accept the screen-capture prompt.
5. The app shows a URL and a 6-digit PIN. Open the URL on your computer, enter the PIN.

## Controls in the browser
| Action | Result |
|---|---|
| Click / touch | Tap |
| Click-drag | Swipe (replayed on the phone after you release) |
| Hold, then release | Long press |
| Mouse wheel | Scroll |
| Right-click, Esc | Back |
| Toolbar | Back, Home, Recents, Notifications |
| Typing, Ctrl+V | Text into the focused field on the phone |

## Protocol
- Phone -> browser, binary: `[1 byte type][payload]`. Type `1` = JPEG.
- Browser -> phone, text JSON, coordinates normalised 0..1:
  `gesture {pts:[[x,y,ms],...]}`, `scroll {x,y,dy}`, `nav {a}`, `text {s}`, `key {k}`.
- WebSocket URL is `/ws?pin=XXXXXX`. Wrong PIN closes with code 1008; 5 failures lock out for 60 s.

## Tunables (MirrorService.kt)
`MAX_LONG_SIDE` (resolution), `FPS`, `JPEG_QUALITY`.

## Known limits of V1
- Drags are sent as one gesture on release, so there is no live finger-follow.
- Keyboard: printable characters, Backspace, Enter, paste. No arrow keys, shortcuts or IME composition. Text is appended at the end of the focused field.
- The PIN stops casual access, but traffic is plain HTTP/WS. Use only on a network you trust.
- Banking and other `FLAG_SECURE` apps show as black frames. Android blocks capture there.
- Each mirroring session needs a fresh screen-capture approval (Android 14/15 rule).

## Next steps (from the plan)
V2 H.264 via MediaCodec (decode with a JS software decoder or MSE, since WebCodecs needs HTTPS),
then live-drag gestures, then device discovery, bitrate controls and optional TLS.


# _Y-u-g-a-s-e-t-U_
