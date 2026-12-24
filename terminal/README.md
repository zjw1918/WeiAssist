# :terminal

Termux's `terminal-emulator` and `terminal-view` libraries, version 0.118.3, from
https://github.com/termux/termux-app/tree/v0.118.3. They derive from
[Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator) and are under the Apache License 2.0
([confirmed by Termux's maintainer](https://github.com/termux/termux-app/discussions/4642)). The rest of Termux is GPL and
is not used.

Changed here:

- `TerminalSession` has no process: it writes to a `Remote` and is fed what arrives from it.
- `JNI.java` and the native code are gone with it.
