# ESP32 Bluetooth and Wi-Fi bridge 1.5a

Connect Android 1.16 to the station over Bluetooth Classic (SPP) or monitor it over the local 2.4 GHz Wi-Fi network.
[Android setup, pairing and troubleshooting](../../MANUAL.md#private-wi-fi-on-android)

## What you need

- ESP32 DevKit, ESP32-WROOM-32 (38 pin, CP2102 USB chip)
- Three wires, optionally 100 uF + 100 nF across 3V3 and GND at the ESP32

## Wiring

| Front board | ESP32 |
| --- | --- |
| PIC pin 32 (RF5, UART2 TX) | GPIO16 (RX2) |
| PIC pin 31 (RF4, UART2 RX) | GPIO17 (TX2) |
| J9 pin 1 or 5 (GND), or 2 (DGND) | GND |
| J9 pin 6 (3.3 V) | 3V3 pin (bypasses the ESP32 regulator) |

- The pins marked TXD/RXD on the ESP32 board are the USB pins. Do not use them.
- The station has no 5 V rail, so the ESP32 runs from 3.3 V. Never connect the ESP32 USB cable while the station powers the board.
- For USB flashing disconnect the ESP32 from the station first.

## Flashing

1. Use the **merged USB image** `UniSolder-ESP32-bridge-<tag>.bin` from the 1.5a release. For a source build, use Arduino-ESP32 3.0.7 with `esp32:esp32:esp32:PartitionScheme=min_spiffs` and select `UniSolderBridge.ino.merged.bin`. An older Bluetooth-only layout requires this first USB flash.
2. Install the CP2102 USB driver if the board does not show up as a COM port.
3. Flash the merged file at address **0x0** (for example with the Espressif web flasher or esptool). If the board does not enter flashing mode, hold BOOT while pressing RST.
4. A full merged flash can reset the PIN and network settings. Check the PIN and pair again if needed.

## Updating over Wi-Fi

Use this route only with an OTA-capable bridge and a compatible two-slot partition layout.

1. Select the **application-only** file `UniSolder-OTA.bin` (source build `UniSolderBridge.ino.bin`). Never upload the merged USB image or a PIC32 HEX file here.
2. Connect Android by Bluetooth, check the bridge Wi-Fi connection and open **Firmware → Authorize ESP32 update**. Select the application file and confirm.
3. Keep Bluetooth connected and the app open. On the same trusted LAN open the displayed `http://<bridge-ip>/update` address, choose the exact same file and complete the upload within three minutes. The bridge checks the authorized SHA-256 digest. The upload page uses HTTP. Live telemetry uses a separate TLS connection.
4. Keep power connected. After reboot, reconnect and check **Settings → Advanced** for version 1.5a. If authorization expires, authorize the file again.

## Pairing and PIN

1. Pair the phone with **UniSolder** in Android's Bluetooth settings (just-works, no code).
2. In the app press **Bluetooth**, choose the device and enter the PIN. The default PIN is **0000**.
3. Use **Settings → Change bridge PIN**. Bluetooth accepts 4–8 digits. Private Wi-Fi requires eight digits.
4. After 5 wrong PINs the bridge locks for 60 seconds.

The blue LED on GPIO2 is lit while a phone is connected and the PIN was accepted.

## Protocol

- Phone to bridge: `PIN:<pin>\n` first. The bridge answers `OK\n`, `NO\n` (and disconnects) or `LOCK\n`.
- After `OK` the link is transparent: frames are `0x7E` + 64-byte USB packet + CRC-8 (polynomial 0x07).
- `#SETPIN:<4-8 digits>\n` changes the PIN. It is accepted only between frames.
- The station sends live data only while a valid frame arrived in the last 3 seconds (the app sends an empty keepalive packet every second).
- Firmware updates (bootloader jump) are blocked over UART and only work over USB.


## Private telemetry

The app connects to TCP 8443 using TLS 1.2 with a pre-shared key. The paired viewer can read telemetry. Control requires a fresh Bluetooth grant. Network credentials are configured through the app and stored on the bridge. Leave `WifiConfig.h` free of personal credentials.
